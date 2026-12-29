//! 逐项计算当前持仓估值。两次收集批量请求只提供标的或币种对，避免向行情源发送持仓明细。
mod decimal;
use super::holdings::Position;
use crate::{cash::trim, FtError, FtResult};
use chrono::{DateTime, Duration, FixedOffset};
pub use decimal::Decimal;
use std::collections::{BTreeMap, BTreeSet};

const FIAT: &[&str] = &[
    "USD", "HKD", "CNY", "EUR", "GBP", "JPY", "AUD", "CAD", "CHF", "NZD", "SGD",
];
const CRYPTO: &[&str] = &[
    "btc", "eth", "usdt", "usdc", "sol", "bnb", "xrp", "doge", "ada",
];

#[derive(Debug, Clone, Copy, PartialEq, Eq, PartialOrd, Ord)]
pub enum Kind {
    Security,
    Crypto,
    PredictionMarket,
}

#[derive(Debug, Clone, PartialEq, Eq, PartialOrd, Ord)]
pub struct Instrument {
    pub kind: Kind,
    pub ticker: String,
}

impl Instrument {
    fn from_identity(identity: &str) -> Option<Self> {
        let ticker = identity.to_lowercase();
        let (kind, ticker) = if ticker.starts_with("pm:") {
            (Kind::PredictionMarket, ticker)
        } else if CRYPTO.contains(&ticker.as_str()) {
            (Kind::Crypto, ticker)
        } else {
            (Kind::Security, security_ticker(&ticker)?)
        };
        Some(Self { kind, ticker })
    }
}

// 同一证券的别名必须在分批前合并。这里的代码仅供行情查询，不能替换账本里的原始代码。
fn security_ticker(identity: &str) -> Option<String> {
    let Some((code, market)) = identity.split_once('.') else {
        return (identity.bytes().all(|b| b.is_ascii_alphanumeric())
            && identity.bytes().any(|b| b.is_ascii_alphabetic()))
        .then(|| format!("{identity}.us"));
    };
    if !code.bytes().any(|b| b.is_ascii_alphanumeric())
        || !code.bytes().all(|b| b.is_ascii_alphanumeric() || b == b'-')
    {
        return None;
    }
    let suffix = match market {
        "hk" => {
            let digits: String = code.chars().filter(char::is_ascii_digit).collect();
            if !digits.is_empty() {
                return Some(format!("{:0>4}.hk", digits.trim_start_matches('0')));
            }
            market
        }
        "sh" => "ss",
        "jp" => "t",
        "kr" => "ks",
        "two" => "tw",
        "us" | "ss" | "sz" | "tw" | "t" | "ks" | "kq" => market,
        _ => return None,
    };
    Some(format!("{code}.{suffix}"))
}

#[derive(Debug, Clone, PartialEq, Eq, PartialOrd, Ord, Hash)]
pub struct Pair {
    pub base: String,
    pub target: String,
}

impl Pair {
    fn new(base: &str, target: &str) -> Self {
        Self {
            base: base.into(),
            target: target.into(),
        }
    }
}

#[derive(Debug, Clone)]
pub enum Quote {
    Observed {
        price: String,
        currency: Option<String>,
        observed_at: Option<DateTime<FixedOffset>>,
        session: Option<String>,
    },
    Unsupported,
    ProviderError,
    Deadline,
}

#[derive(Debug, PartialEq, Eq, Clone, Copy)]
pub enum Status {
    Complete,
    Stale,
    Partial,
    Unsupported,
}

#[derive(Debug, PartialEq, Eq, Clone, Copy)]
pub enum FxStatus {
    Complete,
    Partial,
    NotApplicable,
}

#[derive(Debug)]
pub struct Conversion {
    pub currency: String,
    pub rate: Option<Decimal>,
    pub market_value: Option<Decimal>,
    pub status: FxStatus,
    pub reason: &'static str,
}

#[derive(Debug)]
pub struct Valued<'a> {
    pub account_id: i64,
    pub ticker: &'a str,
    pub position: &'a Position,
    pub status: Status,
    pub reason: &'static str,
    pub currency: Option<String>,
    pub observed_at: Option<DateTime<FixedOffset>>,
    pub session: Option<String>,
    pub current_price: Option<Decimal>,
    pub market_value: Option<Decimal>,
    pub profit: Option<Decimal>,
    pub display: Option<Conversion>,
    pub usd_market_value: Option<Decimal>,
}

enum Source {
    FaceValue,
    Unsupported,
    Market(Instrument),
}

