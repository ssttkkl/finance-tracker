//! 实例配置独立于工作区。读写均从本次请求的会话取得权限。
mod store;
use crate::{assistant, ApiError, ApiResult, AppState, RequestJson};
use axum::{
    extract::{FromRequestParts, Path, Query, State},
    http::request::Parts,
    Json,
};
use ft_core::{FtError, FtResult};
use serde::Deserialize;
use serde_json::{json, Value};
use std::collections::HashMap;

pub(crate) struct Operator {
    user: String,
    digest: String,
}
impl Operator {
    pub(crate) async fn recheck(&self, state: &AppState) -> FtResult<()> {
        store::recheck(&state.db, self).await
    }
}
impl FromRequestParts<AppState> for Operator {
    type Rejection = ApiError;
    async fn from_request_parts(parts: &mut Parts, state: &AppState) -> Result<Self, ApiError> {
        let (token, user) = crate::principal(state, &parts.headers).await?;
        if !state.config.is_admin(&user.user_id) {
            return Err(FtError::forbidden("access_denied").into());
        }
        Ok(Self {
            user: user.user_id,
            digest: crate::auth::token_digest(&token),
        })
    }
}

const SETTINGS: [(&str, &str); 9] = [
    ("assistant.protocol", "enum"),
    ("assistant.address", "text"),
    ("assistant.address_full", "boolean"),
    ("assistant.model", "text"),
    ("assistant.api_key", "secret"),
    ("assistant.context_window_tokens", "integer"),
    ("assistant.max_output_tokens", "integer"),
    ("assistant.context_headroom_tokens", "integer"),
    ("assistant.round_signing_key", "secret"),
];
fn invalid() -> FtError {
    FtError::bad_request("system_setting_value_invalid")
}
fn kind(key: &str) -> FtResult<&'static str> {
    SETTINGS
        .iter()
        .find(|(k, _)| *k == key)
        .map(|(_, t)| *t)
        .ok_or_else(|| FtError::bad_request("system_setting_unknown"))
}

#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
struct Change {
    value: Option<String>,
    secret: Option<String>,
    secret_action: Option<String>,
    expected_revision: i64,
}

#[derive(Default)]
pub(crate) struct Values(HashMap<String, store::Row>);
impl Values {
    pub(crate) fn text(&self, key: &str) -> Option<&str> {
        self.0
            .get(key)
            .and_then(|r| r.value.as_deref())
            .or(match key {
                "assistant.protocol" => Some("openai"),
                "assistant.address_full" => Some("false"),
                _ => None,
            })
    }
    pub(crate) fn secret(
        &self,
        runtime: &assistant::Runtime,
        key: &str,
    ) -> FtResult<Option<String>> {
        self.0
            .get(key)
            .and_then(|r| r.cipher.as_deref())
            .map(|value| runtime.open(key, value))
            .transpose()
    }
    fn view(&self, runtime: &assistant::Runtime, key: &str, ty: &str) -> Value {
        let row = self.0.get(key);
        let configured = row.is_some_and(|r| r.cipher.is_some());
        json!({"key":key,"type":ty,"value":self.text(key),"secret_configured":configured,
            "secret_decryptable":configured && self.secret(runtime,key).is_ok(),
            "revision":row.map_or(0,|r|r.version),"updated_at_ms":row.map_or(0,|r|r.time),
            "updated_by":row.map_or("",|r|r.actor.as_str())})
    }
    fn check(&self, key: &str, value: &str) -> FtResult<()> {
        let valid = match key {
            "assistant.protocol" => matches!(value, "openai" | "anthropic" | "gemini"),
            "assistant.address" => assistant::address(value).is_ok(),
            "assistant.address_full" => matches!(value, "true" | "false"),
            "assistant.model" => {
                (1..=200).contains(&value.len())
                    && value
                        .bytes()
                        .all(|b| b.is_ascii_alphanumeric() || b"._:/-".contains(&b))
                    && !value.split('/').any(|v| matches!(v, "." | ".."))
            }
            "assistant.context_window_tokens"
            | "assistant.max_output_tokens"
            | "assistant.context_headroom_tokens" => {
                let n = value.parse::<i32>().map_err(|_| invalid())?;
                let number = |name: &str| {
                    if name == key {
                        Some(n)
                    } else {
                        self.text(name).and_then(|v| v.parse::<i32>().ok())
                    }
                };
                let window = number("assistant.context_window_tokens");
                let output = number("assistant.max_output_tokens");
                n >= 0
                    && window.is_none_or(|w| w >= 8192)
                    && output.is_none_or(|m| m > 0)
                    && !matches!((window,output),(Some(w),Some(m)) if m>=w)
            }
            _ => false,
        };
        valid.then_some(()).ok_or_else(invalid)
    }
}

