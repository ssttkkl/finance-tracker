use super::{amount, calendar::Calendar, mapped, tables, trim, Amount, Row, Scope};
use crate::{json::sha256_hex, FtError, FtResult, LedgerTime};
use serde::Deserialize;
use std::collections::{BTreeMap, BTreeSet};

#[derive(Default, Deserialize)]
#[serde(deny_unknown_fields)]
pub struct Filters {
    pub date_from: Option<String>,
    pub date_to: Option<String>,
    pub account_id: Option<String>,
    pub counterparty: Option<String>,
    pub category_id: Option<String>,
    pub uncategorized: Option<String>,
    pub currency: Option<String>,
    pub amount_min: Option<String>,
    pub amount_max: Option<String>,
    pub economic_type: Option<String>,
    pub business_label: Option<String>,
    pub composition: Option<String>,
    pub state: Option<String>,
    pub confirmation_status: Option<String>,
    pub hide_zero_amount: Option<String>,
    pub import_transaction_ids: Option<BTreeSet<String>>,
}

pub struct Query {
    values: BTreeMap<String, Option<String>>,
    calendar: Calendar,
    min: Option<Amount>,
    max: Option<Amount>,
    keyword: Option<String>,
    ids: Option<BTreeSet<String>>,
}

pub struct Fields<'a> {
    pub row: &'a Row<'a>,
    pub state: &'a str,
    pub account: Option<&'a str>,
    pub relation_pending: bool,
    pub component_accounts: &'a [&'a str],
    pub members: &'a [&'a str],
    pub category_id: Option<&'a str>,
    pub category_path: &'a [&'a str],
    pub label: Option<&'a str>,
    pub compositions: &'a [&'a str],
    pub counterparty: &'a str,
    pub note: &'a str,
}

fn invalid() -> FtError {
    FtError::bad_request("invalid_filter")
}
fn present(s: &Option<String>) -> Option<&str> {
    s.as_deref().filter(|s| !s.is_empty())
}
fn bounded(s: &str, n: usize) -> FtResult<&str> {
    let text = trim(s);
    if text.is_empty() || text.chars().count() > n {
        Err(invalid())
    } else {
        Ok(text)
    }
}
pub(crate) fn positive_integer(raw: &str) -> FtResult<String> {
    let raw = raw.trim();
    let mut digits = String::new();
    let mut digit = false;
    for c in raw
        .strip_prefix('+')
        .unwrap_or(raw)
        .chars()
        .map(amount::normalize)
    {
        if c == '_' && digit {
            digit = false;
            continue;
        }
        if !c.is_ascii_digit() || digits.len() >= 4300 {
            return Err(invalid());
        }
        digit = true;
        digits.push(c);
    }
    let id = digits.trim_start_matches('0');
    if !digit || id.is_empty() {
        return Err(invalid());
    }
    Ok(id.to_owned())
}
fn currency(raw: &str) -> FtResult<String> {
    let letter = |c: char| {
        let point = c as u32;
        let i = tables::LETTERS.partition_point(|&n| n < point);
        i % 2 == 1 || tables::LETTERS.get(i) == Some(&point)
    };
    if raw.chars().count() != 3 || !raw.chars().all(letter) {
        return Err(invalid());
    }
    Ok(mapped(raw, tables::UPPER))
}
fn flag(b: bool) -> Option<String> {
    Some(if b { "True" } else { "False" }.into())
}

