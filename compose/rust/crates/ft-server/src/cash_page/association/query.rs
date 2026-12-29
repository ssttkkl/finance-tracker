use ft_core::{
    cash::{
        projection::{Fact, Kind},
        Amount, Filters,
    },
    FtError, FtResult, LedgerTime,
};
use serde::Deserialize;

#[derive(Deserialize)]
pub(crate) struct Search {
    query: Option<String>,
    kind: Option<String>,
    account_id: Option<String>,
    amount: Option<String>,
    date_from: Option<String>,
    date_to: Option<String>,
    timezone_name: Option<String>,
    cursor: Option<String>,
    limit: Option<String>,
}

fn invalid() -> FtError {
    FtError::new(422, "record_input_invalid")
}

pub(super) fn id(s: &str) -> FtResult<i64> {
    if s.len() > 19 || !s.bytes().all(|b| b.is_ascii_digit()) {
        return Err(invalid());
    }
    s.parse().ok().filter(|n| *n > 0).ok_or_else(invalid)
}

fn page_size(raw: &str) -> FtResult<usize> {
    let text = raw.trim();
    let whole = match text.split_once('.') {
        Some((n, decimals)) if !decimals.is_empty() && decimals.bytes().all(|b| b == b'0') => n,
        Some(_) => return Err(invalid()),
        None => text,
    };
    let digits = whole.strip_prefix('+').unwrap_or(whole);
    if digits
        .split('_')
        .any(|s| s.is_empty() || !s.bytes().all(|c| c.is_ascii_digit()))
    {
        return Err(invalid());
    }
    digits
        .replace('_', "")
        .parse()
        .ok()
        .filter(|v| (1..=100).contains(v))
        .ok_or_else(invalid)
}

pub(super) struct Criteria {
    pub(super) text: String,
    pub(super) kinds: Vec<Kind>,
    account: Option<i64>,
    amount: Option<Amount>,
    start: Option<LedgerTime>,
    end: Option<LedgerTime>,
    pub(super) after: i64,
    pub(super) limit: usize,
}

impl Search {
    pub(super) fn normalize(self) -> FtResult<Criteria> {
        let text = self.query.unwrap_or_default();
        if text.chars().count() > 256
            || self
                .timezone_name
                .as_deref()
                .is_some_and(|z| z.is_empty() || z.trim() != z)
        {
            return Err(invalid());
        }
        let (start, end) = Filters {
            date_from: self.date_from.map(day).transpose()?,
            date_to: self.date_to.map(day).transpose()?,
            ..Default::default()
        }
        .normalize(self.timezone_name.as_deref())
        .map_err(|_| invalid())?
        .bounds();
        if start.zip(end).is_some_and(|(a, b)| a >= b) {
            return Err(invalid());
        }
        Ok(Criteria {
            text: text.trim().into(),
            kinds: match self.kind {
                Some(s) => vec![s.parse().map_err(|_| invalid())?],
                None => vec![Kind::PaymentMirror, Kind::RefundOffset, Kind::TransferPair],
            },
            account: self.account_id.as_deref().map(id).transpose()?,
            amount: self
                .amount
                .as_deref()
                .map(Amount::from_fact)
                .transpose()
                .map_err(|_| invalid())?
                .map(|a| a.magnitude()),
            start,
            end,
            after: self
                .cursor
                .as_deref()
                .map(id)
                .transpose()?
                .unwrap_or_default(),
            limit: page_size(self.limit.as_deref().unwrap_or("20"))?,
        })
    }
}

impl Criteria {
    pub(super) fn matches(&self, f: &Fact) -> bool {
        !f.draft
            && self.account.is_none_or(|a| f.account == Some(a))
            && self
                .amount
                .as_ref()
                .is_none_or(|v| f.amount.as_ref().is_some_and(|a| &a.magnitude() == v))
            && self
                .start
                .is_none_or(|s| f.occurred.is_some_and(|v| v >= s))
            && self.end.is_none_or(|s| f.occurred.is_some_and(|v| v < s))
    }
}

// 搜索按指定时区的日历日筛选。历史调用可以附带时间，校验后仅取日期部分。
fn day(raw: String) -> FtResult<String> {
    let length = match raw.as_bytes().get(4..) {
        Some([b'-', b'W', _, _, b'-', d, ..]) if d.is_ascii_digit() => 10,
        Some([b'-', b'W', ..]) => 8,
        Some([b'W', _, _, d, ..]) if d.is_ascii_digit() => 8,
        Some([b'W', ..]) => 7,
        Some([b'-', ..]) => 10,
        _ => 8,
    };
    if raw.len() <= length {
        return Ok(raw);
    }
    let (date, suffix) = raw.split_at_checked(length).ok_or_else(invalid)?;
    let mut chars = suffix.chars();
    chars.next();
    let time = chars.as_str();
    let (clock, offset) = time.split_at(time.find(['+', '-', 'Z']).unwrap_or(time.len()));
    if !valid_clock(clock)
        || !matches!(offset, "" | "Z") && !offset.strip_prefix(['+', '-']).is_some_and(valid_clock)
    {
        return Err(invalid());
    }
    Ok(date.into())
}

fn valid_clock(time: &str) -> bool {
    let whole = match time.split_once(['.', ',']) {
        Some((whole, sub)) if !sub.is_empty() && sub.bytes().all(|b| b.is_ascii_digit()) => whole,
        Some(_) => return false,
        None => time,
    };
    let mut clock = whole.as_bytes();
    let colon = clock.get(2) == Some(&b':');
    for limit in [24, 60, 60] {
        let [a, b, rest @ ..] = clock else {
            return false;
        };
        if !a.is_ascii_digit() || !b.is_ascii_digit() || (a - b'0') * 10 + (b - b'0') >= limit {
            return false;
        }
        if rest.is_empty() {
            return true;
        }
        clock = if colon {
            let Some(next) = rest.strip_prefix(b":") else {
                return false;
            };
            next
        } else {
            rest
        };
    }
    false
}
