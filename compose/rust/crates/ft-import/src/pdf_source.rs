//! 工行 PDF 账单按日期和表头识别交易，文本由隔离进程内的 PDFium 提供。
//!
//! 表头决定来源：
//! - 信用卡：入账日期 交易卡号 收支 交易币种 交易金额 入账币种 入账金额 账户余额 对方户名 对方账号 摘要 交易场所
//! - 借记卡：交易日期 账号 储种 序号 币种 钞汇 摘要 地区 收入/支出金额 余额 对方户名 对方账号 渠道
//!
//! 金额取「入账金额」（人民币口径），符号由「借/贷」或金额自带的正负号决定。

use std::sync::OnceLock;

use ft_core::error::FtResult;

use crate::{normalize_wall_clock, parse_amount, ParsedDocument, ParsedRow, SourceType};

/// 单份 PDF 上限，与既有上传上限同一量级。
pub const MAX_PDF_BYTES: usize = 64 * 1024 * 1024;

const CREDIT_HEADER: &str = "交易卡号";
const DEBIT_HEADER: &str = "收入/支出金额";

/// 信用卡「摘要」词表（长词优先，避免把「刷卡金入账」拆成两段）。
const CREDIT_SUMMARIES: &[&str] = &[
    "刷卡金入账", "分期付款", "溢缴款", "境内汇入", "网上支付", "跨行汇款", "银联入账", "转账", "转帐",
    "消费", "退货", "退款", "取现", "还款", "利息", "费用", "年费", "调账", "撤销", "代扣", "缴费",
];

/// 借记卡「渠道」词表（行尾）。
const DEBIT_CHANNELS: &[&str] = &[
    "快捷支付", "网上银行", "手机银行", "批量业务", "自助设备", "第三方支付", "柜面", "其他", "ATM", "POS",
];

fn pdf_error(code: &'static str) -> ft_core::error::FtError {
    let status = if code == "import_file_too_large" { 413 } else { 422 };
    ft_core::error::FtError::new(status, code)
}

fn record_start() -> &'static regex_lite::Regex {
    static START: OnceLock<regex_lite::Regex> = OnceLock::new();
    START.get_or_init(|| regex_lite::Regex::new(r"\d{4}-\d{2}-\d{2}\d{2}:\d{2}:\d{2}").expect("record start"))
}

fn credit_row() -> &'static regex_lite::Regex {
    static ROW: OnceLock<regex_lite::Regex> = OnceLock::new();
    ROW.get_or_init(|| {
        regex_lite::Regex::new(
            r"(\d{4}-\d{2}-\d{2})(\d{2}:\d{2}:\d{2})(\d{6,20})(借|贷)(人民币|美元|欧元|港币|日元|英镑)([0-9,]+\.\d{2})(人民币|美元|欧元|港币|日元|英镑)([0-9,]+\.\d{2})(-?[0-9,]+\.\d{2})(.*)",
        )
        .expect("credit row")
    })
}

fn debit_row() -> &'static regex_lite::Regex {
    static ROW: OnceLock<regex_lite::Regex> = OnceLock::new();
    ROW.get_or_init(|| {
        regex_lite::Regex::new(
            r"(\d{4}-\d{2}-\d{2})(\d{2}:\d{2}:\d{2})(\d{10,20})(活期|定期)([0-9]{2,6})(人民币|美元|欧元|港币|日元|英镑)(钞|汇)(.*?)([0-9]{4})([+-][0-9,]+\.\d{2})([0-9,]+\.\d{2})(.*)",
        )
        .expect("debit row")
    })
}

fn account_number() -> &'static regex_lite::Regex {
    static ACCOUNT: OnceLock<regex_lite::Regex> = OnceLock::new();
    ACCOUNT.get_or_init(|| regex_lite::Regex::new(r"(\d{4}\*{4}\d{4}|\d{8,})$").expect("account"))
}

