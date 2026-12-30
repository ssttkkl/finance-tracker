//! 来源身份只取自账单本方字段。展示名不参与跨文件合并。
use crate::{ParsedDocument, ParsedRow, SourceType};
use ft_core::error::{FtError, FtResult};
use sha2::{Digest, Sha256};
use std::collections::{HashMap, HashSet};
use std::sync::OnceLock;

pub struct Group {
    pub source: SourceType,
    pub key: String,
    pub name: String,
    pub count: usize,
    pub reusable: bool,
    pub identifier: Option<String>,
}

pub struct Part {
    pub group: usize,
    pub amount: Option<String>,
}

pub struct Line {
    pub file: usize,
    pub row: usize,
    pub parts: Vec<Part>,
    pub issue: Option<&'static str>,
}

#[derive(Default)]
pub struct Scan {
    pub groups: Vec<Group>,
    pub lines: Vec<Line>,
}

pub(crate) fn unique(values: impl Iterator<Item = String>) -> Option<String> {
    let mut items = values.filter(|v| !v.is_empty()).collect::<HashSet<_>>();
    if items.len() == 1 {
        items.drain().next()
    } else {
        None
    }
}

pub fn header_owner(source: SourceType, rows: &[Vec<String>]) -> Option<String> {
    let labels: &[&str] = match source {
        SourceType::Wechat => &["微信昵称", "昵称"],
        SourceType::Alipay => &["支付宝账号", "支付宝账户"],
        SourceType::CcbDebit => &["卡号", "账号", "账户号码"],
        SourceType::IcbcDebit => &["卡号"],
        SourceType::IcbcCredit => &["本方卡号"],
    };
    unique(rows.iter().filter_map(|row| {
        let first = row.first()?.trim_matches([' ', '"', '\t']);
        let (label, value) = match first.split_once([':', '：']) {
            Some((label, value)) if !value.trim().is_empty() => (label, value),
            _ => (first.trim_end_matches([':', '：']), row.get(1)?.as_str()),
        };
        labels.contains(&label.trim()).then(|| {
            value
                .trim_matches([' ', '"', '[', ']', '【', '】', '\t'])
                .to_owned()
        })
    }))
}

pub(crate) fn card_number(raw: &str) -> Option<String> {
    static NUMBER: OnceLock<regex_lite::Regex> = OnceLock::new();
    let value = raw.replace([' ', '-'], "").replace('＊', "*");
    let valid = NUMBER.get_or_init(|| {
        regex_lite::Regex::new(r"^([0-9]{12,19}|[0-9]{4,6}[*]{2,11}[0-9]{4})$").unwrap()
    });
    (value.len() <= 19 && valid.is_match(&value)).then_some(value)
}

pub(crate) fn debit_header_cards(page: &str) -> impl Iterator<Item = String> + '_ {
    static CARD: OnceLock<regex_lite::Regex> = OnceLock::new();
    let header = page.split_once("交易日期").map_or("", |(header, _)| header);
    CARD.get_or_init(|| {
        regex_lite::Regex::new(r"(?m)(?:^|[\s，,；;])卡号[：:\s]*([0-9*＊\s-]+)").unwrap()
    })
    .captures_iter(header)
    .filter_map(|m| card_number(&m[1].replace(['\n', '\r', '\t'], "")))
}

fn normalize_method(text: &str) -> Option<String> {
    static BANK: OnceLock<regex_lite::Regex> = OnceLock::new();
    let compact = text
        .split_whitespace()
        .collect::<String>()
        .replace('（', "(")
        .replace('）', ")");
    let value = compact.trim_start_matches("云闪付-").replace("(尾号", "(");
    let bank = BANK.get_or_init(|| regex_lite::Regex::new(
        r"^([一-鿿]+银行|工行|农行|建行|中行|交行|招行)([一-鿿]*卡)?(?:\(([0-9]{4})\)|(?:尾号)?([0-9]{4}))?$"
    ).unwrap());
    if let Some(c) = bank.captures(&value) {
        let mut label = match &c[1] {
            "中国银行" => "中国银行",
            name => name.strip_prefix("中国").unwrap_or(name),
        }
        .to_owned();
        if let Some(kind) = c.get(2) {
            label.push_str(kind.as_str());
        }
        if let Some(tail) = c.get(3).or_else(|| c.get(4)) {
            label.push_str(&format!("({})", tail.as_str()));
        }
        return Some(label);
    }
    match value.as_str() {
        "花呗" | "余额宝" | "支付宝余额" | "零钱通" | "微信零钱" | "亲属卡" | "亲情卡"
        | "信用购" | "网商银行" | "银行卡" => Some(value),
        _ => None,
    }
}

