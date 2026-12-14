//! 账本读取 DTO：版本与分页行。

use serde::{Deserialize, Serialize};
use serde_json::Value;

#[derive(Debug, Clone, Serialize)]
pub struct LedgerVersion {
    pub ledger_seq: i64,
    pub rules_version: i32,
}

/// 分页行：按分区原样携带字段（键序稳定），由后续按分区收紧为具体结构。
pub type PageRow = Value;

#[derive(Debug, Clone, Deserialize)]
pub struct PageQuery {
    pub section: String,
    pub ledger_seq: Option<i64>,
    pub cursor: Option<String>,
    pub limit: Option<usize>,
}