pub fn parse_text(raw: &str) -> FtResult<ParsedDocument> {
    let text: String = raw.chars().filter(|ch| *ch != '\n' && *ch != '\r').collect();
    if !text.contains("中国工商银行") {
        return Err(pdf_error("import_pdf_source_unsupported"));
    }
    let credit = text.contains(CREDIT_HEADER) && text.contains("交易场所");
    let debit = text.contains(DEBIT_HEADER) && text.contains("渠道");
    let (source, rows) = match (credit, debit) {
        (true, false) => (SourceType::IcbcCredit, parse_credit(&text)),
        (false, true) => (SourceType::IcbcDebit, parse_debit(&text)),
        _ => return Err(pdf_error("import_pdf_header_invalid")),
    };
    if rows.is_empty() {
        return Err(pdf_error("import_pdf_rows_empty"));
    }
    let mut document = ParsedDocument {
        position: None,
        coverage: None,
        source_type: Some(source),
        owner: crate::funding::pdf_owner(source, raw),
        rows,
        warnings: Vec::new(),
    };
    crate::classify_rows(source, &mut document);
    document.warnings.extend(declaration_warnings(&text, &document.rows));
    Ok(document)
}

/// 页码声明自检：`本页交易笔数：N` 之和必须等于解析出的行数。
fn declaration_warnings(text: &str, rows: &[ParsedRow]) -> Vec<String> {
    let mut declared = 0usize;
    let mut rest = text;
    while let Some(index) = rest.find("本页交易笔数：") {
        let tail = &rest[index + "本页交易笔数：".len()..];
        let digits: String = tail.chars().take_while(|ch| ch.is_ascii_digit()).collect();
        if let Ok(count) = digits.parse::<usize>() {
            declared += count;
        }
        rest = tail;
    }
    if declared > 0 && declared != rows.len() {
        vec![format!("PDF 声明 {declared} 笔，实际解析 {} 笔", rows.len())]
    } else {
        Vec::new()
    }
}

fn row_tail(text: &str) -> &str {
    let end = ["本页交易笔数：", "中国工商银行借记账户历史明细（电子版）",
        "中国工商银行信用卡历史明细（电子版）", "本页合计：", "打印时间：",
        "入账日期交易卡号收支交易币种", "交易日期账号储种序号币种"]
        .iter().filter_map(|mark| text.find(mark)).min().unwrap_or(text.len());
    &text[..end]
}

fn snapshot(fields: &[(&str, &str)]) -> crate::OriginalRow {
    crate::OriginalRow::from_fields(fields.iter().map(|(key,value)| (key.to_string(),value.to_string())))
}

fn parse_credit(text: &str) -> Vec<ParsedRow> {
    let mut rows = Vec::new();
    for (line, chunk) in chunks(text) {
        let Some(caps) = credit_row().captures(chunk) else { continue };
        let date = caps.get(1).map(|m| m.as_str()).unwrap_or_default();
        let time = caps.get(2).map(|m| m.as_str()).unwrap_or_default();
        let direction = caps.get(4).map(|m| m.as_str()).unwrap_or_default();
        // 入账金额是人民币口径，跨币种交易取它才与账本币种一致。
        let settled = caps.get(8).map(|m| m.as_str()).unwrap_or_default();
        let balance = caps.get(9).map(|m| m.as_str()).unwrap_or_default().trim_start_matches('-').to_string();
        let tail = caps.get(10).map(|m| m.as_str()).unwrap_or_default();
        let (summary, place) = split_credit_tail(row_tail(tail));
        let Some(occurred_at) = normalize_wall_clock(&format!("{date} {time}")) else { continue };
        let Some(magnitude) = parse_amount(settled) else { continue };
        let signed = if direction == "借" {
            format!("-{magnitude}")
        } else {
            magnitude
        };
        rows.push(ParsedRow {
            missing_transfer_direction: false,
            original: snapshot(&[
                ("入账日期",&format!("{date} {time}")),("交易卡号",&caps[3]),("收支",direction),
                ("交易币种",&caps[5]),("交易金额",&caps[6]),("入账币种",&caps[7]),
                ("入账金额",settled),("账户余额",&caps[9]),("摘要",&summary),("交易场所",&place),
            ]),
            line,
            occurred_at,
            amount: signed,
            currency: "CNY".to_string(),
            counterparty: place.clone(),
            note: summary.clone(),
            record_type: summary,
            record_subtype: String::new(),
            category: String::new(),
            provider_id: String::new(),
            direction: direction.to_string(),
            balance: balance.clone(),
            status: String::new(),
            card: caps.get(3).map(|m| m.as_str().to_string()),
            payment_method: String::new(),
        });
    }
    rows
}

