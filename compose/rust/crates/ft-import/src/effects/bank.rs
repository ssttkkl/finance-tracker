use super::merchant::{merchant, payment};
use super::*;

fn decimal(c: char) -> bool {
    ft_core::cash::DECIMAL_ZEROS
        .iter()
        .any(|&zero| (zero..=zero + 9).contains(&(c as u32)))
}

fn ccb_party(location: &str) -> &str {
    if location == "***" {
        return "";
    }
    let value = location.strip_prefix("消费-").unwrap_or(location);
    let prefixes: &[(&str, &[&str])] = &[
        ("财付通-", &["微信支付-", "微信转账", "消费-"]),
        (
            "支付宝-",
            &[
                "淘宝-",
                "支付宝外部商户-",
                "支付宝-转账-",
                "支付宝-",
                "消费-",
            ],
        ),
        ("美团支付-", &["消费-"]),
    ];
    for (prefix, labels) in prefixes {
        if let Some(mut rest) = value.strip_prefix(prefix) {
            while let Some(next) = labels.iter().find_map(|label| rest.strip_prefix(label)) {
                rest = next
            }
            return rest;
        }
    }
    for prefix in ["银行转证券", "证券转银行", "银转证", "证转银"] {
        if let Some(rest) = value.strip_prefix(prefix) {
            if rest.chars().next().is_some_and(decimal) && !rest.contains(space) {
                return prefix;
            }
        }
    }
    value
}

pub(super) fn debit(m: &mut Metadata, c: &Cells, asia: bool, positive: bool) {
    let card = m
        .get("card_number")
        .and_then(Value::as_str)
        .map(|n| format!("({n})"))
        .unwrap_or_default();
    let summary = text(c, "摘要");
    put(m, "summary", summary);
    if asia {
        put(m, "txn_type", text(c, "業務類型"));
        put(m, "location", text(c, "交易場所"));
        put(m, "_raw_cp", text(c, "對方戶名"));
        put(m, "payment_method", &format!("工银亚洲活期账户{card}"));
        return;
    }
    let location = text(c, "交易地点/附言");
    let account = text(c, "对方账号与户名");
    let party = ccb_party(location);
    let acct = account
        .split_once('/')
        .map(|(_, n)| n)
        .unwrap_or(account)
        .trim_matches(space);
    put(m, "location", location);
    put(m, "acct_name_raw", account);
    put(m, "_ccb_location_cp", party);
    put(m, "_ccb_acct_cp", acct);
    put(m, "_raw_cp", if acct.is_empty() { party } else { acct });
    let default = format!("建行储蓄卡{card}");
    let method = if location.starts_with("财付通-") {
        "微信支付"
    } else if location.starts_with("支付宝-") {
        "支付宝"
    } else if location.starts_with("美团支付-") {
        "美团支付"
    } else if location.to_uppercase().contains("PAYPAL") {
        "PayPal"
    } else {
        &default
    };
    put(m, "payment_method", method);
    if positive
        && ["退货", "退款", "冲正", "撤销"]
            .iter()
            .any(|s| summary.contains(s))
    {
        put(m, "_refund_signal", "ccb_debit_refund");
        put(m, "_ccb_refund_signal", "ccb_debit_refund");
    }
}

fn subsequence(pattern: &str, text: &str) -> bool {
    let mut chars = text.chars();
    pattern.chars().all(|p| chars.any(|c| c == p))
}

pub(super) fn icbc(m: &mut Metadata, c: &Cells, credit: bool, positive: bool) {
    let pdf = |key| {
        text(c, key)
            .replace('\n', "")
            .trim_matches(space)
            .to_owned()
    };
    let summary = pdf("摘要");
    let mut party = pdf("对方户名");
    if !credit {
        let clean: String = summary
            .chars()
            .filter(|c| ('一'..='鿿').contains(c))
            .collect();
        let kind = [
            "支付宝转账",
            "无卡支付",
            "工资",
            "转账",
            "购汇还款",
            "撤销交易",
            "个人购汇",
            "跨境汇款",
            "利息",
            "基金购买",
            "基金赎回",
            "他行汇入",
            "银联入账",
            "预约购汇",
            "网转",
            "跨行汇款",
        ]
        .into_iter()
        .find(|p| subsequence(p, &clean))
        .unwrap_or(&clean);
        if !kind.is_empty()
            && ["基金快速赎回", "基金赎回", "基金购买"]
                .iter()
                .any(|p| subsequence(p, &party))
        {
            party = "中国工商银行股份有限公司基金清算专户".into();
        }
        put(m, "summary", kind);
        put(m, "_raw_cp", &party);
        put(m, "payment_method", &pdf("渠道"));
        let refund = matches!(kind, "退款" | "退货");
        let reversal = kind == "撤销交易";
        put(
            m,
            "_debit_offset_type",
            if reversal {
                "reversal"
            } else if refund {
                "refund"
            } else {
                ""
            },
        );
        m.insert("_is_refund".into(), Value::Bool(refund));
        m.insert("_is_reversal".into(), Value::Bool(reversal));
        if kind == "退货" {
            put(m, "refund_signal", "icbc_debit_return");
        }
        if positive && refund {
            put(m, "_refund_signal", "icbc_debit_refund");
        }
        return;
    }
    let description = pdf("交易场所");
    let details = format!("{summary} {party} {description}");
    let offset = if details.contains("减免年费") {
        "fee_reversal"
    } else if details.contains("刷卡金入账") || details.contains("刷卡金退款") {
        "benefit_rebate"
    } else if details.contains("返现") || details.contains("Rebate") {
        "campaign_cashback"
    } else if details.contains("退货") || details.contains("退款") {
        "merchant_refund"
    } else {
        ""
    };
    let hint = if description.is_empty() && payment(&party, "") != "银行卡" {
        &party
    } else {
        &description
    };
    let (name, note) = merchant(&party, hint);
    put(m, "summary", &summary);
    put(m, "_raw_cp", &party);
    put(m, "offset_type", offset);
    put(
        m,
        "payment_method",
        payment(&name, &note.chars().take(80).collect::<String>()),
    );
    if offset == "merchant_refund" {
        let shop = if party == "退货" && !description.is_empty() {
            &description
        } else {
            &party
        };
        let trusted = shop.chars().count() > 1
            && !matches!(shop.as_str(), "工商" | "银行" | "中国" | "请扫描二维码")
            && !shop
                .chars()
                .all(|c| space(c) || decimal(c) || matches!(c, ':' | '.' | '-'));
        m.insert("_icbc_refund_merchant_trusted".into(), Value::Bool(trusted));
        m.insert("_is_refund".into(), Value::Bool(true));
        put(m, "_refund_signal", "icbc_credit_return");
        if summary == "退货" {
            put(m, "refund_signal", "icbc_credit_return");
        }
    }
}

#[test]
fn account_suffix_starts_with_decimal_digit() {
    assert_eq!(ccb_party("银转证２３"), "银转证");
    assert_eq!(ccb_party("银转证²²"), "银转证²²");
}
