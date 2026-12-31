//! 导入链路的解析与规范化：只产出结构化的 `ParsedDocument`，不产出写集。

mod coverage;
pub mod csv_source;
pub use coverage::Coverage;
pub mod effects;
pub mod funding;
pub mod identity;
mod original;
pub use original::OriginalRow;
pub mod pdf_source;
pub mod record_type;
pub mod tabular;
pub mod xlsx_source;

use ft_core::{cash::Amount, money::Money};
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
    pub fn is_bank(self) -> bool {
        matches!(self, Self::CcbDebit | Self::IcbcCredit | Self::IcbcDebit)
    }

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

/// 行错误随解析结果暂存，处理明细只公开稳定代码与安全说明。
#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
pub enum RowIssue {
    Structure,
    ProviderId,
    Time,
    Amount,
    Currency,
    Direction,
    DirectionConflict,
    PaymentAmount,
    PaymentTotal,
}

impl RowIssue {
    pub fn code(self) -> &'static str {
        match self {
            Self::Structure => "row_invalid",
            Self::ProviderId => "provider_id_invalid",
            Self::Time => "import_row_time_invalid",
            Self::Amount => "amount_invalid",
            Self::Currency => "currency_unrecognized",
            Self::Direction => "direction_unrecognized",
            Self::DirectionConflict => "direction_conflict",
            Self::PaymentAmount => "payment_amount_invalid",
            Self::PaymentTotal => "payment_amount_mismatch",
        }
    }
}

