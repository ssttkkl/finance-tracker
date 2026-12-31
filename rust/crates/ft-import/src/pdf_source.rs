//! 工行 PDF 账单按日期和表头识别交易，文本由隔离进程内的 PDFium 提供。
//!
//! 表头决定来源：
//! - 信用卡：入账日期 交易卡号 收支 交易币种 交易金额 入账币种 入账金额 账户余额 对方户名 对方账号 摘要 交易场所
//! - 借记卡：交易日期 账号 储种 序号 币种 钞汇 摘要 地区 收入/支出金额 余额 对方户名 对方账号 渠道
//!
//! 信用卡取入账币种和入账金额，按借贷确定符号。借记卡保留金额自带的符号。

mod layout;
pub use layout::Page;

use std::sync::OnceLock;

use ft_core::error::FtResult;

use crate::{normalize_wall_clock, parse_amount, ParsedDocument, ParsedRow, RowIssue, SourceType};

/// 单份 PDF 上限，与既有上传上限同一量级。
pub const MAX_PDF_BYTES: usize = 64 * 1024 * 1024;

const CREDIT_HEADER: &str = "交易卡号";
const DEBIT_HEADER: &str = "收入/支出金额";

/// 信用卡「摘要」词表（长词优先，避免把「刷卡金入账」拆成两段）。
const CREDIT_SUMMARIES: &[&str] = &[
    "购汇",
    "结汇",
    "汇兑",
    "换汇",
    "刷卡金入账",
    "分期付款",
    "溢缴款",
    "境内汇入",
    "网上支付",
    "银联入账",
    "转账",
    "转帐",
    "消费",
    "退货",
    "退款",
    "取现",
    "还款",
    "利息",
    "手续费",
    "冲正",
    "费用",
    "年费",
    "调账",
    "撤销",
    "代扣",
    "缴费",
];

/// 借记卡「渠道」词表（行尾）。
const DEBIT_CHANNELS: &[&str] = &[
    "中间业务后台方式",
    "ATM交易",
    "POS交易",
    "快捷支付",
    "网上银行",
    "手机银行",
    "批量业务",
    "自助设备",
    "第三方支付",
    "柜面",
    "其他",
    "ATM",
    "POS",
];

fn record_start() -> &'static regex_lite::Regex {
    static START: OnceLock<regex_lite::Regex> = OnceLock::new();
    START.get_or_init(|| {
        regex_lite::Regex::new(r"\d{4}-\d{2}-\d{2}\d{2}:\d{2}:\d{2}").expect("record start")
    })
}

fn credit_row() -> &'static regex_lite::Regex {
    static ROW: OnceLock<regex_lite::Regex> = OnceLock::new();
    ROW.get_or_init(|| {
        regex_lite::Regex::new(
            r"(\d{4}-\d{2}-\d{2})(\d{2}:\d{2}:\d{2})(\d{6,20})([^0-9,.+-]{0,8}?)(人民币元|人民币|美元|港币|日元|欧元|英镑|[A-Za-z]{3})([+-]?[0-9,]+\.\d{2})([^0-9,.+-]{1,16})([+-]?[0-9,]+\.\d{2})(-?[0-9,]+\.\d{2})?(.*)",
        )
        .expect("credit row")
    })
}

fn debit_row() -> &'static regex_lite::Regex {
    static ROW: OnceLock<regex_lite::Regex> = OnceLock::new();
    ROW.get_or_init(|| {
        regex_lite::Regex::new(
            r"(\d{4}-\d{2}-\d{2})(\d{2}:\d{2}:\d{2})(\d{10,20})(活期|定期)([0-9]{2,6})([^钞汇0-9]{0,16})(钞|汇)(.*?)([0-9]{4})([+-][0-9,]+\.\d{2})([0-9,]+\.\d{2})(.*)",
        )
        .expect("debit row")
    })
}

