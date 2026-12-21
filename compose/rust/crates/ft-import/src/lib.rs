//! 导入链路的解析与规范化：只产出结构化的 `ParsedDocument`，不产出写集。

pub mod csv_source;
mod coverage;
pub use coverage::Coverage;
pub mod funding;
pub mod identity;
mod original;
pub mod effects;
pub use original::OriginalRow;
pub mod pdf_source;
pub mod record_type;
pub mod tabular;
pub mod xlsx_source;

use ft_core::money::Money;
use serde::{Deserialize, Serialize};

/// 来源类型。与既有 `source_type` 取值保持一致。
#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum SourceType {
    Alipay,
    Wechat,
    CcbDebit,
    IcbcCredit,
    IcbcDebit,
}

impl SourceType {
    pub fn as_str(&self) -> &'static str {
        match self {
            SourceType::Alipay => "alipay",
            SourceType::Wechat => "wechat",
            SourceType::CcbDebit => "ccb_debit",
            SourceType::IcbcCredit => "icbc_credit",
            SourceType::IcbcDebit => "icbc_debit",
        }
    }
}

/// 解析出的一行账单事实（尚未映射到账户，也未派生身份）。
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct ParsedRow {
    /// 只在解析和入账之间传递，不出现在预览、哈希或调试日志中。
    #[serde(skip)]
    pub original: OriginalRow,
    /// 只用于处理明细，不对缺少收支方向的普通转账推断正负号。
    #[serde(skip)]
    pub missing_transfer_direction: bool,
    pub line: usize,
    pub occurred_at: String,
    pub amount: String,
    /// 银行借记行未提供可识别的币种时留空，只能进入处理明细。
    pub currency: String,
    pub counterparty: String,
    pub note: String,
    pub record_type: String,
    /// 落库用类型（`ParsedRow.record_type` 是来源原文，这里是判定结果）。
    pub record_subtype: String,
    pub category: String,
    /// 来源方订单号（微信「交易单号」、支付宝「交易订单号」等），空表示该来源没有稳定单号。
    pub provider_id: String,
    /// 原始收支方向文本（支付宝「收/支」、微信「收/支」），`不计收支` 也原样保留。
    pub direction: String,
    /// 原始状态文本（支付宝「交易状态」、微信「当前状态」）。
    pub status: String,
    /// 收付款方式文本：为空是「关闭/失败流水」的判据之一。
    pub payment_method: String,
    /// 本方交易卡号，仅供服务端分组。
    #[serde(skip)]
    pub card: Option<String>,
    /// 行内余额（银行流水才有）：同一秒同额的两行只能靠它区分。
    pub balance: String,
}

impl ParsedRow {
    pub fn skip_reason(&self) -> Option<&'static str> {
        if self.missing_transfer_direction {
            Some("direction_unrecognized")
        } else if self.currency.is_empty() {
            Some("currency_unrecognized")
        } else {
            None
        }
    }
}

#[derive(Debug, Clone, Copy, Serialize, Deserialize)]
pub enum SourcePosition {
    CsvRecord(usize),
    WorksheetRow(usize),
}

#[derive(Debug, Clone, Default)]
pub struct ParsedDocument {
    pub position: Option<SourcePosition>,
    pub coverage: Option<Coverage>,
    pub owner: Option<String>,
    pub source_type: Option<SourceType>,
    pub rows: Vec<ParsedRow>,
    pub warnings: Vec<String>,
}

impl ParsedDocument {
    pub fn row_count(&self) -> usize {
        self.rows.len()
    }
}

/// 未付款/已关闭流水不进入账本（旧实现同样跳过，见 `CashStatementRowNormalizationRules`）。
///
/// 判据（只对支付宝生效，微信导出没有「关闭」后仍列出金额的形态）：
/// - 状态是 `交易关闭`/`已关闭`，且没有收付款方式（有方式说明钱真的动过）；
/// - 状态是 `还款失败`，且方向是 `不计收支`。
pub fn skip_unpaid_row(source: SourceType, row: &ParsedRow) -> bool {
    if source != SourceType::Alipay {
        return false;
    }
    let status = row.status.trim();
    let no_method = row.payment_method.trim().is_empty();
    match status {
        // 旧实现还要求方向不是「支出」：钱真的付过又关闭的行要留在账上。
        "交易关闭" | "已关闭" => no_method && row.direction.trim() != "支出",
        "还款失败" => no_method && row.direction.trim() == "不计收支",
        _ => false,
    }
}

