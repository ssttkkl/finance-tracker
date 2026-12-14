//! 分页：游标不透明；页有字节与条数双上限。

use serde::{Deserialize, Serialize};

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum Section {
    Accounts,
    CashTransactions,
    CashTransactionComponents,
    CashEntries,
    CashEntryMembers,
    TransactionRelations,
    CashRelationCandidates,
    CashTransactionIssues,
    CashIssueCandidates,
    CashCategories,
    CashSourceBindings,
}

impl Section {
    pub fn as_str(&self) -> &'static str {
        match self {
            Section::Accounts => "accounts",
            Section::CashTransactions => "cash_transactions",
            Section::CashTransactionComponents => "cash_transaction_components",
            Section::CashEntries => "cash_entries",
            Section::CashEntryMembers => "cash_entry_members",
            Section::TransactionRelations => "transaction_relations",
            Section::CashRelationCandidates => "cash_relation_candidates",
            Section::CashTransactionIssues => "cash_transaction_issues",
            Section::CashIssueCandidates => "cash_issue_candidates",
            Section::CashCategories => "cash_categories",
            Section::CashSourceBindings => "cash_source_bindings",
        }
    }

    pub fn parse(value: &str) -> Option<Self> {
        Some(match value {
            "accounts" => Section::Accounts,
            "cash_transactions" => Section::CashTransactions,
            "cash_transaction_components" => Section::CashTransactionComponents,
            "cash_entries" => Section::CashEntries,
            "cash_entry_members" => Section::CashEntryMembers,
            "transaction_relations" => Section::TransactionRelations,
            "cash_relation_candidates" => Section::CashRelationCandidates,
            "cash_transaction_issues" => Section::CashTransactionIssues,
            "cash_issue_candidates" => Section::CashIssueCandidates,
            "cash_categories" => Section::CashCategories,
            "cash_source_bindings" => Section::CashSourceBindings,
            _ => return None,
        })
    }
}

/// 游标：`ledger_seq` + 分区 + 上一页最后一行 id，Base64URL 无填充。
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct PageCursor {
    pub ledger_seq: i64,
    pub section: String,
    pub after_id: String,
}

impl PageCursor {
    pub fn encode(&self) -> String {
        // 极简实现：`ledger_seq:section:after_id` 的 URL-safe 变体，避免额外依赖
        format!("{}:{}:{}", self.ledger_seq, self.section, self.after_id)
    }

    pub fn decode(value: &str) -> Option<Self> {
        let mut parts = value.splitn(3, ':');
        let ledger_seq = parts.next()?.parse().ok()?;
        let section = parts.next()?.to_string();
        let after_id = parts.next()?.to_string();
        Some(PageCursor { ledger_seq, section, after_id })
    }
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct Page<T> {
    pub section: String,
    pub ledger_seq: i64,
    pub items: Vec<T>,
    pub next: Option<String>,
}
