//! ft-server：在线优先账本服务。当前覆盖认证、工作区、账本读取；其余入口以
//! `501 not_migrated` 明确返回并登记（不做静默 404，也不代理旧实现）。

mod account;
mod assistant;
mod auth;
mod cash;
mod cash_page;
mod finance;
use cash_page::{cash_catalog, cash_evidence, cash_members, cash_page, cash_record, cash_sources};
use import::results::online_import_results;
use import::{
    confirmation::{confirm_online_import, online_import_receipt, resolve_online_import},
    context::import_context,
    files::{cancel_import, remove_import_file, upload_import_file},
    jobs::poll_preview,
    online::create_online_plan,
    pages::{online_plan_detail, online_plan_items, online_plan_processing, online_plan_summary},
};
mod catalog;
mod config;
mod import;
mod plan_page;
mod invest;
mod ledger;
mod legacy;
mod legacy_write;
mod members;
mod relation;
mod route_inventory;
mod sections;
mod state;
mod workspace_access;
mod workspace_management;
use workspace_management::{delete_workspace, rename_workspace};
mod parsed_document;
mod worker;
mod write_set;

use std::collections::HashMap;
use std::sync::Arc;

use axum::extract::{DefaultBodyLimit, Path, Query, State};
use axum::http::{HeaderMap, StatusCode};
use axum::response::{IntoResponse, Response};
use axum::routing::{delete, get, patch, post, put};
use axum::{Json, Router};
use ft_contracts::auth::{Acknowledgement, CreatedWorkspace, Credentials, SessionResponse, SessionState};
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
use workspace_access::{AdminWorkspace, WorkspaceAccess};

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
        let mut response = json!({ "error": body });
        if let Some(state @ ("not_committed" | "unknown")) =
            response["error"]["details"]["commit_state"].as_str()
        {
            response["commit_state"] = json!(state);
        }
        if let Some(diagnostic) = response["error"]
            .get_mut("details")
            .and_then(Value::as_object_mut)
            .and_then(|v| v.remove("diagnostic"))
        {
            response["error"]["diagnostic"] = diagnostic;
        }
        (status, Json(response)).into_response()
    }
}

type ApiResult<T> = Result<Json<T>, ApiError>;

async fn principal(state: &AppState, headers: &HeaderMap) -> FtResult<(String, Principal)> {
    let token = auth::bearer_token(headers).ok_or_else(|| FtError::unauthorized("auth_token_missing"))?;
    let principal = auth::resolve_principal(&state.db, &token).await?;
    Ok((token, principal))
}

type CredentialInput = Result<Json<Credentials>, axum::extract::rejection::JsonRejection>;

fn credentials(input: CredentialInput) -> FtResult<Credentials> {
    input.map(|Json(value)| value).map_err(|error| {
        if error.status() == axum::http::StatusCode::PAYLOAD_TOO_LARGE {
            FtError::new(413, "payload_too_large")
        } else {
            FtError::bad_request("invalid_credentials")
        }
    })
}

async fn register(State(state): State<AppState>, body: CredentialInput) -> ApiResult<SessionResponse> {
    Ok(Json(auth::register(&state, credentials(body)?).await?))
}

async fn login(State(state): State<AppState>, body: CredentialInput) -> ApiResult<SessionResponse> {
    Ok(Json(auth::login(&state, credentials(body)?).await?))
}

async fn logout(State(state): State<AppState>, headers: HeaderMap) -> ApiResult<Acknowledgement> {
    let token = auth::bearer_token(&headers).ok_or_else(|| FtError::unauthorized("auth_token_missing"))?;
    auth::logout(&state, &token).await?;
    Ok(Json(Acknowledgement { ok: true }))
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
) -> ApiResult<CreatedWorkspace> {
    let (token, principal) = principal(&state, &headers).await?;
    Ok(Json(auth::create_workspace(&state, &token, &principal, &body.name).await?))
}

async fn select_workspace(
    State(state): State<AppState>,
    headers: HeaderMap,
    Path(workspace): Path<String>,
) -> ApiResult<SessionState> {
    let (token, principal) = principal(&state, &headers).await?;
    Ok(Json(auth::select_workspace(&state, &token, &principal, &workspace).await?))
}

async fn ledger_version(
    State(state): State<AppState>,
    WorkspaceAccess { workspace, .. }: WorkspaceAccess,
) -> ApiResult<LedgerVersion> {
    Ok(Json(ledger::version(&state, &workspace).await?))
}

async fn ledger_pages(
    State(state): State<AppState>,
    WorkspaceAccess { workspace, .. }: WorkspaceAccess,
    Query(query): Query<PageQuery>,
) -> ApiResult<Page<Value>> {
    let section = Section::parse(&query.section)
        .ok_or_else(|| FtError::bad_request("ledger_section_unknown"))?;
    let cursor = match &query.cursor {
        Some(raw) => Some(PageCursor::decode(raw).ok_or_else(|| FtError::bad_request("ledger_cursor_invalid"))?),
        None => None,
    };
    let limit = query.limit.unwrap_or(state.config.page_limit);
    Ok(Json(ledger::page(&state, &workspace, section, cursor, query.ledger_seq, limit).await?))
}

fn account_key(headers: &HeaderMap) -> Result<String, ApiError> {
    let key = idempotency_key(headers)?;
    if !headers.contains_key("x-ft-workspace-id") {
        return Err(FtError::forbidden("workspace_access_denied").into());
    }
    Ok(key)
}

async fn create_account(
    State(state): State<AppState>,
    access: WorkspaceAccess,
    headers: HeaderMap,
    Json(raw): Json<Value>,
) -> ApiResult<Value> {
    if headers.contains_key("idempotency-key") || raw.get("type").is_some() {
        let key = account_key(&headers)?;
        return Ok(Json(account::create(&state, &access, &key, raw).await?));
    }
    let body: CreateAccountBody = serde_json::from_value(raw).map_err(|_| FtError::bad_request("account_payload_invalid"))?;
    Ok(Json(ledger::create_account(&state, &access, &body.name, &body.account_type, &body.currencies).await?))
}

#[derive(serde::Deserialize)]
struct CreateAccountBody {
    name: String,
    #[serde(default = "default_account_type")]
    account_type: String,
    #[serde(default)]
    currencies: Vec<String>,
}

