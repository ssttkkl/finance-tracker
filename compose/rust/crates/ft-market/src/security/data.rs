use crate::{http, SourceError};
use chrono::{DateTime, Datelike, FixedOffset};
use ft_core::investment::valuation::Decimal;
use serde::Deserialize;
use serde_json::value::RawValue;
use std::collections::BTreeMap;

pub(super) type Fields<'a> = BTreeMap<String, &'a RawValue>;
pub(super) type Moment = DateTime<FixedOffset>;
pub(super) fn read<'a, T: Deserialize<'a>>(raw: &'a RawValue) -> Result<T, SourceError> {
    serde_json::from_str(raw.get()).map_err(|_| SourceError)
}
pub(super) fn fields(raw: &RawValue) -> Result<Fields<'_>, SourceError> {
    read::<http::Object>(raw)?.unique()
}
pub(super) fn get<'a>(map: &Fields<'a>, key: &str) -> Result<&'a RawValue, SourceError> {
    map.get(key).copied().ok_or(SourceError)
}
pub(super) fn epoch(raw: &RawValue) -> Result<Moment, SourceError> {
    let seconds = http::number(raw)?.parse().map_err(|_| SourceError)?;
    DateTime::from_timestamp(seconds, 0)
        .filter(|at| (1..=9999).contains(&at.year()))
        .map(|at| at.fixed_offset())
        .ok_or(SourceError)
}
pub(super) fn price(raw: &RawValue) -> Result<String, SourceError> {
    let value = http::number(raw)?;
    Decimal::price(&value).map(|_| value).ok_or(SourceError)
}

pub(super) fn check_symbol(meta: &Fields, ticker: &str) -> Result<(), SourceError> {
    if let Some(symbol) = meta.get("symbol") {
        if !read::<String>(symbol)?.eq_ignore_ascii_case(ticker) {
            return Err(SourceError);
        }
    }
    Ok(())
}
