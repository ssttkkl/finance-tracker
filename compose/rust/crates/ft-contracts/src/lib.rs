//! 线上契约：只放 serde DTO 与分页语义，不含业务规则。
//!
//! 字段统一 `snake_case`（D13 允许与旧 Kotlin 契约不同，偏离记录在 `design.md` §5.1）。

pub mod auth;
pub mod error;
pub mod ledger;
pub mod page;
pub mod workspace;

pub use error::WireError;
pub use page::{Page, PageCursor, Section};

/// 生成预览前先选择账户。没有可靠匹配时须显式指定。
#[derive(Debug, serde::Serialize, serde::Deserialize)]
#[serde(deny_unknown_fields)]
pub struct ImportPreview {
    pub account_id: Option<i64>,
}

#[derive(Debug, serde::Serialize, serde::Deserialize)]
pub struct ImportPage {
    pub batch_id: String,
    pub account_id: i64,
    pub total: usize,
    pub items: Vec<serde_json::Value>,
    pub next: Option<usize>,
}

/// 确认只使用路径中的预览 ID，拒绝覆盖账户或版本。
#[derive(Debug, serde::Serialize, serde::Deserialize)]
#[serde(deny_unknown_fields)]
pub struct ImportConfirm {}
