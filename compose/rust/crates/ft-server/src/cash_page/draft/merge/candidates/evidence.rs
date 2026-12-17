use super::{reject, FtResult};
use serde::de::{self, Deserializer, MapAccess, Visitor};
use serde_json::value::RawValue;
use std::collections::BTreeMap;

#[derive(PartialEq)]
enum Evidence {
    Literal(String),
    Text(String),
    Number(String, i128),
    Array(Vec<Evidence>),
    Object(BTreeMap<String, Evidence>),
}

struct Object(u8);

impl<'de> Visitor<'de> for Object {
    type Value = Evidence;
    fn expecting(&self, fmt: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        fmt.write_str("JSON object")
    }
    fn visit_map<M: MapAccess<'de>>(self, mut map: M) -> Result<Evidence, M::Error> {
        let mut fields = BTreeMap::new();
        while let Some((key, value)) = map.next_entry::<String, &RawValue>()? {
            if fields.insert(key, value).is_some() {
                return Err(de::Error::custom("duplicate key"));
            }
        }
        Ok(Evidence::Object(
            fields
                .into_iter()
                .map(|(key, value)| {
                    parse(value.get(), self.0 + 1)
                        .map(|item| (key, item))
                        .map_err(|_| de::Error::custom("invalid evidence"))
                })
                .collect::<Result<_, _>>()?,
        ))
    }
}

fn parse(raw: &str, depth: u8) -> FtResult<Evidence> {
    if depth > 64 {
        return Err(reject());
    }
    let raw = raw.trim();
    match raw.as_bytes().first() {
        Some(b'{') => serde_json::Deserializer::from_str(raw)
            .deserialize_map(Object(depth))
            .map_err(|_| reject()),
        Some(b'[') => {
            let items: Vec<&RawValue> = serde_json::from_str(raw).map_err(|_| reject())?;
            Ok(Evidence::Array(
                items
                    .into_iter()
                    .map(|item| parse(item.get(), depth + 1))
                    .collect::<FtResult<_>>()?,
            ))
        }
        Some(b'"') => Ok(Evidence::Text(
            serde_json::from_str(raw).map_err(|_| reject())?,
        )),
        _ if matches!(raw, "null" | "true" | "false") => Ok(Evidence::Literal(raw.into())),
        _ => number(raw),
    }
}

// 以十进制系数和指数比较，不展开大指数，也不把来源编号转成浮点数。
fn number(raw: &str) -> FtResult<Evidence> {
    let (base, exponent) = raw.split_once(['e', 'E']).unwrap_or((raw, "0"));
    let power: i128 = exponent.parse().map_err(|_| reject())?;
    let unsigned = base.strip_prefix('-').unwrap_or(base);
    let (integer, fraction) = unsigned.split_once('.').unwrap_or((unsigned, ""));
    let digits = format!("{integer}{fraction}");
    let significant = digits.trim_start_matches('0');
    if significant.is_empty() {
        return Ok(Evidence::Number("0".into(), 0));
    }
    let coefficient = significant.trim_end_matches('0');
    let zeros = significant.len() - coefficient.len();
    let power = power
        .checked_add(zeros as i128 - fraction.len() as i128)
        .ok_or_else(reject)?;
    let sign = if base.starts_with('-') { "-" } else { "" };
    Ok(Evidence::Number(format!("{sign}{coefficient}"), power))
}

pub(super) fn equivalent(left: &str, right: &str) -> FtResult<bool> {
    let decode = |text: &str| {
        let value: &RawValue = serde_json::from_str(text).map_err(|_| reject())?;
        parse(value.get(), 0)
    };
    Ok(decode(left)? == decode(right)?)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn structural_comparison_preserves_array_order_types_and_precision() {
        assert!(equivalent(
            r#"{"a": [1e2, -0, {"x":"y"}], "b":true}"#,
            r#"{"b":true,"a":[100.0,0,{"x":"\u0079"}]}"#
        )
        .unwrap());
        assert!(!equivalent("[1,2]", "[2,1]").unwrap());
        assert!(!equivalent("true", "1").unwrap());
        assert!(!equivalent(r#""1""#, "1").unwrap());
        assert!(!equivalent("1e-100000000", "1e-100000001").unwrap());
        assert!(!equivalent(
            "9007199254740993.000000000000000001",
            "9007199254740993.000000000000000002"
        )
        .unwrap());
        assert!(equivalent(r#"{"a":1,"a":2}"#, r#"{"a":2}"#).is_err());
        let nested = format!("{}0{}", "[".repeat(66), "]".repeat(66));
        assert!(equivalent(&nested, &nested).is_err());
    }
}