fn account_number() -> &'static regex_lite::Regex {
    static ACCOUNT: OnceLock<regex_lite::Regex> = OnceLock::new();
    ACCOUNT.get_or_init(|| {
        regex_lite::Regex::new(r"([0-9]{4,6}\*{2,11}[A-Za-z0-9]{4}|[0-9*]{8,}|（空）|\(空\))$")
            .expect("account")
    })
}

/// 只有首页唯一匹配后才会请求下一页，首页文本也参与正式解析。
pub fn parse_pages(pages: impl Iterator<Item = FtResult<String>>) -> FtResult<ParsedDocument> {
    parse_positioned_pages(pages.map(|r| r.map(Page::from)))
}

pub fn parse_positioned_pages(
    mut pages: impl Iterator<Item = FtResult<Page>>,
) -> FtResult<ParsedDocument> {
    let unknown = || ft_core::FtError::bad_request("import_channel_unrecognized");
    let raw = pages.next().ok_or_else(unknown)??;
    let first: String = raw
        .text
        .chars()
        .take(64 * 1024)
        .filter(|ch| !matches!(ch, '\n' | '\r'))
        .collect();
    if !first.contains("中国工商银行") {
        return Err(unknown());
    }
    let credit = first.contains(CREDIT_HEADER) && first.contains("交易场所");
    let debit = first.contains(DEBIT_HEADER) && first.contains("渠道");
    let source = match (credit, debit) {
        (true, false) => SourceType::IcbcCredit,
        (false, true) => SourceType::IcbcDebit,
        _ => return Err(unknown()),
    };
    let mut document = ParsedDocument {
        source_type: Some(source),
        ..Default::default()
    };
    let mut cards = Vec::new();
    for (index, page) in std::iter::once(Ok(raw)).chain(pages).enumerate() {
        let page = page?;
        if debit {
            cards.extend(crate::funding::debit_header_cards(&page.text));
        }
        // 下载时间和水印也带有日期。只让表格正文参与切行，最后一笔在本页结束。
        let compact: String = page.text.lines().collect();
        let body = before_footer(&compact);
        let (credit_columns, debit_columns) = if credit {
            (
                page.columns(
                    body,
                    [
                        "入账金额",
                        "账户余额",
                        "对方户名",
                        "对方账号",
                        "摘要",
                        "交易场所",
                    ],
                ),
                None,
            )
        } else {
            (
                None,
                page.columns(
                    body,
                    ["收入/支出金额", "余额", "对方户名", "对方账号", "渠道"],
                ),
            )
        };
        let start = document.rows.len();
        for (at, chunk) in chunks(body) {
            let line = document.rows.len() + 1;
            let row = if credit {
                parse_credit_row(line, chunk, at, credit_columns.as_ref())
            } else {
                parse_debit_row(line, chunk, at, debit_columns.as_ref())
            };
            document
                .rows
                .push(row.unwrap_or_else(|issue| ParsedRow::rejected(line, issue)));
        }
        let count = document.rows.len() - start;
        if let Some(declared) = declared_count(&compact).filter(|n| *n != count) {
            document.warnings.push(format!(
                "PDF 第 {} 页声明 {declared} 笔，实际解析 {count} 笔",
                index + 1
            ));
        }
    }
    if document.rows.is_empty() {
        return Err(ft_core::FtError::new(422, "import_pdf_rows_empty"));
    }
    document.owner = crate::funding::unique(cards.into_iter());
    crate::classify_rows(source, &mut document);
    Ok(document)
}

fn before_footer(text: &str) -> &str {
    let Some((body, _)) = text.rsplit_once("本页交易笔数：") else {
        return text;
    };
    body.rsplit_once("本页支出算术合计：")
        .map_or(body, |(rows, _)| rows)
}

fn declared_count(page: &str) -> Option<usize> {
    let (_, tail) = page.rsplit_once("本页交易笔数：")?;
    let digits = tail
        .trim_start()
        .split(|ch: char| !ch.is_ascii_digit())
        .next()?;
    digits.parse().ok()
}

