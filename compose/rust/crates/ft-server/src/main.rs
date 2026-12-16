//! ft-server：在线优先账本服务。当前覆盖认证、工作区、账本读取；其余入口以
//! `501 not_migrated` 明确返回并登记（不做静默 404，也不代理旧实现）。

mod assistant;
mod finance;
mod auth;
mod cash;
mod catalog;
mod config;
mod import;
mod invest;
mod legacy;
mod legacy_write;
mod ledger;
mod members;
mod relation;
mod sections;
mod route_inventory;
mod write_set;
mod state;

use std::collections::HashMap;
use std::sync::Arc;

use axum::extract::{DefaultBodyLimit, Path, Query, State};
use axum::http::{HeaderMap, StatusCode};
use axum::response::{IntoResponse, Response};
use axum::routing::{delete, get, patch, post, put};
use axum::{Json, Router};
use ft_contracts::auth::{LoginRequest, RegisterRequest, SessionResponse, SessionState};
use ft_contracts::ledger::{LedgerVersion, PageQuery};
use ft_contracts::page::{Page, PageCursor, Section};
use ft_contracts::workspace::{CreateWorkspaceRequest, WorkspaceSummary};
use ft_contracts::WireError;
use ft_core::error::{FtError, FtResult};
use ft_store::Db;
use serde_json::{json, Value};
use tower_http::cors::{AllowOrigin, CorsLayer};
use tower_http::trace::TraceLayer;

use crate::auth::Principal;
use crate::config::Config;
use crate::state::AppState;

/// 错误信封：`{"error": {"code": "...", "details": ...}}`
pub struct ApiError(pub FtError);

impl From<FtError> for ApiError {
    fn from(error: FtError) -> Self {
        ApiError(error)
    }
}

impl IntoResponse for ApiError {
    fn into_response(self) -> Response {
        let status = StatusCode::from_u16(self.0.status).unwrap_or(StatusCode::INTERNAL_SERVER_ERROR);
        let body = WireError { code: self.0.code.to_string(), details: self.0.details };
        (status, Json(json!({ "error": body }))).into_response()
    }
}

type ApiResult<T> = Result<Json<T>, ApiError>;

async fn principal(state: &AppState, headers: &HeaderMap) -> FtResult<(String, Principal)> {
    let token = auth::bearer_token(headers).ok_or_else(|| FtError::unauthorized("auth_token_missing"))?;
    let principal = auth::resolve_principal(&state.db, &token).await?;
    Ok((token, principal))
}

fn require_workspace(principal: &Principal, requested: Option<String>) -> FtResult<String> {
    match (principal.workspace_id.clone(), requested) {
        (Some(active), None) => Ok(active),
        (Some(active), Some(requested)) if requested == active => Ok(active),
        (Some(_), Some(_)) => Err(FtError::forbidden("workspace_access_denied")),
        (None, Some(requested)) => Ok(requested),
        (None, None) => Err(FtError::conflict("workspace_not_selected")),
    }
}

async fn register(State(state): State<AppState>, Json(body): Json<RegisterRequest>) -> ApiResult<SessionResponse> {
    Ok(Json(auth::register(&state, body).await?))
}

async fn login(State(state): State<AppState>, Json(body): Json<LoginRequest>) -> ApiResult<SessionResponse> {
    Ok(Json(auth::login(&state, body).await?))
}

async fn logout(State(state): State<AppState>, headers: HeaderMap) -> ApiResult<Value> {
    let token = auth::bearer_token(&headers).ok_or_else(|| FtError::unauthorized("auth_token_missing"))?;
    auth::logout(&state, &token).await?;
    Ok(Json(json!({ "ok": true })))
}

async fn session(State(state): State<AppState>, headers: HeaderMap) -> ApiResult<SessionState> {
    let (_, principal) = principal(&state, &headers).await?;
    Ok(Json(auth::session_state(&state, &principal).await?))
}

async fn list_workspaces(State(state): State<AppState>, headers: HeaderMap) -> ApiResult<Vec<WorkspaceSummary>> {
    let (_, principal) = principal(&state, &headers).await?;
    Ok(Json(auth::workspaces_of(&state.db, &principal.user_id).await?))
}

async fn create_workspace(
    State(state): State<AppState>,
    headers: HeaderMap,
    Json(body): Json<CreateWorkspaceRequest>,
) -> ApiResult<WorkspaceSummary> {
    let (_, principal) = principal(&state, &headers).await?;
    Ok(Json(auth::create_workspace(&state, &principal, &body.name).await?))
}

async fn select_workspace(
    State(state): State<AppState>,
    headers: HeaderMap,
    Path(workspace): Path<String>,
) -> ApiResult<Value> {
    let (token, principal) = principal(&state, &headers).await?;
    auth::select_workspace(&state, &token, &principal, &workspace).await?;
    Ok(Json(json!({ "active_workspace_id": workspace })))
}

async fn ledger_version(
    State(state): State<AppState>,
    headers: HeaderMap,
    Query(query): Query<std::collections::HashMap<String, String>>,
) -> ApiResult<LedgerVersion> {
    let (_, principal) = principal(&state, &headers).await?;
    let workspace = require_workspace(&principal, query.get("workspace_id").cloned())?;
    Ok(Json(ledger::version(&state, &workspace).await?))
}

async fn ledger_pages(
    State(state): State<AppState>,
    headers: HeaderMap,
    Query(query): Query<PageQuery>,
) -> ApiResult<Page<Value>> {
    let (_, principal) = principal(&state, &headers).await?;
    let section = Section::parse(&query.section)
        .ok_or_else(|| FtError::bad_request("ledger_section_unknown"))?;
    let workspace = require_workspace(&principal, None)?;
    let cursor = match &query.cursor {
        Some(raw) => Some(PageCursor::decode(raw).ok_or_else(|| FtError::bad_request("ledger_cursor_invalid"))?),
        None => None,
    };
    let limit = query.limit.unwrap_or(state.config.page_limit);
    Ok(Json(ledger::page(&state, &workspace, section, cursor, query.ledger_seq, limit).await?))
}

async fn create_account(
    State(state): State<AppState>,
    headers: HeaderMap,
    Json(body): Json<CreateAccountBody>,
) -> ApiResult<Value> {
    let (_, principal) = principal(&state, &headers).await?;
    let workspace = require_workspace(&principal, None)?;
    Ok(Json(ledger::create_account(&state, &workspace, &body.name, &body.account_type).await?))
}

#[derive(serde::Deserialize)]
struct CreateAccountBody {
    name: String,
    #[serde(default = "default_account_type")]
    account_type: String,
}

fn default_account_type() -> String {
    "cash".to_string()
}

async fn update_account(
    State(state): State<AppState>,
    headers: HeaderMap,
    Path(account_id): Path<i64>,
    Json(body): Json<UpdateAccountBody>,
) -> ApiResult<Value> {
    let (_, principal) = principal(&state, &headers).await?;
    let workspace = require_workspace(&principal, None)?;
    Ok(Json(
        catalog::update_account(&state, &workspace, account_id, body.name.as_deref(), body.active).await?,
    ))
}

#[derive(serde::Deserialize)]
struct UpdateAccountBody {
    name: Option<String>,
    active: Option<bool>,
}

async fn create_category(
    State(state): State<AppState>,
    headers: HeaderMap,
    Json(body): Json<CategoryBody>,
) -> ApiResult<Value> {
    let (_, principal) = principal(&state, &headers).await?;
    let workspace = require_workspace(&principal, None)?;
    Ok(Json(
        catalog::create_category(
            &state,
            &workspace,
            body.name.as_deref().unwrap_or(""),
            body.parent_id.as_deref(),
            body.description.as_deref(),
            body.sort_order.unwrap_or(0),
        )
        .await?,
    ))
}

