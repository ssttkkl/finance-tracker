//! 只把受支持的资产 ID 发给行情源。持仓数量、账户、用户输入均留在本进程。
use crate::{
    http::{self, Object},
    Batch, Provider, SourceError,
};
use chrono::Utc;
use ft_core::investment::valuation::{Decimal, Kind, Quote};
use reqwest::{Client, StatusCode};
use tokio::time::Instant;

#[cfg(test)]
mod tests;

pub struct CryptoQuotes {
    client: Client,
    endpoint: String,
}

fn asset(ticker: &str) -> Option<&'static str> {
    Some(match ticker {
        "btc" => "bitcoin",
        "eth" => "ethereum",
        "usdt" => "tether",
        "usdc" => "usd-coin",
        "sol" => "solana",
        "bnb" => "binancecoin",
        "xrp" => "ripple",
        "doge" => "dogecoin",
        "ada" => "cardano",
        _ => return None,
    })
}

impl CryptoQuotes {
    pub fn new() -> Result<Self, SourceError> {
        Ok(Self {
            client: http::client("ft-market/1.0")?,
            endpoint: "https://api.coingecko.com/api/v3/simple/price".into(),
        })
    }
}

fn usd_price(values: &Object<'_>, id: &str) -> Result<Option<String>, SourceError> {
    let Some(raw) = values.field(id)? else {
        return Ok(None);
    };
    let fields = serde_json::from_str::<Object>(raw.get())
        .map_err(|_| SourceError)?
        .unique()?;
    let Some(usd) = fields.get("usd") else {
        return Ok(None);
    };
    let price = http::number(usd)?;
    Ok(Decimal::price(&price).map(|_| price))
}

impl Provider for CryptoQuotes {
    async fn quotes(
        &self,
        kind: Kind,
        symbols: &[&str],
        out: &mut Batch<'_>,
        deadline: Instant,
    ) -> Result<(), SourceError> {
        let mut requested = Vec::new();
        for &ticker in symbols {
            match asset(ticker) {
                Some(name) if kind == Kind::Crypto => requested.push((ticker, name)),
                _ => out.publish(ticker, Quote::Unsupported),
            }
        }
        if requested.is_empty() || Instant::now() >= deadline {
            return Ok(());
        }
        // Budget 已对每种标的排序、去重并限制批量大小，整个请求由同一截止时间取消。
        let ids = requested
            .iter()
            .map(|(_, name)| *name)
            .collect::<Vec<_>>()
            .join(",");
        let response = self
            .client
            .get(&self.endpoint)
            .header(reqwest::header::ACCEPT, "application/json")
            .query(&[("ids", ids.as_str()), ("vs_currencies", "usd")])
            .send()
            .await
            .map_err(|_| SourceError)?;
        if response.status() != StatusCode::OK {
            return Err(SourceError);
        }
        let bytes = http::body(response).await?.ok_or(SourceError)?;
        let values: Object = serde_json::from_slice(&bytes).map_err(|_| SourceError)?;
        let received = Utc::now().fixed_offset();
        for (ticker, id) in requested {
            let price = match usd_price(&values, id) {
                Ok(Some(price)) => price,
                Ok(None) => continue,
                Err(_) => {
                    out.publish(ticker, Quote::ProviderError);
                    continue;
                }
            };
            out.publish(
                ticker,
                Quote::Observed {
                    price,
                    currency: Some("USD".into()),
                    observed_at: Some(received),
                    session: None,
                },
            );
        }
        Ok(())
    }
}
