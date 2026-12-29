//! 模型只返回对话内容和工具请求。工具执行与记账授权由当前设备处理。
mod context;
mod protocols;
mod provider;
pub(crate) use provider::self_check;
mod request;
mod settings;
#[cfg(test)]
mod tests;
mod tools;

use crate::{
    workspace_access::{ReadWorkspace, WorkspaceAccess},
    ApiError, AppState,
};
use axum::{
    body::to_bytes,
    extract::{FromRequestParts, Request, State},
    response::{IntoResponse, Response},
    Json,
};
use ft_core::error::{FtError, FtResult};
use serde_json::{json, Value};
pub(crate) use settings::address;
use settings::Protocol;
pub use settings::{Assistant, Runtime};
use std::sync::Arc;

pub const ROUND_HEADER: &str = "x-ft-assistant-round";
const LIMIT: usize = 512 * 1024;

fn unavailable() -> FtError {
    FtError::new(503, "assistant_unavailable")
}
fn invalid() -> FtError {
    FtError::bad_request("assistant_context_invalid")
}

async fn authorize(
    state: &AppState,
    request: Request,
) -> Result<(Arc<Assistant>, WorkspaceAccess, Request), ApiError> {
    crate::principal(state, request.headers()).await?;
    let service = Assistant::current(state).await?;
    let (mut parts, body) = request.into_parts();
    let ReadWorkspace(access) = ReadWorkspace::from_request_parts(&mut parts, state).await?;
    Ok((service, access, Request::from_parts(parts, body)))
}

pub async fn assistant_policy(
    State(state): State<AppState>,
    request: Request,
) -> Result<Json<Value>, ApiError> {
    let (service, _, _) = authorize(&state, request).await?;
    Ok(Json(service.policy.clone()))
}

pub async fn assistant_inference(
    State(state): State<AppState>,
    request: Request,
) -> Result<Response, ApiError> {
    let (service, access, request) = authorize(&state, request).await?;
    let stream = request
        .headers()
        .get("accept")
        .and_then(|v| v.to_str().ok())
        .is_some_and(|v| v.contains("text/event-stream"));
    let bytes = to_bytes(request.into_body(), LIMIT)
        .await
        .map_err(|_| FtError::new(413, "assistant_context_too_large"))?;
    let input = request::prepare(
        &service,
        serde_json::from_slice(&bytes).map_err(|_| invalid())?,
        &access.user_id,
        &access.workspace,
    )?;
    let token = input.token.clone();
    access.recheck_read(&state).await?;
    let mut response = if stream && !input.compact {
        provider::stream(state, access, service, input)
    } else {
        let result = provider::complete(&service, &input).await?;
        access.recheck_read(&state).await?;
        Json(result).into_response()
    };
    if let Some(token) = token {
        response
            .headers_mut()
            .insert(ROUND_HEADER, token.parse().map_err(|_| unavailable())?);
    }
    response.headers_mut().insert(
        "cache-control",
        axum::http::HeaderValue::from_static("no-store"),
    );
    Ok(response)
}