async fn update_category(
    State(state): State<AppState>,
    headers: HeaderMap,
    Path(category_id): Path<String>,
    Json(body): Json<CategoryBody>,
) -> ApiResult<Value> {
    let (_, principal) = principal(&state, &headers).await?;
    let workspace = require_workspace(&principal, None)?;
    Ok(Json(
        catalog::update_category(
            &state,
            &workspace,
            &category_id,
            body.name.as_deref().filter(|name| !name.trim().is_empty()),
            body.description.as_deref(),
            body.sort_order,
        )
        .await?,
    ))
}

#[derive(serde::Deserialize)]
struct CategoryBody {
    name: Option<String>,
    parent_id: Option<String>,
    description: Option<String>,
    sort_order: Option<i64>,
}

async fn create_cash_record(
    State(state): State<AppState>,
    headers: HeaderMap,
    Json(body): Json<cash::CreateCashRecord>,
) -> ApiResult<Value> {
    let (_, principal) = principal(&state, &headers).await?;
    let workspace = require_workspace(&principal, None)?;
    let key = headers
        .get("idempotency-key")
        .and_then(|value| value.to_str().ok())
        .map(|value| value.trim().to_string())
        .filter(|value| !value.is_empty() && value.len() <= 255)
        .ok_or_else(|| ApiError(FtError::bad_request("mutation_idempotency_key_required")))?;
    Ok(Json(cash::create(&state, &workspace, &principal.user_id, &key, &body).await?))
}

async fn receipt_by_id(
    State(state): State<AppState>,
    headers: HeaderMap,
    Path(receipt_id): Path<String>,
) -> ApiResult<Value> {
    let (_, principal) = principal(&state, &headers).await?;
    let workspace = require_workspace(&principal, None)?;
    Ok(Json(cash::receipt_by_id(&state, &workspace, &principal.user_id, &receipt_id).await?))
}

async fn create_batch(State(state): State<AppState>, headers: HeaderMap) -> ApiResult<Value> {
    let (_, principal) = principal(&state, &headers).await?;
    let workspace = require_workspace(&principal, None)?;
    Ok(Json(import::create_batch(&state, &workspace, &principal.user_id).await?))
}

async fn upload_file(
    State(state): State<AppState>,
    headers: HeaderMap,
    Path(batch_id): Path<String>,
    Query(query): Query<std::collections::HashMap<String, String>>,
    body: axum::body::Bytes,
) -> ApiResult<Value> {
    let (_, principal) = principal(&state, &headers).await?;
    let workspace = require_workspace(&principal, None)?;
    let filename = query.get("filename").cloned().unwrap_or_else(|| "upload.csv".to_string());
    let password = query
        .get("password")
        .cloned()
        .or_else(|| ft_import::pdf_source::password_from_filename(&filename));
    let append = match query.get("append").map(String::as_str) {
        None | Some("false") => false,
        Some("true") => true,
        _ => return Err(FtError::bad_request("import_append_invalid").into()),
    };
    Ok(Json(import::upload(&state, &workspace, &principal.user_id, &batch_id, &filename, password.as_deref(), &body, append).await?))
}

async fn get_batch(
    State(state): State<AppState>,
    headers: HeaderMap,
    Path(batch_id): Path<String>,
) -> ApiResult<Value> {
    let (_, principal) = principal(&state, &headers).await?;
    let workspace = require_workspace(&principal, None)?;
    Ok(Json(import::fetch_batch(&state, &workspace, &principal.user_id, &batch_id).await?))
}

async fn import_sources(
    State(state): State<AppState>, headers: HeaderMap, Path(batch_id): Path<String>,
) -> ApiResult<ft_contracts::ImportPreparation> {
    let (_, principal) = principal(&state, &headers).await?;
    let workspace = require_workspace(&principal, None)?;
    Ok(Json(import::preparation(&state, &workspace, &principal.user_id, &batch_id).await?))
}

async fn import_mapping(
    State(state): State<AppState>,
    headers: HeaderMap,
    Path(batch_id): Path<String>,
) -> ApiResult<Value> {
    let (_, principal) = principal(&state, &headers).await?;
    let workspace = require_workspace(&principal, None)?;
    Ok(Json(import::mapping(&state, &workspace, &principal.user_id, &batch_id).await?))
}

#[derive(serde::Deserialize)]
#[serde(deny_unknown_fields)]
struct ImportPaging {
    after: Option<usize>,
    limit: Option<usize>,
}

async fn import_preview(
    State(state): State<AppState>,
    headers: HeaderMap,
    Path(batch_id): Path<String>,
    Json(body): Json<ft_contracts::ImportPreview>,
) -> ApiResult<ft_contracts::ImportPage> {
    let (_, principal) = principal(&state, &headers).await?;
    let workspace = require_workspace(&principal, None)?;
    Ok(Json(import::preview(&state, &workspace, &principal.user_id, &batch_id, body, 200).await?))
}

async fn import_processing(
    State(state): State<AppState>,
    headers: HeaderMap,
    Path(batch_id): Path<String>,
    Query(query): Query<ImportPaging>,
) -> ApiResult<Value> {
    let (_, principal) = principal(&state, &headers).await?;
    let workspace = require_workspace(&principal, None)?;
    Ok(Json(import::processing(&state, &workspace, &principal.user_id, &batch_id,
        query.after.unwrap_or(0), query.limit.unwrap_or(200)).await?))
}

async fn import_review(
    State(state): State<AppState>,
    headers: HeaderMap,
    Path(batch_id): Path<String>,
    Query(query): Query<ImportPaging>,
) -> ApiResult<ft_contracts::ImportPage> {
    let (_, principal) = principal(&state, &headers).await?;
    let workspace = require_workspace(&principal, None)?;
    Ok(Json(import::review(&state, &workspace, &principal.user_id, &batch_id,
        query.after.unwrap_or(0), query.limit.unwrap_or(200)).await?))
}

async fn import_confirm(
    State(state): State<AppState>,
    headers: HeaderMap,
    Path(batch_id): Path<String>,
    body: Result<Json<ft_contracts::ImportConfirm>, axum::extract::rejection::JsonRejection>,
) -> ApiResult<Value> {
    let (_, principal) = principal(&state, &headers).await?;
    let workspace = require_workspace(&principal, None)?;
    let key = headers
        .get("idempotency-key")
        .and_then(|value| value.to_str().ok())
        .map(|value| value.trim().to_string())
        .filter(|value| !value.is_empty() && value.len() <= 255)
        .ok_or_else(|| ApiError(FtError::bad_request("mutation_idempotency_key_required")))?;
    let Json(_) = body.map_err(|_| ApiError(FtError::bad_request("import_confirm_invalid")))?;
    Ok(Json(import::confirm(&state, &workspace, &principal.user_id, &batch_id, &key).await?))
}

async fn write_set_submit(
    State(state): State<AppState>,
    headers: HeaderMap,
    Query(query): Query<std::collections::HashMap<String, String>>,
    Json(body): Json<Value>,
) -> ApiResult<Value> {
    let (_, principal) = principal(&state, &headers).await?;
    let workspace = require_workspace(&principal, query.get("workspace_id").cloned())?;
    let key = idempotency_key(&headers)?;
    Ok(Json(write_set::submit(&state, &workspace, &principal.user_id, &key, &body).await?))
}

async fn write_set_status(
    State(state): State<AppState>,
    headers: HeaderMap,
    Query(query): Query<std::collections::HashMap<String, String>>,
) -> ApiResult<Value> {
    let (_, principal) = principal(&state, &headers).await?;
    let workspace = require_workspace(&principal, query.get("workspace_id").cloned())?;
    let key = idempotency_key(&headers)?;
    Ok(Json(write_set::status(&state, &workspace, &principal.user_id, &key).await?))
}

async fn write_set_receipt(
    State(state): State<AppState>,
    headers: HeaderMap,
    Query(query): Query<std::collections::HashMap<String, String>>,
) -> ApiResult<Value> {
    let (_, principal) = principal(&state, &headers).await?;
    let workspace = require_workspace(&principal, query.get("workspace_id").cloned())?;
    let key = idempotency_key(&headers)?;
    let receipt = cash::receipt_by_key(&state, &workspace, &principal.user_id, &key)
        .await?
        .ok_or_else(|| ApiError(FtError::not_found("receipt_not_found")))?;
    Ok(Json(receipt))
}

