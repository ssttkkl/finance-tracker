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

/// 确认导入时沿用预览返回的账本版本。
#[derive(Debug, serde::Serialize, serde::Deserialize)]
pub struct ImportConfirm {
    pub account_id: i64,
    pub ledger_seq: i64,
}
