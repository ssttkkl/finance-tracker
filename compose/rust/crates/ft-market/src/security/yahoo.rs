use super::{Listing, ResultQuote};
use crate::{http, SourceError};
use chrono::{DateTime, Datelike, FixedOffset};
use chrono_tz::Tz;
use ft_core::investment::valuation::{Decimal, Quote};
use serde::Deserialize;
use serde_json::value::RawValue;
use std::collections::BTreeMap;

type Fields<'a> = BTreeMap<String, &'a RawValue>;
type Moment = DateTime<FixedOffset>;
fn read<'a, T: Deserialize<'a>>(raw: &'a RawValue) -> Result<T, SourceError> {
    serde_json::from_str(raw.get()).map_err(|_| SourceError)
}
fn fields(raw: &RawValue) -> Result<Fields<'_>, SourceError> {
    read::<http::Object>(raw)?.unique()
}
fn get<'a>(map: &Fields<'a>, key: &str) -> Result<&'a RawValue, SourceError> {
    map.get(key).copied().ok_or(SourceError)
}
fn first<'a>(map: &Fields<'a>, key: &str) -> Result<Fields<'a>, SourceError> {
    let entries: Vec<&RawValue> = read(get(map, key)?)?;
    let [entry] = entries.as_slice() else {
        return Err(SourceError);
    };
    fields(entry)
}
fn epoch(raw: &RawValue) -> Result<Moment, SourceError> {
    let seconds = http::number(raw)?.parse().map_err(|_| SourceError)?;
    DateTime::from_timestamp(seconds, 0)
        .filter(|at| (1..=9999).contains(&at.year()))
        .map(|at| at.fixed_offset())
        .ok_or(SourceError)
}
fn price(raw: &RawValue) -> Result<String, SourceError> {
    let value = http::number(raw)?;
    Decimal::price(&value).map(|_| value).ok_or(SourceError)
}
fn extract<'a>(
    body: &'a [u8],
    listing: &Listing,
) -> Result<Option<(Fields<'a>, Fields<'a>)>, SourceError> {
    let response: http::Object = serde_json::from_slice(body).map_err(|_| SourceError)?;
    let top = response.unique()?;
    let chart = fields(get(&top, "chart")?)?;
    if top.contains_key("status_code") || chart.get("error").is_some_and(|v| v.get() != "null") {
        return Err(SourceError);
    }
    let raw = get(&chart, "result")?;
    if raw.get() == "null" {
        return Ok(None);
    }
    let entries: Vec<&RawValue> = read(raw)?;
    if entries.is_empty() {
        return Ok(None);
    }
    let [entry] = entries.as_slice() else {
        return Err(SourceError);
    };
    let data = fields(entry)?;
    let meta = fields(get(&data, "meta")?)?;
    if let Some(symbol) = meta.get("symbol") {
        if !read::<String>(symbol)?.eq_ignore_ascii_case(&listing.symbol) {
            return Err(SourceError);
        }
    }
    Ok(Some((data, meta)))
}

pub(super) fn latest(body: &[u8], listing: &Listing) -> ResultQuote {
    let Some((_, meta)) = extract(body, listing)? else {
        return Ok(None);
    };
    let mut latest = None;
    for (prefix, session) in [
        ("regularMarket", "regular"),
        ("preMarket", "pre_market"),
        ("postMarket", "post_market"),
    ] {
        let Some(at) = meta
            .get(&format!("{prefix}Time"))
            .and_then(|v| epoch(v).ok())
        else {
            continue;
        };
        let Some(value) = meta
            .get(&format!("{prefix}Price"))
            .and_then(|v| price(v).ok())
        else {
            continue;
        };
        if latest
            .as_ref()
            .is_none_or(|(previous, _, _)| at > *previous)
        {
            latest = Some((at, value, session));
        }
    }
    let Some((at, value, session)) = latest else {
        return Ok(None);
    };
    let currency = match meta.get("currency") {
        None => listing.currency.into(),
        Some(raw) => {
            let code = read::<String>(raw)?;
            if code.len() != 3 || !code.bytes().all(|b| b.is_ascii_alphabetic()) {
                return Err(SourceError);
            }
            code.to_ascii_uppercase()
        }
    };
    Ok(Some(Quote::Observed {
        price: value,
        currency: Some(currency),
        observed_at: Some(at),
        session: Some(session.into()),
    }))
}

