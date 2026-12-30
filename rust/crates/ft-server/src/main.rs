//! ft-server 提供在线账本服务。公开入口见 route_inventory，未注册路径返回 501。

mod account;
mod admin;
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
    files::{cancel_import, remove_import_file, upload_file, upload_import_file},
    jobs::poll_preview,
    online::create_online_plan,
    pages::{online_plan_detail, online_plan_items, online_plan_processing, online_plan_summary},
    parse::{parse_pdf, parse_workbook},
};
mod catalog;
mod config;
mod diagnostics;
mod import;
mod invest;
mod ledger;
mod legacy;
mod legacy_write;
mod members;
mod plan_page;
mod relation;
mod route_inventory;
mod sections;
mod state;
mod workspace_access;
mod workspace_management;
use workspace_management::{
    delete_workspace, get_import_pairing, rename_workspace, set_import_pairing,
};
mod parsed_document;
mod worker;

use std::collections::HashMap;
use std::sync::Arc;

use axum::extract::{Path, Query, State};
use axum::http::{HeaderMap, StatusCode};
use axum::response::{IntoResponse, Response};
use axum::routing::{delete, get, patch, post, put};
use axum::{Json, Router};
use ft_contracts::auth::{
    Acknowledgement, CreatedWorkspace, Credentials, SessionResponse, SessionState,
};
use ft_contracts::ledger::{LedgerVersion, PageQuery};
use ft_contracts::page::{Page, PageCursor, Section};
use ft_contracts::workspace::CreateWorkspaceRequest;
use ft_contracts::WireError;
use ft_core::error::{FtError, FtResult};
use ft_store::Db;
use serde_json::{json, Value};
use tower_http::cors::{AllowOrigin, CorsLayer};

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
        let status =
            StatusCode::from_u16(self.0.status).unwrap_or(StatusCode::INTERNAL_SERVER_ERROR);
        let body = WireError {
            code: self.0.code.to_string(),
            details: self.0.details,
        };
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
    let token =
        auth::bearer_token(headers).ok_or_else(|| FtError::unauthorized("auth_token_missing"))?;
    let principal = auth::resolve_principal(&state.db, &token).await?;
    Ok((token, principal))
}

type RequestJson =
    Result<Json<Box<serde_json::value::RawValue>>, axum::extract::rejection::JsonRejection>;

// 具名请求必须是对象。直接按结构体解码时，Serde 也会按字段顺序接受数组。
fn request_object<T: serde::de::DeserializeOwned>(
    body: RequestJson,
    code: &'static str,
) -> FtResult<T> {
    match body {
        Ok(Json(raw)) => object_input(&raw).ok_or_else(|| FtError::bad_request(code)),
        Err(error) if error.status() == StatusCode::PAYLOAD_TOO_LARGE => {
            Err(FtError::new(413, "payload_too_large"))
        }
        Err(_) => Err(FtError::bad_request(code)),
    }
}

async fn register(State(state): State<AppState>, body: RequestJson) -> ApiResult<SessionResponse> {
    let credentials: Credentials = request_object(body, "invalid_credentials")?;
    Ok(Json(auth::register(&state, credentials).await?))
}

async fn login(State(state): State<AppState>, body: RequestJson) -> ApiResult<SessionResponse> {
    let credentials: Credentials = request_object(body, "invalid_credentials")?;
    Ok(Json(auth::login(&state, credentials).await?))
}

async fn logout(State(state): State<AppState>, headers: HeaderMap) -> ApiResult<Acknowledgement> {
    let token =
        auth::bearer_token(&headers).ok_or_else(|| FtError::unauthorized("auth_token_missing"))?;
    auth::logout(&state, &token).await?;
    Ok(Json(Acknowledgement { ok: true }))
}

async fn session(State(state): State<AppState>, headers: HeaderMap) -> ApiResult<SessionState> {
    let token =
        auth::bearer_token(&headers).ok_or_else(|| FtError::unauthorized("auth_token_missing"))?;
    Ok(Json(auth::session_state(&state, &token).await?))
}

async fn create_workspace(
    State(state): State<AppState>,
    headers: HeaderMap,
    body: RequestJson,
) -> ApiResult<CreatedWorkspace> {
    let body: CreateWorkspaceRequest = request_object(body, "payload_invalid")?;
    let (token, principal) = principal(&state, &headers).await?;
    Ok(Json(
        auth::create_workspace(&state, &token, &principal, &body.name).await?,
    ))
}

async fn select_workspace(
    State(state): State<AppState>,
    headers: HeaderMap,
    Path(workspace): Path<String>,
) -> ApiResult<SessionState> {
    let (token, principal) = principal(&state, &headers).await?;
    Ok(Json(
        auth::select_workspace(&state, &token, &principal, &workspace).await?,
    ))
}

async fn ledger_version(
    State(state): State<AppState>,
    access: WorkspaceAccess,
) -> ApiResult<LedgerVersion> {
    Ok(Json(ledger::version(&state, &access).await?))
}

async fn ledger_pages(
    State(state): State<AppState>,
    access: WorkspaceAccess,
    Query(query): Query<PageQuery>,
) -> ApiResult<Page<Value>> {
    let section = Section::parse(&query.section)
        .ok_or_else(|| FtError::bad_request("ledger_section_unknown"))?;
    let cursor = match &query.cursor {
        Some(raw) => Some(
            PageCursor::decode(raw).ok_or_else(|| FtError::bad_request("ledger_cursor_invalid"))?,
        ),
        None => None,
    };
    let limit = query.limit.unwrap_or(state.config.page_limit);
    Ok(Json(
        ledger::page(&state, &access, section, cursor, query.ledger_seq, limit).await?,
    ))
}