async fn deprecated_usage(State(state): State<AppState>, headers: HeaderMap) -> ApiResult<Value> {
    principal(&state, &headers).await?;
    Ok(Json(write_set::usage_report()))
}

/// 路由清单：已实现与未移植分开列，未移植的入口由兜底 handler 返回 501。
async fn diagnostics_routes(State(state): State<AppState>, headers: HeaderMap) -> ApiResult<Value> {
    principal(&state, &headers).await?;
    let implemented = route_inventory::IMPLEMENTED
        .iter()
        .map(|(method, path)| {
            serde_json::json!({ "method": method, "path": path, "state": "implemented" })
        })
        .collect::<Vec<_>>();
    let migrated: std::collections::HashSet<&str> = route_inventory::IMPLEMENTED.iter().map(|entry| entry.1).collect();
    let pending = route_inventory::NOT_MIGRATED
        .iter()
        .filter(|entry| !migrated.contains(entry.1))
        .map(|(method, path)| {
            serde_json::json!({ "method": method, "path": path, "state": "not_migrated" })
        })
        .collect::<Vec<_>>();
    Ok(Json(serde_json::json!({
        "declared_total": route_inventory::DECLARED_TOTAL,
        "implemented": implemented,
        "not_migrated": pending,
    })))
}


fn idempotency_key(headers: &HeaderMap) -> Result<String, ApiError> {
    headers
        .get("idempotency-key")
        .and_then(|value| value.to_str().ok())
        .map(|value| value.trim().to_string())
        .filter(|value| !value.is_empty() && value.len() <= 255)
        .ok_or_else(|| ApiError(FtError::bad_request("mutation_idempotency_key_required")))
}

async fn create_investment_event(
    State(state): State<AppState>,
    headers: HeaderMap,
    Json(body): Json<InvestmentBody>,
) -> ApiResult<Value> {
    let (_, principal) = principal(&state, &headers).await?;
    let workspace = require_workspace(&principal, None)?;
    let input = invest::InvestmentInput {
        account_id: body.account_id,
        record_type: &body.record_type,
        record_subtype: &body.record_subtype,
        occurred_at: &body.occurred_at,
        currency: &body.currency,
        note: &body.note,
        from_ticker: &body.from_ticker,
        from_amount: body.from_amount.as_deref(),
        to_ticker: &body.to_ticker,
        to_amount: body.to_amount.as_deref(),
        commission: body.commission.as_deref(),
        commission_asset: &body.commission_asset,
        payload: body.payload,
    };
    Ok(Json(invest::create_event(&state, &workspace, &input).await?))
}

#[derive(serde::Deserialize)]
struct InvestmentBody {
    account_id: i64,
    record_type: String,
    #[serde(default = "not_applicable_subtype")]
    record_subtype: String,
    occurred_at: String,
    #[serde(default)]
    currency: String,
    #[serde(default)]
    note: String,
    #[serde(default)]
    from_ticker: String,
    from_amount: Option<String>,
    #[serde(default)]
    to_ticker: String,
    to_amount: Option<String>,
    commission: Option<String>,
    #[serde(default)]
    commission_asset: String,
    #[serde(default = "empty_object")]
    payload: Value,
}

fn not_applicable_subtype() -> String {
    "not_applicable".to_string()
}

fn empty_object() -> Value {
    json!({})
}

async fn update_investment_event(
    State(state): State<AppState>,
    headers: HeaderMap,
    Path(event_id): Path<i64>,
    Json(body): Json<Value>,
) -> ApiResult<Value> {
    let (_, principal) = principal(&state, &headers).await?;
    let workspace = require_workspace(&principal, None)?;
    let note = body
        .get("note")
        .and_then(Value::as_str)
        .ok_or_else(|| ApiError(FtError::bad_request("investment_patch_empty")))?;
    Ok(Json(invest::update_event_note(&state, &workspace, event_id, note).await?))
}

async fn list_sync_cursors(
    State(state): State<AppState>,
    headers: HeaderMap,
    Query(query): Query<std::collections::HashMap<String, String>>,
) -> ApiResult<Value> {
    let (_, principal) = principal(&state, &headers).await?;
    let workspace = require_workspace(&principal, None)?;
    let account_id = query.get("account_id").and_then(|value| value.parse::<i64>().ok());
    Ok(Json(invest::list_cursors(&state, &workspace, account_id).await?))
}

async fn put_sync_cursor(
    State(state): State<AppState>,
    headers: HeaderMap,
    Json(body): Json<SyncCursorBody>,
) -> ApiResult<Value> {
    let (_, principal) = principal(&state, &headers).await?;
    let workspace = require_workspace(&principal, None)?;
    Ok(Json(
        invest::put_cursor(&state, &workspace, body.account_id, &body.source_type, &body.cursor_value).await?,
    ))
}

#[derive(serde::Deserialize)]
struct SyncCursorBody {
    account_id: i64,
    source_type: String,
    cursor_value: String,
}

async fn decide_relation(
    State(state): State<AppState>,
    headers: HeaderMap,
    Path(relation_id): Path<i64>,
    Json(body): Json<Value>,
) -> ApiResult<Value> {
    let (_, principal) = principal(&state, &headers).await?;
    let workspace = require_workspace(&principal, None)?;
    let decision = body
        .get("decision")
        .and_then(Value::as_str)
        .ok_or_else(|| ApiError(FtError::bad_request("relation_decision_invalid")))?;
    Ok(Json(
        relation::decide(&state, &workspace, &principal.user_id, relation_id, decision).await?,
    ))
}

async fn list_members_record(
    State(state): State<AppState>,
    headers: HeaderMap,
    Path(workspace_id): Path<String>,
) -> ApiResult<Value> {
    let (_, principal) = principal(&state, &headers).await?;
    if principal.workspace_id.as_deref() != Some(workspace_id.as_str()) {
        return Err(ApiError(FtError::not_found("workspace_not_found")));
    }
    Ok(Json(members::list_members(&state, &workspace_id).await?))
}

async fn add_member(
    State(state): State<AppState>,
    headers: HeaderMap,
    Path(workspace_id): Path<String>,
    Json(body): Json<MemberBody>,
) -> ApiResult<Value> {
    let (_, principal) = principal(&state, &headers).await?;
    Ok(Json(
        members::add_member(&state, &workspace_id, &principal.user_id, &body.email, &body.role).await?,
    ))
}

#[derive(serde::Deserialize)]
struct MemberBody {
    email: String,
    #[serde(default = "editor_role")]
    role: String,
}

fn editor_role() -> String {
    "editor".to_string()
}

async fn remove_member(
    State(state): State<AppState>,
    headers: HeaderMap,
    Path((workspace_id, user_id)): Path<(String, String)>,
) -> ApiResult<Value> {
    let (_, principal) = principal(&state, &headers).await?;
    Ok(Json(
        members::remove_member(&state, &workspace_id, &principal.user_id, &user_id).await?,
    ))
}

async fn create_invitation(
    State(state): State<AppState>,
    headers: HeaderMap,
    Path(workspace_id): Path<String>,
    Json(body): Json<InvitationBody>,
) -> ApiResult<Value> {
    let (_, principal) = principal(&state, &headers).await?;
    Ok(Json(
        members::create_invitation(&state, &workspace_id, &principal.user_id, &body.role, body.ttl_seconds).await?,
    ))
}

#[derive(serde::Deserialize)]
struct InvitationBody {
    #[serde(default = "editor_role")]
    role: String,
    #[serde(default = "invitation_ttl")]
    ttl_seconds: i64,
}

fn invitation_ttl() -> i64 {
    7 * 24 * 3600
}

