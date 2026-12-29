use super::{data::*, Listing, ResultQuote, SecurityQuotes};
use crate::{http, SourceError};
use chrono::{Datelike, NaiveDate, NaiveDateTime};
use chrono_tz::America;
use ft_core::investment::valuation::{Decimal, Quote};
use reqwest::header::HeaderValue;
use serde_json::value::RawValue;
use tokio::time::Instant;

pub(super) struct Sources {
    pub(super) cboe: String,
    pub(super) nasdaq: String,
    pub(super) finnhub: String,
    pub(super) token: Option<HeaderValue>,
}
impl Default for Sources {
    fn default() -> Self {
        Self {
            cboe: "https://cdn.cboe.com".into(),
            nasdaq: "https://api.nasdaq.com".into(),
            finnhub: "https://finnhub.io".into(),
            token: None,
        }
    }
}

impl SecurityQuotes {
    // 由服务端注入，不从命令参数或用户账户读取。
    pub fn with_finnhub_key(mut self, key: &str) -> Result<Self, SourceError> {
        self.us.token = if key.is_empty() {
            None
        } else {
            let mut token = HeaderValue::from_str(key).map_err(|_| SourceError)?;
            token.set_sensitive(true);
            Some(token)
        };
        Ok(self)
    }

    pub(super) async fn fallback(&self, listing: &Listing, deadline: Instant) -> ResultQuote {
        let chart = self.chart(listing).await;
        if listing.zone != America::New_York || matches!(chart, Ok(Some(_))) {
            return chart;
        }
        let mut failed = chart.is_err();
        for source in [Source::Cboe, Source::Nasdaq, Source::Finnhub] {
            if Instant::now() >= deadline {
                break;
            }
            match self.us_quote(source, listing).await {
                Ok(Some(quote)) => return Ok(Some(quote)),
                Ok(None) => (),
                Err(_) => failed = true,
            }
        }
        if failed {
            Err(SourceError)
        } else {
            Ok(None)
        }
    }

    async fn us_quote(&self, source: Source, listing: &Listing) -> ResultQuote {
        let ticker = &listing.symbol;
        let request = match source {
            Source::Cboe => self.client.get(format!(
                "{}/api/global/delayed_quotes/quotes/{ticker}.json",
                self.us.cboe
            )),
            Source::Nasdaq => self.client.get(format!(
                "{}/api/quote/{ticker}/info?assetclass=stocks",
                self.us.nasdaq
            )),
            Source::Finnhub => {
                let Some(token) = &self.us.token else {
                    return Ok(None);
                };
                self.client
                    .get(format!("{}/api/v1/quote", self.us.finnhub))
                    .query(&[("symbol", ticker)])
                    .header("x-finnhub-token", token)
            }
        };
        let body = self.fetch(request).await?;
        let top = serde_json::from_slice::<http::Object>(&body)
            .map_err(|_| SourceError)?
            .unique()?;
        check_symbol(&top, ticker)?;
        let (value, at) = match source {
            Source::Cboe => {
                let data = source_data(&top, ticker)?;
                let value = quoted_price(get(&data, "current_price")?)?;
                let time = read::<String>(get(&top, "timestamp")?)?;
                year(time.split_once('-').map(|(year, _)| year))?;
                let at = NaiveDateTime::parse_from_str(&time, "%Y-%m-%d %H:%M:%S")
                    .map_err(|_| SourceError)?;
                (value, at.and_utc().fixed_offset())
            }
            Source::Nasdaq => {
                let data = source_data(&top, ticker)?;
                let primary = fields(get(&data, "primaryData")?)?;
                check_symbol(&primary, ticker)?;
                let value = quoted_price(get(&primary, "lastSalePrice")?)?;
                let raw = read::<String>(get(&primary, "lastTradeTimestamp")?)?;
                let time = raw.split_whitespace().collect::<Vec<_>>().join(" ");
                year(time.rsplit_once(' ').map(|(_, year)| year))?;
                let day = NaiveDate::parse_from_str(&time, "%b %d, %Y").map_err(|_| SourceError)?;
                (
                    value,
                    day.and_time(chrono::NaiveTime::MIN)
                        .and_utc()
                        .fixed_offset(),
                )
            }
            Source::Finnhub => (price(get(&top, "c")?)?, epoch(get(&top, "t")?)?),
        };
        if !(1..=9999).contains(&at.year()) {
            return Err(SourceError);
        }
        let session = match source {
            Source::Nasdaq => "unknown",
            _ => listing.session(at),
        };
        Ok(Some(Quote::Observed {
            price: value,
            currency: Some("USD".into()),
            observed_at: Some(at),
            session: Some(session.into()),
        }))
    }
}

// chrono 的 %Y 会把两位年份按公元一世纪解析。来源应明确给出四位年份。
fn year(text: Option<&str>) -> Result<(), SourceError> {
    text.filter(|s| s.len() == 4 && s.bytes().all(|b| b.is_ascii_digit()))
        .map(|_| ())
        .ok_or(SourceError)
}

enum Source {
    Cboe,
    Nasdaq,
    Finnhub,
}

fn source_data<'a>(top: &Fields<'a>, ticker: &str) -> Result<Fields<'a>, SourceError> {
    let data = fields(get(top, "data")?)?;
    check_symbol(&data, ticker)?;
    Ok(data)
}

// 显示金额可能带美元符号或千分位。只接受完整数值，不截取字符串中的第一段数字。
fn quoted_price(raw: &RawValue) -> Result<String, SourceError> {
    let text = http::number(raw)?;
    let trimmed = text.trim();
    let value = trimmed.strip_prefix('$').unwrap_or(trimmed).trim();
    if value.contains(',') {
        let whole = value.split('.').next().ok_or(SourceError)?;
        let whole = whole.strip_prefix(['+', '-']).unwrap_or(whole);
        let mut parts = whole.split(',');
        let first = parts.next().ok_or(SourceError)?;
        if !(1..=3).contains(&first.len())
            || !first.bytes().all(|b| b.is_ascii_digit())
            || parts.any(|part| part.len() != 3 || !part.bytes().all(|b| b.is_ascii_digit()))
            || value
                .split_once('.')
                .is_some_and(|(_, fraction)| fraction.contains(','))
        {
            return Err(SourceError);
        }
    }
    let value = value.replace(',', "");
    Decimal::price(&value).map(|_| value).ok_or(SourceError)
}