/// 平台支付方式必须明确银行和卡尾号。用户选中的内部账户不能替代银行账单的本方身份。
pub fn matches_payment_card(method: &str, source: &str, owner: &str) -> bool {
    let Some(label) = normalize_method(method) else {
        return false;
    };
    let Some((bank, tail)) = label
        .strip_suffix(')')
        .and_then(|label| label.rsplit_once('('))
    else {
        return false;
    };
    let Some(number) = card_number(owner) else {
        return false;
    };
    if !number.ends_with(tail) {
        return false;
    }
    let (name, credit) = if let Some(name) = bank.strip_suffix("信用卡") {
        (name, Some(true))
    } else if let Some(name) = bank
        .strip_suffix("储蓄卡")
        .or_else(|| bank.strip_suffix("借记卡"))
    {
        (name, Some(false))
    } else {
        (bank, None)
    };
    match source {
        "ccb_debit" => matches!(name, "建设银行" | "建行") && credit != Some(true),
        "icbc_debit" => matches!(name, "工商银行" | "工行") && credit != Some(true),
        "icbc_credit" => matches!(name, "工商银行" | "工行") && credit != Some(false),
        _ => false,
    }
}

fn method_parts(row: &ParsedRow) -> FtResult<Vec<(String, Option<String>)>> {
    static MONEY: OnceLock<regex_lite::Regex> = OnceLock::new();
    let money = MONEY.get_or_init(|| {
        regex_lite::Regex::new(r"[¥￥]([0-9,]+(?:\.[0-9]+)?)|([0-9,]+(?:\.[0-9]+)?)元").unwrap()
    });
    let mut parts = Vec::new();
    for (i, raw) in row.payment_method.split('&').enumerate() {
        if i >= 64 {
            return Err(FtError::bad_request("import_funding_parts_too_large"));
        }
        let value = raw.trim();
        if [
            "红包",
            "立减",
            "优惠",
            "抵扣",
            "福利金",
            "政府补贴",
            "券",
            "骑行卡",
            "天天减",
            "每日必减",
        ]
        .iter()
        .any(|v| value.contains(v))
        {
            continue;
        }
        let amount = money.captures(value).and_then(|m| {
            m.get(1)
                .or_else(|| m.get(2))
                .map(|v| v.as_str().replace(',', ""))
        });
        let cleaned = money
            .replace_all(value, "")
            .replace('（', "(")
            .replace('）', ")")
            .replace("()", "");
        let base = crate::effects::without_installment(&cleaned);
        let name = base.trim();
        let name = match name {
            "" | "/" | "-" => continue,
            "余额" | "账户余额" => "支付宝余额",
            other => other,
        };
        if let Some(normal) = normalize_method(name) {
            parts.push((normal, amount));
        }
    }
    if parts.is_empty() {
        let name = if row.note.contains("余额宝") {
            "余额宝"
        } else {
            "支付宝余额"
        };
        parts.push((name.into(), None));
    }
    Ok(parts)
}

pub fn bank_owner(doc: &ParsedDocument) -> FtResult<Option<String>> {
    let owner = doc.owner.as_deref().and_then(card_number);
    if doc.source_type == Some(SourceType::IcbcDebit) && owner.is_none() {
        return Err(FtError::bad_request("import_source_account_invalid"));
    }
    Ok(owner)
}

pub fn scan(files: &[ParsedDocument]) -> FtResult<Scan> {
    scan_files(
        files
            .iter()
            .enumerate()
            .map(|(index, file)| (index.to_string(), file)),
        files.len(),
    )
}