fn default_account_type() -> String {
    "cash".to_string()
}

async fn update_account(
    State(state): State<AppState>,
    access: WorkspaceAccess,
    Path(account_id): Path<i64>,
    Json(body): Json<UpdateAccountBody>,
) -> ApiResult<Value> {
    Ok(Json(
        catalog::update_account(&state, &access, account_id, body.name.as_deref(), body.active).await?,
    ))
}

#[derive(serde::Deserialize)]
struct UpdateAccountBody {
    name: Option<String>,
    active: Option<bool>,
}

async fn create_category(
    State(state): State<AppState>,
    access: WorkspaceAccess,
    body: cash_page::category_write::EditInput,
) -> ApiResult<Value> {
    Ok(Json(cash_page::category_write::save(&state, &access, None, body).await?))
}

async fn update_category(
    State(state): State<AppState>,
    access: WorkspaceAccess,
    Path(category_id): Path<String>,
    body: cash_page::category_write::EditInput,
) -> ApiResult<Value> {
    Ok(Json(cash_page::category_write::save(&state, &access, Some(&category_id), body).await?))
}

async fn create_cash_record(
    State(state): State<AppState>,
    access: WorkspaceAccess,
    headers: HeaderMap,
    Json(body): Json<cash::CreateCashRecord>,
) -> ApiResult<Value> {
    let key = idempotency_key(&headers)?;
    Ok(Json(cash::create(&state, &access, &key, &body).await?))
}

async fn receipt_by_id(
    State(state): State<AppState>,
    access: WorkspaceAccess,
    Path(receipt_id): Path<String>,
) -> ApiResult<Value> {
    Ok(Json(cash::receipt_by_id(&state, &access, &receipt_id).await?))
}

async fn create_batch(State(state): State<AppState>, WorkspaceAccess { workspace, user_id: actor, .. }: WorkspaceAccess) -> ApiResult<Value> {
    Ok(Json(import::create_batch(&state, &workspace, &actor).await?))
}

async fn upload_file(
    State(state): State<AppState>,
    access: WorkspaceAccess,
    Path(batch_id): Path<String>,
    headers: HeaderMap,
    Query(query): Query<std::collections::HashMap<String, String>>,
    body: axum::body::Body,
) -> ApiResult<Value> {
    let filename = query.get("filename").cloned().unwrap_or_else(|| "upload.csv".to_string());
    if query.contains_key("password") {
        return Err(FtError::bad_request("import_files_invalid").into());
    }
    let password = pdf_password(&headers)?;
    let append = match query.get("append").map(String::as_str) {
        None | Some("false") => false,
        Some("true") => true,
        _ => return Err(FtError::bad_request("import_append_invalid").into()),
    };
    Ok(Json(import::files::upload(&state, &access, &batch_id, filename, password, body, append, query.get("client_file_ref").cloned()).await?))
}

async fn get_batch(
    State(state): State<AppState>,
    access: WorkspaceAccess,
    Path(batch_id): Path<String>,
) -> ApiResult<Value> {
    let result = import::fetch_batch(&state, &access.workspace, &access.user_id, &batch_id).await;
    access.recheck_read(&state).await?;
    Ok(Json(result?))
}

async fn import_sources(
    State(state): State<AppState>, access: WorkspaceAccess, Path(batch_id): Path<String>,
) -> ApiResult<ft_contracts::ImportPreparation> {
    let result = import::preparation(&state, &access.workspace, &access.user_id, &batch_id).await;
    access.recheck_read(&state).await?;
    Ok(Json(result?))
}

async fn import_mapping(
    State(state): State<AppState>,
    access: WorkspaceAccess,
    Path(batch_id): Path<String>,
) -> ApiResult<Value> {
    let result = import::mapping(&state, &access.workspace, &access.user_id, &batch_id).await;
    access.recheck_read(&state).await?;
    Ok(Json(result?))
}

#[derive(serde::Deserialize)]
#[serde(deny_unknown_fields)]
struct ImportPaging {
    after: Option<usize>,
    limit: Option<usize>,
}

async fn import_preview(
    State(state): State<AppState>,
    access: WorkspaceAccess,
    Path(batch_id): Path<String>,
    request: axum::extract::Request,
) -> Result<Response, ApiError> {
    let bytes = axum::body::to_bytes(request.into_body(), 1024 * 1024).await
        .map_err(|_| FtError::new(413, "import_payload_invalid"))?;
    let body = import::files::object(&bytes)?;
    import::jobs::schedule(state, access, move |state, access| async move {
        Ok(import::jobs::Preview::Page(import::preview(&state, &access, &batch_id, body, 200).await?))
    }).await
}

async fn import_processing(
    State(state): State<AppState>,
    access: WorkspaceAccess,
    Path(batch_id): Path<String>,
    Query(query): Query<ImportPaging>,
) -> ApiResult<Value> {
    let result = import::processing(&state, &access.workspace, &access.user_id, &batch_id,
        query.after.unwrap_or(0), query.limit.unwrap_or(200)).await;
    access.recheck_read(&state).await?;
    Ok(Json(result?))
}

async fn import_review(
    State(state): State<AppState>,
    access: WorkspaceAccess,
    Path(batch_id): Path<String>,
    Query(query): Query<ImportPaging>,
) -> ApiResult<ft_contracts::ImportPage> {
    let result = import::review(&state, &access.workspace, &access.user_id, &batch_id,
        query.after.unwrap_or(0), query.limit.unwrap_or(200)).await;
    access.recheck_read(&state).await?;
    Ok(Json(result?))
}

async fn import_confirm(
    State(state): State<AppState>,
    access: WorkspaceAccess,
    headers: HeaderMap,
    Path(batch_id): Path<String>,
    body: Result<Json<ft_contracts::ImportConfirm>, axum::extract::rejection::JsonRejection>,
) -> ApiResult<Value> {
    let key = headers
        .get("idempotency-key")
        .and_then(|value| value.to_str().ok())
        .map(|value| value.trim().to_string())
        .filter(|value| !value.is_empty() && value.len() <= 255)
        .ok_or_else(|| ApiError(FtError::bad_request("mutation_idempotency_key_required")))?;
    let Json(_) = body.map_err(|_| ApiError(FtError::bad_request("import_confirm_invalid")))?;
    Ok(Json(import::confirm(&state, &access, &batch_id, &key).await?))
}

