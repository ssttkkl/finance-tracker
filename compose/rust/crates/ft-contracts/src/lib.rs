//! 线上契约：只放 serde DTO 与分页语义，不含业务规则。
//!
//! 字段统一 `snake_case`（D13 允许与旧 Kotlin 契约不同，偏离记录在 `design.md` §5.1）。

#[derive(serde::Serialize, serde::Deserialize)]
#[serde(deny_unknown_fields)]
pub struct PreviewJob {
    pub job_id: String,
}

pub mod auth;
pub mod cash_evidence;
pub mod cash_ledger {
    use crate::auth::Operation;
    include!(concat!(env!("OUT_DIR"), "/cash_ledger.rs"));
}
pub mod investment {
    pub const ACCOUNT_TYPES: &[&str] = &["investment", "security", "crypto"];

    #[derive(serde::Serialize, serde::Deserialize)]
    #[serde(deny_unknown_fields)]
    pub struct CreateInvestmentAccount {
        pub name: String,
        pub account_type: String,
        #[serde(default)]
        pub currencies: Vec<String>,
    }

    use crate::{auth::Operation, cash_ledger::AccountReference};
    include!(concat!(env!("OUT_DIR"), "/investment.rs"));
}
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
    #[serde(default)]
    pub reselect: bool,
    pub account_id: Option<i64>,
    #[serde(default)]
    pub mappings: Vec<(String, i64)>,
}

#[derive(Debug, serde::Serialize, serde::Deserialize)]
pub struct ImportSource {
    pub r#ref: String,
    pub name: String,
    pub count: usize,
    pub suggested_account_id: Option<i64>,
}

#[derive(Debug, serde::Serialize, serde::Deserialize)]
pub struct ImportPreparation {
    pub preparation_id: String,
    pub sources: Vec<ImportSource>,
}

#[derive(Debug, serde::Serialize, serde::Deserialize)]
pub struct ImportPage {
    pub batch_id: String,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub account_id: Option<i64>,
    #[serde(default, skip_serializing_if = "std::collections::BTreeMap::is_empty")]
    pub mappings: std::collections::BTreeMap<String, i64>,
    pub total: usize,
    pub items: Vec<serde_json::Value>,
    pub next: Option<usize>,
}

/// 确认只使用路径中的预览 ID，拒绝覆盖账户或版本。
#[derive(Debug, serde::Serialize, serde::Deserialize)]
#[serde(deny_unknown_fields)]
pub struct ImportConfirm {}