fn periods(raw: &RawValue, depth: u8, out: &mut Vec<(Moment, Moment)>) -> Result<(), SourceError> {
    if depth > 4 {
        return Err(SourceError);
    }
    if raw.get().starts_with('[') {
        for item in read::<Vec<&RawValue>>(raw)? {
            periods(item, depth + 1, out)?;
        }
    } else {
        let map = fields(raw)?;
        if let Some(regular) = map.get("regular") {
            return periods(regular, depth + 1, out);
        }
        let start = epoch(get(&map, "start")?)?;
        let end = epoch(get(&map, "end")?)?;
        if end <= start {
            return Err(SourceError);
        }
        out.push((start, end));
    }
    Ok(())
}

struct Bar {
    at: Moment,
    close: Option<String>,
    active: bool,
}

fn bars(data: &Fields, meta: &Fields) -> Result<Vec<Bar>, SourceError> {
    let zone = read::<String>(get(meta, "exchangeTimezoneName")?)?
        .parse::<Tz>()
        .map_err(|_| SourceError)?;
    let mut ranges = Vec::new();
    periods(get(meta, "tradingPeriods")?, 0, &mut ranges)?;
    let mut sessions = BTreeMap::new();
    for (start, end) in ranges {
        let date = start.with_timezone(&zone).date_naive();
        sessions
            .entry(date)
            .or_insert_with(Vec::new)
            .push((start, end));
    }
    let times: Vec<&RawValue> = read(get(data, "timestamp")?)?;
    let indicators = fields(get(data, "indicators")?)?;
    let quote = first(&indicators, "quote")?;
    let mut columns = Vec::new();
    for field in ["open", "high", "low", "close", "volume"] {
        columns.push(read::<Vec<&RawValue>>(get(&quote, field)?)?);
    }
    if indicators.contains_key("adjclose") {
        let adj = first(&indicators, "adjclose")?;
        columns.push(read(get(&adj, "adjclose")?)?);
    }
    if columns.iter().any(|column| column.len() != times.len()) {
        return Err(SourceError);
    }
    let mut rows = Vec::new();
    for (i, time) in times.into_iter().enumerate() {
        let at = epoch(time)?;
        let day = at.with_timezone(&zone).date_naive();
        if let Some(windows) = sessions.get(&day) {
            if !windows
                .iter()
                .any(|(start, end)| at < *end && at.timestamp() + 300 > start.timestamp())
            {
                continue;
            }
        }
        let mut bar = Bar {
            at,
            close: None,
            active: false,
        };
        for (index, values) in columns.iter().enumerate() {
            let raw = values[i];
            if raw.get() == "null" {
                continue;
            }
            let value = price(raw)?;
            let mantissa = value.split(['e', 'E']).next().unwrap_or_default();
            bar.active |= mantissa.bytes().any(|b| matches!(b, b'1'..=b'9'));
            if index == 3 {
                bar.close = Some(value)
            }
        }
        rows.push(bar);
    }
    rows.sort_by_key(|bar| bar.at);
    if let [.., previous, last] = rows.as_mut_slice() {
        // 最后一笔可能是同一根五分钟行情的盘中更新，沿用起始时间和最新 Close。
        if (1..300).contains(&(last.at - previous.at).num_seconds()) {
            previous.close = last.close.take();
            previous.active |= last.active;
            rows.pop();
        }
    }
    rows.dedup_by_key(|bar| bar.at);
    Ok(rows)
}

pub(super) fn close(body: &[u8], listing: &Listing) -> ResultQuote {
    let Some((data, meta)) = extract(body, listing)? else {
        return Ok(None);
    };
    let currency = read::<String>(get(&meta, "currency")?)?;
    if !currency.eq_ignore_ascii_case(listing.currency)
        || !meta.contains_key("instrumentType")
        || !read::<Vec<String>>(get(&meta, "validRanges")?)?
            .iter()
            .any(|s| s == "1d")
    {
        return Err(SourceError);
    }
    Ok(bars(&data, &meta)?
        .into_iter()
        .rev()
        .filter(|bar| bar.active)
        .find_map(|bar| {
            Some(Quote::Observed {
                price: bar.close?,
                currency: Some(listing.currency.into()),
                observed_at: Some(bar.at),
                session: Some(listing.session(bar.at).into()),
            })
        }))
}
