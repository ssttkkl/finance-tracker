//! 账本助手：现有能力面是「上下文策略 + 推理代理」。
//!
//! 服务端没有配置推理后端时，与 Kotlin 侧行为一致：GET 策略与 POST 推理都返回 503
//! `assistant_unavailable`，而不是静默 404 或伪造回答。

use ft_core::error::{FtError, FtResult};
use serde_json::{json, Value};

use crate::state::AppState;

pub const SKILL_CAPABILITY: &str = "ledger-assistant-v3";

fn enabled(state: &AppState) -> bool {
    state.config.assistant_base_url.is_some()
}

/// 上下文策略：客户端据此决定这次对话带哪些事实包。
pub async fn context_policy(state: &AppState) -> FtResult<Value> {
    if !enabled(state) {
        return Err(FtError::new(503, "assistant_unavailable"));
    }
    Ok(json!({
        "skill_capability": SKILL_CAPABILITY,
        "max_context_bytes": state.config.assistant_max_context_bytes,
        "tools": [
            "ledger_version",
            "ledger_pages",
            "portfolio_summary",
        ],
    }))
}

pub async fn inference(state: &AppState) -> FtResult<Value> {
    if !enabled(state) {
        return Err(FtError::new(503, "assistant_unavailable"));
    }
    // 推理后端只在部署侧配置；本仓库不带模型客户端，调用方拿到明确状态而不是挂起。
    Err(FtError::new(503, "assistant_unavailable"))
}