/// 解析出的一行账单事实（尚未映射到账户，也未派生身份）。
#[derive(Debug, Default, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct ParsedRow {
    /// 只在解析和入账之间传递，不出现在预览、哈希或调试日志中。
    #[serde(skip)]
    pub original: OriginalRow,
    /// 异常行只出现在处理明细。
    #[serde(skip)]
    pub issue: Option<RowIssue>,
    pub line: usize,
    pub occurred_at: String,
    /// 原文明确给出整秒。日期、分钟和截断的小数秒不能用于秒级配对。
    #[serde(default)]
    pub exact_second: bool,
    pub amount: String,
    /// 未识别的银行币种留空，校验时标记为异常行。
    pub currency: String,
    pub counterparty: String,
    pub counterparty_account: String,
    pub counterparty_account_attrs: Vec<String>,
    pub note: String,
    /// 分类前是来源业务列，分类后与子类型一起保存标准值。缺少证据时两者均为空。
    pub record_type: String,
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
    /// 工作表行或 CSV 记录从原文件起点计数。无位置证据时仅保留解析顺序。
    pub fn source_line(&self, position: Option<SourcePosition>) -> usize {
        match position {
            Some(SourcePosition::CsvRecord(offset) | SourcePosition::WorksheetRow(offset)) => {
                self.line + offset
            }
            None => self.line,
        }
    }

    /// 只接收来源直接提供的对方账号或已核实的到账卡尾号。
    pub(crate) fn read_counterparty_account(&mut self, value: &str) {
        let value = value.trim();
        if value.is_empty() || value.len() > 512 {
            return;
        }
        let attr = if value.bytes().all(|b| b.is_ascii_digit()) {
            if value.len() == 4 {
                "tail"
            } else {
                "full"
            }
        } else if value.contains('*')
            && value.bytes().any(|b| b.is_ascii_digit())
            && value.bytes().all(|b| b.is_ascii_digit() || b == b'*')
        {
            "masked"
        } else {
            return;
        };
        self.counterparty_account = value.to_owned();
        self.counterparty_account_attrs = vec![attr.into()];
    }

    pub fn skip_reason(&self) -> Option<&'static str> {
        self.issue.map(RowIssue::code)
    }

    pub(crate) fn rejected(line: usize, issue: RowIssue) -> Self {
        Self {
            line,
            issue: Some(issue),
            original: OriginalRow::from_fields([]),
            ..Self::default()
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
    document
        .rows
        .retain(|row| row.issue.is_some() || !skip_unpaid_row(source, row));
    let dropped = before - document.rows.len();
    if dropped > 0 {
        document
            .warnings
            .push(format!("skipped_unpaid_rows:{dropped}"));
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
    wall_clock(text).map(|(time, _)| time)
}

fn wall_clock(text: &str) -> Option<(String, bool)> {
    let trimmed = text.trim();
    if trimmed.is_empty() {
        return None;
    }
    // 先展开格式，再统一校验日期和时间。
    if matches!(trimmed.len(), 8 | 14) && trimmed.bytes().all(|b| b.is_ascii_digit()) {
        let date = format!("{}-{}-{}", &trimmed[..4], &trimmed[4..6], &trimmed[6..8]);
        let time = if trimmed.len() == 14 {
            format!(
                "{date} {}:{}:{}",
                &trimmed[8..10],
                &trimmed[10..12],
                &trimmed[12..]
            )
        } else {
            format!("{date} 00:00:00")
        };
        return Some((time, trimmed.len() == 14));
    }
    static DATE: std::sync::OnceLock<regex_lite::Regex> = std::sync::OnceLock::new();
    let fields = DATE.get_or_init(|| regex_lite::Regex::new(
        r"^([0-9]{4})[-/]([0-9]{1,2})[-/]([0-9]{1,2})(?:(?:T|\s+)([0-9]{1,2}):([0-9]{1,2})(?::([0-9]{1,2})(?:\.([0-9]+))?)?)?$",
    ).expect("statement date")).captures(trimmed)?;
    let part = |i| fields.get(i).map(|v| v.as_str()).unwrap_or("0");
    let exact_second = fields.get(6).is_some()
        && fields
            .get(7)
            .is_none_or(|v| v.as_str().bytes().all(|b| b == b'0'));
    let time = format!(
        "{}-{:0>2}-{:0>2} {:0>2}:{:0>2}:{:0>2}",
        &fields[1],
        &fields[2],
        &fields[3],
        part(4),
        part(5),
        part(6)
    );
    Some((time, exact_second))
}

/// 账单金额：`¥1,234.56` / `-12.30` / `12.30元` 统一成 `Money` 的规范文本。
pub fn parse_amount(text: &str) -> Option<String> {
    checked_amount(text).map(|(_, canonical)| canonical)
}

fn checked_amount(text: &str) -> Option<(Amount, String)> {
    static AMOUNT: std::sync::OnceLock<regex_lite::Regex> = std::sync::OnceLock::new();
    let raw = text.trim_matches(|ch: char| ch.is_whitespace() || ch == '\u{feff}');
    // 先验证整格，避免把数字之间的空格、币种符号或错误分组删除后拼成新金额。
    let fields = AMOUNT.get_or_init(|| regex_lite::Regex::new(
        r"^(?:[¥￥$]\s*)?([+-]?(?:[0-9]+|[0-9]{1,3}(?:,[0-9]{3})+)(?:\.[0-9]+)?(?:[eE][+-]?[0-9]+)?)\s*元?$",
    ).expect("statement amount")).captures(raw)?;
    let digits = fields[1].replace(',', "");
    // 写入和统计使用同一数值，不能在十进制转换时舍入或在汇总时才发现溢出。
    let exact = Amount::from_fact(&digits).ok()?;
    let canonical = Money::parse(&digits).ok()?.canonical_text();
    (canonical == exact.to_string() || (exact.is_zero() && canonical == "-0"))
        .then_some((exact, canonical))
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

    #[test]
    fn amounts_must_fit_storage_and_ledger_without_rounding() {
        assert_eq!(
            parse_amount("99999999999999999999").as_deref(),
            Some("99999999999999999999")
        );
        assert_eq!(
            parse_amount("1e-18").as_deref(),
            Some("0.000000000000000001")
        );
        assert_eq!(parse_amount("-0").as_deref(), Some("-0"));
        for raw in [
            "100000000000000000000",
            "1e20",
            "1e-19",
            "1.000000000000000000001",
        ] {
            assert_eq!(parse_amount(raw), None, "{raw}");
        }
    }
}

fn bank_name_part(name: &str) -> &str {
    let name = name.trim();
    if name.chars().all(|ch| ch.is_ascii_digit() || ch == '*') {
        ""
    } else {
        name
    }
}

/// 建行组合列只把明确的户名用于展示，原值保留在来源行。
pub fn split_ccb_counterparty(source: SourceType, document: &mut ParsedDocument) {
    if source != SourceType::CcbDebit {
        return;
    }
    for row in &mut document.rows {
        let value = row.counterparty.trim();
        let name = bank_name_part(value.rsplit_once('/').map_or(value, |(_, name)| name));
        if name != row.counterparty {
            row.counterparty = name.to_string();
        }
    }
}

#[cfg(test)]
mod counterparty_tests {
    use super::*;

    fn row(counterparty: &str) -> ParsedRow {
        ParsedRow {
            issue: None,
            counterparty_account: String::new(),
            counterparty_account_attrs: Vec::new(),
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
            exact_second: false,
            balance: String::new(),
        }
    }

    #[test]
    fn ccb_account_and_name_split_to_name_only() {
        let mut document = ParsedDocument {
            position: None,
            coverage: None,
            source_type: Some(SourceType::CcbDebit),
            rows: vec![
                row("6222021001099998888/张三"),
                row("7399/***知非"),
                row("仅账号 6222"),
                row("12345678/"),
                row("1234/***"),
            ],
            warnings: Vec::new(),
            owner: None,
        };
        split_ccb_counterparty(SourceType::CcbDebit, &mut document);
        assert_eq!(document.rows[0].counterparty, "张三");
        assert_eq!(document.rows[1].counterparty, "***知非");
        assert_eq!(document.rows[2].counterparty, "仅账号 6222");
        assert!(document.rows[3..].iter().all(|r| r.counterparty.is_empty()));
        assert_eq!(
            crate::tabular::display_columns(&["对方账号".into()], "icbc_debit").0,
            None
        );
    }
}
