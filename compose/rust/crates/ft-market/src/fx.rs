use super::{ExchangeRates, SourceError};
use chrono::{Datelike, NaiveDate};
use ft_core::{
    cash::Amount,
    investment::valuation::{Decimal, Pair},
};
use hashlink::LinkedHashMap;
use reqwest::{Client, StatusCode};
use serde::de::{self, Deserialize, Deserializer, MapAccess, Visitor};
use serde_json::value::RawValue;
use std::{collections::BTreeMap, sync::Mutex};
use tokio::time::{timeout_at, Instant};

#[cfg(test)]
mod tests;

const MAX_BODY: usize = 64 * 1024;
const CACHE_SIZE: usize = 4096;
const LOOKBACK: usize = 5;
type Cache = LinkedHashMap<(NaiveDate, Pair), Option<String>>;

/// 每个服务进程共用同一实例。缓存不含用户数据，也不参与账本写入。
pub struct FxRates {
    client: Client,
    endpoint: String,
    cache: Mutex<Cache>,
}

enum Response {
    Rate(String),
    Missing,
    NoData,
    Transient,
}

impl FxRates {
    pub fn new() -> Result<Self, SourceError> {
        let client = Client::builder()
            .https_only(!cfg!(test))
            .no_proxy()
            .no_gzip()
            .redirect(reqwest::redirect::Policy::none())
            .retry(reqwest::retry::never())
            .user_agent("ft-fx/1.0")
            .build()
            .map_err(|_| SourceError)?;
        Ok(Self {
            client,
            endpoint: "https://api.frankfurter.dev/v1".into(),
            cache: Mutex::new(Cache::new()),
        })
    }

    async fn fetch(
        &self,
        pair: &Pair,
        day: NaiveDate,
        original: NaiveDate,
    ) -> Result<Response, SourceError> {
        let Ok(mut response) = self
            .client
            .get(format!("{}/{day}", self.endpoint))
            .header(reqwest::header::ACCEPT, "application/json")
            .query(&[("base", &pair.base), ("symbols", &pair.target)])
            .send()
            .await
        else {
            return Ok(Response::Transient);
        };
        match response.status() {
            StatusCode::NOT_FOUND | StatusCode::NO_CONTENT => return Ok(Response::NoData),
            StatusCode::OK => {}
            status if status.is_server_error() => return Ok(Response::Transient),
            _ => return Err(SourceError),
        }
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
                Err(_) => return Ok(Response::Transient),
            };
            if part.len() > MAX_BODY - body.len() {
                return Err(SourceError);
            }
            body.extend_from_slice(&part);
        }
        if body.iter().all(u8::is_ascii_whitespace) {
            return Ok(Response::Transient);
        }
        decode(&body, pair, day, original)
    }

    async fn lookup(
        &self,
        pair: &Pair,
        mut day: NaiveDate,
        deadline: Instant,
    ) -> Result<Option<String>, SourceError> {
        let mut transient = false;
        let original = day;
        for _ in 0..=LOOKBACK {
            if Instant::now() >= deadline {
                return Err(SourceError);
            }
            match self.fetch(pair, day, original).await? {
                Response::Rate(value) => return Ok(Some(value)),
                Response::Missing => break,
                Response::NoData => {}
                Response::Transient => transient = true,
            }
            let Some(previous) = day.pred_opt().filter(|d| d.year() > 0) else {
                break;
            };
            day = previous;
        }
        if transient {
            Err(SourceError)
        } else {
            Ok(None)
        }
    }
}

fn currency(value: &str) -> Option<String> {
    (value.len() == 3 && value.bytes().all(|b| b.is_ascii_alphabetic()))
        .then(|| value.to_ascii_uppercase())
}

impl ExchangeRates for FxRates {
    async fn fx(&self, pair: &Pair, day: NaiveDate, deadline: Instant) -> Option<String> {
        if Instant::now() >= deadline || !(1..=9999).contains(&day.year()) {
            return None;
        }
        let pair = Pair {
            base: currency(&pair.base)?,
            target: currency(&pair.target)?,
        };
        if pair.base == pair.target {
            return Some("1".into());
        }
        let key = (day, pair);
        if let Some(value) = self.cache.lock().ok()?.to_back(&key) {
            return value.clone();
        }
        let value = timeout_at(deadline, self.lookup(&key.1, day, deadline))
            .await
            .ok()?
            .ok()?;
        if Instant::now() >= deadline {
            return None;
        }
        let mut cache = self.cache.lock().ok()?;
        // 并发返回的空表不能覆盖已收到的有效汇率。
        if let Some(Some(existing)) = cache.to_back(&key) {
            return Some(existing.clone());
        }
        cache.insert(key, value.clone());
        if cache.len() > CACHE_SIZE {
            cache.pop_front();
        }
        value
    }
}

// 同一币种出现多个汇率时，不能根据 JSON 字段顺序选取。
struct Object<'a>(BTreeMap<String, &'a RawValue>);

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
                while let Some((key, value)) = map.next_entry::<String, &RawValue>()? {
                    if fields.insert(key, value).is_some() {
                        return Err(de::Error::custom("duplicate key"));
                    }
                }
                Ok(Object(fields))
            }
        }
        d.deserialize_map(Fields)
    }
}

// JSON 数字也必须按原文读取，经过浮点数会丢失精度和末尾的零。
fn number(raw: &RawValue) -> Result<String, SourceError> {
    if raw.get().starts_with('"') {
        serde_json::from_str(raw.get()).map_err(|_| SourceError)
    } else {
        Ok(raw.get().to_owned())
    }
}

fn decode(
    body: &[u8],
    pair: &Pair,
    day: NaiveDate,
    original: NaiveDate,
) -> Result<Response, SourceError> {
    let Some(Object(table)) =
        serde_json::from_slice::<Option<Object>>(body).map_err(|_| SourceError)?
    else {
        return Ok(Response::NoData);
    };
    if let Some(base) = table.get("base") {
        if serde_json::from_str::<String>(base.get()).map_err(|_| SourceError)? != pair.base {
            return Err(SourceError);
        }
    }
    if let Some(date) = table.get("date") {
        let effective = serde_json::from_str::<NaiveDate>(date.get()).map_err(|_| SourceError)?;
        if effective.year() <= 0
            || effective > day
            || (original - effective).num_days() > LOOKBACK as i64
        {
            return Err(SourceError);
        }
    }
    if let Some(amount) = table.get("amount") {
        let amount = number(amount)?;
        if amount.len() > 256
            || Amount::from_fact(&amount).map_err(|_| SourceError)?
                != Amount::from_fact("1").map_err(|_| SourceError)?
        {
            return Err(SourceError);
        }
    }
    let raw = table.get("rates").ok_or(SourceError)?;
    let Object(rates) = serde_json::from_str(raw.get()).map_err(|_| SourceError)?;
    let Some(raw) = rates.get(&pair.target) else {
        return Ok(Response::Missing);
    };
    let value = number(raw)?;
    Decimal::rate(&value).ok_or(SourceError)?;
    Ok(Response::Rate(value))
}