async fn write_set_submit(
    State(state): State<AppState>,
    WorkspaceAccess { workspace, user_id: actor, .. }: WorkspaceAccess,
    headers: HeaderMap,
    Json(body): Json<Value>,
) -> ApiResult<Value> {
    let key = idempotency_key(&headers)?;
    Ok(Json(write_set::submit(&state, &workspace, &actor, &key, &body).await?))
}

async fn write_set_status(
    State(state): State<AppState>,
    WorkspaceAccess { workspace, user_id: actor, .. }: WorkspaceAccess,
    headers: HeaderMap,
) -> ApiResult<Value> {
    let key = idempotency_key(&headers)?;
    Ok(Json(write_set::status(&state, &workspace, &actor, &key).await?))
}

async fn write_set_receipt(
    State(state): State<AppState>,
    WorkspaceAccess { workspace, user_id: actor, .. }: WorkspaceAccess,
    headers: HeaderMap,
) -> ApiResult<Value> {
    let key = idempotency_key(&headers)?;
    let receipt = cash::receipt_by_key(&state, &workspace, &actor, &key)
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


fn normalized_idempotency_key(value: &str) -> Option<&str> {
    let key = value.trim();
    (!key.is_empty() && key.len() <= 255 && !key.contains('\0')).then_some(key)
}

fn idempotency_key(headers: &HeaderMap) -> Result<String, ApiError> {
    headers
        .get("idempotency-key")
        .and_then(|value| value.to_str().ok())
        .and_then(normalized_idempotency_key)
        .map(str::to_owned)
        .ok_or_else(|| ApiError(FtError::bad_request("mutation_idempotency_key_required")))
}

async fn create_investment_event(
    State(state): State<AppState>,
    access: WorkspaceAccess,
    Json(body): Json<InvestmentBody>,
) -> ApiResult<Value> {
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
    Ok(Json(invest::create_event(&state, &access, &input).await?))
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
    access: WorkspaceAccess,
    Path(event_id): Path<i64>,
    Json(body): Json<Value>,
) -> ApiResult<Value> {
    let note = body
        .get("note")
        .and_then(Value::as_str)
        .ok_or_else(|| ApiError(FtError::bad_request("investment_patch_empty")))?;
    Ok(Json(invest::update_event_note(&state, &access, event_id, note).await?))
}

async fn list_sync_cursors(
    State(state): State<AppState>,
    WorkspaceAccess { workspace, .. }: WorkspaceAccess,
    Query(query): Query<std::collections::HashMap<String, String>>,
) -> ApiResult<Value> {
    let account_id = query.get("account_id").and_then(|value| value.parse::<i64>().ok());
    Ok(Json(invest::list_cursors(&state, &workspace, account_id).await?))
}

async fn put_sync_cursor(
    State(state): State<AppState>,
    WorkspaceAccess { workspace, .. }: WorkspaceAccess,
    Json(body): Json<SyncCursorBody>,
) -> ApiResult<Value> {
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
    access: WorkspaceAccess,
    Path(relation_id): Path<i64>,
    Json(body): Json<Value>,
) -> ApiResult<Value> {
    let decision = body
        .get("decision")
        .and_then(Value::as_str)
        .ok_or_else(|| ApiError(FtError::bad_request("relation_decision_invalid")))?;
    Ok(Json(
        relation::decide(&state, &access, relation_id, decision).await?,
    ))
}

async fn list_members_record(
    State(state): State<AppState>,
    access: WorkspaceAccess,
    Path(workspace_id): Path<String>,
) -> ApiResult<ft_contracts::auth::WorkspaceMembers> {
    if access.workspace != workspace_id {
        return Err(ApiError(FtError::not_found("workspace_not_found")));
    }
    Ok(Json(members::list_members(&state, &access).await?))
}

fn member_input<T: serde::de::DeserializeOwned>(body: &serde_json::value::RawValue) -> Option<T> {
    let text = body.get().trim_start();
    if !text.starts_with('{') {
        return None;
    }
    serde_json::from_str(text).ok()
}

async fn add_member(
    State(state): State<AppState>,
    admin: AdminWorkspace,
    Json(body): Json<Box<serde_json::value::RawValue>>,
) -> ApiResult<Value> {
    let body: MemberBody = member_input(&body).ok_or_else(|| FtError::new(422, "payload_invalid"))?;
    Ok(Json(
        members::add_member(&state, &admin, &body.email, &body.role).await?,
    ))
}

#[derive(serde::Deserialize)]
struct MemberBody {
    email: String,
    role: String,
}

async fn remove_member(
    State(state): State<AppState>,
    admin: AdminWorkspace,
    Path((_, user_id)): Path<(String, String)>,
) -> ApiResult<ft_contracts::auth::RemovedMember> {
    Ok(Json(
        members::remove_member(&state, &admin, &user_id).await?,
    ))
}

async fn create_invitation(
    State(state): State<AppState>,
    admin: AdminWorkspace,
    Json(body): Json<Box<serde_json::value::RawValue>>,
) -> ApiResult<ft_contracts::auth::CreatedInvitation> {
    let request = member_input(&body).ok_or_else(|| FtError::new(422, "payload_invalid"))?;
    Ok(Json(members::create_invitation(&state, &admin, request).await?))
}

async fn accept_invitation(
    State(state): State<AppState>,
    headers: HeaderMap,
    Path(token): Path<String>,
) -> ApiResult<SessionState> {
    let (session, principal) = principal(&state, &headers).await?;
    Ok(Json(members::accept_invitation(&state, &principal, &session, &token).await?))
}

async fn create_funding_relation(
    State(state): State<AppState>,
    access: WorkspaceAccess,
    Json(body): Json<FundingBody>,
) -> ApiResult<Value> {
    let input = finance::FundingInput {
        cash_transaction_component_id: body.cash_transaction_component_id,
        investment_event_id: body.investment_event_id,
        direction: &body.direction,
        rule_id: &body.rule_id,
        evidence: body.evidence,
        expected_revision: body.expected_revision,
    };
    Ok(Json(
        finance::create_funding_relation(&state, &access, &input).await?,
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
    access: WorkspaceAccess,
    Path(relation_id): Path<i64>,
    Json(body): Json<Value>,
) -> ApiResult<Value> {
    let decision = body
        .get("decision")
        .and_then(Value::as_str)
        .ok_or_else(|| ApiError(FtError::bad_request("funding_decision_invalid")))?;
    let expected = body.get("expected_revision").and_then(Value::as_i64);
    Ok(Json(
        finance::decide_funding_relation(&state, &access, relation_id, decision, expected).await?,
    ))
}

async fn list_funding_relations(
    State(state): State<AppState>,
    WorkspaceAccess { workspace, .. }: WorkspaceAccess,
) -> ApiResult<Value> {
    Ok(Json(finance::list_funding_relations(&state, &workspace).await?))
}

async fn portfolio_summary(
    State(state): State<AppState>,
    WorkspaceAccess { workspace, .. }: WorkspaceAccess,
    Query(query): Query<std::collections::HashMap<String, String>>,
) -> ApiResult<Value> {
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
    worker::probe().await?;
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
        .allow_headers([AUTHORIZATION, CONTENT_TYPE, axum::http::HeaderName::from_static("idempotency-key"),
            axum::http::header::CONTENT_ENCODING,
            axum::http::HeaderName::from_static("x-ft-account-ids"),
            axum::http::HeaderName::from_static("x-ft-read-page-bundle"),
            axum::http::HeaderName::from_static(ft_contracts::workspace::WORKSPACE_HEADER),
        ])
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
    access: WorkspaceAccess,
    Query(query): Query<HashMap<String, String>>,
) -> ApiResult<Value> {
    if let Some(view) = query.get("view") {
        let items = cash_page::account_list(&state, &access, view).await?;
        return Ok(Json(json!({ "items": items })));
    }
    let active_only = query.get("active").map(|value| value == "true" || value == "1").unwrap_or(false);
    Ok(Json(legacy::list_accounts(&state, &access.workspace, active_only).await?))
}

async fn legacy_account(
    State(state): State<AppState>,
    access: WorkspaceAccess,
    Path(account_id): Path<String>,
    Query(query): Query<HashMap<String,String>>,
) -> ApiResult<Value> {
    let id = account_id.parse().map_err(|_| ApiError(FtError::not_found("account_not_found")))?;
    if query.get("view").is_some_and(|v| v == "cash") {
        return Ok(Json(account::read(&state, &access, id).await?));
    }
    Ok(Json(legacy::get_account(&state, &access.workspace, id).await?))
}

async fn legacy_cash_records(
    State(state): State<AppState>,
    WorkspaceAccess { workspace, .. }: WorkspaceAccess,
    Query(query): Query<HashMap<String, String>>,
) -> ApiResult<Value> {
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
    WorkspaceAccess { workspace, .. }: WorkspaceAccess,
    Path(transaction_id): Path<String>,
) -> ApiResult<Value> {
    let id = transaction_id
        .parse()
        .map_err(|_| ApiError(FtError::not_found("cash_record_not_found")))?;
    Ok(Json(legacy::get_cash_record(&state, &workspace, id).await?))
}

async fn legacy_association_targets(
    State(state): State<AppState>,
    access: WorkspaceAccess,
    Path(transaction_id): Path<String>,
    Query(query): Query<cash_page::association::Search>,
) -> ApiResult<cash_page::association::Page> {
    Ok(Json(cash_page::association::targets(&state, &access, &transaction_id, query).await?))
}

async fn legacy_cash_categories(State(state): State<AppState>, access: WorkspaceAccess) -> ApiResult<Value> {
    Ok(Json(cash_page::category_write::directory(&state, &access).await?))
}

async fn legacy_category_impact(
    State(state): State<AppState>,
    access: WorkspaceAccess,
    Path(category_id): Path<String>,
) -> ApiResult<Value> {
    Ok(Json(catalog::deletion::impact(&state, &access, &category_id).await?))
}

async fn legacy_ledger_options(State(state): State<AppState>, WorkspaceAccess { workspace, .. }: WorkspaceAccess) -> ApiResult<Value> {
    Ok(Json(legacy::ledger_options(&state, &workspace).await?))
}

async fn legacy_ledger_snapshot(State(state): State<AppState>, WorkspaceAccess { workspace, .. }: WorkspaceAccess) -> ApiResult<Value> {
    Ok(Json(legacy::ledger_snapshot(&state, &workspace).await?))
}

async fn legacy_investment_events(
    State(state): State<AppState>,
    WorkspaceAccess { workspace, .. }: WorkspaceAccess,
    Query(query): Query<HashMap<String, String>>,
) -> ApiResult<Value> {
    let after = query.get("after").and_then(|value| value.parse().ok()).unwrap_or(0);
    let limit = query.get("limit").and_then(|value| value.parse().ok()).unwrap_or(200usize).min(1000);
    Ok(Json(legacy::list_investment_events(&state, &workspace, after, limit).await?))
}

async fn legacy_investment_portfolio(State(state): State<AppState>, WorkspaceAccess { workspace, .. }: WorkspaceAccess) -> ApiResult<Value> {
    Ok(Json(legacy::investment_portfolio(&state, &workspace).await?))
}

/// 组合流：旧客户端按 SSE 订阅，这里推一次当前聚合并立即收尾。
async fn legacy_investment_portfolio_stream(
    State(state): State<AppState>,
    WorkspaceAccess { workspace, .. }: WorkspaceAccess,
) -> Result<Response, ApiError> {
    let payload = legacy::investment_portfolio(&state, &workspace).await?;
    let body = format!("event: portfolio\ndata: {}\n\n", serde_json::to_string(&payload).unwrap_or_default());
    Response::builder()
        .status(StatusCode::OK)
        .header("content-type", "text/event-stream")
        .header("cache-control", "no-store")
        .body(axum::body::Body::from(body))
        .map_err(|_| ApiError(FtError::internal("stream_failed")))
}

async fn legacy_pending_funding(State(state): State<AppState>, WorkspaceAccess { workspace, .. }: WorkspaceAccess) -> ApiResult<Value> {
    Ok(Json(legacy::pending_funding_relations(&state, &workspace).await?))
}

async fn legacy_plan(
    State(state): State<AppState>,
    access: WorkspaceAccess,
    headers: HeaderMap,
    Path(plan_id): Path<String>,
) -> ApiResult<Value> {
    if cash_page::draft::ours(&plan_id) {
        cash_page::draft::scope(&headers)?;
        return Ok(Json(cash_page::draft::get(&state, &access, &plan_id, false).await?));
    }
    let WorkspaceAccess { workspace, user_id: actor, .. } = access;
    Ok(Json(legacy::get_plan(&state, &workspace, &actor, &plan_id).await?))
}

async fn legacy_plan_items(
    State(state): State<AppState>,
    access: WorkspaceAccess,
    headers: HeaderMap,
    Path(plan_id): Path<String>,
    Query(query): Query<HashMap<String, String>>,
) -> ApiResult<Value> {
    if cash_page::draft::ours(&plan_id) {
        cash_page::draft::scope(&headers)?;
        return Ok(Json(cash_page::draft::items(&state, &access, &plan_id, &query).await?));
    }
    let WorkspaceAccess { workspace, user_id: actor, .. } = access;
    Ok(Json(legacy::plan_items(&state, &workspace, &actor, &plan_id).await?))
}

async fn legacy_plan_item(
    State(state): State<AppState>,
    access: WorkspaceAccess,
    headers: HeaderMap,
    Path((plan_id, item_id)): Path<(String, String)>,
) -> ApiResult<Value> {
    if cash_page::draft::ours(&plan_id) {
        cash_page::draft::scope(&headers)?;
        return Ok(Json(cash_page::draft::item(&state, &access, &plan_id, &item_id).await?));
    }
    let WorkspaceAccess { workspace, user_id: actor, .. } = access;
    Ok(Json(legacy::plan_item(&state, &workspace, &actor, &plan_id, &item_id).await?))
}

async fn legacy_edit_context_plan(
    State(state): State<AppState>,
    access: WorkspaceAccess,
    headers: HeaderMap,
    Path(edit_context_id): Path<String>,
) -> ApiResult<Value> {
    if cash_page::draft::context_id(&edit_context_id) {
        cash_page::draft::scope(&headers)?;
        return Ok(Json(cash_page::draft::get(&state, &access, &edit_context_id, true).await?));
    }
    let WorkspaceAccess { workspace, .. } = access;
    let id = edit_context_id
        .parse()
        .map_err(|_| ApiError(FtError::not_found("cash_record_not_found")))?;
    Ok(Json(legacy::edit_context_plan(&state, &workspace, id).await?))
}

async fn legacy_receipt_by_key(
    State(state): State<AppState>,
    access: WorkspaceAccess,
    Query(query): Query<HashMap<String, String>>,
) -> ApiResult<Value> {
    let key = query
        .get("key")
        .or_else(|| query.get("idempotency_key"))
        .ok_or_else(|| ApiError(FtError::bad_request("receipt_key_required")))?;
    Ok(Json(legacy::receipt_by_key_path(&state, &access, key).await?))
}

async fn legacy_receipt_by_key_path(
    State(state): State<AppState>,
    access: WorkspaceAccess,
    Path(key): Path<String>,
) -> ApiResult<Value> {
    Ok(Json(legacy::receipt_by_key_path(&state, &access, &key).await?))
}

async fn legacy_receipt_path(
    State(state): State<AppState>,
    access: WorkspaceAccess,
    Path((receipt_id, path)): Path<(String, String)>,
    Query(query): Query<Vec<(String, String)>>,
) -> ApiResult<Value> {
    let kind = match path.as_str() {
        "rows" => "row",
        "relations" => "relation",
        _ => return Ok(Json(legacy::receipt_path(&state, &access, &receipt_id, &path).await?)),
    };
    Ok(Json(cash::result_page(&state, &access, &receipt_id, kind, query).await?))
}

async fn legacy_current_workspace(State(state): State<AppState>, WorkspaceAccess { workspace, .. }: WorkspaceAccess) -> ApiResult<Value> {
    Ok(Json(legacy::current_workspace(&state, &workspace).await?))
}

async fn list_members(State(state): State<AppState>, access: WorkspaceAccess) -> ApiResult<ft_contracts::auth::WorkspaceMembers> {
    Ok(Json(members::list_members(&state, &access).await?))
}

async fn preview_invitation(
    State(state): State<AppState>,
    Path(token): Path<String>,
) -> ApiResult<ft_contracts::auth::InvitationPreview> {
    Ok(Json(members::invitation_preview(&state, &token).await?))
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
    access: WorkspaceAccess,
    Path(account_id): Path<String>,
    headers: HeaderMap,
    bytes: axum::body::Bytes,
) -> ApiResult<Value> {
    let id: i64 = account_id.parse().map_err(|_| ApiError(FtError::not_found("account_not_found")))?;
    let body: Value = if bytes.is_empty() { json!({}) } else {
        serde_json::from_slice(&bytes).map_err(|_| FtError::bad_request("account_payload_invalid"))?
    };
    if headers.contains_key("idempotency-key") || body != json!({}) {
        return Ok(Json(account::edit(&state,&access,&account_key(&headers)?,id,account::Change::Delete(body)).await?));
    }
    Ok(Json(catalog::delete_account(&state, &access, id).await?))
}

async fn legacy_patch_account(
    State(state): State<AppState>,
    access: WorkspaceAccess,
    Path(account_id): Path<String>,
    headers: HeaderMap,
    Json(body): Json<Value>,
) -> ApiResult<Value> {
    let id: i64 = account_id.parse().map_err(|_| ApiError(FtError::not_found("account_not_found")))?;
    if headers.contains_key("idempotency-key") || body.get("expected_revision").is_some() || body.get("patch").is_some() {
        return Ok(Json(account::edit(&state,&access,&account_key(&headers)?,id,account::Change::Patch(body)).await?));
    }
    let name = body.get("name").and_then(Value::as_str);
    let active = body.get("active").and_then(Value::as_bool);
    Ok(Json(catalog::update_account(&state, &access, id, name, active).await?))
}

async fn legacy_delete_category(
    State(state): State<AppState>,
    access: WorkspaceAccess,
    Path(category_id): Path<String>,
    body: axum::body::Body,
) -> ApiResult<Value> {
    Ok(Json(catalog::deletion::remove(&state, &access, &category_id, body).await?))
}

async fn legacy_reorder_category(
    State(state): State<AppState>,
    access: WorkspaceAccess,
    Path(category_id): Path<String>,
    body: cash_page::category_write::OrderInput,
) -> ApiResult<Value> {
    Ok(Json(cash_page::category_write::reorder(&state, &access, &category_id, body).await?))
}

async fn legacy_delete_cash_record(
    State(state): State<AppState>,
    WorkspaceAccess { workspace, user_id: actor, .. }: WorkspaceAccess,
    headers: HeaderMap,
    Path(transaction_id): Path<String>,
) -> ApiResult<Value> {
    let key = idempotency_key(&headers)?;
    let id: i64 = transaction_id
        .parse()
        .map_err(|_| ApiError(FtError::not_found("cash_record_not_found")))?;
    Ok(Json(legacy_write::delete_cash_record(&state, &workspace, &actor, id, &key).await?))
}

async fn save_cash_draft(
    State(state): State<AppState>,
    access: WorkspaceAccess,
    headers: HeaderMap,
    Path(transaction_id): Path<String>,
    Json(body): Json<Value>,
) -> ApiResult<cash_page::draft::Saved> {
    cash_page::draft::scope(&headers)?;
    let key = idempotency_key(&headers)?;
    Ok(Json(cash_page::draft::direct(&state, &access, transaction_id, body, &key).await?))
}

async fn manual_cash_command(
    State(state): State<AppState>,
    access: WorkspaceAccess,
    headers: HeaderMap,
    Json(body): Json<Value>,
) -> ApiResult<Value> {
    if !body.is_object() || body.get("commands").is_some() {
        return Err(ApiError(FtError::bad_request("invalid_record")));
    }
    let key = idempotency_key(&headers)?;
    Ok(Json(cash::command(&state, &access, &headers, &key, body).await?))
}

async fn legacy_transfer(
    State(state): State<AppState>,
    WorkspaceAccess { workspace, user_id: actor, .. }: WorkspaceAccess,
    headers: HeaderMap,
    Json(body): Json<Value>,
) -> ApiResult<Value> {
    let key = idempotency_key(&headers)?;
    Ok(Json(legacy_write::transfer(&state, &workspace, &actor, &body, &key).await?))
}

async fn legacy_transfer_commands(
    State(state): State<AppState>,
    access: WorkspaceAccess,
    headers: HeaderMap,
    Json(body): Json<Value>,
) -> ApiResult<Value> {
    let key = idempotency_key(&headers)?;
    if headers.contains_key("x-ft-account-ids") || body.get("from_account").is_some() {
        return Ok(Json(cash::transfer(&state, &access, &headers, &key, body).await?));
    }
    let WorkspaceAccess { workspace, user_id: actor, .. } = access;
    let command = body
        .get("commands")
        .and_then(Value::as_array)
        .and_then(|commands| commands.first())
        .cloned()
        .unwrap_or_else(|| body.clone());
    Ok(Json(legacy_write::transfer(&state, &workspace, &actor, &command, &key).await?))
}

async fn legacy_create_plan(
    State(state): State<AppState>,
    access: WorkspaceAccess,
    headers: HeaderMap,
    Json(body): Json<Value>,
) -> ApiResult<Value> {
    if body.get("intent").is_some() {
        cash_page::draft::scope(&headers)?;
        return Ok(Json(cash_page::draft::preview(&state, &access, body).await?));
    }
    let WorkspaceAccess { workspace, user_id: actor, .. } = access;
    let key = idempotency_key(&headers)?;
    Ok(Json(legacy_write::create_plan(&state, &workspace, &actor, &body, &key).await?))
}

async fn legacy_commit_plan(
    State(state): State<AppState>,
    access: WorkspaceAccess,
    headers: HeaderMap,
    Path(plan_id): Path<String>,
    Json(body): Json<Value>,
) -> ApiResult<Value> {
    let key = idempotency_key(&headers)?;
    if cash_page::draft::ours(&plan_id) {
        cash_page::draft::scope(&headers)?;
        return Ok(Json(cash_page::draft::commit(&state, &access, &plan_id, &body, &key).await?));
    }
    let WorkspaceAccess { workspace, user_id: actor, .. } = access;
    Ok(Json(legacy_write::commit_plan(&state, &workspace, &actor, &plan_id, &body, &key).await?))
}

async fn legacy_resolve(
    State(state): State<AppState>,
    access: WorkspaceAccess,
    headers: HeaderMap,
    Json(body): Json<Value>,
) -> ApiResult<Value> {
    if body["plan_id"].as_str().is_some_and(cash_page::draft::ours) {
        cash_page::draft::scope(&headers)?;
        return Ok(Json(cash_page::draft::resolve(&state, &access, &body).await?));
    }
    let WorkspaceAccess { workspace, user_id: actor, .. } = access;
    Ok(Json(legacy_write::resolve(&state, &workspace, &actor, &body).await?))
}

async fn legacy_put_alias(
    State(state): State<AppState>,
    WorkspaceAccess { workspace, .. }: WorkspaceAccess,
    Json(body): Json<Value>,
) -> ApiResult<Value> {
    Ok(Json(legacy_write::put_account_alias(&state, &workspace, &body).await?))
}

async fn deletion_impact(State(state): State<AppState>, access: WorkspaceAccess, body: axum::body::Body) -> ApiResult<Value> {
    Ok(Json(catalog::entry_deletion::apply(&state, &access, body, false).await?))
}

async fn delete_entries(State(state): State<AppState>, access: WorkspaceAccess, body: axum::body::Body) -> ApiResult<Value> {
    Ok(Json(catalog::entry_deletion::apply(&state, &access, body, true).await?))
}

async fn legacy_put_projection_category(
    State(state): State<AppState>,
    access: WorkspaceAccess,
    Path(projection_id): Path<String>,
    body: axum::body::Body,
) -> ApiResult<Value> {
    Ok(Json(catalog::classification::apply(&state, &access, Some(projection_id), body).await?))
}

async fn legacy_put_projection_categories(
    State(state): State<AppState>,
    access: WorkspaceAccess,
    body: axum::body::Body,
) -> ApiResult<Value> {
    Ok(Json(catalog::classification::apply(&state, &access, None, body).await?))
}

async fn set_member_role(
    State(state): State<AppState>,
    admin: AdminWorkspace,
    Path(user_id): Path<String>,
    Json(body): Json<Box<serde_json::value::RawValue>>,
) -> ApiResult<ft_contracts::auth::UpdatedMember> {
    let request = member_input(&body).ok_or_else(|| {
        FtError::bad_request("payload_invalid").with_details(json!({"field": "role"}))
    })?;
    Ok(Json(members::set_member_role(&state, &admin, &user_id, request).await?))
}

async fn delete_member(
    State(state): State<AppState>,
    admin: AdminWorkspace,
    Path(user_id): Path<String>,
) -> ApiResult<ft_contracts::auth::RemovedMember> {
    Ok(Json(members::remove_member(&state, &admin, &user_id).await?))
}

// ---- 批次 3：解析入口、投资导入、同步与融资扫描 ----

async fn legacy_parse_xls(
    State(state): State<AppState>,
    _access: WorkspaceAccess,
    Query(query): Query<HashMap<String, String>>,
    body: axum::body::Body,
) -> ApiResult<Value> {
    let kind = match query.get("kind").map(String::as_str) {
        Some("xlsx") | None => worker::Kind::Xlsx,
        Some("xls") => worker::Kind::Xls,
        _ => return Err(FtError::bad_request("import_file_type_unsupported").into()),
    };
    parse_statement(&state, kind, None, body).await
}

async fn legacy_pdf_parse(
    State(state): State<AppState>,
    _access: WorkspaceAccess,
    headers: HeaderMap,
    body: axum::body::Body,
) -> ApiResult<Value> {
    parse_statement(&state, worker::Kind::Pdf, pdf_password(&headers)?, body).await
}

fn pdf_password(headers: &HeaderMap) -> FtResult<Option<String>> {
    headers.get("x-ft-pdf-password").map(|v| v.to_str().map(str::to_owned)
        .map_err(|_|FtError::bad_request("import_files_invalid"))).transpose()
}

async fn parse_statement(state: &AppState, kind: worker::Kind, password: Option<String>, body: axum::body::Body) -> ApiResult<Value> {
    let input = worker::Input::reserve()?;
    let bytes = input.read(body, state.config.max_upload_bytes as usize).await?;
    let doc = input.parse(kind, &bytes, password, state.config.max_rows).await?;
    Ok(Json(legacy::parsed_statement(doc)?))
}

async fn legacy_currency_requirements(
    State(state): State<AppState>,
    access: WorkspaceAccess,
    headers: HeaderMap,
    Query(query): Query<HashMap<String, String>>,
    bytes: axum::body::Bytes,
) -> ApiResult<Value> {
    if bytes.len() > account::MAX_CURRENCY_BYTES {
        return Err(account::invalid().into());
    }
    let body: Value = serde_json::from_slice(&bytes).map_err(|_| account::invalid())?;
    if body.get("items").is_some() || (body.get("batch_id").is_none() && !query.contains_key("batch_id")) {
        if !headers.contains_key("x-ft-workspace-id") {
            return Err(FtError::forbidden("workspace_access_denied").into());
        }
        return Ok(Json(account::ensure_currencies(&state, &access, &bytes).await?));
    }
    let batch_id = body
        .get("batch_id")
        .and_then(Value::as_str)
        .map(str::to_string)
        .or_else(|| query.get("batch_id").cloned())
        .ok_or_else(|| ApiError(FtError::bad_request("payload_invalid")))?;
    let result = legacy::currency_requirements(&state, &access.workspace, &access.user_id, &batch_id).await;
    let (tx, _, writable) = access.begin_read_with_role(&state).await?;
    tx.commit().await?;
    if !writable {
        return Err(FtError::forbidden("workspace_role_insufficient").into());
    }
    Ok(Json(result?))
}

async fn legacy_investment_import(
    State(state): State<AppState>,
    access: WorkspaceAccess,
    headers: HeaderMap,
    Json(body): Json<Value>,
) -> ApiResult<Value> {
    let key = idempotency_key(&headers)?;
    let batch = cash::Batch::new(&access, &key, "investment_import", &body);
    Ok(Json(invest::import_batch(&state, batch, &body).await?))
}

async fn legacy_portfolio_refresh(State(state): State<AppState>, WorkspaceAccess { workspace, .. }: WorkspaceAccess) -> ApiResult<Value> {
    let mut payload = legacy::investment_portfolio(&state, &workspace).await?;
    if let Some(object) = payload.as_object_mut() {
        object.insert("refreshed_at".to_string(), json!(ft_core::time::LedgerTime::now().wire_text()));
    }
    Ok(Json(payload))
}

async fn legacy_operations_sync(
    State(state): State<AppState>,
    access: WorkspaceAccess,
    headers: HeaderMap,
    Json(body): Json<Value>,
) -> ApiResult<Value> {
    let key = idempotency_key(&headers)?;
    Ok(Json(legacy_write::operations_sync(&state, &access, &body, &key).await?))
}

async fn legacy_funding_scan(
    State(state): State<AppState>,
    WorkspaceAccess { workspace, user_id: actor, .. }: WorkspaceAccess,
    headers: HeaderMap,
    Json(body): Json<Value>,
) -> ApiResult<Value> {
    let key = idempotency_key(&headers)?;
    Ok(Json(legacy_write::funding_scan(&state, &workspace, &actor, &body, &key).await?))
}

async fn legacy_funding_decide(
    State(state): State<AppState>,
    access: WorkspaceAccess,
    Path(relation_id): Path<String>,
    Json(body): Json<Value>,
) -> ApiResult<Value> {
    let id: i64 = relation_id
        .parse()
        .map_err(|_| ApiError(FtError::not_found("funding_relation_not_found")))?;
    let decision = body.get("decision").and_then(Value::as_str)
        .ok_or_else(|| ApiError(FtError::bad_request("funding_decision_invalid")))?;
    let expected = body.get("expected_revision").and_then(Value::as_i64);
    Ok(Json(
        finance::decide_funding_relation(&state, &access, id, decision, expected).await?,
    ))
}

async fn investment_evidence(
    State(state): State<AppState>,
    access: WorkspaceAccess,
    Path(event_id): Path<String>,
) -> ApiResult<ft_contracts::investment::InvestmentEvidence> {
    Ok(Json(invest::read::evidence(&state, &access, &event_id).await?))
}

fn router(state: AppState) -> Router {
    ft_contracts::identity_routes!()
        .merge(ft_contracts::investment_routes!())
        .merge(ft_contracts::cash_ledger_routes!())
        .route("/api/v1/cash-ledger/evidence", post(cash_evidence))
        .route("/healthz", get(healthz))
        // QA 与旧反代探测的是 `/health`，保留别名。
        .route("/health", get(healthz))
        .route("/readyz", get(readyz))
        .route("/api/v1/auth/workspaces", get(list_workspaces))
        .route("/api/v1/auth/workspaces/{workspace_id}/members", get(list_members_record).post(add_member))
        .route("/api/v1/auth/workspaces/{workspace_id}/members/{user_id}", delete(remove_member))
        .route("/api/v1/auth/workspaces/{workspace_id}/invitations", post(create_invitation))
        .route("/api/v1/accounts", post(create_account))
        .route("/api/v1/accounts/{account_id}", patch(update_account))
        .route("/api/v1/cash-categories", post(create_category))
        .route("/api/v1/cash-categories/{category_id}", patch(update_category).delete(legacy_delete_category))
        .route("/api/v1/cash-records", post(create_cash_record))
        .route("/api/v1/cash-mutations/receipts/{receipt_id}", get(receipt_by_id))
        .route("/api/v1/cash-import/files", post(upload_import_file))
        .route("/api/v1/cash-import/batches", post(create_batch))
        .route("/api/v1/cash-import/batches/{batch_id}", get(get_batch))
        .route("/api/v1/cash-import/batches/{batch_id}/files", post(upload_file))
        .route("/api/v1/cash-import/batches/{batch_id}/sources", get(import_sources))
        .route("/api/v1/cash-import/batches/{batch_id}/mapping", get(import_mapping))
        .route("/api/v1/cash-import/preview-jobs", post(poll_preview))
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
        .route("/openapi.json", get(openapi_document))
        .route("/api/v1/accounts/by-id/{account_id}", get(legacy_account).patch(legacy_patch_account).delete(legacy_delete_account))
        .route("/api/v1/cash-categories/{category_id}/reorder", post(legacy_reorder_category))
        .route("/api/v1/cash-records/{transaction_id}/draft", patch(save_cash_draft))
        .route("/api/v1/cash-records/commands", post(manual_cash_command))
        .route("/api/v1/cashflow/transfer", post(legacy_transfer))
        .route("/api/v1/cashflow/transfer/commands", post(legacy_transfer_commands))
        .route("/api/v1/cash-mutations/plans", post(legacy_create_plan))
        .route("/api/v1/cash-mutations/plans/{plan_id}/commit", post(legacy_commit_plan))
        .route("/api/v1/cash-mutations/resolve", post(legacy_resolve))
        .route("/api/v1/relations/aliases", post(legacy_put_alias))
        .route("/api/v1/cash-projections/delete-impact", post(deletion_impact))
        .route("/api/v1/cash-projections", delete(delete_entries))
        .route("/api/v1/cash-projections/categories", put(legacy_put_projection_categories))
        .route("/api/v1/cash-projections/{projection_id}/category", put(legacy_put_projection_category))
        .route("/api/v1/auth/workspace", get(legacy_current_workspace))
        .route("/api/v1/cash-import/xls/parse", post(legacy_parse_xls))
        .route("/api/v1/cash-import/pdf/parse", post(legacy_pdf_parse))
        .route("/api/v1/cash-import/accounts/currency-requirements", post(legacy_currency_requirements))
        .route("/api/v1/investment-import", post(legacy_investment_import))
        .route("/api/v1/investment-portfolio/refresh", post(legacy_portfolio_refresh))
        .route("/api/v1/operations/sync", post(legacy_operations_sync))
        .route("/api/v1/funding-relations/scan", post(legacy_funding_scan))
        .route("/api/v1/funding-relations/{relation_id}", post(legacy_funding_decide))
        .route("/api/v1/funding-relations/{relation_id}/", post(legacy_funding_decide))
        .fallback(not_migrated)
        // axum 默认请求体上限是 2MB，会先把大账单（工行 PDF 常有 3MB+）挡在 413 上。
        // 这里关掉 axum 自己的判定，超限仍由各处理函数的 `FT_IMPORT_MAX_UPLOAD_BYTES` 检查报
        // `import_file_too_large`（否则客户端只能拿到一个没有 error code 的空 413）。
        .layer(DefaultBodyLimit::disable())
        .layer(cors(&state.config.web_origins))
        .layer(TraceLayer::new_for_http().make_span_with(|request: &axum::extract::Request| {
            let path = request.extensions().get::<axum::extract::MatchedPath>()
                .map_or("unknown", |p| p.as_str());
            tracing::debug_span!(target: "tower_http", "request", method = %request.method(), path)
        }))
        .with_state(state)
}

async fn run() -> FtResult<()> {
    let config = Config::from_env()?;
    worker::probe().await?;
    let db = Db::connect(&config.database_url).await?;
    ft_store::migrate::migrate(&db).await?;
    let state = AppState { db, previews: Default::default(), config: Arc::new(config.clone()), staging: import::Staging::new(&config), drafts: Default::default() };
    let _draft_cleanup = state.drafts.start_cleanup(config.sweep_interval);
    let _cleanup = state.staging.start_cleanup(config.sweep_interval, config.sweep_page_size);
    let app = router(state);
    let listener = tokio::net::TcpListener::bind(config.bind)
        .await
        .map_err(|_| FtError::new(500, "config_invalid_bind"))?;
    tracing::info!(bind = %config.bind, "ft-server 启动");
    axum::serve(listener, app).await.map_err(|_| FtError::internal("server_stopped"))?;
    Ok(())
}

fn main() {
    if std::env::args_os().nth(1).as_deref() == Some(std::ffi::OsStr::new("worker")) {
        if worker::child().is_err() { std::process::exit(1); }
        return;
    }
    start_server()
}

#[tokio::main]
async fn start_server() {
    tracing_subscriber::fmt()
        .with_env_filter(tracing_subscriber::EnvFilter::from_default_env())
        .init();
    if let Err(error) = run().await {
        tracing::error!(code = error.code, status = error.status, "启动失败");
        std::process::exit(1);
    }
}
