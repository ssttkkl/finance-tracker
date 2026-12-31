use super::*;
use regex_lite::Regex;
use std::sync::LazyLock;

fn bank_label(label: &str) -> Option<String> {
    static BANK: LazyLock<Regex> = LazyLock::new(|| {
        Regex::new(r"^([一-鿿]+银行)([一-鿿]*卡)?(?:[（(](?:尾号)?([0-9]{4})[）)]|尾号([0-9]{4})|([0-9]{4}))?$").unwrap()
    });
    let compact = label.chars().filter(|c| !space(*c)).collect::<String>();
    let caps = BANK.captures(&compact)?;
    let name = &caps[1];
    let mut result = if name == "中国银行" {
        name
    } else {
        name.strip_prefix("中国").unwrap_or(name)
    }
    .to_owned();
    if let Some(kind) = caps.get(2) {
        result.push_str(kind.as_str());
    }
    if let Some(tail) = (3..=5).find_map(|n| caps.get(n)) {
        result.push_str(&format!("({})", tail.as_str()));
    }
    Some(result)
}

pub(crate) fn without_installment(value: &str) -> std::borrow::Cow<'_, str> {
    // 整段移除期数，不能把原有卡尾和期数连在一起，也不能拼接不相邻的卡号数字。
    const TERM: &str = r"(?:[（(]\s*\d+\s*期\s*[）)]|\d+\s*期)";
    static END: LazyLock<Regex> =
        LazyLock::new(|| super::pattern(&format!(r"\s*(?:分期(?:\s*{TERM})?|{TERM})$")));
    static MARKER: LazyLock<Regex> =
        LazyLock::new(|| super::pattern(r"([卡行])\s*分期\s*([（(]|尾号|[0-9])"));
    static BEFORE_TAIL: LazyLock<Regex> = LazyLock::new(|| {
        super::pattern(
            r"\s*[（(]?\s*\d+\s*期\s*[）)]?\s*([（(]\s*(?:尾号)?\s*[0-9]{4}\s*[）)]|(?:尾号)?\s*[0-9]{4})$",
        )
    });
    let value = value.trim_matches(space);
    if !value.contains('期') {
        return std::borrow::Cow::Borrowed(value);
    }
    let base = END.find(value).map_or(value, |m| &value[..m.start()]);
    let base = MARKER.replace(base, "$1$2");
    if !base.contains('期') {
        return base;
    }
    std::borrow::Cow::Owned(BEFORE_TAIL.replace(&base, "$1").into_owned())
}

const AMOUNT: &str =
    r"(?:[¥￥]\s*[+-]?[0-9][0-9,]*(?:\.[0-9]+)?|[+-]?[0-9][0-9,]*(?:\.[0-9]+)?\s*元)";
fn part(value: &str) -> String {
    static GROUP: LazyLock<Regex> =
        LazyLock::new(|| super::pattern(&format!(r"[（(\[【]\s*({AMOUNT})\s*[）)\]】]")));
    static SUFFIX: LazyLock<Regex> = LazyLock::new(|| super::pattern(&format!("{AMOUNT}$")));
    let value = value.trim_matches(space);
    let token = GROUP.replace_all(value.strip_prefix("云闪付-").unwrap_or(value), "$1");
    let token = token.trim_matches(space);
    let (label, suffix) =
        token.split_at(SUFFIX.find(token).map(|m| m.start()).unwrap_or(token.len()));
    let label = without_installment(label);
    bank_label(&label).unwrap_or_else(|| label.into_owned()) + suffix
}

fn wealth<'a>(desc: &str, method: &'a str) -> &'a str {
    if desc.contains("转出到银行卡") && desc.contains("余额宝")
        || desc.contains("余额宝-转出到余额")
    {
        "余额宝"
    } else if desc.contains("转出到银行卡") && desc.contains("余利宝") {
        "余利宝"
    } else if desc.contains("支付宝转入到余利宝") || desc.contains("余额宝-单次转入")
    {
        method
    } else if desc.contains("收益发放") && desc.contains("余额宝")
        || desc.contains("卖出至余额宝")
        || method.starts_with("余额宝")
    {
        "余额宝"
    } else if method.starts_with("余利宝") {
        "余利宝"
    } else {
        method
    }
}

pub(super) fn explain(m: &mut Metadata, c: &Cells, wechat: bool, amount: Option<&Amount>) {
    // 一段手填原文可能混有另一渠道的列。完整账单才使用该渠道支持的别名。
    let statement = c.contains_key(if wechat {
        "交易单号"
    } else {
        "交易订单号"
    });
    let field = |names: &[&str]| {
        if !statement {
            return text(c, names[0]);
        }
        names
            .iter()
            .find_map(|key| c.get(*key))
            .map(|s| s.trim_matches(space))
            .unwrap_or_default()
    };
    let direction = field(crate::tabular::DIRECTION);
    if wechat {
        let status = field(crate::tabular::WECHAT_STATUS);
        let kind = text(c, "交易类型");
        let method = if kind == crate::record_type::WECHAT_WITHDRAWAL
            && !crate::record_type::income_direction(direction)
        {
            "零钱"
        } else {
            field(crate::tabular::WECHAT_METHOD)
        };
        let method = method.strip_prefix("云闪付-").unwrap_or(method);
        put(m, "txn_type", kind);
        put(m, "txn_id", text(c, "交易单号"));
        put(m, "merchant_order_id", text(c, "商户单号"));
        put(m, "platform_status", status);
        put(m, "status", status);
        put(m, "_wechat_direction", direction);
        put(
            m,
            "payment_method",
            bank_label(method).as_deref().unwrap_or(method),
        );
        if status.contains("退款") && !crate::record_type::wechat_original_payment(kind, direction)
        {
            put(m, "_refund_signal", "wechat_status");
        }
        return;
    }
    let status = field(crate::tabular::ALIPAY_STATUS);
    let kind = field(crate::tabular::CATEGORY);
    let party = text(c, "交易对方");
    let hint = text(c, "商品说明");
    let (_, description) = merchant::merchant(party, if hint.is_empty() { party } else { hint });
    let method = field(crate::tabular::ALIPAY_METHOD);
    let method = if amount.is_some() {
        wealth(&description, method)
    } else {
        method
    };
    let refund = if status == "退款成功" {
        "alipay_status"
    } else if kind == "退款" && direction == "不计收支" {
        "alipay_category_nocount"
    } else if description.contains("退款") {
        "alipay_desc"
    } else {
        ""
    };
    put(m, "txn_type", kind);
    put(m, "txn_id", text(c, "交易订单号"));
    put(m, "merchant_order_id", text(c, "商家订单号"));
    put(m, "platform_status", status);
    put(m, "_alipay_direction", direction);
    let card = amount
        .filter(|a| statement && a.negative() && method.contains(['&', '¥', '￥', '元']))
        .and_then(|total| crate::funding::single_alipay_card(method, total));
    if let Some(card) = card {
        put(m, "payment_card", &card);
    }
    put(
        m,
        "payment_method",
        &method.split('&').map(part).collect::<Vec<_>>().join("&"),
    );
    put(m, "_refund_signal", refund);
}
