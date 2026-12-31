//! 身份派生：由规范化行推出稳定身份（`provider-v1:` 前缀 + 有序摘要）。

use sha2::{Digest, Sha256};

use crate::ParsedRow;

pub const PROVIDER_PREFIX: &str = "provider-v1:";

/// 没有可靠账户和编号时，只能识别同一文件的同一行。
pub fn file_occurrence(source: &str, digest: &str, line: usize) -> String {
    let mut hasher = Sha256::new();
    hasher.update(b"file-occurrence-v1\0");
    hasher.update(source.as_bytes());
    hasher.update([0]);
    hasher.update(digest.as_bytes());
    hasher.update([0]);
    hasher.update((line as u64).to_be_bytes());
    format!("{PROVIDER_PREFIX}{:x}", hasher.finalize())
}

/// 有来源方编号时按编号派生。已识别本方账户的无编号流水沿用该账户内的内容摘要。
///
/// 订单号才是来源方给一笔交易的稳定标识：同一笔交易的对方名/备注在两次导出之间可能被改
/// （微信把「Zelophre」改成「美团 林智帆 (Zelophre)」），用内容摘要会把同一笔导入成两笔。
pub fn derive(source_type: &str, row: &ParsedRow) -> String {
    let mut hasher = Sha256::new();
    hasher.update(source_type.as_bytes());
    hasher.update([0u8]);
    let provider_id = valid_provider_id(&row.provider_id);
    if provider_id.is_none() {
        // 无编号银行流水的内容分组用于统计同文件内的出现次数。余额可以区分部分同秒同额的流水。
        if row.currency != "CNY" {
            hasher.update(row.currency.as_bytes());
            hasher.update([0u8]);
        }
        for part in [
            row.occurred_at.as_str(),
            row.amount.as_str(),
            row.counterparty.as_str(),
            row.note.as_str(),
            row.balance.as_str(),
        ] {
            hasher.update(part.as_bytes());
            hasher.update([0u8]);
        }
    } else {
        hasher.update(provider_id.unwrap_or_default().as_bytes());
    }
    format!("{PROVIDER_PREFIX}{:x}", hasher.finalize())
}

/// 相同内容在同一份无编号账单中可以真实出现多次。首次出现沿用原标识。
pub fn occurrence(first: String, ordinal: usize) -> String {
    if ordinal == 0 {
        return first;
    }
    let mut hasher = Sha256::new();
    hasher.update(b"bank-occurrence-v1\0");
    hasher.update(first.as_bytes());
    hasher.update((ordinal as u64).to_be_bytes());
    format!("{PROVIDER_PREFIX}{:x}", hasher.finalize())
}

/// 订单号有效性：导出里的占位符（`/`、`-`、`--`）和空串都不能当身份。
pub fn valid_provider_id(raw: &str) -> Option<&str> {
    let text = raw.trim();
    if text.is_empty() || text == "/" || text == "-" || text == "--" || text.chars().count() > 512 {
        return None;
    }
    Some(text)
}

#[cfg(test)]
mod tests {
    use super::*;

    fn row(note: &str) -> ParsedRow {
        ParsedRow {
            issue: None,
            counterparty_account: String::new(),
            counterparty_account_attrs: Vec::new(),
            original: Default::default(),
            line: 2,
            occurred_at: "2023-06-12 08:00:00".to_string(),
            amount: "28".to_string(),
            currency: "CNY".to_string(),
            counterparty: "星巴克".to_string(),
            note: note.to_string(),
            record_type: "商户消费".to_string(),
            record_subtype: String::new(),
            category: String::new(),
            provider_id: String::new(),
            direction: String::new(),
            status: String::new(),
            card: None,
            payment_method: String::new(),
            exact_second: false,
            balance: String::new(),
        }
    }

    #[test]
    fn local_occurrences_are_scoped_to_source_file_and_position() {
        let key = file_occurrence("ccb_debit", "a", 4);
        assert_eq!(key, file_occurrence("ccb_debit", "a", 4));
        assert_ne!(key, file_occurrence("ccb_debit", "a", 5));
        assert_ne!(key, file_occurrence("ccb_debit", "b", 4));
        assert_ne!(key, file_occurrence("icbc_credit", "a", 4));
        assert_eq!(key.strip_prefix(PROVIDER_PREFIX).unwrap().len(), 64);
    }

    #[test]
    fn identity_is_stable_and_sensitive() {
        let a = derive("wechat", &row("咖啡"));
        assert_eq!(a, derive("wechat", &row("咖啡")));
        assert_ne!(a, derive("wechat", &row("奶茶")));
        assert_ne!(a, derive("alipay", &row("咖啡")));
        assert!(a.starts_with(PROVIDER_PREFIX));
        assert_eq!(a.len(), PROVIDER_PREFIX.len() + 64);
    }

    #[test]
    fn provider_id_wins_over_content() {
        let mut first = row("咖啡");
        first.provider_id = "100004950126061200055211597696214214".to_string();
        // 同一笔交易在另一次导出里对方名与备注被改写
        let mut second = first.clone();
        second.counterparty = "美团 林智帆 (星巴克)".to_string();
        second.note = "奶茶".to_string();
        assert_eq!(derive("wechat", &first), derive("wechat", &second));

        let mut other = first.clone();
        other.provider_id = "100004950126061200055211597696214215".to_string();
        assert_ne!(derive("wechat", &first), derive("wechat", &other));
        // 来源仍然参与摘要：同号不同来源不能撞
        assert_ne!(derive("wechat", &first), derive("alipay", &first));
    }
}