async fn accept_invitation(
    State(state): State<AppState>,
    headers: HeaderMap,
    Path(token): Path<String>,
) -> ApiResult<Value> {
    let (_, principal) = principal(&state, &headers).await?;
    Ok(Json(members::accept_invitation(&state, &principal.user_id, &token).await?))
}

async fn create_funding_relation(
    State(state): State<AppState>,
    headers: HeaderMap,
    Json(body): Json<FundingBody>,
) -> ApiResult<Value> {
    let (_, principal) = principal(&state, &headers).await?;
    let workspace = require_workspace(&principal, None)?;
    let input = finance::FundingInput {
        cash_transaction_component_id: body.cash_transaction_component_id,
        investment_event_id: body.investment_event_id,
        direction: &body.direction,
        rule_id: &body.rule_id,
        evidence: body.evidence,
        expected_revision: body.expected_revision,
    };
    Ok(Json(
        finance::create_funding_relation(&state, &workspace, &principal.user_id, &input).await?,
    ))
}

#[derive(serde::Deserialize)]
struct FundingBody {
    cash_transaction_component_id: i64,
    investment_event_id: i64,
    direction: String,
    #[serde(default)]
    rule_id: String,
    #[serde(default = "empty_object")]
    evidence: Value,
    expected_revision: Option<i64>,
}

async fn decide_funding_relation(
    State(state): State<AppState>,
    headers: HeaderMap,
    Path(relation_id): Path<i64>,
    Json(body): Json<Value>,
) -> ApiResult<Value> {
    let (_, principal) = principal(&state, &headers).await?;
    let workspace = require_workspace(&principal, None)?;
    let decision = body
        .get("decision")
        .and_then(Value::as_str)
        .ok_or_else(|| ApiError(FtError::bad_request("funding_decision_invalid")))?;
    let expected = body.get("expected_revision").and_then(Value::as_i64);
    Ok(Json(
        finance::decide_funding_relation(&state, &workspace, &principal.user_id, relation_id, decision, expected).await?,
    ))
}

async fn list_funding_relations(
    State(state): State<AppState>,
    headers: HeaderMap,
) -> ApiResult<Value> {
    let (_, principal) = principal(&state, &headers).await?;
    let workspace = require_workspace(&principal, None)?;
    Ok(Json(finance::list_funding_relations(&state, &workspace).await?))
}

async fn portfolio_summary(
    State(state): State<AppState>,
    headers: HeaderMap,
    Query(query): Query<std::collections::HashMap<String, String>>,
) -> ApiResult<Value> {
    let (_, principal) = principal(&state, &headers).await?;
    let workspace = require_workspace(&principal, None)?;
    Ok(Json(
        finance::portfolio_summary(
            &state,
            &workspace,
            query.get("from").map(String::as_str),
            query.get("to").map(String::as_str),
        )
        .await?,
    ))
}

async fn assistant_policy(State(state): State<AppState>, headers: HeaderMap) -> ApiResult<Value> {
    principal(&state, &headers).await?;
    Ok(Json(assistant::context_policy(&state).await?))
}

async fn assistant_inference(State(state): State<AppState>, headers: HeaderMap) -> ApiResult<Value> {
    principal(&state, &headers).await?;
    Ok(Json(assistant::inference(&state).await?))
}

async fn healthz() -> Json<Value> {
    Json(json!({ "status": "ok" }))
}

async fn readyz(State(state): State<AppState>) -> ApiResult<Value> {
    state.db.ping().await?;
    Ok(Json(json!({ "status": "ready", "schema_version": ft_store::migrate::SCHEMA_VERSION })))
}

async fn not_migrated(request: axum::http::request::Request<axum::body::Body>) -> ApiError {
    ApiError(
        FtError::new(501, "not_migrated").with_details(json!({
            "method": request.method().to_string(),
            "path": request.uri().path(),
        })),
    )
}

/// 站点跨源：只放行 `FT_WEB_ORIGIN` 列出的来源，方法覆盖账本读写的全部动词。
fn cors(origins: &[String]) -> CorsLayer {
    use axum::http::header::{AUTHORIZATION, CONTENT_TYPE};
    use axum::http::Method;
    let layer = CorsLayer::new()
        .allow_methods([
            Method::GET,
            Method::POST,
            Method::PUT,
            Method::PATCH,
            Method::DELETE,
            Method::OPTIONS,
        ])
        .allow_headers([AUTHORIZATION, CONTENT_TYPE, axum::http::HeaderName::from_static("idempotency-key")])
        .allow_credentials(true);
    if origins.is_empty() {
        return layer;
    }
    let parsed = origins
        .iter()
        .filter_map(|origin| origin.parse::<axum::http::HeaderValue>().ok())
        .collect::<Vec<_>>();
    layer.allow_origin(AllowOrigin::list(parsed))
}


// ---- 旧形状读路径（批次 1）：账户、流水、分类、选项、快照、计划与收据子路径 ----

async fn legacy_accounts(
    State(state): State<AppState>,
    headers: HeaderMap,
    Query(query): Query<HashMap<String, String>>,
) -> ApiResult<Value> {
    let (_, principal) = principal(&state, &headers).await?;
    let workspace = require_workspace(&principal, None)?;
    let active_only = query.get("active").map(|value| value == "true" || value == "1").unwrap_or(false);
    Ok(Json(legacy::list_accounts(&state, &workspace, active_only).await?))
}

async fn legacy_account(
    State(state): State<AppState>,
    headers: HeaderMap,
    Path(account_id): Path<String>,
) -> ApiResult<Value> {
    let (_, principal) = principal(&state, &headers).await?;
    let workspace = require_workspace(&principal, None)?;
    let id = account_id.parse().map_err(|_| ApiError(FtError::not_found("account_not_found")))?;
    Ok(Json(legacy::get_account(&state, &workspace, id).await?))
}

async fn legacy_cash_records(
    State(state): State<AppState>,
    headers: HeaderMap,
    Query(query): Query<HashMap<String, String>>,
) -> ApiResult<Value> {
    let (_, principal) = principal(&state, &headers).await?;
    let workspace = require_workspace(&principal, None)?;
    let after = query.get("after").and_then(|value| value.parse().ok()).unwrap_or(0);
    let limit = query
        .get("limit")
        .and_then(|value| value.parse().ok())
        .unwrap_or(200usize)
        .min(1000);
    let account = query.get("account_id").and_then(|value| value.parse().ok());
    Ok(Json(legacy::list_cash_records(&state, &workspace, account, after, limit).await?))
}

async fn legacy_cash_record(
    State(state): State<AppState>,
    headers: HeaderMap,
    Path(transaction_id): Path<String>,
) -> ApiResult<Value> {
    let (_, principal) = principal(&state, &headers).await?;
    let workspace = require_workspace(&principal, None)?;
    let id = transaction_id
        .parse()
        .map_err(|_| ApiError(FtError::not_found("cash_record_not_found")))?;
    Ok(Json(legacy::get_cash_record(&state, &workspace, id).await?))
}

async fn legacy_association_targets(
    State(state): State<AppState>,
    headers: HeaderMap,
    Path(transaction_id): Path<String>,
) -> ApiResult<Value> {
    let (_, principal) = principal(&state, &headers).await?;
    let workspace = require_workspace(&principal, None)?;
    let id = transaction_id
        .parse()
        .map_err(|_| ApiError(FtError::not_found("cash_record_not_found")))?;
    Ok(Json(legacy::association_targets(&state, &workspace, id).await?))
}

async fn legacy_cash_categories(State(state): State<AppState>, headers: HeaderMap) -> ApiResult<Value> {
    let (_, principal) = principal(&state, &headers).await?;
    let workspace = require_workspace(&principal, None)?;
    Ok(Json(legacy::list_categories(&state, &workspace).await?))
}

async fn legacy_category_impact(
    State(state): State<AppState>,
    headers: HeaderMap,
    Path(category_id): Path<String>,
) -> ApiResult<Value> {
    let (_, principal) = principal(&state, &headers).await?;
    let workspace = require_workspace(&principal, None)?;
    Ok(Json(legacy::category_deletion_impact(&state, &workspace, &category_id).await?))
}