/// 解析期的收尾：丢弃未付款/已关闭流水，并记一条可解释的 warning。
pub fn classify_rows(source: SourceType, document: &mut ParsedDocument) {
    record_type::classify_document(source, document);
}

pub fn drop_unpaid(source: SourceType, document: &mut ParsedDocument) {
    let before = document.rows.len();
    document.rows.retain(|row| !skip_unpaid_row(source, row));
    let dropped = before - document.rows.len();
    if dropped > 0 {
        document.warnings.push(format!("skipped_unpaid_rows:{dropped}"));
    }
}

/// 账单文本解码：先按 UTF-8，失败回退 GB18030（支付宝/银行导出常见）。
///
/// 返回 `(文本, 是否用了回退编码)`；回退时上层应记录一条 warning，而不是静默吞掉。
pub fn decode_text(bytes: &[u8]) -> (String, bool) {
    let body = bytes.strip_prefix(&[0xEF, 0xBB, 0xBF]).unwrap_or(bytes);
    match std::str::from_utf8(body) {
        Ok(text) => (text.to_string(), false),
        Err(_) => {
            let (decoded, _, _) = encoding_rs::GB18030.decode(body);
            (decoded.into_owned(), true)
        }
    }
}

pub(crate) fn bank_currency(raw: &str) -> Option<&'static str> {
    match ft_core::cash::trim(raw) {
        "人民币" | "人民币元" | "CNY" => Some("CNY"),
        "美元" | "USD" => Some("USD"),
        "港币" | "HKD" => Some("HKD"),
        "日元" | "JPY" => Some("JPY"),
        "欧元" | "EUR" => Some("EUR"),
        "英镑" | "GBP" => Some("GBP"),
        _ => None,
    }
}

/// 账单时间缺秒时补零，纯日期补零点。支持连续 8 位日期和 14 位日期时间。
///
/// 输出统一为 `YYYY-MM-DD HH:MM:SS`（本地墙钟，不含时区；转 UTC 由写入侧负责）。
pub fn normalize_wall_clock(text: &str) -> Option<String> {
    let trimmed = text.trim();
    if trimmed.is_empty() {
        return None;
    }
    // 先展开格式，非法日期仍交给预览报错。解析阶段返回 None 会丢弃该行。
    if matches!(trimmed.len(), 8 | 14) && trimmed.bytes().all(|b| b.is_ascii_digit()) {
        let date = format!("{}-{}-{}", &trimmed[..4], &trimmed[4..6], &trimmed[6..8]);
        return Some(if trimmed.len() == 14 {
            format!("{date} {}:{}:{}", &trimmed[8..10], &trimmed[10..12], &trimmed[12..])
        } else {
            format!("{date} 00:00:00")
        });
    }
    let normalized = trimmed.replace('/', "-").replace('T', " ");
    let mut parts = normalized.split_whitespace();
    let date = parts.next()?;
    let clock = parts.next();
    let date_parts: Vec<&str> = date.split('-').collect();
    if date_parts.len() != 3 || date_parts.iter().any(|part| part.is_empty()) {
        return None;
    }
    let year = date_parts[0].parse::<i32>().ok()?;
    let month = date_parts[1].parse::<u32>().ok()?;
    let day = date_parts[2].parse::<u32>().ok()?;
    if !(1..=12).contains(&month) || !(1..=31).contains(&day) {
        return None;
    }
    let clock = clock.unwrap_or("00:00:00");
    let mut clock_parts = clock.split(':');
    let hour = clock_parts.next().and_then(|value| value.parse::<u32>().ok()).unwrap_or(0);
    let minute = clock_parts.next().and_then(|value| value.parse::<u32>().ok()).unwrap_or(0);
    let second = clock_parts
        .next()
        .and_then(|value| value.split('.').next())
        .and_then(|value| value.parse::<u32>().ok())
        .unwrap_or(0);
    if hour > 23 || minute > 59 || second > 59 {
        return None;
    }
    Some(format!("{year:04}-{month:02}-{day:02} {hour:02}:{minute:02}:{second:02}"))
}

