//! 收支命令的金额使用文本，编号和版本号可使用整数。每个对象内的字段必须唯一。
use serde::de::{self, Deserialize, MapAccess, SeqAccess, Visitor};
use serde_json::{Map, Value};

pub fn command_object(bytes: &[u8]) -> Option<Value> {
    let Field(value) = serde_json::from_slice(bytes).ok()?;
    value.is_object().then_some(value)
}

struct Field(Value);
struct ReadField;

impl<'de> Deserialize<'de> for Field {
    fn deserialize<D: serde::Deserializer<'de>>(d: D) -> Result<Self, D::Error> {
        d.deserialize_any(ReadField)
    }
}

impl<'de> Visitor<'de> for ReadField {
    type Value = Field;

    fn expecting(&self, f: &mut std::fmt::Formatter) -> std::fmt::Result {
        f.write_str("cash command field")
    }

    fn visit_bool<E>(self, value: bool) -> Result<Field, E> {
        Ok(Field(value.into()))
    }

    fn visit_str<E>(self, value: &str) -> Result<Field, E> {
        Ok(Field(value.into()))
    }

    fn visit_unit<E>(self) -> Result<Field, E> {
        Ok(Field(Value::Null))
    }

    fn visit_u64<E>(self, value: u64) -> Result<Field, E> {
        Ok(Field(value.into()))
    }

    fn visit_i64<E>(self, value: i64) -> Result<Field, E> {
        Ok(Field(value.into()))
    }

    fn visit_map<M: MapAccess<'de>>(self, mut map: M) -> Result<Field, M::Error> {
        let mut fields = Map::new();
        while let Some(key) = map.next_key::<String>()? {
            if fields.contains_key(&key) {
                return Err(de::Error::custom("duplicate field"));
            }
            fields.insert(key, map.next_value::<Field>()?.0);
        }
        Ok(Field(Value::Object(fields)))
    }

    fn visit_seq<S: SeqAccess<'de>>(self, mut seq: S) -> Result<Field, S::Error> {
        let mut items = Vec::new();
        while let Some(Field(item)) = seq.next_element()? {
            items.push(item);
        }
        Ok(Field(Value::Array(items)))
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn rejects_duplicates_inside_each_object() {
        for invalid in [
            r#"{"note":null,"note":null}"#,
            r#"{"patch":{"parts":[{"amount":"1","am\u006funt":"2"}]}}"#,
            r#"["1","2"]"#,
            r#"{"patch":{}} {}"#,
        ] {
            assert!(command_object(invalid.as_bytes()).is_none());
        }
    }

    #[test]
    fn keeps_exact_values_and_order_for_receipts() {
        let input = r#"{"revision":9007199254740993,"note":null,"parts":[{"amount":"-20.00"},{"amount":"-28"}],"done":false}"#;
        assert_eq!(command_object(input.as_bytes()).unwrap().to_string(), input);
    }
}