async fn legacy_ledger_options(State(state): State<AppState>, headers: HeaderMap) -> ApiResult<Value> {
    let (_, principal) = principal(&state, &headers).await?;
    let workspace = require_workspace(&principal, None)?;
    Ok(Json(legacy::ledger_options(&state, &workspace).await?))
}

async fn legacy_ledger_snapshot(State(state): State<AppState>, headers: HeaderMap) -> ApiResult<Value> {
    let (_, principal) = principal(&state, &headers).await?;
    let workspace = require_workspace(&principal, None)?;
    Ok(Json(legacy::ledger_snapshot(&state, &workspace).await?))
}

async fn legacy_investment_events(
    State(state): State<AppState>,
    headers: HeaderMap,
    Query(query): Query<HashMap<String, String>>,
) -> ApiResult<Value> {
    let (_, principal) = principal(&state, &headers).await?;
    let workspace = require_workspace(&principal, None)?;
    let after = query.get("after").and_then(|value| value.parse().ok()).unwrap_or(0);
    let limit = query.get("limit").and_then(|value| value.parse().ok()).unwrap_or(200usize).min(1000);
    Ok(Json(legacy::list_investment_events(&state, &workspace, after, limit).await?))
}

async fn legacy_investment_portfolio(State(state): State<AppState>, headers: HeaderMap) -> ApiResult<Value> {
    let (_, principal) = principal(&state, &headers).await?;
    let workspace = require_workspace(&principal, None)?;
    Ok(Json(legacy::investment_portfolio(&state, &workspace).await?))
}

/// 组合流：旧客户端按 SSE 订阅，这里推一次当前聚合并立即收尾。
async fn legacy_investment_portfolio_stream(
    State(state): State<AppState>,
    headers: HeaderMap,
) -> Result<Response, ApiError> {
    let (_, principal) = principal(&state, &headers).await?;
    let workspace = require_workspace(&principal, None)?;
    let payload = legacy::investment_portfolio(&state, &workspace).await?;
    let body = format!("event: portfolio\ndata: {}\n\n", serde_json::to_string(&payload).unwrap_or_default());
    Response::builder()
        .status(StatusCode::OK)
        .header("content-type", "text/event-stream")
        .header("cache-control", "no-store")
        .body(axum::body::Body::from(body))
        .map_err(|_| ApiError(FtError::internal("stream_failed")))
}

async fn legacy_pending_funding(State(state): State<AppState>, headers: HeaderMap) -> ApiResult<Value> {
    let (_, principal) = principal(&state, &headers).await?;
    let workspace = require_workspace(&principal, None)?;
    Ok(Json(legacy::pending_funding_relations(&state, &workspace).await?))
}

async fn legacy_plan(
    State(state): State<AppState>,
    headers: HeaderMap,
    Path(plan_id): Path<String>,
) -> ApiResult<Value> {
    let (_, principal) = principal(&state, &headers).await?;
    let workspace = require_workspace(&principal, None)?;
    Ok(Json(legacy::get_plan(&state, &workspace, &principal.user_id, &plan_id).await?))
}

async fn legacy_plan_items(
    State(state): State<AppState>,
    headers: HeaderMap,
    Path(plan_id): Path<String>,
) -> ApiResult<Value> {
    let (_, principal) = principal(&state, &headers).await?;
    let workspace = require_workspace(&principal, None)?;
    Ok(Json(legacy::plan_items(&state, &workspace, &principal.user_id, &plan_id).await?))
}

async fn legacy_plan_item(
    State(state): State<AppState>,
    headers: HeaderMap,
    Path((plan_id, item_id)): Path<(String, String)>,
) -> ApiResult<Value> {
    let (_, principal) = principal(&state, &headers).await?;
    let workspace = require_workspace(&principal, None)?;
    Ok(Json(legacy::plan_item(&state, &workspace, &principal.user_id, &plan_id, &item_id).await?))
}

async fn legacy_edit_context_plan(
    State(state): State<AppState>,
    headers: HeaderMap,
    Path(edit_context_id): Path<String>,
) -> ApiResult<Value> {
    let (_, principal) = principal(&state, &headers).await?;
    let workspace = require_workspace(&principal, None)?;
    let id = edit_context_id
        .parse()
        .map_err(|_| ApiError(FtError::not_found("cash_record_not_found")))?;
    Ok(Json(legacy::edit_context_plan(&state, &workspace, id).await?))
}

async fn legacy_receipt_by_key(
    State(state): State<AppState>,
    headers: HeaderMap,
    Query(query): Query<HashMap<String, String>>,
) -> ApiResult<Value> {
    let (_, principal) = principal(&state, &headers).await?;
    let workspace = require_workspace(&principal, None)?;
    let key = query
        .get("key")
        .or_else(|| query.get("idempotency_key"))
        .ok_or_else(|| ApiError(FtError::bad_request("receipt_key_required")))?;
    Ok(Json(legacy::receipt_by_key_path(&state, &workspace, &principal.user_id, key).await?))
}

async fn legacy_receipt_by_key_path(
    State(state): State<AppState>,
    headers: HeaderMap,
    Path(key): Path<String>,
) -> ApiResult<Value> {
    let (_, principal) = principal(&state, &headers).await?;
    let workspace = require_workspace(&principal, None)?;
    Ok(Json(legacy::receipt_by_key_path(&state, &workspace, &principal.user_id, &key).await?))
}

async fn legacy_receipt_path(
    State(state): State<AppState>,
    headers: HeaderMap,
    Path((receipt_id, path)): Path<(String, String)>,
) -> ApiResult<Value> {
    let (_, principal) = principal(&state, &headers).await?;
    let workspace = require_workspace(&principal, None)?;
    Ok(Json(legacy::receipt_path(&state, &workspace, &principal.user_id, &receipt_id, &path).await?))
}

async fn legacy_current_workspace(State(state): State<AppState>, headers: HeaderMap) -> ApiResult<Value> {
    let (_, principal) = principal(&state, &headers).await?;
    let workspace = require_workspace(&principal, None)?;
    Ok(Json(legacy::current_workspace(&state, &workspace).await?))
}

async fn legacy_members(State(state): State<AppState>, headers: HeaderMap) -> ApiResult<Value> {
    let (_, principal) = principal(&state, &headers).await?;
    let workspace = require_workspace(&principal, None)?;
    Ok(Json(members::list_members(&state, &workspace).await?))
}

async fn legacy_invitation_preview(
    State(state): State<AppState>,
    headers: HeaderMap,
    Path(token): Path<String>,
) -> ApiResult<Value> {
    principal(&state, &headers).await?;
    Ok(Json(legacy::invitation_preview(&state, &token).await?))
}

/// OpenAPI：由路由清单生成，路径与方法是唯一事实来源。
async fn openapi_document(State(state): State<AppState>) -> Json<Value> {
    let mut paths = serde_json::Map::new();
    for (method, path) in route_inventory::IMPLEMENTED {
        if !path.starts_with("/api/v1") {
            continue;
        }
        let entry = paths.entry(path.to_string()).or_insert_with(|| json!({}));
        if let Some(object) = entry.as_object_mut() {
            object.insert(
                method.to_ascii_lowercase(),
                json!({ "responses": { "200": { "description": "ok" } } }),
            );
        }
    }
    let _ = state;
    Json(json!({
        "openapi": "3.1.0",
        "info": { "title": "finance-tracker", "version": "0.1.0" },
        "servers": [{ "url": "/" }],
        "paths": paths,
    }))
}


// ---- 旧形状写路径（批次 2）：账户/分类/流水维护、转账、计划、投影与成员 ----