fn row_tail(text: &str) -> &str {
    let end = [
        "本页交易笔数：",
        "中国工商银行借记账户历史明细（电子版）",
        "中国工商银行信用卡历史明细（电子版）",
        "本页合计：",
        "打印时间：",
        "入账日期交易卡号收支交易币种",
        "交易日期账号储种序号币种",
    ]
    .iter()
    .filter_map(|mark| text.find(mark))
    .min()
    .unwrap_or(text.len());
    &text[..end]
}

fn snapshot(fields: &[(&str, &str)]) -> crate::OriginalRow {
    crate::OriginalRow::from_fields(
        fields
            .iter()
            .map(|(key, value)| (key.to_string(), value.to_string())),
    )
}

fn parse_credit_row(
    line: usize,
    chunk: &str,
    at: usize,
    columns: Option<&layout::Columns<'_, 6>>,
) -> Result<ParsedRow, RowIssue> {
    let caps = credit_row().captures(chunk).ok_or(RowIssue::Structure)?;
    let (date, time, direction, settled) = (&caps[1], &caps[2], &caps[4], &caps[8]);
    let (balance, name, account, summary, place) = if let Some(columns) = columns {
        let start = caps.get(8).ok_or(RowIssue::Amount)?.start();
        let [amount, balance, name, account, summary, place] =
            columns.read(at + start, row_tail(&chunk[start..]))?;
        if amount != settled || (!balance.is_empty() && parse_amount(balance).is_none()) {
            return Err(RowIssue::Amount);
        }
        (balance, name, account, summary, place)
    } else {
        // 紧凑文本无法证明唯一的数字在入账列还是余额列，必须同时存在。
        let balance = caps.get(9).ok_or(RowIssue::Structure)?.as_str();
        let (summary, place) = split_credit_tail(row_tail(&caps[10]).trim());
        (balance, "", "", summary, place)
    };
    let occurred_at = normalize_wall_clock(&format!("{date} {time}")).ok_or(RowIssue::Time)?;
    // 紧凑文本的场所可能紧贴摘要。保留原分列用于历史去重，分类时检查完整业务前缀。
    let kind = if columns.is_none() && summary == "转帐" && place.starts_with("收入") {
        "转帐收入"
    } else {
        summary
    };
    let signed = parse_amount(settled).ok_or(RowIssue::Amount)?;
    let mut row = ParsedRow {
        issue: None,
        counterparty_account: String::new(),
        counterparty_account_attrs: Vec::new(),
        original: snapshot(&[
            ("入账日期", &format!("{date} {time}")),
            ("交易卡号", &caps[3]),
            ("收支", direction),
            ("交易币种", &caps[5]),
            ("交易金额", &caps[6]),
            ("入账币种", &caps[7]),
            ("入账金额", settled),
            ("账户余额", balance),
            ("对方户名", name),
            ("对方账号", account),
            ("摘要", summary),
            ("交易场所", place),
        ]),
        line,
        occurred_at,
        exact_second: true,
        amount: signed,
        currency: crate::bank_currency(&caps[7]).unwrap_or_default().into(),
        counterparty: if name.is_empty() { place } else { name }.to_owned(),
        note: summary.to_owned(),
        record_type: kind.to_owned(),
        record_subtype: String::new(),
        category: String::new(),
        provider_id: String::new(),
        direction: direction.to_string(),
        balance: balance.trim_start_matches('-').to_owned(),
        status: String::new(),
        card: Some(caps[3].to_owned()),
        payment_method: String::new(),
    };
    row.read_counterparty_account(account);
    Ok(row)
}

fn split_credit_tail(tail: &str) -> (&str, &str) {
    // 汇款可附带汇兑或收费业务，完整摘要优先于较短的词条。
    static REMITTANCE: OnceLock<regex_lite::Regex> = OnceLock::new();
    let remittance = REMITTANCE.get_or_init(|| {
        regex_lite::Regex::new(r"^(?:外币)?(?:跨境|跨行)?汇款(?:购汇|结汇|汇兑|换汇)?(?:手续费)?")
            .expect("remittance summary")
    });
    if let Some(summary) = remittance.find(tail) {
        return (summary.as_str(), tail[summary.end()..].trim());
    }
    for summary in CREDIT_SUMMARIES {
        if let Some(rest) = tail.strip_prefix(summary) {
            return (summary, rest.trim());
        }
    }
    ("", tail)
}

