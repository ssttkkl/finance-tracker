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
mod cash_input;
pub mod cash_ledger {
    use crate::auth::Operation;
    pub use crate::cash_input::command_object;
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

#[derive(Debug, Clone, Copy, PartialEq, Eq, serde::Serialize, serde::Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum ImportRelationAction {
    Accept,
    Defer,
    Ignore,
}

impl std::str::FromStr for ImportRelationAction {
    type Err = &'static str;

    fn from_str(action: &str) -> Result<Self, Self::Err> {
        match action {
            "accept" => Ok(Self::Accept),
            "defer" => Ok(Self::Defer),
            "ignore" => Ok(Self::Ignore),
            _ => Err("invalid relation action"),
        }
    }
}

#[derive(Debug, Clone, serde::Serialize)]
pub struct ImportRelationChoice {
    pub suggestion_id: String,
    pub action: ImportRelationAction,
}

// serde 默认还会接受按字段顺序排列的数组，写入决定只允许具名字段和字符串动作。
impl<'de> serde::Deserialize<'de> for ImportRelationChoice {
    fn deserialize<D: serde::Deserializer<'de>>(input: D) -> Result<Self, D::Error> {
        use serde::de::{value::MapAccessDeserializer, Deserialize, Error, MapAccess, Visitor};

        #[derive(serde::Deserialize)]
        #[serde(deny_unknown_fields)]
        struct Fields {
            suggestion_id: String,
            action: String,
        }

        struct Choice;
        impl<'de> Visitor<'de> for Choice {
            type Value = ImportRelationChoice;

            fn expecting(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
                f.write_str("an object with suggestion_id and action")
            }

            fn visit_map<M: MapAccess<'de>>(self, map: M) -> Result<Self::Value, M::Error> {
                let fields = Fields::deserialize(MapAccessDeserializer::new(map))?;
                Ok(ImportRelationChoice {
                    suggestion_id: fields.suggestion_id,
                    action: fields.action.parse().map_err(M::Error::custom)?,
                })
            }
        }
        input.deserialize_map(Choice)
    }
}

/// 生成预览时可按来源选择账户。未选且没有可靠建议时保留草稿。
#[derive(Debug, serde::Serialize, serde::Deserialize)]
#[serde(deny_unknown_fields)]
pub struct ImportPreview {
    #[serde(default)]
    pub reselect: bool,
    pub account_id: Option<i64>,
    #[serde(default)]
    pub mappings: Vec<(String, i64)>,
    #[serde(default)]
    pub relation_choices: Vec<ImportRelationChoice>,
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

/// 批次确认、同键重试和查回收据使用同一组业务字段。
#[derive(serde::Serialize, serde::Deserialize)]
#[serde(deny_unknown_fields)]
pub struct ImportReceipt {
    pub receipt_id: String,
    pub batch_id: String,
    pub inserted: i32,
    pub updated: i32,
    pub drafts: i32,
    pub ledger_seq: i64,
}

impl ImportReceipt {
    pub fn decode(value: &serde_json::Value, batch: &str) -> Option<Self> {
        use serde::Deserialize;
        value.as_object()?;
        let receipt = Self::deserialize(value).ok()?;
        (receipt.batch_id == batch
            && (0..=receipt.inserted).contains(&receipt.drafts)
            && receipt.updated >= 0
            && (receipt.ledger_seq > 0
                || (receipt.ledger_seq == 0 && receipt.inserted == 0 && receipt.updated == 0)))
            .then_some(receipt)
    }
}

#[cfg(test)]
mod tests {
    use super::ImportReceipt;
    use serde_json::json;

    #[test]
    fn version_zero_is_only_valid_for_receipts_without_writes() {
        let mut value = json!({"receipt_id":"r", "batch_id":"b", "ledger_seq":0,
            "inserted":0, "updated":0, "drafts":0});
        assert!(ImportReceipt::decode(&value, "b").is_some());
        for field in ["inserted", "updated", "drafts"] {
            value[field] = json!(1);
            assert!(ImportReceipt::decode(&value, "b").is_none());
            value[field] = json!(0);
        }
        value["ledger_seq"] = json!(-1);
        assert!(ImportReceipt::decode(&value, "b").is_none());
    }
}