impl Change {
    fn apply(
        &self,
        values: &Values,
        key: &str,
        runtime: &assistant::Runtime,
        user: &str,
    ) -> FtResult<store::Row> {
        let ty = kind(key)?;
        let current = values.0.get(key).map_or(0, |r| r.version);
        if current != self.expected_revision {
            return Err(FtError::conflict("system_setting_conflict"));
        }
        let mut row = store::Row {
            version: current.checked_add(1).ok_or_else(invalid)?,
            time: chrono::Utc::now().timestamp_millis(),
            actor: user.to_owned(),
            ..Default::default()
        };
        match (
            ty == "secret",
            self.value.as_deref(),
            self.secret.as_deref(),
            self.secret_action.as_deref(),
        ) {
            (false, Some(value), None, None) => {
                let v = value.trim();
                values.check(key, v)?;
                row.value = Some(v.to_owned())
            }
            (true, None, Some(secret), None) => {
                let secret = secret.trim();
                let allowed = if key == "assistant.api_key" {
                    1..=1024
                } else {
                    32..=256
                };
                if !allowed.contains(&secret.len()) || !secret.bytes().all(|b| b.is_ascii_graphic())
                {
                    return Err(invalid());
                }
                row.cipher = Some(runtime.seal(key, secret)?);
            }
            (true, None, None, Some("clear")) if runtime.writable() => {}
            _ => return Err(invalid()),
        }
        Ok(row)
    }
}

pub(crate) async fn snapshot(state: &AppState) -> FtResult<Values> {
    store::read(&state.db).await
}

#[derive(Deserialize)]
pub(crate) struct Filter {
    group: Option<String>,
}
pub(crate) async fn settings(
    State(state): State<AppState>,
    actor: Operator,
    Query(filter): Query<Filter>,
) -> ApiResult<Value> {
    if filter.group.is_some_and(|v| v != "assistant") {
        return Err(FtError::bad_request("system_setting_group_unknown").into());
    }
    let values = snapshot(&state).await?;
    actor.recheck(&state).await?;
    let runtime = &state.config.assistant;
    Ok(Json(
        json!({"group":"assistant","secret_writable":runtime.writable(),
        "settings":SETTINGS.map(|(key,ty)|values.view(runtime,key,ty))}),
    ))
}
pub(crate) async fn update(
    State(state): State<AppState>,
    actor: Operator,
    Path(key): Path<String>,
    body: RequestJson,
) -> ApiResult<Value> {
    let change: Change = crate::request_object(body, "system_setting_invalid")?;
    let updated = store::write(&state, &key, &change, &actor).await?;
    Ok(Json(updated.view(
        &state.config.assistant,
        &key,
        kind(&key)?,
    )))
}
pub(crate) async fn probe(State(state): State<AppState>, actor: Operator) -> ApiResult<Value> {
    Ok(Json(assistant::self_check(&state, &actor, false).await?))
}
pub(crate) async fn models(State(state): State<AppState>, actor: Operator) -> ApiResult<Value> {
    Ok(Json(assistant::self_check(&state, &actor, true).await?))
}