fn parse_debit_row(
    line: usize,
    chunk: &str,
    at: usize,
    columns: Option<&layout::Columns<'_, 5>>,
) -> Result<ParsedRow, RowIssue> {
    let caps = debit_row().captures(chunk).ok_or(RowIssue::Structure)?;
    let (date, time, summary, amount, balance) =
        (&caps[1], &caps[2], caps[8].trim(), &caps[10], &caps[11]);
    let occurred_at = normalize_wall_clock(&format!("{date} {time}")).ok_or(RowIssue::Time)?;
    let signed = parse_amount(amount).ok_or(RowIssue::Amount)?;
    let (name, account, channel) = if let Some(columns) = columns {
        let start = caps.get(10).ok_or(RowIssue::Amount)?.start();
        let [money, rest, name, account, channel] =
            columns.read(at + start, row_tail(&chunk[start..]))?;
        if money != amount || rest != balance {
            return Err(RowIssue::Amount);
        }
        (name, account, channel)
    } else {
        split_debit_tail(row_tail(&caps[12]))
    };
    let counterparty = if matches!(name, "（空）" | "(空)") {
        String::new()
    } else {
        name.to_owned()
    };
    let mut row = ParsedRow {
        issue: None,
        counterparty_account: String::new(),
        counterparty_account_attrs: Vec::new(),
        original: snapshot(&[
            ("交易日期", &format!("{date} {time}")),
            ("账号", &caps[3]),
            ("储种", &caps[4]),
            ("序号", &caps[5]),
            ("币种", &caps[6]),
            ("钞汇", &caps[7]),
            ("摘要", &caps[8]),
            ("地区", &caps[9]),
            ("收入/支出金额", amount),
            ("余额", balance),
            ("对方户名", name),
            ("对方账号", account),
            ("渠道", channel),
        ]),
        line,
        occurred_at,
        exact_second: true,
        amount: signed,
        currency: crate::bank_currency(&caps[6]).unwrap_or_default().into(),
        counterparty,
        note: summary.to_string(),
        record_type: summary.to_string(),
        record_subtype: String::new(),
        category: String::new(),
        provider_id: String::new(),
        direction: if amount.trim_start().starts_with('-') {
            "支出".to_string()
        } else {
            "收入".to_string()
        },
        balance: balance.to_owned(),
        status: String::new(),
        card: None,
        payment_method: String::new(),
    };
    row.read_counterparty_account(account);
    Ok(row)
}

/// 借记卡行尾：`对方户名 对方账号 渠道`；`（空）` 视为空值。
fn split_debit_tail(tail: &str) -> (&str, &str, &str) {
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
        return (
            rest[..rest.len() - account.len()].trim_end(),
            account,
            method,
        );
    }
    (rest, "", method)
}