impl Filters {
    pub fn normalize(self, zone: Option<&str>) -> FtResult<Query> {
        let calendar = Calendar::new(present(&self.date_from), present(&self.date_to), zone)?;
        let account = present(&self.account_id)
            .map(positive_integer)
            .transpose()?;
        let min = present(&self.amount_min).map(Amount::filter).transpose()?;
        let max = present(&self.amount_max).map(Amount::filter).transpose()?;
        if min
            .as_ref()
            .zip(max.as_ref())
            .is_some_and(|(lo, hi)| lo.0 > hi.0)
        {
            return Err(invalid());
        }
        let mut economic = present(&self.economic_type);
        let mut label = present(&self.business_label)
            .map(|s| bounded(s, 32))
            .transpose()?;
        if economic == Some("bank_security_transfer") {
            if label.is_some() && label != economic {
                return Err(invalid());
            }
            label = economic;
            economic = Some("internal_transfer");
        }
        if label.is_some() {
            if economic.is_some_and(|k| k != "internal_transfer") {
                return Err(invalid());
            }
            economic = Some("internal_transfer");
        }
        let composition = present(&self.composition);
        let state = present(&self.state).unwrap_or("all");
        let confirmation = present(&self.confirmation_status);
        if !matches!(
            economic,
            None | Some("income" | "expense" | "internal_transfer")
        ) || !matches!(
            composition,
            None | Some("single" | "payment_mirror" | "refund_offset" | "combined")
        ) || !matches!(state, "all" | "posted" | "draft" | "relation_pending")
            || !matches!(confirmation, None | Some("pending" | "confirmed"))
        {
            return Err(invalid());
        }
        let category = present(&self.category_id)
            .map(|s| bounded(s, 64))
            .transpose()?;
        let uncategorized = match self
            .uncategorized
            .map(|s| s.to_ascii_lowercase())
            .as_deref()
        {
            None | Some("0" | "false" | "no" | "n" | "off" | "f") => false,
            Some("1" | "true" | "yes" | "y" | "on" | "t") => true,
            _ => return Err(FtError::bad_request("bool_parsing")),
        };
        if category.is_some() && uncategorized {
            return Err(invalid());
        }
        let hide = match self
            .hide_zero_amount
            .map(|s| s.to_ascii_lowercase())
            .as_deref()
        {
            None | Some("true") => true,
            Some("false") => false,
            _ => return Err(invalid()),
        };
        let text = present(&self.counterparty)
            .map(trim)
            .filter(|s| !s.is_empty());
        let mut values = BTreeMap::from([
            ("date_from".into(), calendar.first.map(|d| d.to_string())),
            ("date_to".into(), calendar.last.map(|d| d.to_string())),
            ("timezone".into(), Some(calendar.name.clone())),
            ("account_id".into(), account),
            ("counterparty".into(), text.map(str::to_owned)),
            ("category_id".into(), category.map(str::to_owned)),
            ("uncategorized".into(), flag(uncategorized)),
            (
                "currency".into(),
                present(&self.currency).map(currency).transpose()?,
            ),
            ("amount_min".into(), min.as_ref().map(|p| p.1.clone())),
            ("amount_max".into(), max.as_ref().map(|p| p.1.clone())),
            ("economic_type".into(), economic.map(str::to_owned)),
            ("business_label".into(), label.map(str::to_owned)),
            ("composition".into(), composition.map(str::to_owned)),
            ("state".into(), Some(state.to_owned())),
            (
                "confirmation_status".into(),
                confirmation.map(str::to_owned),
            ),
            ("hide_zero_amount".into(), flag(hide)),
        ]);
        if let Some(ids) = &self.import_transaction_ids {
            if ids
                .iter()
                .any(|s| !s.parse::<i64>().is_ok_and(|n| n > 0 && n.to_string() == *s))
            {
                return Err(invalid());
            }
            let ordered = ids.iter().map(String::as_str).collect::<Vec<_>>().join(",");
            values.insert("import_pending_scope".into(), Some(sha256_hex(&ordered)));
        }
        Ok(Query {
            calendar,
            values,
            min: min.map(|p| p.0),
            max: max.map(|p| p.0),
            keyword: text.map(|s| mapped(s, tables::FOLD)),
            ids: self.import_transaction_ids,
        })
    }
}

impl Query {
    pub fn restrict_to_import(
        &mut self,
        receipt: String,
        transactions: BTreeSet<String>,
    ) -> FtResult<()> {
        if self.ids.is_some() || self.values["confirmation_status"].as_deref() != Some("pending") {
            return Err(invalid());
        }
        self.ids = Some(transactions);
        self.values
            .insert("import_receipt_id".into(), Some(receipt));
        Ok(())
    }

    pub fn filters(&self) -> &BTreeMap<String, Option<String>> {
        &self.values
    }
    pub fn scope(&self, workspace: &str, version: i64) -> Scope {
        Scope::new(workspace, version, self.calendar.zone.clone(), &self.values)
    }
    pub fn bounds(&self) -> (Option<LedgerTime>, Option<LedgerTime>) {
        (self.calendar.start, self.calendar.end)
    }

    pub fn validate_category(&self, exists: impl FnOnce(&str) -> bool) -> FtResult<()> {
        if self.values["category_id"]
            .as_deref()
            .is_some_and(|id| !exists(id))
        {
            return Err(invalid());
        }
        Ok(())
    }

    pub fn accepts(&self, f: &Fields<'_>) -> bool {
        let get = |key: &str| self.values[key].as_deref();
        let row = f.row;
        if self
            .ids
            .as_ref()
            .is_some_and(|ids| !f.members.iter().any(|id| ids.contains(*id)))
            || get("state").is_some_and(|s| match s {
                "all" => false,
                "relation_pending" => !f.relation_pending,
                _ => s != f.state,
            })
            || get("confirmation_status").is_some_and(|s| (s == "pending") != (row.attention > 0))
            || (get("hide_zero_amount") == Some("True") && row.amount.is_some_and(Amount::is_zero))
            || self
                .calendar
                .start
                .is_some_and(|t| row.occurred.is_none_or(|at| at < t))
            || self
                .calendar
                .end
                .is_some_and(|t| row.occurred.is_none_or(|at| at >= t))
            || self
                .min
                .as_ref()
                .is_some_and(|a| row.amount.is_none_or(|v| v < a))
            || self
                .max
                .as_ref()
                .is_some_and(|a| row.amount.is_none_or(|v| v > a))
        {
            return false;
        }
        if get("account_id")
            .is_some_and(|id| f.account != Some(id) && !f.component_accounts.contains(&id))
            || get("currency").is_some_and(|s| row.currency != Some(s))
            || get("category_id").is_some_and(|s| !f.category_path.contains(&s))
            || (get("uncategorized") == Some("True") && f.category_id.is_some())
            || get("economic_type").is_some_and(|s| row.economic != Some(s))
            || get("business_label").is_some_and(|s| f.label != Some(s))
        {
            return false;
        }
        if let Some(word) = &self.keyword {
            if !mapped(f.counterparty, tables::FOLD).contains(word)
                && !mapped(f.note, tables::FOLD).contains(word)
            {
                return false;
            }
        }
        match get("composition") {
            None => true,
            Some("single") => f.compositions.is_empty(),
            Some("combined") => f.compositions.len() >= 2,
            Some(s) => f.compositions.contains(&s),
        }
    }
}