struct Holding<'a> {
    account_id: i64,
    ticker: &'a str,
    position: &'a Position,
    source: Source,
}

pub struct Plan<'a> {
    display: Option<String>,
    holdings: Vec<Holding<'a>>,
    instruments: BTreeSet<Instrument>,
}

pub struct Priced<'a> {
    display: Option<String>,
    rows: Vec<Valued<'a>>,
    pairs: BTreeSet<Pair>,
}

fn display_currency(value: &str) -> FtResult<String> {
    let currency = trim(value).to_uppercase();
    if currency == "RMB" {
        return Ok("CNY".into());
    }
    if !FIAT.contains(&currency.as_str()) {
        return Err(FtError::bad_request("valuation.invalid_display_currency"));
    }
    Ok(currency)
}

impl<'a> Plan<'a> {
    pub fn new(
        positions: impl IntoIterator<Item = (i64, &'a str, &'a Position)>,
        configured: &[&str],
        display: Option<&str>,
    ) -> FtResult<Self> {
        let display = display.map(display_currency).transpose()?;
        let mut instruments = BTreeSet::new();
        let mut holdings = Vec::new();
        for (account_id, ticker, position) in positions {
            if position.shares.is_zero() {
                continue;
            }
            let identity = trim(ticker);
            if identity.is_empty() {
                return Err(FtError::bad_request("valuation.invalid_identity"));
            }
            let source =
                if position.cost.is_none() || FIAT.contains(&identity.to_uppercase().as_str()) {
                    Source::FaceValue
                } else if configured
                    .iter()
                    .any(|base| trim(base).eq_ignore_ascii_case(identity))
                {
                    Source::Unsupported
                } else {
                    match Instrument::from_identity(identity) {
                        Some(key) => {
                            instruments.insert(key.clone());
                            Source::Market(key)
                        }
                        None => Source::Unsupported,
                    }
                };
            holdings.push(Holding {
                account_id,
                ticker,
                position,
                source,
            });
        }
        Ok(Self {
            display,
            holdings,
            instruments,
        })
    }

    pub fn instruments(&self) -> &BTreeSet<Instrument> {
        &self.instruments
    }

    pub fn face_value_pairs(&self) -> BTreeSet<Pair> {
        let mut pairs = BTreeSet::new();
        for holding in &self.holdings {
            if matches!(holding.source, Source::FaceValue) {
                collect_pairs(
                    &mut pairs,
                    &trim(holding.ticker).to_uppercase(),
                    self.display.as_deref(),
                );
            }
        }
        pairs
    }

    pub fn quote_pairs(
        &self,
        kind: Kind,
        quote: &Quote,
        now: DateTime<FixedOffset>,
    ) -> BTreeSet<Pair> {
        let mut pairs = BTreeSet::new();
        if let Quote::Observed {
            price,
            currency: Some(currency),
            observed_at,
            ..
        } = quote
        {
            let base = trim(currency).to_uppercase();
            if !base.is_empty()
                && Decimal::price(price).is_some()
                && !observed_at.is_some_and(|at| freshness(kind, now - at) == Status::Partial)
            {
                collect_pairs(&mut pairs, &base, self.display.as_deref());
            }
        }
        pairs
    }

    pub fn price(
        self,
        quotes: &BTreeMap<Instrument, Quote>,
        now: DateTime<FixedOffset>,
    ) -> Priced<'a> {
        let mut pairs = BTreeSet::new();
        let mut rows = Vec::with_capacity(self.holdings.len());
        for holding in self.holdings {
            let row = holding.price(quotes, now);
            if let (Some(base), Some(_)) = (&row.currency, &row.market_value) {
                collect_pairs(&mut pairs, base, self.display.as_deref());
            }
            rows.push(row);
        }
        Priced {
            display: self.display,
            rows,
            pairs,
        }
    }
}

fn collect_pairs(pairs: &mut BTreeSet<Pair>, base: &str, display: Option<&str>) {
    for target in [Some("USD"), display].into_iter().flatten() {
        if base != target {
            pairs.insert(Pair::new(base, target));
        }
    }
}

fn freshness(kind: Kind, age: Duration) -> Status {
    let (fresh, maximum) = if kind == Kind::Crypto {
        (1, 7)
    } else {
        (5, 30)
    };
    if age > Duration::days(maximum) {
        Status::Partial
    } else if age > Duration::days(fresh) {
        Status::Stale
    } else {
        Status::Complete
    }
}

