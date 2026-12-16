//! 收支查询基于已派生的流水，先汇总全部匹配项再分页。
mod amount;
use crate::{FtError, FtResult, LedgerTime};
pub use amount::Amount;
use chrono_tz::Tz;
use serde::Serialize;
use std::collections::BTreeMap;

fn trim(raw: &str) -> &str {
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
        let month = row
            .occurred
            .map(|at| {
                at.utc()
                    .with_timezone(&self.zone)
                    .format("%Y-%m")
                    .to_string()
            })
            .unwrap_or_else(|| "unknown".to_owned());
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
                    .entry(trim(currency).to_uppercase())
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
