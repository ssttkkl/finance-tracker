use super::{context::source_handle, online::invalid, Entry, Outcome, PlannedRow};
use ft_contracts::cash_ledger::OnlineRowChoice;
use ft_core::{cash::Amount, money::Money, FtResult};
use serde::Deserialize;

#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
struct Part {
    ordinal: usize,
    source_account_ref: Option<String>,
    label: Option<String>,
    currency: String,
    #[serde(deserialize_with = "Option::deserialize")]
    amount: Option<String>,
    #[serde(deserialize_with = "Option::deserialize")]
    account_id: Option<String>,
}

pub(super) fn apply(
    entry: &Entry,
    session: &str,
    row: &mut PlannedRow,
    choice: &OnlineRowChoice,
) -> FtResult<Outcome> {
    let assigned = &mut row.assigned;
    if choice.patch.len() != 1 || assigned.parts.len() < 2 {
        return Err(invalid());
    }
    let parts = choice.patch.get("components").ok_or_else(invalid)?;
    let parts: Vec<&serde_json::value::RawValue> =
        serde_json::from_str(parts.get()).map_err(|_| invalid())?;
    if parts.len() != assigned.parts.len() {
        return Err(invalid());
    }
    let mut input = parts
        .into_iter()
        .map(|part| super::files::object::<Part>(part.get().as_bytes()).map_err(|_| invalid()))
        .collect::<FtResult<Vec<_>>>()?;
    input.sort_unstable_by_key(|p| p.ordinal);
    let (source, raw) = entry.row(&entry.data.scan.lines[row.index]);
    let parent = Amount::from_fact(&raw.amount)?;
    let nonzero = !parent.is_zero()
        && source == "alipay"
        && ft_import::record_type::neutral_credit_repayment(&raw.category, &raw.direction);
    let mut total = Amount::default();
    let mut missing = false;
    let mut missing_account = false;
    for (ordinal, (next, part)) in input.into_iter().zip(&mut assigned.parts).enumerate() {
        let source = part.source(entry);
        if next.ordinal != ordinal
            || next.currency != raw.currency
            || next
                .source_account_ref
                .is_some_and(|r| Some(r) != source.map(|g| source_handle(session, g)))
            || next
                .label
                .is_some_and(|s| s != source.map_or("", |g| g.name.as_str()))
        {
            return Err(invalid());
        }
        part.account = match next.account_id {
            Some(text) => Some(
                text.parse::<i64>()
                    .ok()
                    .filter(|id| *id > 0 && id.to_string() == text)
                    .ok_or_else(invalid)?,
            ),
            None => {
                missing_account = true;
                None
            }
        };
        part.amount = match next.amount {
            Some(text) => {
                let value = Amount::from_fact(&text).map_err(|_| invalid())?;
                let money = Money::parse(&text).map_err(|_| invalid())?;
                if Amount::from_fact(&money.canonical_text())? != value
                    || nonzero && money.is_zero()
                    || !money.is_zero()
                        && (parent.is_zero() || parent.negative() != value.negative())
                {
                    return Err(invalid());
                }
                total += &value;
                Some(money)
            }
            None => {
                missing = true;
                None
            }
        };
    }
    if !missing && total != parent {
        return Err(invalid());
    }
    row.manual_parts = true;
    assigned.amount_mismatch = false;
    assigned.draft = missing || missing_account || raw.record_type.is_empty();
    Ok(if missing_account {
        Outcome::MissingAccount
    } else if raw.record_type.is_empty() {
        Outcome::MissingType
    } else if missing {
        Outcome::Draft
    } else {
        Outcome::Posted
    })
}
