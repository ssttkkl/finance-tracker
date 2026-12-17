use ft_core::{
    cash::Amount,
    investment::{
        holdings::Position,
        valuation::{FxStatus, Kind, Pair, Plan, Quote, Status},
    },
};
use ft_market::{Batch, Budget, ExchangeRates, Provider, SourceError};
use std::{
    future::pending,
    sync::{
        atomic::{AtomicUsize, Ordering::SeqCst},
        Mutex,
    },
};
use tokio::time::{sleep, Duration, Instant};

#[derive(Default)]
struct Activity {
    active: AtomicUsize,
    peak: AtomicUsize,
    total: AtomicUsize,
}
struct Guard<'a>(&'a Activity);
impl Activity {
    fn enter(&self) -> Guard<'_> {
        self.peak
            .fetch_max(1 + self.active.fetch_add(1, SeqCst), SeqCst);
        self.total.fetch_add(1, SeqCst);
        Guard(self)
    }
}
impl Drop for Guard<'_> {
    fn drop(&mut self) {
        self.0.active.fetch_sub(1, SeqCst);
    }
}

#[derive(Default)]
struct Feed {
    quotes: Activity,
    fx: Activity,
    requests: Mutex<Vec<Vec<String>>>,
    slow_fx: bool,
}

fn quote(price: &str) -> Quote {
    Quote::Observed {
        price: price.into(),
        currency: Some("USD".into()),
        observed_at: None,
        session: None,
    }
}

impl Provider for Feed {
    async fn quotes(
        &self,
        kind: Kind,
        symbols: &[&str],
        out: &mut Batch<'_>,
        deadline: Instant,
    ) -> Result<(), SourceError> {
        assert!(Instant::now() < deadline);
        let _guard = self.quotes.enter();
        self.requests
            .lock()
            .unwrap()
            .push(symbols.iter().map(|s| s.to_string()).collect());
        sleep(Duration::from_millis(100)).await;
        for symbol in symbols {
            match *symbol {
                "aborted.us" => return Err(SourceError),
                "blocked.us" => pending::<()>().await,
                "missing.us" => continue,
                "spoof.us" => {
                    out.publish("btc", quote("999"));
                    out.publish(symbol, quote("1"));
                    out.publish(symbol, quote("999"));
                    continue;
                }
                _ => {}
            }
            out.publish(
                symbol,
                quote(match kind {
                    Kind::Security => "2",
                    Kind::Crypto => "3",
                    Kind::PredictionMarket => "4",
                }),
            );
        }
        Ok(())
    }
}
impl ExchangeRates for Feed {
    async fn fx(&self, pair: &Pair, _: chrono::NaiveDate, deadline: Instant) -> Option<String> {
        assert!(Instant::now() < deadline);
        let _guard = self.fx.enter();
        if self.slow_fx || pair.base == "HKD" {
            pending::<()>().await;
        }
        sleep(Duration::from_millis(150)).await;
        assert_eq!(pair.base, "USD");
        assert_eq!(pair.target, "CNY");
        Some("7.0".into())
    }
}
fn pos() -> Position {
    Position {
        shares: Amount::from_fact("10").unwrap(),
        cost: Some(Amount::from_fact("1").unwrap()),
        currency: "USD".into(),
    }
}

#[tokio::test(start_paused = true)]
async fn budget_starts_before_snapshot_and_expired_work_never_starts() {
    let feed = Feed::default();
    let budget = Budget::start();
    sleep(Duration::from_secs(3)).await;
    let p = pos();
    let plan = Plan::new([(1, "abc.us", &p)], &[], Some("CNY")).unwrap();
    let rows = budget
        .current(&feed, &feed, plan, chrono::Utc::now().fixed_offset())
        .await;
    assert_eq!(rows[0].reason, "query_deadline_exceeded");
    assert_eq!(feed.quotes.total.load(SeqCst), 0);
    assert_eq!(feed.fx.total.load(SeqCst), 0);
}