/// 信用卡行尾：`对方户名 对方账号 摘要 交易场所`。户名/账号多数为空，摘要按词表取。
fn split_credit_tail(tail: &str) -> (String, String) {
    let tail = tail.trim();
    for summary in CREDIT_SUMMARIES {
        if let Some(rest) = tail.strip_prefix(summary) {
            return ((*summary).to_string(), rest.trim().to_string());
        }
    }
    let head: String = tail.chars().take(2).collect();
    let rest = &tail[head.len()..];
    (head, rest.trim().to_string())
}

fn parse_debit(text: &str) -> Vec<ParsedRow> {
    let mut rows = Vec::new();
    for (line, chunk) in chunks(text) {
        let Some(caps) = debit_row().captures(chunk) else { continue };
        let date = caps.get(1).map(|m| m.as_str()).unwrap_or_default();
        let time = caps.get(2).map(|m| m.as_str()).unwrap_or_default();
        let summary = caps.get(8).map(|m| m.as_str()).unwrap_or_default().trim();
        let balance = caps.get(11).map(|m| m.as_str()).unwrap_or_default().to_string();
        let amount = caps.get(10).map(|m| m.as_str()).unwrap_or_default();
        let tail = caps.get(12).map(|m| m.as_str()).unwrap_or_default();
        let Some(occurred_at) = normalize_wall_clock(&format!("{date} {time}")) else { continue };
        // 借记卡导出自带正负号（`+` 入账、`-` 支出），符号不能按固定方向补。
        let Some(signed) = parse_amount(amount) else { continue };
        let (name,account,channel) = split_debit_tail(row_tail(tail));
        let counterparty = if matches!(name,"（空）" | "(空)") {String::new()} else {name.to_owned()};
        rows.push(ParsedRow {
            missing_transfer_direction: false,
            original: snapshot(&[
                ("交易日期",&format!("{date} {time}")),("账号",&caps[3]),("储种",&caps[4]),
                ("序号",&caps[5]),("币种",&caps[6]),("钞汇",&caps[7]),("摘要",&caps[8]),
                ("地区",&caps[9]),("收入/支出金额",amount),("余额",&balance),
                ("对方户名",name),("对方账号",account),("渠道",channel),
            ]),
            line,
            occurred_at,
            amount: signed,
            currency: "CNY".to_string(),
            counterparty,
            note: summary.to_string(),
            record_type: summary.to_string(),
            record_subtype: String::new(),
            category: String::new(),
            provider_id: String::new(),
            direction: if amount.trim_start().starts_with('-') { "支出".to_string() } else { "收入".to_string() },
            balance: balance.clone(),
            status: String::new(),
            card: None,
            payment_method: String::new(),
        });
    }
    rows
}

/// 借记卡行尾：`对方户名 对方账号 渠道`；`（空）` 视为空值。
fn split_debit_tail(tail: &str) -> (&str,&str,&str) {
    let mut method = "";
    let mut rest = tail.trim();
    for channel in DEBIT_CHANNELS {
        if let Some(head) = rest.strip_suffix(channel) {
            method = channel;
            rest = head.trim_end();
            break;
        }
    }
    if let Some(caps) = account_number().captures(rest) {
        let account = caps.get(1).map(|m| m.as_str()).unwrap_or_default();
        return (rest[..rest.len() - account.len()].trim_end(),account,method);
    }
    (rest,"",method)
}

