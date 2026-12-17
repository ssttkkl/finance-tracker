//! 收支查询基于已派生的流水，先汇总全部匹配项再分页。
mod amount;
use crate::{FtError, FtResult, LedgerTime};
pub use amount::{Amount, ZEROS as DECIMAL_ZEROS};
use jiff::tz::TimeZone as Tz;
use serde::Serialize;
use std::collections::BTreeMap;

pub(crate) fn trim(raw: &str) -> &str {
    raw.trim_matches(|c: char| c.is_whitespace() || matches!(c, '\u{1c}'..='\u{1f}'))
}

pub struct Row<'a> {
    pub occurred: Option<LedgerTime>,
    pub economic: Option<&'a str>,
    pub currency: Option<&'a str>,
    pub amount: Option<&'a Amount>,
    pub eligible: bool,
    pub attention: usize,
}

#[derive(Serialize)]
pub struct Position {
    pub month: String,
    pub start_index: usize,
    pub end_index: usize,
}

#[derive(Serialize)]
pub struct CurrencySummary {
    pub currency: String,
    pub income: String,
    pub expense: String,
}

#[derive(Serialize)]
pub struct Summary {
    pub month: String,
    pub currencies: Vec<CurrencySummary>,
}

pub struct Totals {
    pub summaries: Vec<Summary>,
    pub positions: Vec<Position>,
    pub total: usize,
    pub pending: usize,
}

#[derive(Default)]
struct Balance {
    income: Amount,
    expense: Amount,
}

pub struct Monthly {
    zone: Tz,
    balances: BTreeMap<String, BTreeMap<String, Balance>>,
    positions: Vec<Position>,
    count: usize,
    pending: usize,
}

impl Monthly {
    pub fn for_timezone(zone: &str) -> FtResult<Self> {
        if zone.trim().is_empty() {
            return Err(FtError::bad_request("invalid_filter"));
        }
        Ok(Self::new(
            calendar::Calendar::new(None, None, Some(zone))?.zone,
        ))
    }

    pub fn new(zone: Tz) -> Self {
        Self {
            zone,
            balances: BTreeMap::new(),
            positions: Vec::new(),
            count: 0,
            pending: 0,
        }
    }

    pub fn add(&mut self, row: &Row<'_>) -> FtResult<()> {
        self.accumulate(row, false)
    }

    pub fn add_preview(&mut self, row: &Row<'_>) -> FtResult<()> {
        self.accumulate(row, true)
    }

    fn accumulate(&mut self, row: &Row<'_>, keep_empty_month: bool) -> FtResult<()> {
        let month = if let Some(at) = row.occurred {
            calendar::month_at(at, &self.zone)?
        } else {
            "unknown".to_owned()
        };
        if keep_empty_month && !row.eligible && row.occurred.is_some() {
            self.balances.entry(month.clone()).or_default();
        }
        if row.eligible && row.occurred.is_some() {
            if let (Some(kind @ ("income" | "expense")), Some(currency)) =
                (row.economic, row.currency.filter(|c| !c.is_empty()))
            {
                let amount = row
                    .amount
                    .ok_or_else(|| FtError::internal("cash_amount_missing"))?;
                let balance = self
                    .balances
                    .entry(month.clone())
                    .or_default()
                    .entry(mapped(trim(currency), tables::UPPER))
                    .or_default();
                if kind == "income" {
                    balance.income += amount;
                } else {
                    balance.expense += amount;
                }
            } else {
                self.balances.entry(month.clone()).or_default();
            }
        }
        match self.positions.last_mut() {
            Some(position) if position.month == month => position.end_index += 1,
            _ => self.positions.push(Position {
                month,
                start_index: self.count,
                end_index: self.count + 1,
            }),
        }
        self.count += 1;
        self.pending += usize::from(row.attention > 0);
        Ok(())
    }

    pub fn finish(self) -> Totals {
        let summaries = self
            .balances
            .into_iter()
            .rev()
            .map(|(month, balances)| Summary {
                month,
                currencies: balances
                    .into_iter()
                    .map(|(currency, b)| CurrencySummary {
                        currency,
                        income: b.income.to_string(),
                        expense: b.expense.to_string(),
                    })
                    .collect(),
            })
            .collect();
        Totals {
            summaries,
            positions: self.positions,
            total: self.count,
            pending: self.pending,
        }
    }
}

mod page;
pub use page::{Entry, PageRequest, Scope, Selection};

mod calendar;
pub(crate) use calendar::Calendar;
pub(crate) use filters::positive_integer;
mod filters;
mod tables;
pub use filters::{Fields, Filters, Query};

fn mapped(text: &str, table: &[(u32, &str)]) -> String {
    let mut out = String::with_capacity(text.len());
    for c in text.chars() {
        if let Ok(i) = table.binary_search_by_key(&(c as u32), |p| p.0) {
            out.push_str(table[i].1);
        } else {
            out.push(c);
        }
    }
    out
}
mod transfer;
pub use transfer::TransferTypes;
pub mod draft_merge;
pub mod graph;
pub mod projection;