#[tokio::test(start_paused = true)]
async fn partial_results_survive_timeout_and_unstarted_batches_are_suppressed() {
    let start = Instant::now();
    let feed = Feed::default();
    let p = pos();
    let mut tickers = vec![
        "ABC.US".to_owned(),
        "blocked.us".into(),
        "BTC".into(),
        "pm:foo:no".into(),
    ];
    tickers.extend((0..160).map(|i| format!("z{i}.us")));
    let plan = Plan::new(tickers.iter().map(|s| (1, s.as_str(), &p)), &[], None).unwrap();
    let rows = Budget::start()
        .current(&feed, &feed, plan, chrono::Utc::now().fixed_offset())
        .await;
    assert_eq!(start.elapsed(), Duration::from_secs(2));
    assert_eq!(rows.len(), 164);
    for (i, value) in [(0, "20"), (2, "30"), (3, "40")] {
        assert_eq!(rows[i].market_value.as_ref().unwrap().to_string(), value);
    }
    assert_eq!(rows[1].reason, "query_deadline_exceeded");
    assert!(rows[4..]
        .iter()
        .all(|r| r.reason == "query_deadline_exceeded"));
    assert_eq!(feed.quotes.total.load(SeqCst), 3);
    assert_eq!(feed.quotes.peak.load(SeqCst), 3);
    assert_eq!(feed.quotes.active.load(SeqCst), 0);
}

#[tokio::test(start_paused = true)]
async fn provider_errors_keep_accepted_quotes_and_never_cross_groups() {
    let p = pos();
    let plan = Plan::new(
        [(1, "a.us", &p), (2, "aborted.us", &p), (3, "btc", &p)],
        &[],
        None,
    )
    .unwrap();
    let feed = Feed::default();
    let rows = Budget::start()
        .current(&feed, &feed, plan, chrono::Utc::now().fixed_offset())
        .await;
    assert_eq!(rows[0].status, Status::Complete);
    assert_eq!(rows[1].reason, "provider_error");
    assert_eq!(rows[2].status, Status::Complete);
    let plan = Plan::new(
        [
            (1, "btc", &p),
            (2, "BTC", &p),
            (3, "spoof.us", &p),
            (4, "missing.us", &p),
        ],
        &[],
        Some("CNY"),
    )
    .unwrap();
    let rows = Budget::start()
        .current(&feed, &feed, plan, chrono::Utc::now().fixed_offset())
        .await;
    assert_eq!(rows[0].market_value, rows[1].market_value);
    assert_eq!(rows[1].market_value.as_ref().unwrap().to_string(), "30");
    assert_eq!(rows[2].market_value.as_ref().unwrap().to_string(), "10");
    assert_eq!(rows[3].reason, "empty_provider_response");
    assert_eq!(
        rows[0]
            .display
            .as_ref()
            .unwrap()
            .market_value
            .as_ref()
            .unwrap()
            .to_string(),
        "210.0"
    );
    assert_eq!(feed.fx.total.load(SeqCst), 1);
}

#[tokio::test(start_paused = true)]
async fn fx_uses_remaining_time_and_bounded_concurrency() {
    let start = Instant::now();
    let budget = Budget::start();
    let feed = Feed {
        slow_fx: true,
        ..Default::default()
    };
    let p = Position {
        cost: None,
        ..pos()
    };
    let names: Vec<_> = (0..40).map(|i| format!("TOKEN{i}")).collect();
    let plan = Plan::new(names.iter().map(|s| (1, s.as_str(), &p)), &[], Some("CNY")).unwrap();
    sleep(Duration::from_millis(1700)).await;
    let rows = budget
        .current(&feed, &feed, plan, chrono::Utc::now().fixed_offset())
        .await;
    assert_eq!(start.elapsed(), Duration::from_secs(2));
    assert_eq!(feed.fx.total.load(SeqCst), 8);
    assert_eq!(feed.fx.peak.load(SeqCst), 8);
    assert_eq!(feed.fx.active.load(SeqCst), 0);
    assert!(rows.iter().all(
        |r| r.market_value.is_some() && r.display.as_ref().unwrap().status == FxStatus::Partial
    ));
}