/// 按「以日期时间开头」切块，块序号即行号（PDF 的物理行，给错误定位用）。
fn chunks(text: &str) -> Vec<(usize, &str)> {
    let starts: Vec<usize> = record_start().find_iter(text).map(|m| m.start()).collect();
    let mut out = Vec::with_capacity(starts.len());
    for (index, start) in starts.iter().enumerate() {
        let end = starts.get(index + 1).copied().unwrap_or(text.len());
        out.push((index + 1, &text[*start..end]));
    }
    out
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn credit_rows_keep_settled_amount_and_summary() {
        let text = "中国工商银行信用卡历史明细（电子版）入账日期交易卡号收支交易币种交易金额入账币种入账金额账户余额对方户名对方账号摘要交易场所\
                    2024-11-1918:32:245276610034020851借人民币41.76美元5.78-5.78消费XSOLLA *MAHJONGSOUL\
                    2024-11-2113:18:246225990041051200贷人民币0.66人民币0.66-61.49转帐刷卡金入账-任务中心11月连续签到\
                    2024-11-2210:02:516225990041051200借美元1.95人民币14.13-78.12消费PP*1414CODE";
        let rows = parse_credit(text);
        assert_eq!(rows.len(), 3);
        let original: serde_json::Value = serde_json::from_str(rows[0].original.json().unwrap()).unwrap();
        assert_eq!(original["入账金额"], "5.78");
        assert_eq!(original["交易金额"], "41.76");
        assert_eq!(original["账户余额"], "-5.78");
        assert_eq!(rows[0].amount, "-5.78");
        assert_eq!(rows[0].note, "消费");
        assert_eq!(rows[0].counterparty, "XSOLLA *MAHJONGSOUL");
        assert_eq!(rows[1].amount, "0.66");
        assert_eq!(rows[1].note, "转帐");
        assert_eq!(rows[1].counterparty, "刷卡金入账-任务中心11月连续签到");
        // 美元消费按人民币入账金额落账
        assert_eq!(rows[2].amount, "-14.13");
        assert_eq!(rows[2].occurred_at, "2024-11-22 10:02:51");
    }

    #[test]
    fn debit_rows_carry_signed_amount_and_counterparty() {
        let text = "中国工商银行借记账户历史明细（电子版）交易日期账号储种序号币种钞汇摘要地区收入/支出金额余额对方户名对方账号渠道\
                    2026-08-0612:34:241614020101021984636活期00000人民币钞银联入账1614+28,579.2829,945.14黄文龙6236****0523网上银行\
                    2026-09-1714:15:011614020101021984636活期00000人民币钞购汇还款1614-123.698,953.90黄文龙5276****0851手机银行";
        let rows = parse_debit(text);
        assert_eq!(rows.len(), 2);
        let original: serde_json::Value = serde_json::from_str(rows[0].original.json().unwrap()).unwrap();
        assert_eq!(original["收入/支出金额"], "+28,579.28");
        assert_eq!(original["渠道"], "网上银行");
        assert_eq!(original["对方账号"], "6236****0523");
        assert_eq!(rows[0].amount, "28579.28");
        assert_eq!(rows[0].counterparty, "黄文龙");
        assert_eq!(rows[0].note, "银联入账");
        assert_eq!(rows[1].amount, "-123.69");
        assert_eq!(rows[1].occurred_at, "2026-09-17 14:15:01");
    }

    #[test]
    fn bank_name_inside_a_transaction_is_preserved_across_page_breaks() {
        let credit = parse_credit("2024-11-1918:32:245276610034020851借人民币41.76美元5.78-5.78消费中国工商银行上海分行本页交易笔数：1中国工商银行信用卡历史明细（电子版）");
        assert_eq!(credit[0].counterparty, "中国工商银行上海分行");
        let debit = parse_debit("2026-08-0612:34:241614020101021984636活期00000人民币钞银联入账1614+28,579.2829,945.14中国工商银行股份有限公司6236****0523网上银行中国工商银行借记账户历史明细（电子版）");
        assert_eq!(debit[0].counterparty, "中国工商银行股份有限公司");
        assert!(debit[0].original.json().unwrap().contains("6236****0523"));
        assert!(!debit[0].original.json().unwrap().contains("电子版"));
    }

    #[test]
    fn declared_page_counts_are_checked() {
        let rows = vec![ParsedRow {
            missing_transfer_direction: false,
            original: Default::default(),
            line: 1,
            occurred_at: "2024-11-19 18:32:24".to_string(),
            amount: "-1".to_string(),
            currency: "CNY".to_string(),
            counterparty: String::new(),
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
        }];
        assert!(declaration_warnings("本页交易笔数：1", &rows).is_empty());
        assert_eq!(declaration_warnings("本页交易笔数：25", &rows).len(), 1);
    }
}
