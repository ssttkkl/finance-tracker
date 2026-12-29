//! 分页：游标不透明；页有字节与条数双上限。

use base64::{engine::general_purpose::URL_SAFE_NO_PAD, Engine};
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

/// 游标：工作区 + `ledger_seq` + 分区 + 上一页最后一行 id，Base64URL 无填充。
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct PageCursor {
    pub workspace_id: String,
    pub ledger_seq: i64,
    pub section: String,
    pub after_id: String,
}

impl PageCursor {
    pub fn encode(&self) -> String {
        URL_SAFE_NO_PAD.encode(format!(
            "{}:{}:{}:{}",
            self.workspace_id, self.ledger_seq, self.section, self.after_id
        ))
    }

    pub fn decode(value: &str) -> Option<Self> {
        let decoded = URL_SAFE_NO_PAD.decode(value).ok()?;
        let mut parts = std::str::from_utf8(&decoded).ok()?.splitn(4, ':');
        let workspace_id = parts.next()?.to_string();
        let ledger_seq = parts.next()?.parse().ok()?;
        let section = parts.next()?.to_string();
        let after_id = parts.next()?.to_string();
        (!after_id.is_empty()).then_some(PageCursor {
            workspace_id,
            ledger_seq,
            section,
            after_id,
        })
    }
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct Page<T> {
    pub section: String,
    pub ledger_seq: i64,
    pub items: Vec<T>,
    pub next: Option<String>,
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn cursor_is_url_safe_and_preserves_text_ids() {
        let cursor = PageCursor {
            workspace_id: "home".into(),
            ledger_seq: 5,
            section: "cash_entries".into(),
            after_id: "cash-entry:a:b".into(),
        };
        let token = cursor.encode();
        assert!(token
            .bytes()
            .all(|b| b.is_ascii_alphanumeric() || matches!(b, b'-' | b'_')));
        assert_eq!(PageCursor::decode(&token), Some(cursor));
        assert_eq!(PageCursor::decode("5:accounts:7"), None);
    }
}