pub fn scan_files<'a>(
    files: impl Iterator<Item = (String, &'a ParsedDocument)>,
    count: usize,
) -> FtResult<Scan> {
    let mut scan = Scan::default();
    let mut groups = HashMap::new();
    for (file, (reference, doc)) in files.enumerate() {
        let source = doc
            .source_type
            .ok_or_else(|| FtError::bad_request("import_channel_unrecognized"))?;
        let bank_owner = bank_owner(doc)?;
        for (row, item) in doc.rows.iter().enumerate() {
            if item.issue.is_some() {
                scan.lines.push(Line {
                    file,
                    row,
                    parts: Vec::new(),
                    issue: None,
                });
                continue;
            }
            let card = item.card.as_deref().and_then(card_number);
            let owner = match source {
                SourceType::IcbcCredit if item.card.is_some() => card.as_deref(),
                SourceType::IcbcCredit | SourceType::IcbcDebit | SourceType::CcbDebit => {
                    bank_owner.as_deref()
                }
                _ => doc.owner.as_deref(),
            }
            .filter(|s| !s.is_empty());
            let methods = match source {
                SourceType::Wechat => {
                    // 零钱提现的支付方式列写的是到账卡，付款侧始终是零钱。
                    let name = match (item.record_type.as_str(), item.payment_method.trim()) {
                        ("withdrawal_out", _) | (_, "/" | "零钱" | "微信零钱") => "微信零钱",
                        (_, name) => name,
                    };
                    normalize_method(name)
                        .into_iter()
                        .map(|n| (n, None))
                        .collect()
                }
                SourceType::Alipay => method_parts(item)?,
                _ => owner.into_iter().map(|id| (id.to_owned(), None)).collect(),
            };
            let mut parts = Vec::new();
            let mut counted = HashSet::new();
            for (method, amount) in methods {
                let bank = source.is_bank();
                let scope = match owner {
                    Some(value) => format!("owner:{value}"),
                    None => format!("file:{reference}"),
                };
                let identity = serde_json::to_vec(&(source, scope, &method))
                    .map_err(|_| FtError::new(500, "import_identity_failed"))?;
                let key = format!("{:x}", Sha256::digest(identity));
                let group = *groups.entry(key.clone()).or_insert_with(|| {
                    let index = scan.groups.len();
                    let name = if bank {
                        format!("****{}", &method[method.len() - 4..])
                    } else if owner.is_none() && count > 1 {
                        format!("文件 {} · {}", file + 1, method)
                    } else {
                        method.clone()
                    };
                    scan.groups.push(Group {
                        source,
                        key,
                        name,
                        count: 0,
                        reusable: source != SourceType::Wechat && owner.is_some(),
                        identifier: owner.filter(|_| bank).map(str::to_owned),
                    });
                    index
                });
                if counted.insert(group) {
                    scan.groups[group].count += 1;
                }
                parts.push(Part { group, amount });
            }
            let issue = parts.is_empty().then_some("funding_unrecognized");
            scan.lines.push(Line {
                file,
                row,
                parts,
                issue,
            });
        }
    }
    Ok(scan)
}
#[cfg(test)]
mod tests {
    use super::*;

    fn bill(methods: &[&str]) -> ParsedDocument {
        let mut csv = String::from("交易时间,交易类型,交易对方,商品,收/支,金额(元),支付方式,当前状态,交易单号,商户单号,备注\n");
        for (i, method) in methods.iter().enumerate() {
            csv.push_str(&format!("2023-06-12 08:00:00,商户消费,对方卡号1234,咖啡,支出,28.00,{method},已支付,W{i},M{i},\n"));
        }
        crate::csv_source::parse(&csv).unwrap()
    }

    #[test]
    fn unrecognized_payments_do_not_disclose_or_invent_accounts() {
        let mut doc = bill(&[
            "",
            "对方账户 6222 0200 1234 5678",
            "张三 user@example.com",
            "12345678",
        ]);
        let result = scan(&[doc.clone()]).unwrap();
        assert!(result.groups.is_empty());
        assert!(result
            .lines
            .iter()
            .all(|l| l.parts.is_empty() && l.issue == Some("funding_unrecognized")));
        doc.source_type = Some(SourceType::Alipay);
        let result = scan(&[doc]).unwrap();
        assert_eq!(result.groups.len(), 1);
        assert_eq!(result.groups[0].name, "支付宝余额");
    }

    #[test]
    fn only_valid_debit_card_header_is_authoritative() {
        for text in [
            "对方卡号：6222021234567890 交易日期",
            "卡号：6222021234567890",
            "卡号：**************** 交易日期",
            "卡号：123456789012345678901 交易日期",
        ] {
            assert_eq!(unique(debit_header_cards(text)), None);
        }
        assert_eq!(
            unique(debit_header_cards("卡号：622202******5678 交易日期")).as_deref(),
            Some("622202******5678")
        );
        let mut doc = bill(&[""]);
        doc.source_type = Some(SourceType::IcbcDebit);
        assert!(scan(&[doc]).is_err());
    }