/// 返回每行在本页紧凑文本中的起点，供金额列定位。
fn chunks(text: &str) -> Vec<(usize, &str)> {
    let starts: Vec<usize> = record_start()
        .find_iter(text)
        .map(|m| m.start())
        .filter(|&start| {
            !text[..start]
                .trim_end()
                .trim_end_matches(['：', ':'])
                .trim_end()
                .ends_with("打印时间")
        })
        .collect();
    let mut out = Vec::with_capacity(starts.len());
    for (index, start) in starts.iter().enumerate() {
        let end = starts.get(index + 1).copied().unwrap_or(text.len());
        out.push((*start, &text[*start..end]));
    }
    out
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn masked_account_keeps_the_entire_suffix() {
        for number in ["123456****7890", "1234******7890"] {
            let tail = format!("商户{number}网上银行");
            assert_eq!(split_debit_tail(&tail), ("商户", number, "网上银行"));
        }
    }

    #[test]
    fn credit_remittance_keeps_the_full_business_summary() {
        for (summary, kind, subtype) in [
            ("跨境汇款", "transfer_out", "cross_border_remittance"),
            ("跨境汇款购汇", "fx_out", "currency_exchange"),
            ("跨境汇款汇兑", "fx_out", "currency_exchange"),
            ("外币跨境汇款手续费", "fee", "not_applicable"),
        ] {
            let rows = parse_credit(&format!(
                "2025-01-0110:00:010000000000000101借人民币28.00人民币28.00-28.00{summary}测试甲"
            ));
            assert_eq!(rows[0].record_type, kind, "{summary}");
            assert_eq!(rows[0].record_subtype, subtype, "{summary}");
            assert_eq!(rows[0].counterparty, "测试甲");
        }
    }

    #[test]
    fn compact_credit_transfer_income_requires_a_credit_direction() {
        for (direction, amount, kind) in [
            ("贷", "28.00", "transfer_in"),
            ("借", "28.00", ""),
            ("借", "0.00", ""),
        ] {
            let rows = parse_credit(&format!("2025-01-0110:00:010000000000000101{direction}人民币{amount}人民币{amount}-28.00转帐收入测试甲"));
            assert_eq!(rows[0].record_type, kind, "{direction} {amount}");
            assert_eq!(rows[0].note, "转帐");
            assert_eq!(rows[0].counterparty, "收入测试甲");
            assert!(rows[0].original.json().unwrap().contains("收入测试甲"));
        }
    }

    fn parse_credit(text: &str) -> Vec<ParsedRow> {
        parse_pages(std::iter::once(Ok(format!(
            "中国工商银行交易卡号交易场所{text}"
        ))))
        .unwrap()
        .rows
    }

    fn parse_debit(text: &str) -> Vec<ParsedRow> {
        parse_pages(std::iter::once(Ok(format!(
            "中国工商银行收入/支出金额渠道{text}"
        ))))
        .unwrap()
        .rows
    }

    #[test]
    fn credit_issue_does_not_discard_next_row() {
        let rows = parse_credit(
            "2025-01-0110:00:010000000000000101人民币70.07美元10.01-10.01消费测试甲\
            2025-01-0210:00:010000000000000101贷人民币70.07美元-10.01-20.02退货测试乙\
            2025-01-0310:00:010000000000000101格式错误\
            2025-01-0410:00:010000000000000101借人民币70.07美元10.01-30.03消费测试丙",
        );
        assert_eq!(
            rows.iter().map(|r| r.issue).collect::<Vec<_>>(),
            [
                Some(RowIssue::Direction),
                Some(RowIssue::DirectionConflict),
                Some(RowIssue::Structure),
                None,
            ]
        );
        assert_eq!(rows[3].amount, "-10.01");
    }

    #[test]
    fn credit_rows_keep_settled_amount_and_summary() {
        let text = "中国工商银行信用卡历史明细（电子版）入账日期交易卡号收支交易币种交易金额入账币种入账金额账户余额对方户名对方账号摘要交易场所\
                    2025-01-0110:00:010000000000000101借人民币70.07美元10.01-10.01消费TEST *SHOP\
                    2025-01-0210:00:020000000000000102贷人民币1.25人民币1.25-8.75转帐刷卡金入账-测试活动\
                    2025-01-0310:00:030000000000000102借美元2.50人民币17.51-27.50消费TEST*STORE";
        let rows = parse_credit(text);
        assert_eq!(rows.len(), 3);
        let original: serde_json::Value =
            serde_json::from_str(rows[0].original.json().unwrap()).unwrap();
        assert_eq!(original["入账金额"], "10.01");
        assert_eq!(original["交易金额"], "70.07");
        assert_eq!(original["账户余额"], "-10.01");
        assert_eq!(original["交易币种"], "人民币");
        assert_eq!(original["入账币种"], "美元");
        assert_eq!(rows[0].currency, "USD");
        assert_eq!(rows[0].amount, "-10.01");
        assert_eq!(rows[0].note, "消费");
        assert_eq!(rows[0].counterparty, "TEST *SHOP");
        assert_eq!(rows[1].amount, "1.25");
        assert_eq!(rows[1].note, "转帐");
        assert_eq!(rows[1].counterparty, "刷卡金入账-测试活动");
        assert_eq!(rows[2].currency, "CNY");
        assert_eq!(rows[2].amount, "-17.51");
        assert_eq!(rows[2].occurred_at, "2025-01-03 10:00:03");
    }

    #[test]
    fn debit_rows_carry_signed_amount_and_counterparty() {
        let text = "中国工商银行借记账户历史明细（电子版）交易日期账号储种序号币种钞汇摘要地区收入/支出金额余额对方户名对方账号渠道\
                    2025-02-0111:00:010000000000000000201活期00000人民币钞银联入账0001+12,345.6713,345.67测试商户0000****0301网上银行\
                    2025-02-0211:00:020000000000000000201活期00000人民币钞购汇还款0001-100.2513,245.42测试商户0000****0301手机银行";
        let rows = parse_debit(text);
        assert_eq!(rows.len(), 2);
        let original: serde_json::Value =
            serde_json::from_str(rows[0].original.json().unwrap()).unwrap();
        assert_eq!(original["收入/支出金额"], "+12,345.67");
        assert_eq!(original["渠道"], "网上银行");
        assert_eq!(original["对方账号"], "0000****0301");
        assert_eq!(rows[0].amount, "12345.67");
        assert_eq!(rows[0].counterparty, "测试商户");
        assert_eq!(rows[0].note, "银联入账");
        assert_eq!(rows[1].amount, "-100.25");
        assert_eq!(rows[1].occurred_at, "2025-02-02 11:00:02");
    }

    #[test]
    fn bank_name_inside_a_transaction_is_preserved_across_page_breaks() {
        let credit = parse_credit("2025-01-0110:00:010000000000000101借人民币70.07美元10.01-10.01消费中国工商银行上海分行本页交易笔数：1中国工商银行信用卡历史明细（电子版）");
        assert_eq!(credit[0].counterparty, "中国工商银行上海分行");
        let debit = parse_debit("2025-02-0111:00:010000000000000000201活期00000人民币钞银联入账0001+12,345.6713,345.67中国工商银行股份有限公司0000****0301网上银行中国工商银行借记账户历史明细（电子版）");
        assert_eq!(debit[0].counterparty, "中国工商银行股份有限公司");
        assert!(debit[0].original.json().unwrap().contains("0000****0301"));
        assert!(!debit[0].original.json().unwrap().contains("电子版"));
    }

    #[test]
    fn debit_currency_and_signed_amount_are_a_pair() {
        let text = "2025-02-0111:00:010000000000000000201活期00000美元汇银联入账0001+12,345.6713,345.67商户0000****0301网上银行";
        let debit = parse_debit(text);
        assert_eq!(debit[0].currency, "USD");
        assert_eq!(debit[0].amount, "12345.67");
    }

    #[test]
    fn debit_currency_codes_and_invalid_lines_are_preserved() {
        let text = ["USD", "人民币元", "", "未知"].map(|currency| {
            format!("2025-02-0111:00:010000000000000000201活期00000{currency}汇消费0001-19.8090.20商户手机银行")
        }).concat();
        let rows = parse_debit(&text);
        assert_eq!(rows.len(), 4);
        assert_eq!(rows[0].currency, "USD");
        assert_eq!(rows[1].currency, "CNY");
        for row in &rows[2..] {
            assert_eq!(row.skip_reason(), Some("currency_unrecognized"));
        }
    }

    #[test]
    fn compact_rows_never_guess_missing_money_or_party_from_merchant() {
        let rows = parse_credit("2025-01-0110:00:010000000000000101借人民币70.07美元10.01消费测试甲\
            2025-01-0410:00:010000000000000101借人民币70.07美元消费商户\
            2025-01-0510:00:010000000000000101借人民币70.07美元10.010.3消费商户\
            2025-01-0610:00:010000000000000101借人民币70.07美元10.01-1.00跨境汇款店名1111****2222转帐服务\
            2025-01-0710:00:010000000000000101贷人民币5.00人民币5.00-1.00冲正测试店本页支出算术合计：1.00本页交易笔数：5下载时间：2025-03-0112:00:00");
        assert_eq!(rows.len(), 5);
        assert!(rows[..3].iter().all(|row| row.issue.is_some()));
        assert_eq!(rows[3].record_subtype, "cross_border_remittance");
        assert_eq!(rows[3].counterparty, "店名1111****2222转帐服务");
        assert!(rows[3].counterparty_account.is_empty());
        assert_eq!(rows[4].record_type, "reversal");
        assert_eq!(rows[4].counterparty, "测试店");
    }

    #[test]
    fn debit_tails_keep_channels_and_empty_placeholders_separate() {
        for method in ["POS交易", "ATM交易", "中间业务后台方式"] {
            let tail = format!("商户1111****2222{method}");
            assert_eq!(split_debit_tail(&tail), ("商户", "1111****2222", method));
        }
        assert_eq!(
            split_debit_tail("（空）（空）批量业务"),
            ("（空）", "（空）", "批量业务")
        );
        let rows = parse_debit("2025-02-0111:00:010000000000000000201活期00000人民币钞消费0001-1.002.00商户0000****1abc快捷支付");
        assert_eq!(rows[0].counterparty, "商户");
        assert!(rows[0].counterparty_account.is_empty());
        assert!(rows[0].original.json().unwrap().contains("0000****1abc"));
    }

    #[test]
    fn each_page_counts_only_transactions_before_the_footer() {
        let page = |n| {
            Ok(format!("中国工商银行信用卡历史明细（电子版）入账日期交易卡号交易场所\n\
            2025-01-0110:00:010000000000000101借人民币70.07美元10.01-10.01消费小店\n\
            本页支出算术合计：70.07\n本页交易笔数：{n}\n本页收入算术合计：0.00下载时间：2025-03-0112:00:00\n\
            中国工商银行000000002025-03-0112:00:00"))
        };
        let doc = parse_pages([page(1), page(1)].into_iter()).unwrap();
        assert_eq!(doc.rows.len(), 2);
        assert_eq!(doc.rows[1].line, 2);
        assert!(doc.rows.iter().all(|r| r.counterparty == "小店"));
        assert!(doc.warnings.is_empty());
        let mismatched = parse_pages([page(0), page(2)].into_iter()).unwrap();
        assert_eq!(mismatched.warnings.len(), 2);
    }

    #[test]
    fn debit_statements_require_one_header_card_across_pages() {
        let page = |number| {
            Ok(format!(
                "中国工商银行借记账户历史明细（电子版）\n卡号：{number} 户名：甲\n\
            交易日期账号储种序号币种钞汇摘要地区收入/支出金额余额对方户名对方账号渠道\n\
            2025-02-0111:00:010000000000000000201活期00000人民币钞消费0001-19.8090.20商户手机银行"
            ))
        };
        let a = "622202******1111";
        let b = "622202******2222";
        let matching = parse_pages([page(a), page(a)].into_iter()).unwrap();
        assert_eq!(matching.owner.as_deref(), Some(a));
        for conflict in [vec![page(a), page(b)], vec![page(a), page(b), page(a)]] {
            let doc = parse_pages(conflict.into_iter()).unwrap();
            assert!(doc.owner.is_none());
            assert!(crate::funding::scan(&[doc]).is_err());
        }
    }

    #[test]
    fn declared_page_counts_are_checked() {
        assert_eq!(declared_count("本页交易笔数： 25 本页合计："), Some(25));
        assert_eq!(declared_count("本页交易笔数：0"), Some(0));
        assert_eq!(declared_count("没有声明"), None);
    }
}