fn require_account_workspace(headers: &HeaderMap) -> Result<(), ApiError> {
    if !headers.contains_key(ft_contracts::workspace::WORKSPACE_HEADER) {
        return Err(FtError::forbidden("workspace_access_denied").into());
    }
    Ok(())
}

fn account_key(headers: &HeaderMap) -> Result<String, ApiError> {
    let key = idempotency_key(headers)?;
    require_account_workspace(headers)?;
    Ok(key)
}

async fn ensure_account_currencies(
    State(state): State<AppState>,
    access: WorkspaceAccess,
    headers: HeaderMap,
    Query(query): Query<Vec<(String, String)>>,
    bytes: axum::body::Bytes,
) -> ApiResult<Value> {
    require_account_workspace(&headers)?;
    if query.iter().any(|(key, _)| key != "workspace_id") {
        return Err(account::invalid().into());
    }
    Ok(Json(
        account::ensure_currencies(&state, &access, &bytes).await?,
    ))
}

async fn create_account(
    State(state): State<AppState>,
    access: WorkspaceAccess,
    headers: HeaderMap,
    Json(body): Json<Box<serde_json::value::RawValue>>,
) -> ApiResult<Value> {
    let raw: Value = object_input(&body).ok_or_else(account::invalid)?;
    if raw.get("account_type").is_some() {
        let input: ft_contracts::investment::CreateInvestmentAccount =
            serde_json::from_value(raw).map_err(|_| account::invalid())?;
        return Ok(Json(
            ledger::create_investment_account(&state, &access, input).await?,
        ));
    }
    let key = account_key(&headers)?;
    let input = object_input(&body).ok_or_else(account::invalid)?;
    Ok(Json(account::create(&state, &access, &key, input).await?))
}

async fn update_investment_account(
    State(state): State<AppState>,
    access: WorkspaceAccess,
    Path(account_id): Path<i64>,
    Json(body): Json<UpdateAccountBody>,
) -> ApiResult<Value> {
    Ok(Json(
        catalog::update_investment_account(
            &state,
            &access,
            account_id,
            body.name.as_deref(),
            body.active,
        )
        .await?,
    ))
}

#[derive(serde::Deserialize)]
#[serde(deny_unknown_fields)]
struct UpdateAccountBody {
    name: Option<String>,
    active: Option<bool>,
}

async fn create_category(
    State(state): State<AppState>,
    access: WorkspaceAccess,
    body: RequestJson,
) -> ApiResult<Value> {
    Ok(Json(
        cash_page::category_write::save(
            &state,
            &access,
            None,
            request_object(body, "payload_invalid")?,
        )
        .await?,
    ))
}

async fn update_category(
    State(state): State<AppState>,
    access: WorkspaceAccess,
    Path(category_id): Path<String>,
    body: RequestJson,
) -> ApiResult<Value> {
    Ok(Json(
        cash_page::category_write::save(
            &state,
            &access,
            Some(&category_id),
            request_object(body, "payload_invalid")?,
        )
        .await?,
    ))
}

async fn create_investment_cash_record(
    State(state): State<AppState>,
    access: WorkspaceAccess,
    headers: HeaderMap,
    Json(body): Json<Value>,
) -> ApiResult<Value> {
    let key = idempotency_key(&headers)?;
    Ok(Json(
        cash::create_investment(&state, &access, &key, body).await?,
    ))
}

async fn receipt_by_key(
    State(state): State<AppState>,
    access: WorkspaceAccess,
    Query(query): Query<Vec<(String, String)>>,
) -> ApiResult<Value> {
    let key = match query.as_slice() {
        [(name, key)] if name == "key" && normalized_idempotency_key(key) == Some(key.as_str()) => {
            key
        }
        _ => return Err(FtError::bad_request("receipt_key_required").into()),
    };
    Ok(Json(cash::receipt_by_key(&state, &access, key).await?))
}

async fn receipt_by_id(
    State(state): State<AppState>,
    access: WorkspaceAccess,
    Path(receipt_id): Path<String>,
) -> ApiResult<Value> {
    Ok(Json(
        cash::receipt_by_id(&state, &access, &receipt_id).await?,
    ))
}

async fn receipt_rows(
    State(state): State<AppState>,
    access: WorkspaceAccess,
    Path(receipt_id): Path<String>,
    Query(query): Query<Vec<(String, String)>>,
) -> ApiResult<Value> {
    Ok(Json(
        cash::result_page(&state, &access, &receipt_id, "row", query).await?,
    ))
}

async fn receipt_relations(
    State(state): State<AppState>,
    access: WorkspaceAccess,
    Path(receipt_id): Path<String>,
    Query(query): Query<Vec<(String, String)>>,
) -> ApiResult<Value> {
    Ok(Json(
        cash::result_page(&state, &access, &receipt_id, "relation", query).await?,
    ))
}

async fn create_batch(
    State(state): State<AppState>,
    WorkspaceAccess {
        workspace,
        user_id: actor,
        ..
    }: WorkspaceAccess,
) -> ApiResult<Value> {
    Ok(Json(
        import::create_batch(&state, &workspace, &actor).await?,
    ))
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
    State(state): State<AppState>,
    access: WorkspaceAccess,
    Path(batch_id): Path<String>,
) -> ApiResult<ft_contracts::ImportPreparation> {
    let result = import::preparation(&state, &access.workspace, &access.user_id, &batch_id).await;
    access.recheck_read(&state).await?;
    Ok(Json(result?))
}

