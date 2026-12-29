use super::*;
use chrono::{Datelike, Timelike};
use ft_core::cash::Amount;

#[derive(Clone, PartialEq)]
pub(crate) struct Manual {
    pub account: i64,
    pub amount: String,
    pub currency: String,
    pub occurred: LedgerTime,
    pub kind: String,
    pub subtype: String,
}

pub(super) fn financial(k: &str) -> bool {
    matches!(
        k,
        "amount"
            | "currency"
            | "occurred_at"
            | "account_id"
            | "record_type"
            | "record_subtype"
            | "cash_granularity"
            | "components"
    )
}

pub(super) fn time(raw: &str) -> FtResult<LedgerTime> {
    let invalid = || FtError::new(422, "invalid_datetime");
    if !raw.is_ascii()
        || raw.len() > 32
        || raw.as_bytes().get(10) != Some(&b'T')
        || raw
            .split_once('.')
            .is_some_and(|(_, tail)| tail.bytes().take_while(u8::is_ascii_digit).count() > 6)
    {
        return Err(invalid());
    }
    let dt = chrono::DateTime::parse_from_rfc3339(raw).map_err(|_| invalid())?;
    if !(1..=9999).contains(&dt.to_utc().year())
        || dt.nanosecond() >= 1_000_000_000
        || dt.nanosecond() % 1000 != 0
    {
        return Err(invalid());
    }
    LedgerTime::from_micros(dt.timestamp_micros()).map_err(|_| invalid())
}

impl Manual {
    pub(super) fn patched(&self, patch: &Map<String, Value>) -> FtResult<Self> {
        let mut result = self.clone();
        for (key, value) in patch {
            let text = || value.as_str().ok_or_else(invalid_field);
            match key.as_str() {
                "amount" => {
                    result.amount = parts::parse_amount(text()?)
                        .map_err(|_| FtError::new(422, "invalid_amount"))?
                        .to_string();
                }
                "account_id" => result.account = id(text()?).map_err(|_| invalid_field())?,
                "currency" => {
                    let currency = text()?;
                    if currency.len() != 3 || !currency.bytes().all(|b| b.is_ascii_uppercase()) {
                        return Err(FtError::new(422, "invalid_currency"));
                    }
                    result.currency = currency.to_owned();
                }
                "occurred_at" => result.occurred = time(text()?)?,
                "record_type" => result.kind = text()?.to_owned(),
                "record_subtype" => result.subtype = text()?.to_owned(),
                "cash_granularity" if text()? != "atomic" => return Err(invalid_field()),
                _ => (),
            }
        }
        let amount = Amount::from_fact(&result.amount)?;
        if !amount.is_zero()
            && matches!(
                (result.kind.as_str(), amount.negative()),
                ("consumption", false) | ("income", true)
            )
        {
            return Err(FtError::new(422, "invalid_amount"));
        }
        Ok(result)
    }
}