async fn legacy_delete_account(
    State(state): State<AppState>,
    headers: HeaderMap,
    Path(account_id): Path<String>,
) -> ApiResult<Value> {
    let (_, principal) = principal(&state, &headers).await?;
    let workspace = require_workspace(&principal, None)?;
    let id: i64 = account_id.parse().map_err(|_| ApiError(FtError::not_found("account_not_found")))?;
    Ok(Json(legacy_write::delete_account(&state, &workspace, id).await?))
}

async fn legacy_patch_account(
    State(state): State<AppState>,
    headers: HeaderMap,
    Path(account_id): Path<String>,
    Json(body): Json<Value>,
) -> ApiResult<Value> {
    let (_, principal) = principal(&state, &headers).await?;
    let workspace = require_workspace(&principal, None)?;
    let id: i64 = account_id.parse().map_err(|_| ApiError(FtError::not_found("account_not_found")))?;
    let name = body.get("name").and_then(Value::as_str);
    let active = body.get("active").and_then(Value::as_bool);
    Ok(Json(catalog::update_account(&state, &workspace, id, name, active).await?))
}

async fn legacy_delete_category(
    State(state): State<AppState>,
    headers: HeaderMap,
    Path(category_id): Path<String>,
) -> ApiResult<Value> {
    let (_, principal) = principal(&state, &headers).await?;
    let workspace = require_workspace(&principal, None)?;
    Ok(Json(legacy_write::delete_category(&state, &workspace, &category_id).await?))
}

async fn legacy_reorder_category(
    State(state): State<AppState>,
    headers: HeaderMap,
    Path(category_id): Path<String>,
    Json(body): Json<Value>,
) -> ApiResult<Value> {
    let (_, principal) = principal(&state, &headers).await?;
    let workspace = require_workspace(&principal, None)?;
    Ok(Json(legacy_write::reorder_category(&state, &workspace, &category_id, &body).await?))
}

async fn legacy_delete_cash_record(
    State(state): State<AppState>,
    headers: HeaderMap,
    Path(transaction_id): Path<String>,
) -> ApiResult<Value> {
    let (_, principal) = principal(&state, &headers).await?;
    let workspace = require_workspace(&principal, None)?;
    let key = idempotency_key(&headers)?;
    let id: i64 = transaction_id
        .parse()
        .map_err(|_| ApiError(FtError::not_found("cash_record_not_found")))?;
    Ok(Json(legacy_write::delete_cash_record(&state, &workspace, &principal.user_id, id, &key).await?))
}

async fn legacy_patch_draft(
    State(state): State<AppState>,
    headers: HeaderMap,
    Path(transaction_id): Path<String>,
    Json(body): Json<Value>,
) -> ApiResult<Value> {
    let (_, principal) = principal(&state, &headers).await?;
    let workspace = require_workspace(&principal, None)?;
    let key = idempotency_key(&headers)?;
    let id: i64 = transaction_id
        .parse()
        .map_err(|_| ApiError(FtError::not_found("cash_record_not_found")))?;
    Ok(Json(legacy_write::patch_draft(&state, &workspace, &principal.user_id, id, &body, &key).await?))
}

async fn legacy_cash_commands(
    State(state): State<AppState>,
    headers: HeaderMap,
    Json(body): Json<Value>,
) -> ApiResult<Value> {
    let (_, principal) = principal(&state, &headers).await?;
    let workspace = require_workspace(&principal, None)?;
    let key = idempotency_key(&headers)?;
    Ok(Json(legacy_write::cash_commands(&state, &workspace, &principal.user_id, &body, &key).await?))
}

async fn legacy_transfer(
    State(state): State<AppState>,
    headers: HeaderMap,
    Json(body): Json<Value>,
) -> ApiResult<Value> {
    let (_, principal) = principal(&state, &headers).await?;
    let workspace = require_workspace(&principal, None)?;
    let key = idempotency_key(&headers)?;
    Ok(Json(legacy_write::transfer(&state, &workspace, &principal.user_id, &body, &key).await?))
}

async fn legacy_transfer_commands(
    State(state): State<AppState>,
    headers: HeaderMap,
    Json(body): Json<Value>,
) -> ApiResult<Value> {
    let (_, principal) = principal(&state, &headers).await?;
    let workspace = require_workspace(&principal, None)?;
    let key = idempotency_key(&headers)?;
    let command = body
        .get("commands")
        .and_then(Value::as_array)
        .and_then(|commands| commands.first())
        .cloned()
        .unwrap_or_else(|| body.clone());
    Ok(Json(legacy_write::transfer(&state, &workspace, &principal.user_id, &command, &key).await?))
}

async fn legacy_create_plan(
    State(state): State<AppState>,
    headers: HeaderMap,
    Json(body): Json<Value>,
) -> ApiResult<Value> {
    let (_, principal) = principal(&state, &headers).await?;
    let workspace = require_workspace(&principal, None)?;
    let key = idempotency_key(&headers)?;
    Ok(Json(legacy_write::create_plan(&state, &workspace, &principal.user_id, &body, &key).await?))
}

async fn legacy_commit_plan(
    State(state): State<AppState>,
    headers: HeaderMap,
    Path(plan_id): Path<String>,
    Json(body): Json<Value>,
) -> ApiResult<Value> {
    let (_, principal) = principal(&state, &headers).await?;
    let workspace = require_workspace(&principal, None)?;
    let key = idempotency_key(&headers)?;
    Ok(Json(legacy_write::commit_plan(&state, &workspace, &principal.user_id, &plan_id, &body, &key).await?))
}

async fn legacy_resolve(
    State(state): State<AppState>,
    headers: HeaderMap,
    Json(body): Json<Value>,
) -> ApiResult<Value> {
    let (_, principal) = principal(&state, &headers).await?;
    let workspace = require_workspace(&principal, None)?;
    Ok(Json(legacy_write::resolve(&state, &workspace, &principal.user_id, &body).await?))
}

async fn legacy_put_alias(
    State(state): State<AppState>,
    headers: HeaderMap,
    Json(body): Json<Value>,
) -> ApiResult<Value> {
    let (_, principal) = principal(&state, &headers).await?;
    let workspace = require_workspace(&principal, None)?;
    Ok(Json(legacy_write::put_account_alias(&state, &workspace, &body).await?))
}

async fn legacy_put_projection_category(
    State(state): State<AppState>,
    headers: HeaderMap,
    Path(projection_id): Path<String>,
    Json(body): Json<Value>,
) -> ApiResult<Value> {
    let (_, principal) = principal(&state, &headers).await?;
    let workspace = require_workspace(&principal, None)?;
    let id: i64 = projection_id
        .parse()
        .map_err(|_| ApiError(FtError::not_found("cash_record_not_found")))?;
    Ok(Json(legacy_write::set_category(&state, &workspace, id, &body).await?))
}

async fn legacy_put_projection_categories(
    State(state): State<AppState>,
    headers: HeaderMap,
    Json(body): Json<Value>,
) -> ApiResult<Value> {
    let (_, principal) = principal(&state, &headers).await?;
    let workspace = require_workspace(&principal, None)?;
    Ok(Json(legacy_write::set_categories(&state, &workspace, &body).await?))
}

async fn legacy_create_invitation(
    State(state): State<AppState>,
    headers: HeaderMap,
    Json(body): Json<Value>,
) -> ApiResult<Value> {
    let (_, principal) = principal(&state, &headers).await?;
    let workspace = require_workspace(&principal, None)?;
    let role = body.get("role").and_then(Value::as_str).unwrap_or("editor");
    let ttl = body.get("ttl_seconds").and_then(Value::as_i64).unwrap_or(600);
    Ok(Json(members::create_invitation(&state, &workspace, &principal.user_id, role, ttl).await?))
}

async fn legacy_put_member_role(
    State(state): State<AppState>,
    headers: HeaderMap,
    Path(user_id): Path<String>,
    Json(body): Json<Value>,
) -> ApiResult<Value> {
    let (_, principal) = principal(&state, &headers).await?;
    let workspace = require_workspace(&principal, None)?;
    Ok(Json(legacy_write::set_member_role(&state, &workspace, &principal.user_id, &user_id, &body).await?))
}

