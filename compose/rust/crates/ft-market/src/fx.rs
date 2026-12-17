use super::{ExchangeRates, SourceError};
use crate::http::{self, number, Object};
use chrono::{Datelike, NaiveDate};
use ft_core::{
    cash::Amount,
    investment::valuation::{Decimal, Pair},
};
use hashlink::LinkedHashMap;
use reqwest::{Client, StatusCode};
use std::sync::Mutex;
use tokio::time::{timeout_at, Instant};

#[cfg(test)]
mod tests;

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
        let client = http::client("ft-fx/1.0")?;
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
        let Ok(response) = self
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
        let Some(body) = http::body(response).await? else {
            return Ok(Response::Transient);
        };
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

fn decode(
    body: &[u8],
    pair: &Pair,
    day: NaiveDate,
    original: NaiveDate,
) -> Result<Response, SourceError> {
    let Some(table) = serde_json::from_slice::<Option<Object>>(body).map_err(|_| SourceError)?
    else {
        return Ok(Response::NoData);
    };
    let table = table.unique()?;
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
    let rates = serde_json::from_str::<Object>(raw.get())
        .map_err(|_| SourceError)?
        .unique()?;
    let Some(raw) = rates.get(&pair.target) else {
        return Ok(Response::Missing);
    };
    let value = number(raw)?;
    Decimal::rate(&value).ok_or(SourceError)?;
    Ok(Response::Rate(value))
}