#[tokio::test(start_paused = true)]
async fn cancellation_drops_inflight_calls() {
    let feed = Feed::default();
    let p = pos();
    let plan = Plan::new([(1, "blocked.us", &p)], &[], None).unwrap();
    let task = Budget::start().current(&feed, &feed, plan, chrono::Utc::now().fixed_offset());
    assert!(tokio::time::timeout(Duration::from_millis(250), task)
        .await
        .is_err());
    assert_eq!(feed.quotes.total.load(SeqCst), 1);
    assert_eq!(feed.quotes.active.load(SeqCst), 0);
}

#[tokio::test(start_paused = true)]
async fn a_blocked_batch_cannot_starve_fx_for_an_already_observed_quote() {
    let feed = Feed::default();
    let p = pos();
    let plan = Plan::new([(1, "abc.us", &p), (2, "blocked.us", &p)], &[], Some("CNY")).unwrap();
    let rows = Budget::start()
        .current(&feed, &feed, plan, chrono::Utc::now().fixed_offset())
        .await;
    assert_eq!(feed.fx.total.load(SeqCst), 1);
    assert_eq!(rows[0].display.as_ref().unwrap().status, FxStatus::Complete);
    assert_eq!(rows[1].reason, "query_deadline_exceeded");
}

#[tokio::test(start_paused = true)]
async fn batches_are_bounded_and_do_not_repeat_across_accounts() {
    fn require_send<T: Send>(_: &T) {}
    let feed = Feed::default();
    let p = pos();
    let names: Vec<_> = (0..130).map(|i| format!("security-{i}.us")).collect();
    let positions = names
        .iter()
        .flat_map(|s| [(1, s.as_str(), &p), (2, s.as_str(), &p)]);
    let plan = Plan::new(positions, &[], Some("CNY")).unwrap();
    let run = Budget::start().current(&feed, &feed, plan, chrono::Utc::now().fixed_offset());
    require_send(&run);
    let results = run.await;
    assert_eq!(results.len(), 260);
    let batches = feed.requests.lock().unwrap();
    assert_eq!(
        batches.iter().map(Vec::len).collect::<Vec<_>>(),
        [64, 64, 2]
    );
    assert_eq!(feed.quotes.peak.load(SeqCst), 1);
    assert_eq!(feed.fx.total.load(SeqCst), 1);
    assert!(results
        .iter()
        .all(|r| r.display.as_ref().unwrap().status == FxStatus::Complete));
}

#[tokio::test(start_paused = true)]
async fn cancel_during_both_quote_and_fx_waits_leaves_no_pending_work() {
    let feed = Feed {
        slow_fx: true,
        ..Feed::default()
    };
    let p = pos();
    let plan = Plan::new([(1, "abc.us", &p), (2, "blocked.us", &p)], &[], Some("CNY")).unwrap();
    let work = Budget::start().current(&feed, &feed, plan, chrono::Utc::now().fixed_offset());
    assert!(tokio::time::timeout(Duration::from_millis(300), work)
        .await
        .is_err());
    for calls in [&feed.quotes, &feed.fx] {
        assert_eq!(calls.total.load(SeqCst), 1);
        assert_eq!(calls.active.load(SeqCst), 0);
    }
}

#[tokio::test(start_paused = true)]
async fn surviving_rate_remains_when_others_expire() {
    let feed = Feed::default();
    let usd = Position {
        cost: None,
        ..pos()
    };
    let hkd = Position {
        cost: None,
        currency: "HKD".into(),
        ..pos()
    };
    let plan = Plan::new([(1, "USD", &usd), (2, "HKD", &hkd)], &[], Some("CNY")).unwrap();
    let rows = Budget::start()
        .current(&feed, &feed, plan, chrono::Utc::now().fixed_offset())
        .await;
    assert_eq!(feed.fx.total.load(SeqCst), 3);
    assert_eq!(
        rows[0]
            .display
            .as_ref()
            .unwrap()
            .market_value
            .as_ref()
            .unwrap()
            .to_string(),
        "70.0"
    );
    assert_eq!(rows[1].display.as_ref().unwrap().status, FxStatus::Partial);
    assert!(rows[1].usd_market_value.is_none());
    assert_eq!(rows[1].market_value.as_ref().unwrap().to_string(), "10");
}
