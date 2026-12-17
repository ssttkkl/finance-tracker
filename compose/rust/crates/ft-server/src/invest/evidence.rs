//! 投资流水只展示受限来源摘要。
use serde::Serialize;
use serde_json::{
    value::{to_raw_value, RawValue},
    Value,
};
use std::collections::BTreeMap;

type Snapshot = BTreeMap<String, Box<RawValue>>;

#[derive(Serialize)]
pub(crate) struct InvestmentEvidence {
    pub event: Value,
    pub source_snapshot: Option<Snapshot>,
    pub funding_relations: Vec<Value>,
}

// 输入是解析器已验证的 JSON 值。保留整数原文，避免大整数经过浮点数。
fn integer(text: &str) -> bool {
    text.trim_start_matches('-')
        .bytes()
        .all(|b| b.is_ascii_digit())
}

fn safe_field(value: Box<RawValue>) -> Option<Box<RawValue>> {
    let text = value.get();
    if matches!(text, "true" | "false") || integer(text) {
        return Some(value);
    }
    if text.starts_with('"') {
        let s = serde_json::from_str::<String>(text).ok()?;
        return (s.chars().count() <= 160).then_some(value);
    }
    let items = serde_json::from_str::<Vec<&RawValue>>(text).ok()?;
    let mut remaining: usize = 320;
    let mut rendered = Vec::new();
    for item in items {
        let text = match item.get() {
            "true" => "True".to_owned(),
            "false" => "False".to_owned(),
            n if integer(n) => n.to_owned(),
            s => serde_json::from_str::<String>(s).ok()?,
        };
        remaining = remaining.checked_sub(text.chars().count())?;
        rendered.push(text);
    }
    to_raw_value(&rendered).ok()
}

pub(crate) fn source_snapshot(raw: Option<&str>) -> Option<Snapshot> {
    let input = serde_json::from_str::<Snapshot>(raw?).ok()?;
    let mut snapshot = Snapshot::new();
    for (key, value) in input {
        if matches!(
            key.as_str(),
            "action"
                | "action_raw"
                | "ticker"
                | "symbol"
                | "quantity"
                | "shares"
                | "price"
                | "unit_price"
                | "amount"
                | "currency"
                | "commission"
                | "commission_asset"
                | "fee"
                | "fees"
                | "record_type"
                | "record_subtype"
                | "description"
                | "transaction_type"
                | "type"
                | "原始文本单元"
        ) {
            if let Some(safe) = safe_field(value) {
                snapshot.insert(key, safe);
            }
        }
    }
    (!snapshot.is_empty()).then_some(snapshot)
}

#[cfg(test)]
mod tests {
    use super::*;
    use serde_json::json;
    #[test]
    fn restricted_snapshot() {
        let input = json!({"password":"not-for-display","api-key":"private","ticker":"ABC",
            "amount":1.5,"fees":[1,false,"1.25"],"action":true,"type":null,"price":{"secret":"private"},
            "description":"字".repeat(161),"原始文本单元":["a",{"secret":"private"}],"action_raw":"🧾".repeat(160)});
        let read = |v: Value| source_snapshot(Some(&v.to_string()));
        assert_eq!(
            serde_json::to_value(read(input)).unwrap(),
            json!({"ticker":"ABC","fees":["1","False","1.25"],"action":true,"action_raw":"🧾".repeat(160)})
        );
        assert!(read(json!({"fees":["字".repeat(320)]})).is_some());
        for item in [
            json!({"fees":["字".repeat(320),"x"]}),
            json!({"action":[1.5]}),
            json!({"secret":"x"}),
            json!([1]),
            Value::Null,
        ] {
            assert!(read(item).is_none());
        }
        let raw = r#"{"quantity":12345678901234567890123456789012345678}"#;
        assert_eq!(
            serde_json::to_string(&source_snapshot(Some(raw))).unwrap(),
            raw
        );
    }
}
