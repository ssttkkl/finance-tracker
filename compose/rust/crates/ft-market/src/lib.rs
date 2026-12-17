//! 行情和汇率共享一次持仓查询的截止时间。调用方在读取本地持仓前启动计时。
mod crypto;
mod fx;
mod http;
mod security;
pub use crypto::CryptoQuotes;
pub use security::SecurityQuotes;
#[cfg(test)]
mod test_server;
use chrono::{DateTime, FixedOffset, NaiveDate};
use ft_core::investment::valuation::{Instrument, Kind, Pair, Plan, Quote, Valued};
use futures_util::{future::join_all, stream, StreamExt};
pub use fx::FxRates;
use std::collections::{btree_map::Entry, BTreeSet};
use std::{collections::BTreeMap, future::Future};
use tokio::sync::mpsc;
use tokio::time::{timeout_at, Duration, Instant};

const BATCH_SIZE: usize = 64;
const FX_CONCURRENCY: usize = 8;

#[derive(Clone, Copy)]
pub struct Budget {
    deadline: Instant,
}

#[derive(Debug)]
pub struct SourceError;

/// 实现须可取消。回退和重试沿用传入的截止时间，不自行派生后台任务。
pub trait Provider: Sync {
    fn quotes(
        &self,
        kind: Kind,
        symbols: &[&str],
        out: &mut Batch<'_>,
        deadline: Instant,
    ) -> impl Future<Output = Result<(), SourceError>> + Send;
}

pub trait ExchangeRates: Sync {
    fn fx(
        &self,
        pair: &Pair,
        day: NaiveDate,
        deadline: Instant,
    ) -> impl Future<Output = Option<String>> + Send;
}

/// 只接受本批请求的标的。数据源可逐项交付，之后超时或失败也能保留已有报价。
pub struct Batch<'a> {
    symbols: &'a [&'a str],
    kind: Kind,
    group_started: Instant,
    deadline: Instant,
    on_quote: &'a (dyn Fn(Kind, &Quote) + Sync),
    accepted: &'a mut BTreeMap<Instrument, Quote>,
}

impl Batch<'_> {
    pub fn publish(&mut self, ticker: &str, quote: Quote) {
        if Instant::now() >= self.deadline || self.symbols.binary_search(&ticker).is_err() {
            return;
        }
        if let Entry::Vacant(slot) = self.accepted.entry(Instrument {
            kind: self.kind,
            ticker: ticker.into(),
        }) {
            (self.on_quote)(self.kind, &quote);
            slot.insert(quote);
        }
    }
}

impl Budget {
    pub fn start() -> Self {
        Self {
            deadline: Instant::now() + Duration::from_secs(2),
        }
    }

    pub fn deadline(&self) -> Instant {
        self.deadline
    }

    pub async fn current<'a>(
        self,
        provider: &impl Provider,
        exchange: &impl ExchangeRates,
        plan: Plan<'a>,
        observed_now: DateTime<FixedOffset>,
    ) -> Vec<Valued<'a>> {
        // 每类行情最多一个批次在等待。标的按类型和代码排序，批内可以二分查找。
        let mut groups = BTreeMap::<Kind, Vec<&str>>::new();
        for key in plan.instruments() {
            groups.entry(key.kind).or_default().push(&key.ticker);
        }
        // 仅首次收到标的结果时通知一次，队列长度不会超过去重后的标的数。
        let (tx, rx) = mpsc::channel(plan.instruments().len().max(1));
        let fetch_quotes = async {
            let on_quote = |kind, quote: &Quote| {
                let pairs = plan.quote_pairs(kind, quote, observed_now);
                if !pairs.is_empty() {
                    let _ = tx.try_send(pairs);
                }
            };
            let batches = groups
                .into_iter()
                .map(|(kind, symbols)| self.group(provider, kind, symbols, &on_quote));
            let results = join_all(batches).await;
            drop(tx);
            results.into_iter().flatten().collect()
        };
        let (quotes, rates) = tokio::join!(
            fetch_quotes,
            self.rates(
                exchange,
                observed_now.naive_utc().date(),
                plan.face_value_pairs(),
                rx
            )
        );
        plan.price(&quotes, observed_now).finish(&rates)
    }

    async fn rates(
        self,
        exchange: &impl ExchangeRates,
        day: NaiveDate,
        initial: BTreeSet<Pair>,
        rx: mpsc::Receiver<BTreeSet<Pair>>,
    ) -> BTreeMap<Pair, String> {
        let incoming = stream::unfold(rx, |mut rx| async move {
            rx.recv().await.map(|batch| (batch, rx))
        });
        let mut requested = BTreeSet::new();
        let requests = stream::iter(initial)
            .chain(incoming.flat_map(stream::iter))
            .filter(|pair| std::future::ready(requested.insert(pair.clone())))
            .map(|pair| async move {
                if Instant::now() >= self.deadline {
                    return None;
                }
                let rate = timeout_at(self.deadline, exchange.fx(&pair, day, self.deadline))
                    .await
                    .ok()??;
                (Instant::now() < self.deadline).then_some((pair, rate))
            })
            .buffer_unordered(FX_CONCURRENCY);
        let mut pending = std::pin::pin!(requests);
        let mut rates = BTreeMap::new();
        while Instant::now() < self.deadline {
            match pending.next().await {
                Some(Some((pair, rate))) => {
                    rates.insert(pair, rate);
                }
                Some(None) => continue,
                None => break,
            }
        }
        rates
    }

    async fn group(
        self,
        provider: &impl Provider,
        kind: Kind,
        symbols: Vec<&str>,
        on_quote: &(dyn Fn(Kind, &Quote) + Sync),
    ) -> BTreeMap<Instrument, Quote> {
        let mut accepted = BTreeMap::new();
        let group_started = Instant::now();
        for chunk in symbols.chunks(BATCH_SIZE) {
            let fallback = if Instant::now() >= self.deadline {
                Quote::Deadline
            } else {
                let mut out = Batch {
                    symbols: chunk,
                    on_quote,
                    kind,
                    group_started,
                    deadline: self.deadline,
                    accepted: &mut accepted,
                };
                match timeout_at(
                    self.deadline,
                    provider.quotes(kind, chunk, &mut out, self.deadline),
                )
                .await
                {
                    Ok(Ok(())) if Instant::now() < self.deadline => continue,
                    Ok(Err(_)) if Instant::now() < self.deadline => Quote::ProviderError,
                    _ => Quote::Deadline,
                }
            };
            for &ticker in chunk {
                accepted
                    .entry(Instrument {
                        kind,
                        ticker: ticker.into(),
                    })
                    .or_insert_with(|| fallback.clone());
            }
        }
        accepted
    }
}
