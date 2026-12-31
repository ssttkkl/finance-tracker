//! 支付宝的付款方式可能同时列出账户、分摊金额和非资金优惠。
use super::normalize_method;
use crate::{ParsedRow, RowIssue};
use ft_core::cash::Amount;

const MAX_PARTS: usize = 64;

pub(super) fn too_many(row: &ParsedRow) -> bool {
    row.payment_method.split('&').nth(MAX_PARTS).is_some()
}

#[derive(Default)]
struct Share {
    known: Amount,
    missing: bool,
    invalid: bool,
}

impl Share {
    fn parse(text: &str) -> Self {
        match crate::checked_amount(text) {
            Some((amount, _)) => Self {
                known: amount.magnitude(),
                ..Self::default()
            },
            None => Self {
                invalid: true,
                ..Self::default()
            },
        }
    }

    fn combine(&mut self, next: Self) {
        self.known += &next.known;
        self.missing |= next.missing;
        self.invalid |= next.invalid;
    }

    fn value(&self) -> Option<String> {
        if self.missing || self.invalid {
            return None;
        }
        // 多项相加后也必须符合账本的精度和范围。
        crate::parse_amount(&self.known.to_string())
    }
}

fn method_name(label: &str) -> Option<String> {
    let base = crate::effects::without_installment(label);
    match base.trim() {
        "余额" | "账户余额" => Some("支付宝余额".into()),
        other => normalize_method(other),
    }
}

fn is_name_char(c: char) -> bool {
    ('一'..='鿿').contains(&c)
}

fn split_share(text: &str) -> (&str, Share) {
    // “美元信用卡”中的“元”属于账户名称。金额从首个显式标记开始整段校验。
    let marker = text.char_indices().find(|&(i, c)| {
        matches!(c, '¥' | '￥')
            || c == '元'
                && (!text[..i].ends_with(is_name_char)
                    || text[i + c.len_utf8()..]
                        .trim_start()
                        .starts_with([')', '）', ']', '】']))
    });
    let Some((marker, unit)) = marker else {
        return (
            text,
            Share {
                missing: true,
                ..Share::default()
            },
        );
    };
    let prefix = &text[..marker];
    if let Some(index) = prefix.rfind(['(', '（', '[', '【']) {
        let (label, suffix) = text.split_at(index);
        let mut chars = suffix.chars();
        let end = match chars.next() {
            Some('(') => ')',
            Some('（') => '）',
            Some('[') => ']',
            _ => '】',
        };
        if !prefix[index..].contains(end) {
            return (
                label,
                Share::parse(chars.as_str().strip_suffix(end).unwrap_or("")),
            );
        }
    }
    if unit != '元' {
        return (prefix, Share::parse(&text[marker..]));
    }
    // 裸卡尾和金额用空格分开。只有前面是完整的账户名称，空格才是分隔符。
    if let Some((label, _)) = prefix.trim_end().rsplit_once(char::is_whitespace) {
        if label.trim_end().ends_with(|c: char| c.is_ascii_digit()) && method_name(label).is_some()
        {
            return (label, Share::parse(&text[label.len()..]));
        }
    }
    let label =
        prefix.trim_end_matches(|c| !is_name_char(c) && !matches!(c, ')' | '）' | ']' | '】'));
    // 能确认账户边界时，校验其后的全部字符。未知支付方式也保留独立标注的金额。
    if method_name(label).is_some() {
        return (label, Share::parse(&text[label.len()..]));
    }
    let head = prefix.trim_end_matches(|c| !matches!(c, ')' | '）' | ']' | '】' | '期'));
    let token = &prefix[head.len()..];
    let start = token
        .find(|c: char| c.is_numeric() || "+-.,".contains(c))
        .unwrap_or(0);
    let (label, suffix) = text.split_at(head.len() + start);
    (label, Share::parse(suffix))
}

const PROMOTION_SUFFIXES: &[&str] = &[
    "红包",
    "立减",
    "立减金",
    "优惠",
    "抵扣",
    "福利金",
    "政府补贴",
    "优惠券",
    "代金券",
    "抵扣券",
    "骑行卡",
    "天天减",
    "每日必减",
];

fn promotion(value: &str) -> bool {
    value.contains('券') || PROMOTION_SUFFIXES.iter().any(|v| value.contains(v))
}

pub(super) type Method = (Option<String>, Option<String>);

fn funding_parts(method: &str, total: &Amount) -> Result<Vec<Method>, RowIssue> {
    let mut parts: Vec<(Option<String>, Share)> = Vec::new();
    for value in method.split('&').map(str::trim) {
        if matches!(value, "" | "/" | "-") || promotion(value) {
            continue;
        }
        // 金额既可能在分期说明之前，也可能位于说明之后。
        let method = crate::effects::without_installment(value);
        let (label, amount) = split_share(&method);
        let name = method_name(label);
        if name.is_some() {
            if let Some((_, known)) = parts.iter_mut().find(|(key, _)| *key == name) {
                known.combine(amount);
                continue;
            }
        }
        parts.push((name, amount));
    }
    if let [(_, share)] = parts.as_slice() {
        if share.invalid {
            return Err(RowIssue::PaymentAmount);
        }
        if !share.missing || !share.known.is_zero() {
            let total = total.magnitude();
            if share.known > total || !share.missing && share.known != total {
                return Err(RowIssue::PaymentTotal);
            }
        }
    }
    Ok(parts
        .into_iter()
        .map(|(name, share)| (name, share.value()))
        .collect())
}

pub(super) fn methods(row: &ParsedRow) -> Result<Vec<Method>, RowIssue> {
    let total = Amount::from_fact(&row.amount).map_err(|_| RowIssue::Amount)?;
    let parts = funding_parts(&row.payment_method, &total)?;
    if parts.iter().all(|(name, _)| name.is_none()) {
        let name = if row.note.contains("余额宝") {
            "余额宝"
        } else {
            "支付宝余额"
        };
        return Ok(vec![(Some(name.into()), None)]);
    }
    Ok(parts)
}

// 仅实际资金项可以证明付款卡。未知项不能被当成优惠，也不能按备注补猜。
pub(crate) fn single_alipay_card(method: &str, total: &Amount) -> Option<String> {
    if method.split('&').nth(MAX_PARTS).is_some() {
        return None;
    }
    // 账户分组兼容账单里的优惠描述。证明同卡时必须能识别整项，不能把证券账户误当成券。
    for term in method.split('&').map(str::trim).filter(|t| promotion(t)) {
        let (label, share) = split_share(term);
        let label = label.trim_end();
        if share.invalid
            || (label != "券" && !PROMOTION_SUFFIXES.iter().any(|name| label.ends_with(name)))
        {
            return None;
        }
    }
    let mut parts = funding_parts(method, total).ok()?;
    let (name, _) = parts.pop()?;
    name.filter(|n| parts.is_empty() && n.ends_with(')'))
}