    fn alipay_methods<'a>(methods: impl Iterator<Item = &'a str>) -> ParsedDocument {
        let mut csv =
            String::from("交易时间,交易分类,商品说明,收/支,金额,收/付款方式,交易状态,交易订单号\n");
        for (index, raw) in methods.enumerate() {
            csv.push_str(&format!(
                "2026-05-01 12:00:00,购物,商品,支出,20,{raw},交易成功,card{index}\n"
            ));
        }
        crate::csv_source::parse(&csv).unwrap()
    }

    #[test]
    fn alipay_installments_use_the_card_described_in_the_statement() {
        let cases = [
            ("工商银行信用卡(1234)", "工商银行信用卡(1234)"),
            ("工商银行信用卡分期(1234) 3期", "工商银行信用卡(1234)"),
            ("工商银行信用卡分期(1234)", "工商银行信用卡(1234)"),
            (
                "工商银行信用卡分期(1234) 6期&银行立减",
                "工商银行信用卡(1234)",
            ),
            (
                "云闪付-中国工商银行信用卡分期（3期）（尾号 1234）",
                "工商银行信用卡(1234)",
            ),
            ("工商银行信用卡1234分期3期", "工商银行信用卡(1234)"),
            ("工商银行信用卡尾号1234分期3期", "工商银行信用卡(1234)"),
            ("工商银行信用卡分期(2345) 6期", "工商银行信用卡(2345)"),
            ("工商银行信用卡分期", "工商银行信用卡"),
            ("工商银行储蓄卡(1234)", "工商银行储蓄卡(1234)"),
            ("花呗分期(3期)", "花呗"),
        ];
        let doc = alipay_methods(cases.iter().map(|(raw, _)| *raw));
        let scan = scan(std::slice::from_ref(&doc)).unwrap();
        assert_eq!(scan.lines.len(), cases.len());
        for (line, (raw, expected)) in scan.lines.iter().zip(cases) {
            let row = &doc.rows[line.row];
            assert_eq!(row.payment_method, raw);
            let original: serde_json::Value =
                serde_json::from_str(row.original.json().unwrap()).unwrap();
            assert_eq!(original["收/付款方式"], raw);
            let metadata = crate::effects::initial(SourceType::Alipay, row, None).unwrap();
            let metadata: serde_json::Value = serde_json::from_str(metadata.get()).unwrap();
            assert_eq!(
                metadata["payment_method"]
                    .as_str()
                    .unwrap()
                    .split('&')
                    .next(),
                Some(expected)
            );
            assert_eq!(line.parts.len(), 1);
            assert_eq!(scan.groups[line.parts[0].group].name, expected, "{raw}");
        }
        assert_eq!(scan.groups.len(), 5);
        assert_eq!(scan.groups[0].count, 7);
    }

    #[test]
    fn wechat_does_not_use_alipay_installment_rules() {
        let doc = bill(&["工商银行信用卡分期(1234) 3期"]);
        assert!(scan(&[doc]).unwrap().groups.is_empty());
    }

    #[test]
    fn installment_text_cannot_create_a_card_number() {
        let doc = alipay_methods(
            [
                "工行信用卡分期(12(3期)34)",
                "工商银行信用卡分期(12(3期)34)",
                "工商银行信用卡(12(3期)34)",
                "工商银行信用卡(12分期34)",
                "工商银行信用卡(12分期(3期)34)",
            ]
            .into_iter(),
        );
        let scan = scan(std::slice::from_ref(&doc)).unwrap();
        assert_eq!(scan.groups.len(), 1);
        assert_eq!(scan.groups[0].name, "支付宝余额");
        assert_eq!(scan.groups[0].count, doc.rows.len());
        for row in &doc.rows {
            let metadata = crate::effects::initial(SourceType::Alipay, row, None).unwrap();
            let value: serde_json::Value = serde_json::from_str(metadata.get()).unwrap();
            let method = value["payment_method"].as_str().unwrap();
            assert!(!matches_payment_card(
                method,
                "icbc_credit",
                "6222000011111234"
            ));
        }
    }

    #[test]
    fn bank_names_do_not_depend_on_a_catalog() {
        let mut doc = bill(&[
            "工商银行储蓄卡尾号3697",
            "浙商银行信用卡(1234)",
            "杭州银行储蓄卡1234",
        ]);
        doc.source_type = Some(SourceType::Alipay);
        let result = scan(&[doc]).unwrap();
        assert_eq!(
            result
                .groups
                .iter()
                .map(|g| g.name.as_str())
                .collect::<Vec<_>>(),
            [
                "工商银行储蓄卡(3697)",
                "浙商银行信用卡(1234)",
                "杭州银行储蓄卡(1234)"
            ]
        );
    }

    #[test]
    fn normalize_only_explicit_bank_fields() {
        let doc = bill(&[
            "中国工商银行 储蓄卡（尾号 3697）",
            "云闪付-中国工商银行储蓄卡（尾号 3697）",
            "工商银行信用卡(3697)",
        ]);
        let result = scan(&[doc]).unwrap();
        assert_eq!(result.groups.len(), 2);
        assert_eq!(result.groups[0].name, "工商银行储蓄卡(3697)");
        assert_eq!(result.groups[0].count, 2);
    }

    #[test]
    fn wallet_and_cards_are_separate_and_counts_are_per_row() {
        let doc = bill(&["零钱", "微信零钱", "工行(1234)", "工行(5678)"]);
        let scan = scan(&[doc]).unwrap();
        assert_eq!(scan.groups.len(), 3);
        assert_eq!(scan.groups[0].name, "微信零钱");
        assert_eq!(scan.groups[0].count, 2);
        assert_eq!(scan.lines[2].parts[0].group, 1);
        assert_eq!(scan.lines[3].parts[0].group, 2);
        assert!(scan.groups.iter().all(|g| !g.reusable));
    }

    #[test]
    fn file_local_sources_are_not_merged_by_name() {
        let mut doc = bill(&["零钱"]);
        assert_eq!(scan(&[doc.clone(), doc.clone()]).unwrap().groups.len(), 2);
        doc.owner = Some("昵称甲".into());
        assert_eq!(scan(&[doc.clone(), doc]).unwrap().groups.len(), 1);
    }

    #[test]
    fn bank_rows_without_owner_have_no_selectable_account() {
        for source in [SourceType::CcbDebit, SourceType::IcbcCredit] {
            let mut doc = bill(&[""]);
            doc.source_type = Some(source);
            doc.rows[0].counterparty_account = "6222020012345678".into();
            let result = scan(&[doc]).unwrap();
            assert!(result.groups.is_empty(), "{source:?}");
            assert!(result.lines[0].parts.is_empty());
            assert_eq!(result.lines[0].issue, Some("funding_unrecognized"));
        }
    }

    #[test]
    fn credit_card_uses_only_explicit_owner_when_transaction_card_is_missing() {
        let source = SourceType::IcbcCredit;
        let mut doc = bill(&["", ""]);
        doc.source_type = Some(source);
        let headers = vec![
            vec!["对方卡号：6222020012347777".into()],
            vec!["本方卡号：6222020012341234".into()],
        ];
        doc.owner = header_owner(source, &headers);
        doc.rows[1].card = Some("6222020012345678".into());
        let scan = scan(&[doc]).unwrap();
        assert_eq!(scan.groups.len(), 2);
        assert_eq!(scan.groups[0].name, "****1234");
        assert_eq!(scan.groups[1].name, "****5678");
    }

    #[test]
    fn credit_cards_keep_identity_without_exposing_complete_numbers() {
        let mut doc = bill(&["", "", ""]);
        doc.source_type = Some(SourceType::IcbcCredit);
        for (row, card) in
            doc.rows
                .iter_mut()
                .zip(["6222020012345678", "6222030012345678", "6222020012345678"])
        {
            row.card = Some(card.to_owned());
        }
        let scan = scan(&[doc]).unwrap();
        assert_eq!(scan.groups.len(), 2);
        assert_eq!(scan.groups[0].count, 2);
        assert_eq!(scan.groups[0].name, "****5678");
        assert_ne!(scan.groups[0].key, scan.groups[1].key);
    }

    #[test]
    fn only_owner_headers_can_join_files() {
        let rows = vec![vec!["对方账号".into(), "6222021234567890".into()]];
        assert_eq!(header_owner(SourceType::CcbDebit, &rows), None);
        let mut rows = vec![vec!["微信昵称：[小明]".into()]];
        assert_eq!(
            header_owner(SourceType::Wechat, &rows).as_deref(),
            Some("小明")
        );
        rows.push(vec!["微信昵称：[小红]".into()]);
        assert_eq!(header_owner(SourceType::Wechat, &rows), None);
    }

    #[test]
    fn composite_counts_only_distinct_funding_accounts() {
        let mut doc = bill(&["余额&余额宝&红包&政府补贴", "账户余额"]);
        doc.source_type = Some(SourceType::Alipay);
        doc.owner = Some("user@example.com".into());
        let scan = scan(&[doc]).unwrap();
        assert_eq!(scan.groups.len(), 2);
        assert_eq!(scan.groups[0].count, 2);
        assert_eq!(scan.groups[1].count, 1);
        assert_eq!(scan.lines[0].parts.len(), 2);
        assert!(scan.groups.iter().all(|g| g.reusable));
    }
}