impl<'a> Holding<'a> {
    fn price(self, quotes: &BTreeMap<Instrument, Quote>, now: DateTime<FixedOffset>) -> Valued<'a> {
        let mut row = Valued {
            account_id: self.account_id,
            ticker: self.ticker,
            position: self.position,
            status: Status::Partial,
            reason: "empty_provider_response",
            currency: None,
            observed_at: None,
            session: None,
            current_price: None,
            market_value: None,
            profit: None,
            display: None,
            usd_market_value: None,
        };
        let instrument = match self.source {
            Source::FaceValue => {
                row.status = Status::Complete;
                row.reason = "ok";
                row.currency = Some(trim(self.ticker).to_uppercase());
                row.current_price = Some(Decimal::one());
                row.set_market_value(Decimal::from(&self.position.shares));
                return row;
            }
            Source::Unsupported => {
                row.status = Status::Unsupported;
                row.reason = "unsupported_identity";
                return row;
            }
            Source::Market(key) => key,
        };
        match quotes.get(&instrument) {
            None => {}
            Some(Quote::Unsupported) => {
                row.status = Status::Unsupported;
                row.reason = "unsupported_identity";
            }
            Some(Quote::ProviderError) => row.reason = "provider_error",
            Some(Quote::Deadline) => row.reason = "query_deadline_exceeded",
            Some(Quote::Observed {
                price,
                currency,
                observed_at,
                session,
            }) => {
                let Some(unit) = Decimal::price(price) else {
                    row.reason = "non_finite_price";
                    return row;
                };
                row.observed_at = *observed_at;
                row.session = Some(
                    session
                        .as_deref()
                        .filter(|s| !s.is_empty())
                        .unwrap_or("unknown")
                        .to_owned(),
                );
                row.status = observed_at
                    .map(|at| freshness(instrument.kind, now - at))
                    .unwrap_or(Status::Complete);
                row.reason = match (row.status, observed_at) {
                    (_, None) => "quote_time_unknown",
                    (Status::Complete, _) => "ok",
                    _ => "stale_quote",
                };
                if row.status == Status::Partial {
                    return row;
                }
                row.currency = currency
                    .as_deref()
                    .map(trim)
                    .filter(|v| !v.is_empty())
                    .map(str::to_uppercase);
                let market = unit.multiply(&Decimal::from(&self.position.shares));
                row.set_market_value(market);
                row.current_price = Some(unit);
            }
        }
        row
    }
}

impl<'a> Priced<'a> {
    pub fn fx_pairs(&self) -> &BTreeSet<Pair> {
        &self.pairs
    }

    pub fn finish(self, rates: &BTreeMap<Pair, String>) -> Vec<Valued<'a>> {
        let rates: BTreeMap<_, _> = self
            .pairs
            .into_iter()
            .filter_map(|key| {
                let rate = Decimal::rate(rates.get(&key)?)?;
                Some((key, rate))
            })
            .collect();
        let mut rows = self.rows;
        for row in &mut rows {
            row.display = self
                .display
                .as_ref()
                .map(|target| row.convert(target, &rates));
            row.usd_market_value = if self.display.as_deref() == Some("USD") {
                row.display
                    .as_ref()
                    .and_then(|display| display.market_value.clone())
            } else {
                row.convert("USD", &rates).market_value
            };
        }
        rows
    }
}

impl Valued<'_> {
    fn set_market_value(&mut self, market: Decimal) {
        if self
            .currency
            .as_ref()
            .is_some_and(|v| v.eq_ignore_ascii_case(&self.position.currency))
        {
            self.profit = self
                .position
                .cost
                .as_ref()
                .map(|cost| market.subtract(&Decimal::from(cost)));
        }
        self.market_value = Some(market);
    }

    fn convert(&self, target: &str, rates: &BTreeMap<Pair, Decimal>) -> Conversion {
        let currency = target.into();
        let (Some(base), Some(value)) = (&self.currency, &self.market_value) else {
            return Conversion {
                currency,
                rate: None,
                market_value: None,
                status: FxStatus::NotApplicable,
                reason: "currency_unspecified",
            };
        };
        let (rate, converted) = if base == target {
            (Decimal::one(), value.clone())
        } else if let Some(rate) = rates.get(&Pair::new(base, target)) {
            (rate.clone(), value.multiply(rate))
        } else {
            return Conversion {
                currency,
                rate: None,
                market_value: None,
                status: FxStatus::Partial,
                reason: "fx_unavailable",
            };
        };
        Conversion {
            currency,
            rate: Some(rate),
            market_value: Some(converted),
            status: FxStatus::Complete,
            reason: "ok",
        }
    }
}