async fn legacy_delete_member(
    State(state): State<AppState>,
    headers: HeaderMap,
    Path(user_id): Path<String>,
) -> ApiResult<Value> {
    let (_, principal) = principal(&state, &headers).await?;
    let workspace = require_workspace(&principal, None)?;
    Ok(Json(legacy_write::remove_member(&state, &workspace, &principal.user_id, &user_id).await?))
}

async fn legacy_put_workspace(
    State(state): State<AppState>,
    headers: HeaderMap,
    Json(body): Json<Value>,
) -> ApiResult<Value> {
    let (_, principal) = principal(&state, &headers).await?;
    let workspace = require_workspace(&principal, None)?;
    Ok(Json(legacy_write::rename_workspace(&state, &workspace, &body).await?))
}

async fn legacy_delete_workspace(State(state): State<AppState>, headers: HeaderMap) -> ApiResult<Value> {
    let (_, principal) = principal(&state, &headers).await?;
    let workspace = require_workspace(&principal, None)?;
    Ok(Json(legacy_write::delete_workspace(&state, &workspace, &principal.user_id).await?))
}


// ---- 批次 3：解析入口、投资导入、同步与融资扫描 ----

async fn legacy_parse_xls(
    State(state): State<AppState>,
    headers: HeaderMap,
    Query(query): Query<HashMap<String, String>>,
    body: axum::body::Bytes,
) -> ApiResult<Value> {
    principal(&state, &headers).await?;
    if body.len() as u64 > state.config.max_upload_bytes {
        return Err(ApiError(FtError::new(413, "import_file_too_large")));
    }
    let kind = match query.get("kind").map(String::as_str) {
        Some("xlsx") | None => 0u8,
        Some("xls") => 1u8,
        _ => return Err(ApiError(FtError::bad_request("import_file_type_unsupported"))),
    };
    Ok(Json(legacy::parse_workbook(&body, kind).await?))
}

async fn legacy_pdf_parse(
    State(state): State<AppState>,
    headers: HeaderMap,
    body: axum::body::Bytes,
) -> ApiResult<Value> {
    principal(&state, &headers).await?;
    if body.len() >= 5 && &body[..5] == b"%PDF-" {
        // PDF 文本抽取尚未移植（design.md §7 的 pdfium 对齐门禁未落地），明确报不支持而不是假装解析。
        return Err(ApiError(FtError::new(422, "import_pdf_parser_unavailable").with_details(json!({
            "bytes": body.len(),
            "hint": "先导出 CSV/XLSX，或等 pdfium 抽取器落地"
        }))));
    }
    Err(ApiError(FtError::bad_request("import_parse_failed")))
}

async fn legacy_currency_requirements(
    State(state): State<AppState>,
    headers: HeaderMap,
    Query(query): Query<HashMap<String, String>>,
    Json(body): Json<Value>,
) -> ApiResult<Value> {
    let (_, principal) = principal(&state, &headers).await?;
    let workspace = require_workspace(&principal, None)?;
    let batch_id = body
        .get("batch_id")
        .and_then(Value::as_str)
        .map(str::to_string)
        .or_else(|| query.get("batch_id").cloned())
        .ok_or_else(|| ApiError(FtError::bad_request("payload_invalid")))?;
    Ok(Json(legacy::currency_requirements(&state, &workspace, &batch_id).await?))
}

async fn legacy_investment_import(
    State(state): State<AppState>,
    headers: HeaderMap,
    Json(body): Json<Value>,
) -> ApiResult<Value> {
    let (_, principal) = principal(&state, &headers).await?;
    let workspace = require_workspace(&principal, None)?;
    let key = idempotency_key(&headers)?;
    Ok(Json(legacy_write::investment_import(&state, &workspace, &principal.user_id, &body, &key).await?))
}

async fn legacy_portfolio_refresh(State(state): State<AppState>, headers: HeaderMap) -> ApiResult<Value> {
    let (_, principal) = principal(&state, &headers).await?;
    let workspace = require_workspace(&principal, None)?;
    let mut payload = legacy::investment_portfolio(&state, &workspace).await?;
    if let Some(object) = payload.as_object_mut() {
        object.insert("refreshed_at".to_string(), json!(ft_core::time::LedgerTime::now().wire_text()));
    }
    Ok(Json(payload))
}

async fn legacy_operations_sync(
    State(state): State<AppState>,
    headers: HeaderMap,
    Json(body): Json<Value>,
) -> ApiResult<Value> {
    let (_, principal) = principal(&state, &headers).await?;
    let workspace = require_workspace(&principal, None)?;
    let key = idempotency_key(&headers)?;
    Ok(Json(legacy_write::operations_sync(&state, &workspace, &principal.user_id, &body, &key).await?))
}

async fn legacy_funding_scan(
    State(state): State<AppState>,
    headers: HeaderMap,
    Json(body): Json<Value>,
) -> ApiResult<Value> {
    let (_, principal) = principal(&state, &headers).await?;
    let workspace = require_workspace(&principal, None)?;
    let key = idempotency_key(&headers)?;
    Ok(Json(legacy_write::funding_scan(&state, &workspace, &principal.user_id, &body, &key).await?))
}

async fn legacy_funding_decide(
    State(state): State<AppState>,
    headers: HeaderMap,
    Path(relation_id): Path<String>,
    Json(body): Json<Value>,
) -> ApiResult<Value> {
    let (_, principal) = principal(&state, &headers).await?;
    let workspace = require_workspace(&principal, None)?;
    let id: i64 = relation_id
        .parse()
        .map_err(|_| ApiError(FtError::not_found("funding_relation_not_found")))?;
    let decision = body.get("decision").and_then(Value::as_str).unwrap_or("accept");
    let expected = body.get("expected_revision").and_then(Value::as_i64);
    Ok(Json(
        finance::decide_funding_relation(&state, &workspace, &principal.user_id, id, decision, expected).await?,
    ))
}

async fn legacy_investment_evidence(
    State(state): State<AppState>,
    headers: HeaderMap,
    Path(event_id): Path<String>,
) -> ApiResult<Value> {
    let (_, principal) = principal(&state, &headers).await?;
    let workspace = require_workspace(&principal, None)?;
    let id: i64 = event_id
        .parse()
        .map_err(|_| ApiError(FtError::not_found("investment_event_not_found")))?;
    Ok(Json(legacy::investment_evidence(&state, &workspace, id).await?))
}

