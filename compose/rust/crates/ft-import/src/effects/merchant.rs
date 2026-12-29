use super::space;
use regex_lite::Regex;
use std::sync::LazyLock;

const BRANDS: &[(&[&str], &str)] = &[
    (&["滴滴", "嘀嘀", "广州骑安", "先乘车后付款"], "滴滴"),
    (
        &["高德打车", "高德地图", "高德信息技术", "高德云信"],
        "高德",
    ),
    (&["麦当劳"], "麦当劳"),
    (&["汉堡王"], "汉堡王"),
    (&["肯德基", "KFC"], "肯德基"),
    (&["必胜客"], "必胜客"),
    (&["海底捞"], "海底捞"),
    (&["食其家"], "食其家"),
    (&["争鲜寿司"], "争鲜寿司"),
    (&["和府捞面"], "和府捞面"),
    (&["袁记云饺"], "袁记云饺"),
    (&["霸王茶姬"], "霸王茶姬"),
    (&["茶百道"], "茶百道"),
    (&["瑞幸咖啡", "luckin", "瑞幸", "luckincoffee"], "瑞幸咖啡"),
    (&["奈雪"], "奈雪"),
    (&["星巴克", "starbucks"], "星巴克"),
    (&["LINLEE", "林里"], "LINLEE林里"),
    (&["便利蜂", "梦想蜂"], "便利蜂"),
    (&["7-11", "7-ELEVEN"], "7-11"),
    (&["喜家德"], "喜家德"),
    (&["新又好", "NewUhoo"], "新又好"),
    (&["西部马华"], "西部马华"),
    (&["立普世"], "立普世"),
    (&["小红书"], "小红书"),
    (&["bilibili", "哔哩哔哩", "B站", "b站"], "B站"),
    (&["DeepSeek", "深度求索"], "DeepSeek"),
    (&["携程", "去哪儿"], "携程"),
    (&["飞猪"], "飞猪"),
    (&["首开易生活", "预付费充电"], "首开易生活"),
    (&["哈啰好物", "上海钧哈", "哈啰", "电动车租车"], "哈啰"),
    (&["美团平台商户", "新渔阳滑雪场"], "美团"),
    (&["先骑后付"], "美团"),
    (&["北京象鲜科技", "小象超市", "美团买菜"], "美团"),
    (&["三快在线", "三快科技"], "美团"),
    (&["微信红包", "群收款", "转账"], "微信"),
    (&["猫眼"], "猫眼"),
    (&["Steam"], "Steam"),
    (&["PIXIV", "FANBOX", "pixiv"], "pixiv"),
    (&["中国电信"], "中国电信"),
    (&["杭州乐读", "网易云音乐"], "网易云音乐"),
    (&["天猫"], "天猫"),
    (&["淘宝"], "淘宝"),
    (&["拼多多"], "拼多多"),
    (&["京东", "京东超市"], "京东"),
];
const PAYMENTS: &[(&str, &str)] = &[
    ("美团支付", "美团支付"),
    ("京东支付", "京东支付"),
    ("财付通(银联云闪付)", "银联云闪付"),
    ("财付通", "微信支付"),
    ("支付宝", "支付宝"),
    ("网银在线", "网银在线"),
    ("Apple.com/bill", "Apple Pay"),
    ("Apple Pay", "Apple Pay"),
    ("拼多多支付", "拼多多支付"),
    ("程支付", "携程"),
    ("抖音支付", "抖音支付"),
    ("银联云闪付", "银联云闪付"),
    ("云闪付", "云闪付"),
];
pub(super) fn payment(party: &str, description: &str) -> &'static str {
    let haystack = format!("{party} {description}").to_lowercase();
    PAYMENTS
        .iter()
        .find(|(keyword, _)| haystack.contains(&keyword.to_lowercase()))
        .map(|(_, name)| *name)
        .unwrap_or("银行卡")
}
fn platform(value: &str) -> &str {
    ["美团App", "饿了么", "大众点评", "高德团购"]
        .iter()
        .find_map(|s| value.strip_prefix(s))
        .map(|s| s.trim_start_matches(space))
        .filter(|s| !s.is_empty())
        .unwrap_or(value)
}
fn leftover(party: &str, brand: &str) -> String {
    let Some((terms, _)) = BRANDS.iter().find(|(_, b)| *b == brand) else {
        return String::new();
    };
    let mut terms = terms.to_vec();
    terms.sort_by_key(|t| std::cmp::Reverse(t.chars().count()));
    let mut clean = party.to_owned();
    for term in terms {
        if clean.to_lowercase().contains(&term.to_lowercase()) {
            clean = Regex::new(&format!("(?i){}", regex_lite::escape(term)))
                .unwrap()
                .replace_all(&clean, "")
                .into_owned();
        }
    }
    let name = platform(&clean);
    let name = [
        "自营旗舰店",
        "官方旗舰店",
        "旗舰店",
        "官方店",
        "专卖店",
        "专营店",
    ]
    .iter()
    .find_map(|s| name.strip_suffix(s))
    .unwrap_or(name);
    name.trim_start_matches(|c| space(c) || "（(【[、,，-—".contains(c))
        .trim_end_matches(|c| space(c) || "）)】]、,，-—".contains(c))
        .to_owned()
}

