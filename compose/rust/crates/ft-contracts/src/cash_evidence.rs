//! 单笔收支的展示依据。仅包含该收支及其关联端点，原始账单另按流水读取。
use crate::cash_ledger::{CashCategoryPathItem, CashProjection};
use serde::{Deserialize, Serialize};

#[derive(Serialize, Deserialize)]
pub struct Evidence {
    pub projection_version: i64,
    pub projection: CashProjection,
    pub root_record: Member,
    pub members: Vec<Member>,
    pub accepted_relations: Vec<Relation>,
    pub inactive_relation_hints: Vec<Relation>,
    pub refund_timeline: Vec<Refund>,
    pub funding_relation: Option<Funding>,
}

#[derive(Clone, Serialize, Deserialize)]
pub struct Account {
    pub id: i64,
    pub name: String,
    pub r#type: String,
    pub active: bool,
}

#[derive(Clone, Serialize, Deserialize)]
pub struct Category {
    pub id: String,
    pub name: String,
    pub path: Vec<CashCategoryPathItem>,
}

#[derive(Clone, Serialize, Deserialize)]
pub struct Record {
    pub id: String,
    pub occurred_at: Option<String>,
    pub account: Option<Account>,
    pub account_name: String,
    pub account_id: Option<i64>,
    pub account_type: Option<String>,
    pub counterparty: String,
    pub category: Option<Category>,
    pub note: String,
    pub amount: Option<String>,
    pub currency: Option<String>,
    pub source_type: Option<String>,
    pub counterparty_account: String,
    pub record_type: Option<String>,
    pub record_subtype: Option<String>,
    pub state: String,
    pub row_revision: i64,
}

#[derive(Clone, Serialize, Deserialize)]
pub struct Part {
    pub id: String,
    pub amount: Option<String>,
    pub currency: Option<String>,
    pub account_id: Option<i64>,
    pub ordinal: i64,
    pub label: String,
}

#[derive(Clone, Serialize, Deserialize)]
pub struct Component {
    #[serde(flatten)]
    pub part: Part,
    pub cash_transaction_id: String,
    pub account: Option<Account>,
    pub account_name: String,
    pub account_type: Option<String>,
}

#[derive(Clone, Serialize, Deserialize)]
pub struct Member {
    #[serde(flatten)]
    pub record: Record,
    pub cash_granularity: String,
    pub components: Vec<Component>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub roles: Option<Vec<String>>,
}

#[derive(Serialize, Deserialize)]
pub struct Endpoint {
    #[serde(flatten)]
    pub record: Record,
    pub component_id: String,
    pub component: Part,
}

#[derive(Serialize, Deserialize)]
pub struct Relation {
    pub id: String,
    pub kind: String,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub rule_id: Option<String>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub status: Option<String>,
    pub primary_fact_id: Option<String>,
    pub primary_component_id: Option<String>,
    pub secondary_fact_id: Option<String>,
    pub secondary_component_id: Option<String>,
    pub applied_amount: String,
    pub primary_record: Option<Endpoint>,
    pub secondary_record: Option<Endpoint>,
}

#[derive(Serialize, Deserialize)]
pub struct Refund {
    pub record_id: String,
    pub occurred_at: Option<String>,
    pub amount: Option<String>,
    pub currency: Option<String>,
    pub source_type: Option<String>,
}

#[derive(Serialize, Deserialize)]
pub struct Funding {
    pub id: String,
    pub investment_event_id: String,
    pub direction: String,
    pub status: String,
    pub rule_id: String,
    pub evidence: FundingEvidence,
}

#[derive(Serialize, Deserialize, Default)]
pub struct FundingEvidence {
    #[serde(skip_serializing_if = "Option::is_none")]
    pub business_day_window: Option<i64>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub candidate_count: Option<i64>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub cash_record_type: Option<String>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub match_keys: Option<Vec<String>>,
}
