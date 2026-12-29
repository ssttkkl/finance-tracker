//! 主源和备用源都用规范化证券代码查询，禁止用其他证券的行情填补缺价。
use crate::{http, Batch, Provider, SourceError};
use chrono::{DateTime, FixedOffset, Timelike};
use chrono_tz::{America, Asia, Tz};
use ft_core::investment::valuation::{Kind, Quote};
use futures_util::{stream, StreamExt};
use reqwest::{Client, StatusCode};
use std::collections::BTreeMap;
use tokio::time::{timeout_at, Duration, Instant};

mod data;
#[cfg(test)]
mod tests;
mod us;
mod yahoo;

const CONCURRENCY: usize = 8;
const PRIMARY_TIME: Duration = Duration::from_millis(250);
type ResultQuote = Result<Option<Quote>, SourceError>;

pub struct SecurityQuotes {
    client: Client,
    primary: String,
    chart: String,
    us: us::Sources,
}

struct Listing {
    symbol: String,
    zone: Tz,
    currency: &'static str,
}

impl Listing {
    fn new(ticker: &str) -> Option<Self> {
        let (code, market) = ticker.split_once('.')?;
        if code.is_empty() || !code.bytes().all(|b| b.is_ascii_alphanumeric() || b == b'-') {
            return None;
        }
        let (zone, currency) = match market {
            "us" => (America::New_York, "USD"),
            "hk" => (Asia::Hong_Kong, "HKD"),
            "ss" | "sz" => (Asia::Shanghai, "CNY"),
            "t" => (Asia::Tokyo, "JPY"),
            "ks" | "kq" => (Asia::Seoul, "KRW"),
            "tw" => (Asia::Taipei, "TWD"),
            _ => return None,
        };
        let symbol = if market == "us" { code } else { ticker };
        Some(Self {
            symbol: symbol.to_ascii_uppercase(),
            zone,
            currency,
        })
    }

    fn session(&self, at: DateTime<FixedOffset>) -> &'static str {
        let local = at.with_timezone(&self.zone);
        let minute = local.hour() * 60 + local.minute();
        match (self.zone, minute) {
            (America::New_York, 240..570) => "pre_market",
            (America::New_York, 570..960)
            | (Asia::Hong_Kong, 570..720 | 780..960)
            | (Asia::Shanghai, 570..690 | 780..900)
            | (Asia::Tokyo, 540..690 | 750..900)
            | (Asia::Seoul, 540..930)
            | (Asia::Taipei, 540..810) => "regular",
            (America::New_York | Asia::Hong_Kong, 960..1200)
            | (Asia::Seoul, 940..1080)
            | (Asia::Taipei, 840..870) => "post_market",
            (America::New_York, _) => "overnight",
            _ => "unknown",
        }
    }
}

impl SecurityQuotes {
    pub fn new() -> Result<Self, SourceError> {
        Ok(Self {
            client: http::client("ft-market/1.0")?,
            us: us::Sources::default(),
            primary: "https://query2.finance.yahoo.com".into(),
            chart: "https://query1.finance.yahoo.com".into(),
        })
    }

    async fn fetch(&self, request: reqwest::RequestBuilder) -> Result<Vec<u8>, SourceError> {
        let response = request
            .header(reqwest::header::ACCEPT, "application/json")
            .send()
            .await
            .map_err(|_| SourceError)?;
        if response.status() != StatusCode::OK {
            return Err(SourceError);
        }
        http::body(response).await?.ok_or(SourceError)
    }

    async fn primary(&self, listing: &Listing) -> ResultQuote {
        let url=format!("{}/v8/finance/chart/{}?range=1d&interval=5m&includePrePost=false&events=div%2Csplits%2CcapitalGains",self.primary,listing.symbol);
        yahoo::close(&self.fetch(self.client.get(url)).await?, listing)
    }

    async fn chart(&self, listing: &Listing) -> ResultQuote {
        let url = format!(
            "{}/v8/finance/chart/{}?range=1d&interval=1m",
            self.chart, listing.symbol
        );
        yahoo::latest(&self.fetch(self.client.get(url)).await?, listing)
    }
}

impl Provider for SecurityQuotes {
    async fn quotes(
        &self,
        kind: Kind,
        symbols: &[&str],
        out: &mut Batch<'_>,
        deadline: Instant,
    ) -> Result<(), SourceError> {
        let mut pending = BTreeMap::new();
        let mut listings = Vec::new();
        for &ticker in symbols {
            match Listing::new(ticker) {
                Some(listing) if kind == Kind::Security => {
                    listings.push((ticker, listing));
                    pending.insert(listings.len() - 1, false);
                }
                _ => out.publish(ticker, Quote::Unsupported),
            }
        }
        // 截止时间从本类第一批开始算，不能每次请求再等 250 毫秒。
        let stop = deadline.min(out.group_started + PRIMARY_TIME);
        let primary = async {
            let mut requests = stream::iter(0..listings.len())
                .map(|index: usize| {
                    let listing = &listings[index].1;
                    async move {
                        let result = if Instant::now() >= stop {
                            Ok(None)
                        } else {
                            self.primary(listing).await
                        };
                        (index, result)
                    }
                })
                .buffer_unordered(CONCURRENCY);
            while let Some((i, result)) = requests.next().await {
                if Instant::now() >= stop {
                    break;
                }
                match result {
                    Ok(Some(quote)) => {
                        out.publish(listings[i].0, quote);
                        pending.remove(&i);
                    }
                    other => {
                        pending.insert(i, other.is_err());
                    }
                }
            }
        };
        let _ = timeout_at(stop, primary).await;
        let mut requests = stream::iter(pending)
            .map(|(i, failed)| {
                let listing = &listings[i].1;
                async move {
                    if Instant::now() >= deadline {
                        return (i, None);
                    }
                    let quote = match self.fallback(listing, deadline).await {
                        Ok(None) if failed => Some(Quote::ProviderError),
                        Ok(value) => value,
                        Err(_) => Some(Quote::ProviderError),
                    };
                    (i, quote)
                }
            })
            .buffer_unordered(CONCURRENCY);
        while let Some((i, quote)) = requests.next().await {
            if let Some(quote) = quote {
                out.publish(listings[i].0, quote);
            }
        }
        Ok(())
    }
}