pub(super) fn merchant(raw: &str, hint: &str) -> (String, String) {
    static INSTALLMENT: LazyLock<Regex> = LazyLock::new(|| super::pattern(r"^\d+/\d+\s*"));
    static LOCATION: LazyLock<Regex> = LazyLock::new(|| Regex::new(r"[（(][^)）]*[)）]").unwrap());
    let description = hint.chars().take(80).collect::<String>();
    if raw.is_empty() {
        return (raw.into(), description);
    }
    let stripped = INSTALLMENT.replace(raw, "");
    let party = [
        "美团支付-",
        "京东支付-",
        "财付通(银联云闪付)",
        "财付通-",
        "支付宝-",
        "网银在线-",
        "拼多多支付-",
        "程支付-",
        "抖音支付-",
    ]
    .iter()
    .find_map(|p| stripped.strip_prefix(p))
    .map(|s| s.trim_start_matches('-'))
    .unwrap_or(&stripped);
    let query = format!("{party} {description}")
        .to_lowercase()
        .replace("北京东子", "");
    let Some((_, brand)) = BRANDS
        .iter()
        .find(|(terms, _)| terms.iter().any(|k| query.contains(&k.to_lowercase())))
    else {
        return (platform(party).into(), description);
    };
    if party.contains("先骑后付") {
        return (
            "美团".into(),
            if description.is_empty() {
                "先骑后付".into()
            } else {
                format!("先骑后付|{description}")
            },
        );
    }
    if !description.is_empty() {
        if matches!(*brand, "淘宝" | "天猫") {
            let store = ["外卖订单", "订单", "购物车"]
                .iter()
                .filter_map(|s| description.find(s))
                .filter(|&n| n > 0)
                .min()
                .map(|n| description[..n].trim_matches([' ', '·', '-', '—']))
                .unwrap_or(&description);
            if !matches!(store, "超级吃货卡" | "外卖红包") && !store.starts_with("淘宝")
            {
                let name = LOCATION
                    .replace_all(store, "")
                    .trim_matches(space)
                    .to_owned();
                if name.chars().count() >= 2 {
                    return (name, description);
                }
            }
        } else if *brand == "高德" {
            if let Some((name, _)) = description.split_once("-高德地图") {
                return (name.trim_matches(space).into(), description);
            }
        }
    }
    if description.is_empty() || description == raw {
        let rest = leftover(party, brand);
        if !rest.is_empty() {
            return ((*brand).into(), rest);
        }
    }
    ((*brand).into(), description)
}