#[derive(serde::Deserialize)]
#[serde(deny_unknown_fields)]
struct MappingQuery {
    #[serde(default)]
    summary_only: bool,
    // WorkspaceAccess 已核对当前会话的工作区。
    #[serde(rename = "workspace_id")]
    _workspace_id: Option<String>,
}

async fn import_mapping(
    State(state): State<AppState>,
    access: WorkspaceAccess,
    Path(batch_id): Path<String>,
    Query(query): Query<MappingQuery>,
) -> ApiResult<Value> {
    let result = import::mapping(
        &state,
        &access.workspace,
        &access.user_id,
        &batch_id,
        query.summary_only,
    )
    .await;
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
    let bytes = axum::body::to_bytes(request.into_body(), 1024 * 1024)
        .await
        .map_err(|_| FtError::new(413, "import_payload_invalid"))?;
    let body = import::files::object(&bytes)?;
    import::jobs::schedule(state, access, move |state, access| async move {
        Ok(import::jobs::Preview::Page(
            import::preview(&state, &access, &batch_id, body, 200).await?,
        ))
    })
    .await
}

async fn import_processing(
    State(state): State<AppState>,
    access: WorkspaceAccess,
    Path(batch_id): Path<String>,
    Query(query): Query<ImportPaging>,
) -> ApiResult<Value> {
    let result = import::processing(
        &state,
        &access.workspace,
        &access.user_id,
        &batch_id,
        query.after.unwrap_or(0),
        query.limit.unwrap_or(200),
    )
    .await;
    access.recheck_read(&state).await?;
    Ok(Json(result?))
}

async fn import_review(
    State(state): State<AppState>,
    access: WorkspaceAccess,
    Path(batch_id): Path<String>,
    Query(query): Query<ImportPaging>,
) -> ApiResult<ft_contracts::ImportPage> {
    let result = import::review(
        &state,
        &access.workspace,
        &access.user_id,
        &batch_id,
        query.after.unwrap_or(0),
        query.limit.unwrap_or(200),
    )
    .await;
    access.recheck_read(&state).await?;
    Ok(Json(result?))
}