/// 账单金额：`¥1,234.56` / `-12.30` / `12.30元` 统一成 `Money` 的规范文本。
pub fn parse_amount(text: &str) -> Option<String> {
    let cleaned: String = text
        .chars()
        .filter(|ch| !matches!(ch, '¥' | '￥' | '$' | ',' | ' ' | '\u{feff}'))
        .collect();
    let trimmed = cleaned.trim().trim_end_matches('元');
    if trimmed.is_empty() {
        return None;
    }
    Money::parse(trimmed).ok().map(|money| money.canonical_text())
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn compact_statement_times_preserve_seconds() {
        for (input, expected) in [
            ("20240229", "2024-02-29 00:00:00"),
            ("20240229120509", "2024-02-29 12:05:09"),
            ("2024/2/29 8:05", "2024-02-29 08:05:00"),
        ] {
            assert_eq!(normalize_wall_clock(input).as_deref(), Some(expected));
        }
    }

    #[test]
    fn normalizes_amounts() {
        assert_eq!(parse_amount("¥1,234.56").unwrap(), "1234.56");
        assert_eq!(parse_amount("-12.30").unwrap(), "-12.3");
        assert_eq!(parse_amount("8.80元").unwrap(), "8.8");
        assert!(parse_amount("").is_none());
        assert!(parse_amount("abc").is_none());
    }
}

/// 建行「对方账号与户名」是 `账号/户名` 一格：对方要取户名，账号单独留在原串里没有意义。
///
/// 旧实现 `ccbCounterparty` / `ccbAcctCounterparty`（`CashStatementRowNormalizationRules`）：
/// 优先用「交易地点/附言」并剥掉渠道前缀，没有附言时取 `/` 后的户名。这里做同一件事的后半段。
pub fn split_ccb_counterparty(source: SourceType, document: &mut ParsedDocument) {
    if source != SourceType::CcbDebit {
        return;
    }
    for row in &mut document.rows {
        if let Some((_, name)) = row.counterparty.rsplit_once('/') {
            let name = name.trim();
            if !name.is_empty() && !name.chars().all(|ch| ch.is_ascii_digit() || ch == '*') {
                row.counterparty = name.to_string();
            }
        }
    }
}

#[cfg(test)]
mod counterparty_tests {
    use super::*;

    fn row(counterparty: &str) -> ParsedRow {
        ParsedRow {
            missing_transfer_direction: false,
            original: Default::default(),
            line: 1,
            occurred_at: "2024-01-01 00:00:00".to_string(),
            amount: "-1".to_string(),
            currency: "CNY".to_string(),
            counterparty: counterparty.to_string(),
            note: String::new(),
            record_type: String::new(),
            record_subtype: String::new(),
            category: String::new(),
            provider_id: String::new(),
            direction: String::new(),
            status: String::new(),
            card: None,
            payment_method: String::new(),
            balance: String::new(),
        }
    }

    #[test]
    fn ccb_account_and_name_split_to_name_only() {
        let mut document = ParsedDocument {
            position: None,
            coverage: None,
            source_type: Some(SourceType::CcbDebit),
            rows: vec![row("6222021001099998888/张三"), row("7399/***知非"), row("仅账号 6222")],
            warnings: Vec::new(),
            owner: None,
        };
        split_ccb_counterparty(SourceType::CcbDebit, &mut document);
        assert_eq!(document.rows[0].counterparty, "张三");
        assert_eq!(document.rows[1].counterparty, "***知非");
        assert_eq!(document.rows[2].counterparty, "仅账号 6222");
    }
}
