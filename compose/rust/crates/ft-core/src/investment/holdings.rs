//! 依次应用单一账户的投资事件。只有完整重放成功才返回持仓。
use crate::{
    cash::{trim, Amount},
    FtError, FtResult,
};
use std::collections::{BTreeMap, BTreeSet};

#[derive(Debug, Copy, Clone, Default)]
pub struct Movement<'a> {
    pub kind: &'a str,
    pub subtype: Option<&'a str>,
    pub currency: &'a str,
    pub from: &'a str,
    pub paid: Option<&'a str>,
    pub to: &'a str,
    pub received: Option<&'a str>,
    pub fee_asset: &'a str,
    pub fee: Option<&'a str>,
    pub total_cost: Option<&'a str>,
    pub price: Option<&'a str>,
}

#[derive(Debug, PartialEq, Eq)]
pub struct Position {
    pub shares: Amount,
    pub currency: String,
    /// 本位资产只记录面值余额。
    pub cost: Option<Amount>,
}

struct Book {
    bases: BTreeSet<String>,
    positions: BTreeMap<String, Position>,
}

fn invalid() -> FtError {
    FtError::bad_request("investment_event_invalid")
}

fn decimal(raw: &str) -> FtResult<Amount> {
    if raw.contains('_') {
        return Err(invalid());
    }
    Amount::from_fact(raw).map_err(|_| invalid())
}

fn ticker(raw: &str) -> String {
    trim(raw).to_uppercase()
}

pub fn replay(bases: &[&str], events: &[Movement<'_>]) -> FtResult<BTreeMap<String, Position>> {
    let mut bases: BTreeSet<_> = bases
        .iter()
        .map(|raw| ticker(raw))
        .filter(|t| !t.is_empty())
        .collect();
    if bases.is_empty() {
        bases.extend(
            [
                "USD", "HKD", "CNY", "EUR", "GBP", "JPY", "AUD", "CAD", "CHF", "NZD", "SGD",
                "USDT", "USDC",
            ]
            .map(String::from),
        );
    }
    let mut book = Book {
        bases,
        positions: BTreeMap::new(),
    };
    for event in events {
        book.apply(event)?;
    }
    Ok(book.positions)
}

impl Book {
    fn position(&mut self, asset: &str, currency: &str) -> FtResult<&mut Position> {
        let base = self.bases.contains(asset);
        let currency = if base { asset } else { currency };
        let p = self
            .positions
            .entry(asset.into())
            .or_insert_with(|| Position {
                shares: Amount::default(),
                currency: currency.into(),
                cost: (!base).then(Amount::default),
            });
        if p.currency != currency {
            if !p.shares.is_zero() || p.cost.as_ref().is_some_and(|c| !c.is_zero()) {
                return Err(FtError::bad_request("investment_cost_currency_conflict"));
            }
            p.currency = currency.into();
        }
        Ok(p)
    }

    fn apply(&mut self, e: &Movement<'_>) -> FtResult<()> {
        let allowed = super::subtypes(e.kind).ok_or_else(invalid)?;
        if e.subtype.is_some_and(|s| !allowed.contains(&s)) {
            return Err(invalid());
        }
        let currency = ticker(e.currency);
        if currency.is_empty() || !currency.bytes().all(|b| b.is_ascii_uppercase()) {
            return Err(invalid());
        }
        let from = ticker(e.from);
        let to = ticker(e.to);
        let paid = decimal(e.paid.unwrap_or("0"))?;
        let received = decimal(e.received.unwrap_or("0"))?;
        let fee = decimal(e.fee.unwrap_or("0"))?;
        let fee_asset = ticker(e.fee_asset);
        if fee.negative() || (!fee.is_zero() && fee_asset.is_empty()) {
            return Err(invalid());
        }
        match e.kind {
            "trade" => {
                if from.is_empty()
                    || to.is_empty()
                    || from == to
                    || e.paid.is_none()
                    || e.received.is_none()
                    || paid.negative()
                    || received.negative()
                    || (self.bases.contains(&from) && !self.bases.contains(&to) && from != currency)
                    || (fee_asset == to && fee > received)
                {
                    return Err(invalid());
                }
                let source_fee = (fee_asset == from).then_some(&fee);
                let cost = self.position(&from, &currency)?.sell(&paid, source_fee)?;
                let mut acquired = received;
                if fee_asset == to {
                    acquired -= &fee;
                } else if source_fee.is_none() && !fee.is_zero() {
                    self.position(&fee_asset, &currency)?.debit(&fee)?;
                }
                let basis = if to == currency { &acquired } else { &cost };
                self.position(&to, &currency)?.credit(&acquired, basis)
            }
            "snapshot" => {
                let asset = if !to.is_empty() {
                    &to
                } else if !from.is_empty() {
                    &from
                } else {
                    &currency
                };
                let target = self.position(asset, &currency)?;
                target.shares = received;
                if let Some(cost) = &mut target.cost {
                    *cost = if let Some(raw) = e.total_cost.filter(|s| !s.is_empty()) {
                        decimal(raw)?
                    } else if let Some(price) = e.price.filter(|s| !s.is_empty()) {
                        target
                            .shares
                            .exact_product(&decimal(price)?)
                            .ok_or_else(invalid)?
                    } else {
                        Amount::default()
                    };
                }
                target.validate()
            }
            "funding" | "income" | "expense" | "reversal" | "subscription" | "adjustment" => {
                if paid.negative()
                    || received.negative()
                    || (!paid.is_zero() && !received.is_zero())
                {
                    return Err(invalid());
                }
                if received > Amount::default() && paid.is_zero() {
                    let asset = if to.is_empty() { &currency } else { &to };
                    let cost = if asset == &currency {
                        received.clone()
                    } else {
                        Amount::default()
                    };
                    self.position(asset, &currency)?.credit(&received, &cost)
                } else {
                    let asset = if from.is_empty() { &currency } else { &from };
                    self.position(asset, &currency)?.debit(&paid)
                }
            }
            _ => Err(invalid()),
        }
    }
}

impl Position {
    fn validate(&self) -> FtResult<()> {
        if !self.shares.fits_fact() || self.cost.as_ref().is_some_and(|cost| !cost.fits_fact()) {
            return Err(FtError::bad_request("investment_position_overflow"));
        }
        Ok(())
    }
    fn credit(&mut self, quantity: &Amount, basis: &Amount) -> FtResult<()> {
        self.shares += quantity;
        if let Some(cost) = &mut self.cost {
            *cost += basis;
        }
        self.validate()
    }
    fn debit(&mut self, quantity: &Amount) -> FtResult<()> {
        self.shares -= quantity;
        if let Some(cost) = &mut self.cost {
            *cost -= quantity;
        }
        self.validate()
    }
    fn sell(&mut self, quantity: &Amount, fee: Option<&Amount>) -> FtResult<Amount> {
        let mut released = match &self.cost {
            Some(cost) if self.shares > Amount::default() => cost
                .released_cost(quantity, &self.shares)
                .ok_or_else(|| FtError::bad_request("investment_position_overflow"))?,
            _ => quantity.clone(),
        };
        self.shares -= quantity;
        if let Some(fee) = fee {
            self.shares -= fee;
            released += fee;
        }
        if let Some(cost) = &mut self.cost {
            *cost -= &released;
        }
        self.validate()?;
        Ok(released)
    }
}
