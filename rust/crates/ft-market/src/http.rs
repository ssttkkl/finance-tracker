use crate::SourceError;
use reqwest::{Client, Response};
use serde::de::{Deserialize, Deserializer, MapAccess, Visitor};
use serde_json::value::RawValue;
use std::collections::{BTreeMap, BTreeSet};

const MAX_BODY: usize = 64 * 1024;

pub fn client(agent: &'static str) -> Result<Client, SourceError> {
    Client::builder()
        .https_only(!cfg!(test))
        .no_proxy()
        .no_gzip()
        .redirect(reqwest::redirect::Policy::none())
        .retry(reqwest::retry::never())
        .user_agent(agent)
        .build()
        .map_err(|_| SourceError)
}

// 传输中断允许汇率源按原规则回看前一日，超过上限则直接拒绝本次请求。
pub async fn body(mut response: Response) -> Result<Option<Vec<u8>>, SourceError> {
    if response
        .content_length()
        .is_some_and(|n| n > MAX_BODY as u64)
    {
        return Err(SourceError);
    }
    let mut body = Vec::new();
    loop {
        let part = match response.chunk().await {
            Ok(None) => break,
            Ok(Some(part)) => part,
            Err(_) => return Ok(None),
        };
        if part.len() > MAX_BODY - body.len() {
            return Err(SourceError);
        }
        body.extend_from_slice(&part);
    }

    Ok(Some(body))
}

// 同一字段有不同取值时，不能根据 JSON 字段顺序选取。
pub struct Object<'a> {
    fields: BTreeMap<String, &'a RawValue>,
    duplicates: BTreeSet<String>,
}

impl<'a> Object<'a> {
    pub fn unique(self) -> Result<BTreeMap<String, &'a RawValue>, SourceError> {
        self.duplicates
            .is_empty()
            .then_some(self.fields)
            .ok_or(SourceError)
    }

    pub fn field(&self, id: &str) -> Result<Option<&'a RawValue>, SourceError> {
        if self.duplicates.contains(id) {
            return Err(SourceError);
        }
        Ok(self.fields.get(id).copied())
    }
}

impl<'de> Deserialize<'de> for Object<'de> {
    fn deserialize<D: Deserializer<'de>>(d: D) -> Result<Self, D::Error> {
        struct Fields;
        impl<'de> Visitor<'de> for Fields {
            type Value = Object<'de>;
            fn expecting(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
                f.write_str("JSON object")
            }
            fn visit_map<M: MapAccess<'de>>(self, mut map: M) -> Result<Self::Value, M::Error> {
                let mut fields = BTreeMap::new();
                let mut duplicates = BTreeSet::new();
                while let Some((key, value)) = map.next_entry::<String, &RawValue>()? {
                    if fields.insert(key.clone(), value).is_some() {
                        duplicates.insert(key);
                    }
                }
                Ok(Object { fields, duplicates })
            }
        }
        d.deserialize_map(Fields)
    }
}

// JSON 数字也必须按原文读取，经过浮点数会丢失精度和末尾的零。
pub fn number(raw: &RawValue) -> Result<String, SourceError> {
    if raw.get().starts_with('"') {
        serde_json::from_str(raw.get()).map_err(|_| SourceError)
    } else {
        Ok(raw.get().to_owned())
    }
}
