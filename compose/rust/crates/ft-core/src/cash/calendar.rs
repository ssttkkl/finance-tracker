use super::{tables, trim};
use crate::{FtError, FtResult, LedgerTime};
use chrono::{Datelike, NaiveDate, Weekday};
use jiff::tz::{offset, TimeZone as Tz};

pub(crate) struct Calendar {
    pub zone: Tz,
    pub name: String,
    pub first: Option<NaiveDate>,
    pub last: Option<NaiveDate>,
    pub start: Option<LedgerTime>,
    pub end: Option<LedgerTime>,
}

fn invalid() -> FtError {
    FtError::bad_request("invalid_filter")
}

fn date(raw: &str) -> FtResult<NaiveDate> {
    if !raw.is_ascii() || !(7..=10).contains(&raw.len()) {
        return Err(invalid());
    }
    let bytes = raw.as_bytes();
    let digits = |s: &str| s.bytes().all(|b| b.is_ascii_digit());
    if !digits(&raw[..4]) {
        return Err(invalid());
    }
    let year = raw[..4].parse::<i32>().map_err(|_| invalid())?;
    if year == 0 {
        return Err(invalid());
    }
    let day = match &bytes[4..] {
        [b'-', _, _, b'-', _, _] if digits(&raw[5..7]) && digits(&raw[8..]) => {
            NaiveDate::parse_from_str(raw, "%Y-%m-%d").ok()
        }
        [_, _, _, _] if digits(&raw[4..]) => NaiveDate::parse_from_str(raw, "%Y%m%d").ok(),
        [b'-', b'W', _, _] | [b'-', b'W', _, _, b'-', _] | [b'W', _, _] | [b'W', _, _, _] => {
            let i = if bytes[4] == b'-' { 6 } else { 5 };
            if !digits(&raw[i..i + 2]) {
                return Err(invalid());
            }
            let week = raw[i..i + 2].parse().map_err(|_| invalid())?;
            let weekday = if raw.len() == i + 2 {
                Weekday::Mon
            } else {
                let n = bytes[raw.len() - 1];
                if !(b'1'..=b'7').contains(&n) {
                    return Err(invalid());
                }
                Weekday::try_from(n - b'1').map_err(|_| invalid())?
            };
            NaiveDate::from_isoywd_opt(year, week, weekday)
        }
        _ => None,
    };
    day.filter(|d| (1..=9999).contains(&d.year()))
        .ok_or_else(invalid)
}

fn midnight(day: NaiveDate, zone: &Tz) -> FtResult<LedgerTime> {
    let date = jiff::civil::Date::new(day.year() as i16, day.month() as i8, day.day() as i8)
        .map_err(|_| invalid())?;
    use jiff::tz::AmbiguousOffset;
    let local = day
        .and_hms_opt(0, 0, 0)
        .ok_or_else(invalid)?
        .and_utc()
        .timestamp();
    let offset = match zone.to_ambiguous_timestamp(date.at(0, 0, 0, 0)).offset() {
        AmbiguousOffset::Unambiguous { offset } => offset,
        AmbiguousOffset::Fold { before, .. } => before,
        AmbiguousOffset::Gap { after, .. } => {
            // 取跳时后的第一个真实时刻，包含整天被跳过的情况。
            let prior = jiff::Timestamp::from_second(local - i64::from(after.seconds()))
                .map_err(|_| invalid())?;
            let transition = zone.following(prior).next().ok_or_else(invalid)?;
            return LedgerTime::from_micros(transition.timestamp().as_microsecond());
        }
    };
    LedgerTime::from_micros((local - i64::from(offset.seconds())) * 1_000_000)
}

pub(super) fn month_at(at: LedgerTime, zone: &Tz) -> FtResult<String> {
    // Jiff 的 Timestamp 为最大时区偏移预留空间，最后一天仍按当地偏移计算。
    let instant = match jiff::Timestamp::from_microsecond(at.micros()) {
        Ok(ts) => ts,
        Err(_) if at.utc().year() == 9999 => jiff::Timestamp::MAX,
        Err(_) => return Err(FtError::internal("ledger_time_out_of_range")),
    };
    let offset = zone.to_offset(instant);
    let local = at.utc() + chrono::TimeDelta::seconds(i64::from(offset.seconds()));
    Ok(format!("{:04}-{:02}", local.year(), local.month()))
}

impl Calendar {
    pub fn new(from: Option<&str>, to: Option<&str>, name: Option<&str>) -> FtResult<Self> {
        let first = from.map(date).transpose()?;
        let last = to.map(date).transpose()?;
        if first.zip(last).is_some_and(|(a, b)| a > b) {
            return Err(invalid());
        }
        if last == NaiveDate::from_ymd_opt(9999, 12, 31) {
            return Err(FtError::internal("internal"));
        }
        let name = trim(name.filter(|s| !s.is_empty()).unwrap_or("UTC"));
        let zone = match name {
            "EST" => Tz::fixed(offset(-5)),
            "MST" => Tz::fixed(offset(-7)),
            "HST" => Tz::fixed(offset(-10)),
            _ if tables::ZONES.binary_search(&name).is_ok() => {
                Tz::get(name).map_err(|_| invalid())?
            }
            _ => return Err(invalid()),
        };
        let start = first.map(|d| midnight(d, &zone)).transpose()?;
        let end = last
            .map(|d| midnight(d.succ_opt().ok_or_else(invalid)?, &zone))
            .transpose()?;
        Ok(Self {
            zone,
            name: name.into(),
            first,
            last,
            start,
            end,
        })
    }
}