fn router(state: AppState) -> Router {
    Router::new()
        .route("/healthz", get(healthz))
        // QA 与旧反代探测的是 `/health`，保留别名。
        .route("/health", get(healthz))
        .route("/readyz", get(readyz))
        .route("/api/v1/auth/register", post(register))
        .route("/api/v1/auth/login", post(login))
        .route("/api/v1/auth/logout", post(logout))
        .route("/api/v1/auth/session", get(session))
        .route("/api/v1/auth/workspaces", get(list_workspaces).post(create_workspace))
        .route("/api/v1/auth/workspaces/{workspace_id}/select", post(select_workspace))
        .route("/api/v1/auth/workspaces/{workspace_id}/members", get(list_members_record).post(add_member))
        .route("/api/v1/auth/workspaces/{workspace_id}/members/{user_id}", delete(remove_member))
        .route("/api/v1/auth/workspaces/{workspace_id}/invitations", post(create_invitation))
        .route("/api/v1/auth/invitations/{token}/accept", post(accept_invitation))
        .route("/api/v1/accounts", post(create_account))
        .route("/api/v1/accounts/{account_id}", patch(update_account))
        .route("/api/v1/cash-categories", post(create_category))
        .route("/api/v1/cash-categories/{category_id}", patch(update_category).delete(legacy_delete_category))
        .route("/api/v1/cash-records", post(create_cash_record))
        .route("/api/v1/cash-mutations/receipts/{receipt_id}", get(receipt_by_id))
        .route("/api/v1/cash-import/batches", post(create_batch))
        .route("/api/v1/cash-import/batches/{batch_id}", get(get_batch))
        .route("/api/v1/cash-import/batches/{batch_id}/files", post(upload_file))
        .route("/api/v1/cash-import/batches/{batch_id}/sources", get(import_sources))
        .route("/api/v1/cash-import/batches/{batch_id}/mapping", get(import_mapping))
        .route("/api/v1/cash-import/batches/{batch_id}/preview", post(import_preview))
        .route("/api/v1/cash-import/batches/{batch_id}/processing", get(import_processing))
        .route("/api/v1/cash-import/batches/{batch_id}/review", get(import_review))
        .route("/api/v1/cash-import/batches/{batch_id}/confirm", post(import_confirm))
        .route("/api/v1/cash-import/write-set", post(write_set_submit))
        .route("/api/v1/cash-import/write-set/status", get(write_set_status))
        .route("/api/v1/cash-import/write-set/receipt", get(write_set_receipt))
        .route("/api/v1/diagnostics/deprecated-usage", get(deprecated_usage))
        .route("/api/v1/diagnostics/routes", get(diagnostics_routes))
        .route("/api/v1/investment-events", post(create_investment_event))
        .route("/api/v1/investment-events/{event_id}", patch(update_investment_event))
        .route("/api/v1/sync-cursors", get(list_sync_cursors).put(put_sync_cursor))
        .route("/api/v1/cash-relations/{relation_id}/decision", post(decide_relation))
        .route("/api/v1/investment-funding-relations", get(list_funding_relations).post(create_funding_relation))
        .route("/api/v1/investment-funding-relations/{relation_id}/decision", post(decide_funding_relation))
        .route("/api/v1/portfolio/summary", get(portfolio_summary))
        .route("/api/v1/ledger-assistant/inference", get(assistant_policy).post(assistant_inference))
        .route("/api/v1/ledger/version", get(ledger_version))
        .route("/api/v1/ledger/pages", get(ledger_pages))
        .route("/api/v1/accounts", get(legacy_accounts))
        .route("/api/v1/cash-records", get(legacy_cash_records))
        .route("/api/v1/cash-records/{transaction_id}", get(legacy_cash_record).delete(legacy_delete_cash_record))
        .route("/api/v1/cash-records/{transaction_id}/association-targets", get(legacy_association_targets))
        .route("/api/v1/cash-categories", get(legacy_cash_categories))
        .route("/api/v1/cash-categories/{category_id}/deletion-impact", get(legacy_category_impact))
        .route("/api/v1/cash-ledger/options", get(legacy_ledger_options))
        .route("/api/v1/ledger/snapshot", get(legacy_ledger_snapshot))
        .route("/api/v1/investment-events", get(legacy_investment_events))
        .route("/api/v1/investment-portfolio", get(legacy_investment_portfolio))
        .route("/api/v1/investment-portfolio/stream", get(legacy_investment_portfolio_stream))
        .route("/api/v1/funding-relations/pending", get(legacy_pending_funding))
        .route("/api/v1/queries/accounts", get(legacy_accounts))
        .route("/api/v1/queries/transactions", get(legacy_cash_records))
        .route("/api/v1/cash-mutations/plans/{plan_id}", get(legacy_plan))
        .route("/api/v1/cash-mutations/plans/{plan_id}/items", get(legacy_plan_items))
        .route("/api/v1/cash-mutations/plans/{plan_id}/items/{preview_item_id}", get(legacy_plan_item))
        .route("/api/v1/cash-mutations/edit-contexts/{edit_context_id}/plan", get(legacy_edit_context_plan))
        .route("/api/v1/cash-mutations/receipts/by-key", get(legacy_receipt_by_key))
        .route("/api/v1/cash-mutations/receipts/by-key/{key}", get(legacy_receipt_by_key_path))
        .route("/api/v1/cash-mutations/receipts/{receipt_id}/{*path}", get(legacy_receipt_path))
        .route("/api/v1/auth/members", get(legacy_members))
        .route("/api/v1/auth/invitations/{invitation_token}", get(legacy_invitation_preview))
        .route("/openapi.json", get(openapi_document))
        .route("/api/v1/accounts/by-id/{account_id}", get(legacy_account).patch(legacy_patch_account).delete(legacy_delete_account))
        .route("/api/v1/cash-categories/{category_id}/reorder", post(legacy_reorder_category))
        .route("/api/v1/cash-records/{transaction_id}/draft", patch(legacy_patch_draft))
        .route("/api/v1/cash-records/commands", post(legacy_cash_commands))
        .route("/api/v1/cashflow/transfer", post(legacy_transfer))
        .route("/api/v1/cashflow/transfer/commands", post(legacy_transfer_commands))
        .route("/api/v1/cash-mutations/plans", post(legacy_create_plan))
        .route("/api/v1/cash-mutations/plans/{plan_id}/commit", post(legacy_commit_plan))
        .route("/api/v1/cash-mutations/resolve", post(legacy_resolve))
        .route("/api/v1/relations/aliases", post(legacy_put_alias))
        .route("/api/v1/cash-projections/categories", put(legacy_put_projection_categories))
        .route("/api/v1/cash-projections/{projection_id}/category", put(legacy_put_projection_category))
        .route("/api/v1/auth/invitations", post(legacy_create_invitation))
        .route("/api/v1/auth/members/{user_id}", put(legacy_put_member_role).delete(legacy_delete_member))
        .route("/api/v1/auth/workspace", get(legacy_current_workspace).put(legacy_put_workspace).delete(legacy_delete_workspace))
        .route("/api/v1/cash-import/xls/parse", post(legacy_parse_xls))
        .route("/api/v1/cash-import/pdf/parse", post(legacy_pdf_parse))
        .route("/api/v1/cash-import/accounts/currency-requirements", post(legacy_currency_requirements))
        .route("/api/v1/investment-import", post(legacy_investment_import))
        .route("/api/v1/investment-portfolio/refresh", post(legacy_portfolio_refresh))
        .route("/api/v1/operations/sync", post(legacy_operations_sync))
        .route("/api/v1/funding-relations/scan", post(legacy_funding_scan))
        .route("/api/v1/funding-relations/{relation_id}", post(legacy_funding_decide))
        .route("/api/v1/funding-relations/{relation_id}/", post(legacy_funding_decide))
        .route("/api/v1/evidence/investment-events/{event_id}", get(legacy_investment_evidence))
        .fallback(not_migrated)
        // axum 默认请求体上限是 2MB，会先把大账单（工行 PDF 常有 3MB+）挡在 413 上。
        // 这里关掉 axum 自己的判定，超限仍由各处理函数的 `FT_IMPORT_MAX_UPLOAD_BYTES` 检查报
        // `import_file_too_large`（否则客户端只能拿到一个没有 error code 的空 413）。
        .layer(DefaultBodyLimit::disable())
        .layer(cors(&state.config.web_origins))
        .layer(TraceLayer::new_for_http())
        .with_state(state)
}

async fn run() -> FtResult<()> {
    let config = Config::from_env()?;
    let db = Db::connect(&config.database_url).await?;
    ft_store::migrate::migrate(&db).await?;
    let state = AppState { db, config: Arc::new(config.clone()), staging: import::Staging::default() };
    let app = router(state);
    let listener = tokio::net::TcpListener::bind(config.bind)
        .await
        .map_err(|_| FtError::new(500, "config_invalid_bind"))?;
    tracing::info!(bind = %config.bind, "ft-server 启动");
    axum::serve(listener, app).await.map_err(|_| FtError::internal("server_stopped"))?;
    Ok(())
}

#[tokio::main]
async fn main() {
    tracing_subscriber::fmt()
        .with_env_filter(tracing_subscriber::EnvFilter::from_default_env())
        .init();
    if let Err(error) = run().await {
        tracing::error!(code = error.code, status = error.status, "启动失败");
        std::process::exit(1);
    }
}
