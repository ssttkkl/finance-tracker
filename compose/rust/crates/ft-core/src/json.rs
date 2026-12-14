//! 规范 JSON：键序稳定（依赖 `serde_json` 的 `preserve_order`），并提供结论摘要口径。

use serde_json::{Map, Value};
use sha2::{Digest, Sha256};

/// 按插入顺序构造对象；序列化后即规范文本。
pub fn object(entries: impl IntoIterator<Item = (&'static str, Value)>) -> Value {
    let mut map = Map::new();
    for (key, value) in entries {
        map.insert(key.to_string(), value);
    }
    Value::Object(map)
}

/// 规范文本：紧凑序列化，不排序键（顺序即构造顺序）。
pub fn canonical_text(value: &Value) -> String {
    serde_json::to_string(value).expect("serde_json::Value 序列化不会失败")
}

/// 规范文本的 SHA-256 十六进制摘要。
pub fn sha256_hex(text: &str) -> String {
    let mut hasher = Sha256::new();
    hasher.update(text.as_bytes());
    format!("{:x}", hasher.finalize())
}

pub fn canonical_digest(value: &Value) -> String {
    sha256_hex(&canonical_text(value))
}

#[cfg(test)]
mod tests {
    use super::*;
    use serde_json::json;

    #[test]
    fn keeps_insertion_order() {
        let value = object([
            ("b", json!(1)),
            ("a", json!([1, 2, 3])),
            ("c", Value::Null),
        ]);
        assert_eq!(canonical_text(&value), r#"{"b":1,"a":[1,2,3],"c":null}"#);
    }

    #[test]
    fn digests_are_stable() {
        let value = object([("z", json!("值")), ("a", json!(0.5))]);
        assert_eq!(canonical_digest(&value), canonical_digest(&value.clone()));
        assert_eq!(canonical_digest(&value).len(), 64);
    }
}