async fn import_confirm(
    State(state): State<AppState>,
    access: WorkspaceAccess,
    headers: HeaderMap,
    Path(batch_id): Path<String>,
    body: RequestJson,
) -> ApiResult<Value> {
    let key = idempotency_key(&headers)?;
    request_object::<ft_contracts::ImportConfirm>(body, "import_confirm_invalid")?;
    Ok(Json(
        import::confirm(&state, &access, &batch_id, &key).await?,
    ))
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
    let migrated: std::collections::HashSet<&str> = route_inventory::IMPLEMENTED
        .iter()
        .map(|entry| entry.1)
        .collect();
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

fn single_header(headers: &HeaderMap, name: impl axum::http::header::AsHeaderName) -> Option<&str> {
    let mut values = headers.get_all(name).iter();
    let first = values.next()?;
    if values.next().is_some() {
        return None;
    }
    first.to_str().ok()
}

fn normalized_idempotency_key(value: &str) -> Option<&str> {
    let key = value.trim();
    (!key.is_empty() && key.len() <= 255 && key.bytes().all(|b| b.is_ascii_graphic() || b == b' '))
        .then_some(key)
}

fn idempotency_key(headers: &HeaderMap) -> Result<String, ApiError> {
    single_header(headers, "idempotency-key")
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
    Ok(Json(
        invest::update_event_note(&state, &access, event_id, note).await?,
    ))
}

async fn list_sync_cursors(
    State(state): State<AppState>,
    WorkspaceAccess { workspace, .. }: WorkspaceAccess,
    Query(query): Query<std::collections::HashMap<String, String>>,
) -> ApiResult<Value> {
    let account_id = query
        .get("account_id")
        .and_then(|value| value.parse::<i64>().ok());
    Ok(Json(
        invest::list_cursors(&state, &workspace, account_id).await?,
    ))
}

async fn put_sync_cursor(
    State(state): State<AppState>,
    WorkspaceAccess { workspace, .. }: WorkspaceAccess,
    Json(body): Json<SyncCursorBody>,
) -> ApiResult<Value> {
    Ok(Json(
        invest::put_cursor(
            &state,
            &workspace,
            body.account_id,
            &body.source_type,
            &body.cursor_value,
        )
        .await?,
    ))
}

#[derive(serde::Deserialize)]
struct SyncCursorBody {
    account_id: i64,
    source_type: String,
    cursor_value: String,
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

fn object_input<T: serde::de::DeserializeOwned>(body: &serde_json::value::RawValue) -> Option<T> {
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
    let body: MemberBody =
        object_input(&body).ok_or_else(|| FtError::new(422, "payload_invalid"))?;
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
    let request = object_input(&body).ok_or_else(|| FtError::new(422, "payload_invalid"))?;
    Ok(Json(
        members::create_invitation(&state, &admin, request).await?,
    ))
}

async fn accept_invitation(
    State(state): State<AppState>,
    headers: HeaderMap,
    Path(token): Path<String>,
) -> ApiResult<SessionState> {
    let (session, principal) = principal(&state, &headers).await?;
    Ok(Json(
        members::accept_invitation(&state, &principal, &session, &token).await?,
    ))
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
    Ok(Json(
        finance::list_funding_relations(&state, &workspace).await?,
    ))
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

use assistant::{assistant_inference, assistant_policy};

async fn healthz() -> Json<Value> {
    Json(json!({ "status": "ok" }))
}

async fn readyz(State(state): State<AppState>) -> ApiResult<Value> {
    state.db.ping().await?;
    worker::probe().await?;
    Ok(Json(
        json!({ "status": "ready", "schema_version": ft_store::migrate::SCHEMA_VERSION }),
    ))
}

async fn not_migrated(request: axum::http::request::Request<axum::body::Body>) -> ApiError {
    ApiError(FtError::new(501, "not_migrated").with_details(json!({
        "method": request.method().to_string(),
        "path": request.uri().path(),
    })))
}

/// 站点跨源：只放行 `FT_WEB_ORIGIN` 列出的来源，方法覆盖账本读写的全部动词。
fn cors(origins: &[axum::http::HeaderValue]) -> CorsLayer {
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
        .allow_headers([
            AUTHORIZATION,
            CONTENT_TYPE,
            axum::http::HeaderName::from_static("idempotency-key"),
            axum::http::header::CONTENT_ENCODING,
            axum::http::HeaderName::from_static("x-ft-account-ids"),
            axum::http::HeaderName::from_static("x-ft-read-page-bundle"),
            axum::http::HeaderName::from_static(ft_contracts::workspace::WORKSPACE_HEADER),
        ])
        .expose_headers([
            axum::http::HeaderName::from_static(assistant::ROUND_HEADER),
            diagnostics::REQUEST_ID,
        ])
        .allow_credentials(true);
    if origins.is_empty() {
        return layer;
    }
    layer.allow_origin(AllowOrigin::list(origins.iter().cloned()))
}

// ---- 账户、关联候选、分类和账本选项 ----

#[derive(serde::Deserialize)]
struct AccountQuery {
    view: Option<String>,
    active: Option<String>,
}

async fn list_accounts(
    State(state): State<AppState>,
    access: WorkspaceAccess,
    query: Result<Query<AccountQuery>, axum::extract::rejection::QueryRejection>,
) -> ApiResult<Value> {
    let Query(query) = query.map_err(|_| FtError::bad_request("invalid_filter"))?;
    if let Some(view) = query.view {
        let items = cash_page::account_list(&state, &access, &view).await?;
        return Ok(Json(json!({ "items": items })));
    }
    let active_only = matches!(query.active.as_deref(), Some("true" | "1"));
    let items = account::summaries(&state, &access, None, active_only).await?;
    Ok(Json(json!({"items": items, "count":items.len()})))
}

async fn get_account(
    State(state): State<AppState>,
    access: WorkspaceAccess,
    Path(account_id): Path<String>,
    query: Result<Query<AccountQuery>, axum::extract::rejection::QueryRejection>,
) -> ApiResult<Value> {
    let Query(query) = query.map_err(|_| FtError::bad_request("invalid_filter"))?;
    let id = account_id
        .parse()
        .map_err(|_| FtError::not_found("account_not_found"))?;
    let result = match query.view.as_deref() {
        Some("cash-details") => json!(account::details(&state, &access, id).await?),
        Some("cash") => json!(account::read(&state, &access, id).await?),
        Some(_) => return Err(FtError::bad_request("invalid_filter").into()),
        None => account::summaries(&state, &access, Some(id), false)
            .await?
            .pop()
            .ok_or_else(|| FtError::not_found("account_not_found"))?,
    };
    Ok(Json(result))
}

async fn legacy_association_targets(
    State(state): State<AppState>,
    access: WorkspaceAccess,
    Path(transaction_id): Path<String>,
    Query(query): Query<cash_page::association::Search>,
) -> ApiResult<cash_page::association::Page> {
    Ok(Json(
        cash_page::association::targets(&state, &access, &transaction_id, query).await?,
    ))
}

async fn legacy_cash_categories(
    State(state): State<AppState>,
    access: WorkspaceAccess,
) -> ApiResult<Value> {
    Ok(Json(
        cash_page::category_write::directory(&state, &access).await?,
    ))
}

async fn legacy_category_impact(
    State(state): State<AppState>,
    access: WorkspaceAccess,
    Path(category_id): Path<String>,
) -> ApiResult<Value> {
    Ok(Json(
        catalog::deletion::impact(&state, &access, &category_id).await?,
    ))
}

async fn legacy_investment_events(
    State(state): State<AppState>,
    WorkspaceAccess { workspace, .. }: WorkspaceAccess,
    Query(query): Query<HashMap<String, String>>,
) -> ApiResult<Value> {
    let after = query
        .get("after")
        .and_then(|value| value.parse().ok())
        .unwrap_or(0);
    let limit = query
        .get("limit")
        .and_then(|value| value.parse().ok())
        .unwrap_or(200usize)
        .min(1000);
    Ok(Json(
        legacy::list_investment_events(&state, &workspace, after, limit).await?,
    ))
}

async fn legacy_investment_portfolio(
    State(state): State<AppState>,
    WorkspaceAccess { workspace, .. }: WorkspaceAccess,
) -> ApiResult<Value> {
    Ok(Json(
        legacy::investment_portfolio(&state, &workspace).await?,
    ))
}

/// 组合流：旧客户端按 SSE 订阅，这里推一次当前聚合并立即收尾。
async fn legacy_investment_portfolio_stream(
    State(state): State<AppState>,
    WorkspaceAccess { workspace, .. }: WorkspaceAccess,
) -> Result<Response, ApiError> {
    let payload = legacy::investment_portfolio(&state, &workspace).await?;
    let body = format!(
        "event: portfolio\ndata: {}\n\n",
        serde_json::to_string(&payload).unwrap_or_default()
    );
    Response::builder()
        .status(StatusCode::OK)
        .header("content-type", "text/event-stream")
        .header("cache-control", "no-store")
        .body(axum::body::Body::from(body))
        .map_err(|_| ApiError(FtError::internal("stream_failed")))
}

async fn legacy_pending_funding(
    State(state): State<AppState>,
    WorkspaceAccess { workspace, .. }: WorkspaceAccess,
) -> ApiResult<Value> {
    Ok(Json(
        legacy::pending_funding_relations(&state, &workspace).await?,
    ))
}

async fn cash_plan(
    State(state): State<AppState>,
    access: WorkspaceAccess,
    headers: HeaderMap,
    Path(plan_id): Path<String>,
) -> ApiResult<Value> {
    cash_page::draft::scope(&headers)?;
    Ok(Json(
        cash_page::draft::get(&state, &access, &plan_id, false).await?,
    ))
}

async fn cash_plan_items(
    State(state): State<AppState>,
    access: WorkspaceAccess,
    headers: HeaderMap,
    Path(plan_id): Path<String>,
    Query(query): Query<HashMap<String, String>>,
) -> ApiResult<Value> {
    cash_page::draft::scope(&headers)?;
    Ok(Json(
        cash_page::draft::items(&state, &access, &plan_id, &query).await?,
    ))
}

async fn cash_plan_item(
    State(state): State<AppState>,
    access: WorkspaceAccess,
    headers: HeaderMap,
    Path((plan_id, item_id)): Path<(String, String)>,
) -> ApiResult<Value> {
    cash_page::draft::scope(&headers)?;
    Ok(Json(
        cash_page::draft::item(&state, &access, &plan_id, &item_id).await?,
    ))
}

async fn cash_edit_context_plan(
    State(state): State<AppState>,
    access: WorkspaceAccess,
    headers: HeaderMap,
    Path(edit_context_id): Path<String>,
) -> ApiResult<Value> {
    cash_page::draft::scope(&headers)?;
    Ok(Json(
        cash_page::draft::get(&state, &access, &edit_context_id, true).await?,
    ))
}

async fn list_members(
    State(state): State<AppState>,
    access: WorkspaceAccess,
) -> ApiResult<ft_contracts::auth::WorkspaceMembers> {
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

async fn delete_account(
    State(state): State<AppState>,
    access: WorkspaceAccess,
    Path(account_id): Path<String>,
    headers: HeaderMap,
    bytes: axum::body::Bytes,
) -> ApiResult<Value> {
    let id: i64 = account_id
        .parse()
        .map_err(|_| ApiError(FtError::not_found("account_not_found")))?;
    let body: Option<&serde_json::value::RawValue> = if bytes.is_empty() {
        None
    } else {
        Some(serde_json::from_slice(&bytes).map_err(|_| account::invalid())?)
    };
    if !headers.contains_key("idempotency-key")
        && body.is_none_or(|raw| {
            object_input::<serde_json::Map<String, Value>>(raw)
                .is_some_and(|fields| fields.is_empty())
        })
    {
        return Ok(Json(
            catalog::delete_investment_account(&state, &access, id).await?,
        ));
    }
    let key = account_key(&headers)?;
    let input = body.and_then(object_input).ok_or_else(account::invalid)?;
    Ok(Json(
        account::edit(&state, &access, &key, id, account::Change::Delete(input)).await?,
    ))
}

async fn patch_account(
    State(state): State<AppState>,
    access: WorkspaceAccess,
    Path(account_id): Path<String>,
    headers: HeaderMap,
    Json(raw): Json<Box<serde_json::value::RawValue>>,
) -> ApiResult<Value> {
    let id: i64 = account_id
        .parse()
        .map_err(|_| ApiError(FtError::not_found("account_not_found")))?;
    if !headers.contains_key("idempotency-key") {
        let body: Value = object_input(&raw).ok_or_else(account::invalid)?;
        if body.get("expected_revision").is_none() && body.get("patch").is_none() {
            let name = body.get("name").and_then(Value::as_str);
            let active = body.get("active").and_then(Value::as_bool);
            return Ok(Json(
                catalog::update_investment_account(&state, &access, id, name, active).await?,
            ));
        }
    }
    let key = account_key(&headers)?;
    Ok(Json(
        account::edit(&state, &access, &key, id, account::Change::Patch(raw)).await?,
    ))
}

async fn legacy_delete_category(
    State(state): State<AppState>,
    access: WorkspaceAccess,
    Path(category_id): Path<String>,
    body: axum::body::Body,
) -> ApiResult<Value> {
    Ok(Json(
        catalog::deletion::remove(&state, &access, &category_id, body).await?,
    ))
}

async fn legacy_reorder_category(
    State(state): State<AppState>,
    access: WorkspaceAccess,
    Path(category_id): Path<String>,
    body: RequestJson,
) -> ApiResult<Value> {
    Ok(Json(
        cash_page::category_write::reorder(
            &state,
            &access,
            &category_id,
            request_object(body, "payload_invalid")?,
        )
        .await?,
    ))
}

fn cash_command_input(raw: &serde_json::value::RawValue) -> FtResult<Value> {
    ft_contracts::cash_ledger::command_object(raw.get().as_bytes()).ok_or_else(|| {
        FtError::bad_request("invalid_record").with_details(json!({"commit_state":"not_committed"}))
    })
}

async fn save_cash_draft(
    State(state): State<AppState>,
    access: WorkspaceAccess,
    headers: HeaderMap,
    Path(transaction_id): Path<String>,
    Json(raw): Json<Box<serde_json::value::RawValue>>,
) -> ApiResult<cash_page::draft::Saved> {
    cash_page::draft::scope(&headers)?;
    let key = idempotency_key(&headers)?;
    let body = ft_contracts::cash_ledger::command_object(raw.get().as_bytes())
        .ok_or_else(|| FtError::new(422, "record_input_invalid"))?;
    Ok(Json(
        cash_page::draft::direct(&state, &access, transaction_id, body, &key).await?,
    ))
}

async fn manual_cash_command(
    State(state): State<AppState>,
    access: WorkspaceAccess,
    headers: HeaderMap,
    Json(raw): Json<Box<serde_json::value::RawValue>>,
) -> ApiResult<Value> {
    let body = cash_command_input(&raw)?;
    let key = idempotency_key(&headers)?;
    Ok(Json(
        cash::command(&state, &access, &headers, &key, body).await?,
    ))
}

async fn transfer_command(
    State(state): State<AppState>,
    access: WorkspaceAccess,
    headers: HeaderMap,
    Json(raw): Json<Box<serde_json::value::RawValue>>,
) -> ApiResult<Value> {
    let body = cash_command_input(&raw)?;
    let key = idempotency_key(&headers)?;
    Ok(Json(
        cash::transfer(&state, &access, &headers, &key, body).await?,
    ))
}

fn cash_plan_input(raw: &serde_json::value::RawValue) -> FtResult<Value> {
    ft_contracts::cash_ledger::command_object(raw.get().as_bytes())
        .ok_or_else(|| FtError::bad_request("plan_input_invalid"))
}

async fn cash_create_plan(
    State(state): State<AppState>,
    access: WorkspaceAccess,
    headers: HeaderMap,
    Json(raw): Json<Box<serde_json::value::RawValue>>,
) -> ApiResult<Value> {
    cash_page::draft::scope(&headers)?;
    let body = cash_plan_input(&raw)?;
    Ok(Json(
        cash_page::draft::preview(&state, &access, body).await?,
    ))
}

async fn cash_commit_plan(
    State(state): State<AppState>,
    access: WorkspaceAccess,
    headers: HeaderMap,
    Path(plan_id): Path<String>,
    Json(raw): Json<Box<serde_json::value::RawValue>>,
) -> ApiResult<Value> {
    let key = idempotency_key(&headers)?;
    cash_page::draft::scope(&headers)?;
    let body = cash_plan_input(&raw)?;
    Ok(Json(
        cash_page::draft::commit(&state, &access, &plan_id, &body, &key).await?,
    ))
}

async fn cash_resolve(
    State(state): State<AppState>,
    access: WorkspaceAccess,
    headers: HeaderMap,
    Json(raw): Json<Box<serde_json::value::RawValue>>,
) -> ApiResult<Value> {
    cash_page::draft::scope(&headers)?;
    let body = cash_plan_input(&raw)?;
    Ok(Json(
        cash_page::draft::resolve(&state, &access, &body).await?,
    ))
}

async fn put_account_alias(
    State(state): State<AppState>,
    access: WorkspaceAccess,
    Json(body): Json<Box<serde_json::value::RawValue>>,
) -> ApiResult<Value> {
    let body = object_input(&body).ok_or_else(account::invalid)?;
    Ok(Json(account::register_alias(&state, &access, body).await?))
}

async fn deletion_impact(
    State(state): State<AppState>,
    access: WorkspaceAccess,
    body: axum::body::Body,
) -> ApiResult<Value> {
    Ok(Json(
        catalog::entry_deletion::apply(&state, &access, body, false).await?,
    ))
}

async fn delete_entries(
    State(state): State<AppState>,
    access: WorkspaceAccess,
    body: axum::body::Body,
) -> ApiResult<Value> {
    Ok(Json(
        catalog::entry_deletion::apply(&state, &access, body, true).await?,
    ))
}

async fn legacy_put_projection_category(
    State(state): State<AppState>,
    access: WorkspaceAccess,
    Path(projection_id): Path<String>,
    body: axum::body::Body,
) -> ApiResult<Value> {
    Ok(Json(
        catalog::classification::apply(&state, &access, Some(projection_id), body).await?,
    ))
}

async fn legacy_put_projection_categories(
    State(state): State<AppState>,
    access: WorkspaceAccess,
    body: axum::body::Body,
) -> ApiResult<Value> {
    Ok(Json(
        catalog::classification::apply(&state, &access, None, body).await?,
    ))
}

async fn set_member_role(
    State(state): State<AppState>,
    admin: AdminWorkspace,
    Path(user_id): Path<String>,
    Json(body): Json<Box<serde_json::value::RawValue>>,
) -> ApiResult<ft_contracts::auth::UpdatedMember> {
    let request = object_input(&body).ok_or_else(|| {
        FtError::bad_request("payload_invalid").with_details(json!({"field": "role"}))
    })?;
    Ok(Json(
        members::set_member_role(&state, &admin, &user_id, request).await?,
    ))
}

async fn delete_member(
    State(state): State<AppState>,
    admin: AdminWorkspace,
    Path(user_id): Path<String>,
) -> ApiResult<ft_contracts::auth::RemovedMember> {
    Ok(Json(
        members::remove_member(&state, &admin, &user_id).await?,
    ))
}

// ---- 投资导入、同步与融资扫描 ----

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

async fn legacy_portfolio_refresh(
    State(state): State<AppState>,
    WorkspaceAccess { workspace, .. }: WorkspaceAccess,
) -> ApiResult<Value> {
    let mut payload = legacy::investment_portfolio(&state, &workspace).await?;
    if let Some(object) = payload.as_object_mut() {
        object.insert(
            "refreshed_at".to_string(),
            json!(ft_core::time::LedgerTime::now().wire_text()),
        );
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
    Ok(Json(
        legacy_write::operations_sync(&state, &access, &body, &key).await?,
    ))
}

async fn legacy_funding_scan(
    State(state): State<AppState>,
    WorkspaceAccess {
        workspace,
        user_id: actor,
        ..
    }: WorkspaceAccess,
    headers: HeaderMap,
    Json(body): Json<Value>,
) -> ApiResult<Value> {
    let key = idempotency_key(&headers)?;
    Ok(Json(
        legacy_write::funding_scan(&state, &workspace, &actor, &body, &key).await?,
    ))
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
    let decision = body
        .get("decision")
        .and_then(Value::as_str)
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
    Ok(Json(
        invest::read::evidence(&state, &access, &event_id).await?,
    ))
}

fn router(state: AppState) -> Router {
    ft_contracts::identity_routes!(crate)
        .merge(ft_contracts::investment_routes!(crate))
        .merge(ft_contracts::cash_ledger_routes!(crate))
        .route("/api/v1/cash-ledger/evidence", post(cash_evidence))
        .route("/healthz", get(healthz))
        .route("/readyz", get(readyz))
        .route(
            "/api/v1/auth/workspaces/{workspace_id}/members",
            get(list_members_record).post(add_member),
        )
        .route(
            "/api/v1/auth/workspaces/{workspace_id}/members/{user_id}",
            delete(remove_member),
        )
        .route(
            "/api/v1/auth/workspaces/{workspace_id}/invitations",
            post(create_invitation),
        )
        .route("/api/v1/accounts", post(create_account))
        .route(
            "/api/v1/accounts/{account_id}",
            patch(update_investment_account),
        )
        .route("/api/v1/cash-categories", post(create_category))
        .route(
            "/api/v1/cash-categories/{category_id}",
            patch(update_category).delete(legacy_delete_category),
        )
        .route("/api/v1/cash-records", post(create_investment_cash_record))
        .route(
            "/api/v1/cash-mutations/receipts/{receipt_id}",
            get(receipt_by_id),
        )
        .route(
            "/api/v1/cash-mutations/receipts/{receipt_id}/rows",
            get(receipt_rows),
        )
        .route(
            "/api/v1/cash-mutations/receipts/{receipt_id}/relations",
            get(receipt_relations),
        )
        .route(
            "/api/v1/cash-import/files",
            post(upload_import_file).layer(axum::extract::DefaultBodyLimit::disable()),
        )
        .route("/api/v1/cash-import/batches", post(create_batch))
        .route("/api/v1/cash-import/batches/{batch_id}", get(get_batch))
        .route(
            "/api/v1/cash-import/batches/{batch_id}/files",
            post(upload_file),
        )
        .route(
            "/api/v1/cash-import/batches/{batch_id}/sources",
            get(import_sources),
        )
        .route(
            "/api/v1/cash-import/batches/{batch_id}/mapping",
            get(import_mapping),
        )
        .route("/api/v1/cash-import/preview-jobs", post(poll_preview))
        .route(
            "/api/v1/cash-import/batches/{batch_id}/preview",
            post(import_preview),
        )
        .route(
            "/api/v1/cash-import/batches/{batch_id}/processing",
            get(import_processing),
        )
        .route(
            "/api/v1/cash-import/batches/{batch_id}/review",
            get(import_review),
        )
        .route(
            "/api/v1/cash-import/batches/{batch_id}/confirm",
            post(import_confirm),
        )
        .route("/api/v1/diagnostics/routes", get(diagnostics_routes))
        .route("/api/v1/investment-events", post(create_investment_event))
        .route(
            "/api/v1/investment-events/{event_id}",
            patch(update_investment_event),
        )
        .route(
            "/api/v1/sync-cursors",
            get(list_sync_cursors).put(put_sync_cursor),
        )
        .route(
            "/api/v1/investment-funding-relations",
            get(list_funding_relations).post(create_funding_relation),
        )
        .route(
            "/api/v1/investment-funding-relations/{relation_id}/decision",
            post(decide_funding_relation),
        )
        .route("/api/v1/portfolio/summary", get(portfolio_summary))
        .route("/api/v1/admin/system-settings", get(admin::settings))
        .route(
            "/api/v1/admin/system-settings/{key}",
            axum::routing::put(admin::update),
        )
        .route("/api/v1/admin/assistant/test", post(admin::probe))
        .route("/api/v1/admin/assistant/models", get(admin::models))
        .route(
            "/api/v1/ledger-assistant/inference",
            get(assistant_policy).post(assistant_inference),
        )
        .route("/api/v1/ledger/pages", get(ledger_pages))
        .route("/api/v1/accounts", get(list_accounts))
        .route(
            "/api/v1/cash-records/{transaction_id}/association-targets",
            get(legacy_association_targets),
        )
        .route("/api/v1/cash-categories", get(legacy_cash_categories))
        .route(
            "/api/v1/cash-categories/{category_id}/deletion-impact",
            get(legacy_category_impact),
        )
        .route("/api/v1/investment-events", get(legacy_investment_events))
        .route(
            "/api/v1/investment-portfolio",
            get(legacy_investment_portfolio),
        )
        .route(
            "/api/v1/investment-portfolio/stream",
            get(legacy_investment_portfolio_stream),
        )
        .route(
            "/api/v1/funding-relations/pending",
            get(legacy_pending_funding),
        )
        .route("/api/v1/cash-mutations/plans/{plan_id}", get(cash_plan))
        .route(
            "/api/v1/cash-mutations/plans/{plan_id}/items",
            get(cash_plan_items),
        )
        .route(
            "/api/v1/cash-mutations/plans/{plan_id}/items/{preview_item_id}",
            get(cash_plan_item),
        )
        .route(
            "/api/v1/cash-mutations/edit-contexts/{edit_context_id}/plan",
            get(cash_edit_context_plan),
        )
        .route(
            "/api/v1/cash-mutations/receipts/by-key",
            get(receipt_by_key),
        )
        .route("/openapi.json", get(openapi_document))
        .route(
            "/api/v1/accounts/by-id/{account_id}",
            get(get_account).patch(patch_account).delete(delete_account),
        )
        .route(
            "/api/v1/cash-categories/{category_id}/reorder",
            post(legacy_reorder_category),
        )
        .route(
            "/api/v1/cash-records/{transaction_id}/draft",
            patch(save_cash_draft),
        )
        .route("/api/v1/cash-records/commands", post(manual_cash_command))
        .route("/api/v1/cashflow/transfer/commands", post(transfer_command))
        .route("/api/v1/cash-mutations/plans", post(cash_create_plan))
        .route(
            "/api/v1/cash-mutations/plans/{plan_id}/commit",
            post(cash_commit_plan),
        )
        .route("/api/v1/cash-mutations/resolve", post(cash_resolve))
        .route("/api/v1/relations/aliases", post(put_account_alias))
        .route(
            "/api/v1/cash-projections/delete-impact",
            post(deletion_impact),
        )
        .route("/api/v1/cash-projections", delete(delete_entries))
        .route(
            "/api/v1/cash-projections/categories",
            put(legacy_put_projection_categories),
        )
        .route(
            "/api/v1/cash-projections/{projection_id}/category",
            put(legacy_put_projection_category),
        )
        .route("/api/v1/cash-import/xls/parse", post(parse_workbook))
        .route("/api/v1/cash-import/pdf/parse", post(parse_pdf))
        .route(
            "/api/v1/cash-import/accounts/currency-requirements",
            post(ensure_account_currencies),
        )
        .route("/api/v1/investment-import", post(legacy_investment_import))
        .route(
            "/api/v1/investment-portfolio/refresh",
            post(legacy_portfolio_refresh),
        )
        .route("/api/v1/operations/sync", post(legacy_operations_sync))
        .route("/api/v1/funding-relations/scan", post(legacy_funding_scan))
        .route(
            "/api/v1/funding-relations/{relation_id}",
            post(legacy_funding_decide),
        )
        .route(
            "/api/v1/funding-relations/{relation_id}/",
            post(legacy_funding_decide),
        )
        .fallback(not_migrated)
        .layer(axum::middleware::from_fn(diagnostics::recover))
        .layer(cors(&state.config.web_origins))
        .layer(axum::middleware::from_fn_with_state(
            diagnostics::Diagnostics::from_env(),
            diagnostics::observe,
        ))
        .with_state(state)
}

async fn run() -> FtResult<()> {
    let config = Config::from_env()?;
    worker::probe().await?;
    let db = Db::connect(&config.database_url).await?;
    ft_store::migrate::migrate(&db, config.postgres_startup).await?;
    let state = AppState {
        db,
        previews: Default::default(),
        config: Arc::new(config.clone()),
        staging: import::Staging::new(&config),
        drafts: Default::default(),
    };
    let _draft_cleanup = state.drafts.start_cleanup(config.sweep_interval);
    let _cleanup = state
        .staging
        .start_cleanup(config.sweep_interval, config.sweep_page_size);
    let app = router(state);
    let listener = tokio::net::TcpListener::bind(config.bind)
        .await
        .map_err(|_| FtError::new(500, "config_invalid_bind"))?;
    tracing::info!(bind = %config.bind, "ft-server 启动");
    axum::serve(listener, app)
        .await
        .map_err(|_| FtError::internal("server_stopped"))?;
    Ok(())
}

fn main() {
    if std::env::args_os().nth(1).as_deref() == Some(std::ffi::OsStr::new("worker")) {
        if worker::child().is_err() {
            std::process::exit(1);
        }
        return;
    }
    start_server()
}

#[tokio::main]
async fn start_server() {
    diagnostics::install_panic_hook();
    tracing_subscriber::fmt()
        .with_ansi(false)
        .with_env_filter(
            tracing_subscriber::EnvFilter::try_from_default_env()
                .unwrap_or_else(|_| "ft_server=info".into()),
        )
        .init();
    if let Err(error) = run().await {
        tracing::error!(code = error.code, status = error.status, "启动失败");
        std::process::exit(1);
    }
}
