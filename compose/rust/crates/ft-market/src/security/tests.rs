use super::*;
use crate::{
    test_server::{mock, ok, Server},
    Budget, ExchangeRates,
};
use chrono::{DateTime, FixedOffset, NaiveDate};
use ft_core::{
    cash::Amount,
    investment::{
        holdings::Position,
        valuation::{Pair, Plan, Status, Valued},
    },
};
struct NoFx;
impl ExchangeRates for NoFx {
    async fn fx(&self, _: &Pair, _: NaiveDate, _: Instant) -> Option<String> {
        None
    }
}

fn feed(primary: &Server, chart: &Server) -> SecurityQuotes {
    let mut feed = SecurityQuotes::new().unwrap();
    feed.primary = primary.endpoint.clone();
    feed.chart = chart.endpoint.clone();
    feed.us.cboe = chart.endpoint.clone();
    feed.us.nasdaq = chart.endpoint.clone();
    feed.us.finnhub = chart.endpoint.clone();
    feed
}
fn position() -> Position {
    Position {
        shares: Amount::from_fact("2").unwrap(),
        cost: Some(Amount::from_fact("1234.56").unwrap()),
        currency: "USD".into(),
    }
}
async fn rows<'a>(feed: &SecurityQuotes, p: &'a Position, names: &[&'a str]) -> Vec<Valued<'a>> {
    let plan = Plan::new(
        names
            .iter()
            .enumerate()
            .map(|(i, t)| (82741 + i as i64, *t, p)),
        &[],
        None,
    )
    .unwrap();
    Budget::start()
        .current(
            feed,
            &NoFx,
            plan,
            "2026-08-13T01:00:00+00:00".parse().unwrap(),
        )
        .await
}

const BARS: &str = r#"{"chart":{"error":null,"result":[{"meta":{
    "instrumentType":"EQUITY","currency":"USD","exchangeTimezoneName":"America/New_York",
    "symbol":"AAPL","validRanges":["1d"],"tradingPeriods":{"regular":[[{"start":1786541400,"end":1786564800}]]}
},"timestamp":[1786541100,1786541700,1786541400,1786541710,1786564800],
"indicators":{"quote":[{"open":[10,11,12,13,14],"high":[10,11,12,13,14],"low":[10,11,12,13,14],
"close":[20,21,22,23.45678912345678912345,24],"volume":[10,11,12,13,14]}],
"adjclose":[{"adjclose":[0,0,0,0,0]}]}}]}}"#;
const META: &str = r#"{"chart":{"result":[{"meta":{"symbol":"AAPL","regularMarketPrice":"101","regularMarketTime":1786564800,"postMarketPrice":"102","postMarketTime":1786572000,"preMarketPrice":"99","preMarketTime":1786536000,"currency":"usd"}}]}}"#;

#[tokio::test]
async fn primary_combines_partial_bar_uses_only_unadjusted_close_and_does_not_fallback() {
    let main = mock(vec![ok(BARS)]).await;
    let chart = mock(vec![]).await;
    let p = position();
    let values = rows(
        &feed(&main, &chart),
        &p,
        &["aapl.us", "AAPL", "test?secret.us"],
    )
    .await;
    for r in &values[..2] {
        assert_eq!(r.status, Status::Complete);
        assert_eq!(
            r.current_price.as_ref().unwrap().to_string(),
            "23.45678912345678912345"
        );
        assert_eq!(r.observed_at.unwrap().timestamp(), 1786541700);
        assert_eq!(r.currency.as_deref(), Some("USD"));
        assert_eq!(r.session.as_deref(), Some("regular"));
    }
    assert_eq!(values[2].status, Status::Unsupported);
    assert!(chart.requests.lock().unwrap().is_empty());
    let req = main.requests.lock().unwrap();
    assert_eq!(req.len(), 1);
    assert_eq!(req[0].lines().next(),Some("GET /v8/finance/chart/AAPL?range=1d&interval=5m&includePrePost=false&events=div%2Csplits%2CcapitalGains HTTP/1.1"));
    for secret in ["82741", "1234.56", "secret", "authorization:", "cookie:"] {
        assert!(!req[0].to_lowercase().contains(secret));
    }
}
#[tokio::test]
async fn corrupt_or_mismatched_primary_uses_latest_valid_extended_quote() {
    for invalid in [
        BARS.replace("AAPL", "B"),
        BARS.replace("10,11,12", "12"),
        BARS.replace("23.45678912345678912345", "false"),
        BARS.replace("\"error\":null", "\"error\":{}"),
        BARS.replace("\"close\":", "\"close\":[],\"close\":"),
    ] {
        let main = mock(vec![ok(&invalid)]).await;
        let chart = mock(vec![ok(META)]).await;
        let p = position();
        let v = &rows(&feed(&main, &chart), &p, &["aapl.us"]).await[0];
        assert_eq!(v.current_price.as_ref().unwrap().to_string(), "102");
        assert_eq!(v.observed_at.unwrap().timestamp(), 1786572000);
        assert_eq!(v.session.as_deref(), Some("post_market"));
        assert_eq!(
            chart.requests.lock().unwrap()[0].lines().next(),
            Some("GET /v8/finance/chart/AAPL?range=1d&interval=1m HTTP/1.1")
        );
    }
}
#[tokio::test]
async fn primary_timeout_allows_fallback_and_invalid_latest_candidate_does_not_hide_regular() {
    let main = mock(vec!["slow".into()]).await;
    let chart = mock(vec![ok(&META.replace("\"102\"", "\"NaN\""))]).await;
    let p = position();
    let v = &rows(&feed(&main, &chart), &p, &["aapl"]).await[0];
    assert_eq!(v.current_price.as_ref().unwrap().to_string(), "101");
    assert_eq!(v.session.as_deref(), Some("regular"));
}
#[tokio::test]
async fn fallback_does_not_trust_another_symbol_or_invalid_currency() {
    for invalid in [
        META.replace("AAPL", "B"),
        META.replace("usd", "US D"),
        META.replace("\"usd\"", "\"usd\",\"currency\":\"EUR\""),
    ] {
        let main = mock(vec!["disconnect".into()]).await;
        let chart = mock(vec![ok(&invalid)]).await;
        let p = position();
        let v = &rows(&feed(&main, &chart), &p, &["aapl"]).await[0];
        assert_eq!(v.reason, "provider_error");
        assert!(v.market_value.is_none());
    }
}
#[tokio::test]
async fn hung_fallback_does_not_block_other_quotes_and_stops_at_deadline() {
    let main = mock(vec!["429 Slow Down\r\n\r\n".into(); 2]).await;
    let chart = mock(vec![
        ok(&META.replace("\"symbol\":\"AAPL\",", "")),
        "slow".into(),
    ])
    .await;
    let p = position();
    let values = rows(&feed(&main, &chart), &p, &["aapl", "msft"]).await;
    assert_eq!(
        values
            .iter()
            .filter(|r| r.reason == "query_deadline_exceeded")
            .count(),
        1
    );
    assert_eq!(
        values
            .iter()
            .filter(|r| r.status == Status::Complete)
            .count(),
        1
    );
}

#[test]
fn sessions_include_market_breaks_and_daylight_saving_time() {
    for (ticker, at, currency, session) in [
        ("aapl.us", "2026-08-12T13:00:00Z", "USD", "pre_market"),
        ("aapl.us", "2026-08-12T13:30:00Z", "USD", "regular"),
        ("aapl.us", "2026-12-01T13:30:00Z", "USD", "pre_market"),
        ("aapl.us", "2026-08-12T20:00:00Z", "USD", "post_market"),
        ("aapl.us", "2026-08-13T01:00:00Z", "USD", "overnight"),
        ("0700.hk", "2026-08-12T01:30:00Z", "HKD", "regular"),
        ("0700.hk", "2026-08-12T04:30:00Z", "HKD", "unknown"),
        ("0700.hk", "2026-08-12T08:00:00Z", "HKD", "post_market"),
        ("600000.ss", "2026-08-12T03:30:00Z", "CNY", "unknown"),
        ("002001.sz", "2026-08-12T05:00:00Z", "CNY", "regular"),
        ("7203.t", "2026-08-12T00:00:00Z", "JPY", "regular"),
        ("005930.ks", "2026-08-12T07:00:00Z", "KRW", "post_market"),
        ("2330.tw", "2026-08-12T06:00:00Z", "TWD", "post_market"),
    ] {
        let listing = Listing::new(ticker).unwrap();
        let moment: DateTime<FixedOffset> = at.parse().unwrap();
        assert_eq!(listing.currency, currency);
        assert_eq!(listing.session(moment), session);
    }
}
#[test]
fn split_sessions_ignore_lunch_and_keep_afternoon_in_either_order() {
    let listing = Listing::new("0700.hk").unwrap();
    let morning = r#"[{"start":1786498200,"end":1786507200}]"#;
    let afternoon = r#"[{"start":1786510800,"end":1786521600}]"#;
    for (first, second) in [(morning, afternoon), (afternoon, morning)] {
        for (last, expected) in [("12", "12"), ("null", "10")] {
            let body = BARS
                .replace("AAPL", "0700.HK")
                .replace("USD", "HKD")
                .replace("America/New_York", "Asia/Hong_Kong")
                .replace(
                    r#"[{"start":1786541400,"end":1786564800}]"#,
                    &format!("{first},{second}"),
                )
                .replace(
                    "1786541100,1786541700,1786541400,1786541710,1786564800",
                    "1786498200,1786506900,1786509900,1786521300,1786521600",
                )
                .replace(
                    "20,21,22,23.45678912345678912345,24",
                    &format!("9,10,99,{last},100"),
                );
            let Some(Quote::Observed { price, .. }) =
                yahoo::close(body.as_bytes(), &listing).unwrap()
            else {
                panic!("有效时段报价缺失")
            };
            assert_eq!(price, expected);
        }
    }
}

#[tokio::test]
async fn primary_limit_and_time_budget_are_shared_across_batches() {
    let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
    let endpoint = format!("http://{}", listener.local_addr().unwrap());
    let count = std::sync::Arc::new(std::sync::atomic::AtomicUsize::new(0));
    let accepted = count.clone();
    let blocker = tokio::spawn(async move {
        let mut connections = Vec::new();
        while let Ok((socket, _)) = listener.accept().await {
            connections.push(socket);
            accepted.fetch_add(1, std::sync::atomic::Ordering::Relaxed);
        }
    });
    let chart = mock(vec![ok(&META.replace("\"symbol\":\"AAPL\",", "")); 65]).await;
    let mut quotes = feed(&chart, &chart);
    quotes.primary = endpoint;
    let p = position();
    let names: Vec<_> = (0..65).map(|i| format!("s{i}.us")).collect();
    let values = rows(
        &quotes,
        &p,
        &names.iter().map(String::as_str).collect::<Vec<_>>(),
    )
    .await;
    blocker.abort();
    assert_eq!(count.load(std::sync::atomic::Ordering::Relaxed), 8);
    assert_eq!(chart.requests.lock().unwrap().len(), 65);
    assert!(values.iter().all(|v| v.status == Status::Complete));
}
const CBOE: &str = r#"{"timestamp":"2026-08-12 05:59:00","data":{"symbol":"AAPL","current_price":"1,102.50000000000000000042"}}"#;
const NASDAQ: &str = r#"{"data":{"symbol":"AAPL","primaryData":{"lastSalePrice":"$103.75","lastTradeTimestamp":"Aug 12, 2026"}}}"#;
const FINN: &str = r#"{"c":104.123456789123456789,"t":1786564800}"#;
const NONE: &str = r#"{"chart":{"result":[]}}"#;

#[tokio::test]
async fn cboe_short_circuits_later_sources_and_preserves_utc_and_precision() {
    let mock = mock(vec![ok(NONE), ok(NONE), ok(CBOE), ok(NASDAQ), ok(FINN)]).await;
    let p = position();
    let v = &rows(&feed(&mock, &mock), &p, &["aapl"]).await[0];
    assert_eq!(
        v.current_price.as_ref().unwrap().to_string(),
        "1102.50000000000000000042"
    );
    assert_eq!(v.session.as_deref(), Some("overnight"));
    assert_eq!(
        v.observed_at.unwrap(),
        "2026-08-12T05:59:00Z"
            .parse::<DateTime<FixedOffset>>()
            .unwrap()
    );
    let req = mock.requests.lock().unwrap();
    assert_eq!(req.len(), 3);
    assert!(req[2].starts_with("GET /api/global/delayed_quotes/quotes/AAPL.json "));
}

#[tokio::test]
async fn nasdaq_uses_trade_date_when_cboe_is_unusable() {
    for invalid in [
        CBOE.replace("AAPL", "AMZN"),
        CBOE.replace("1,102", "1,2"),
        CBOE.replace("1,102", "01bad"),
        CBOE.replace("08-12", "02-30"),
        CBOE.replace("1,102", "1,102.02"),
    ] {
        let mock = mock(vec![
            "disconnect".into(),
            ok(NONE),
            ok(&invalid),
            ok(NASDAQ),
        ])
        .await;
        let p = position();
        let v = &rows(&feed(&mock, &mock), &p, &["aapl"]).await[0];
        assert_eq!(v.current_price.as_ref().unwrap().to_string(), "103.75");
        assert_eq!(v.session.as_deref(), Some("unknown"));
        assert_eq!(
            v.observed_at.unwrap(),
            "2026-08-12T00:00:00Z"
                .parse::<DateTime<FixedOffset>>()
                .unwrap()
        );
        let req = mock.requests.lock().unwrap();
        assert_eq!(req.len(), 4);
        assert!(req[3].starts_with("GET /api/quote/AAPL/info?assetclass=stocks "));
    }
}

#[tokio::test]
async fn other_markets_and_successful_chart_never_send_us_requests() {
    for (id, data) in [("00700.hk", NONE), ("aapl", META)] {
        let mock = mock(vec![ok(NONE), ok(data), ok(CBOE)]).await;
        let p = position();
        let v = &rows(&feed(&mock, &mock), &p, &[id]).await[0];
        assert_eq!(v.market_value.is_some(), id == "aapl");
        assert_eq!(mock.requests.lock().unwrap().len(), 2);
    }
}

#[tokio::test]
async fn token_is_optional_sensitive_and_only_sent_to_finnhub() {
    for token in [None, Some(""), Some("test-secret")] {
        let upstream = mock(vec![
            ok(NONE),
            ok(NONE),
            ok("{}"),
            ok(&NASDAQ.replace("AAPL", "AMZN")),
        ])
        .await;
        let finnhub = mock(vec![ok(FINN)]).await;
        let mut quotes = feed(&upstream, &upstream);
        quotes.us.finnhub = finnhub.endpoint.clone();
        if let Some(t) = token {
            quotes = quotes.with_finnhub_key(t).unwrap();
        }
        let p = position();
        let v = &rows(&quotes, &p, &["aapl"]).await[0];
        let calls = upstream.requests.lock().unwrap();
        assert_eq!(calls.len(), 4);
        assert!(calls.iter().all(|req| !req.contains("test-secret")));
        let requests = finnhub.requests.lock().unwrap();
        if token == Some("test-secret") {
            assert!(quotes.us.token.as_ref().unwrap().is_sensitive());
            assert_eq!(
                v.current_price.as_ref().unwrap().to_string(),
                "104.123456789123456789"
            );
            assert_eq!(v.observed_at.unwrap().timestamp(), 1786564800);
            assert_eq!(requests.len(), 1);
            assert!(requests[0].starts_with("GET /api/v1/quote?symbol=AAPL HTTP/1.1\r\n"));
            assert!(requests[0]
                .to_ascii_lowercase()
                .contains("\r\nx-finnhub-token: test-secret\r\n"));
        } else {
            assert!(requests.is_empty());
            assert!(v.market_value.is_none());
        }
    }
}

#[tokio::test]
async fn rejects_header_injection_redirect_and_ambiguous_quotes() {
    let trap = mock(vec![ok(FINN)]).await;
    for reply in [
        format!("302 Found\r\nLocation: {}/x\r\n\r\n", trap.endpoint),
        ok(&FINN.replace("\"c\":", "\"c\":44,\"c\":")),
        ok(r#"{"symbol":"AMZN","c":104,"t":1786564800}"#),
        ok(&FINN.replace("1786564800", "123456789123456789")),
    ] {
        let upstream = mock(vec![ok(NONE), ok(NONE), ok("{}"), ok("{}"), reply]).await;
        assert!(feed(&upstream, &upstream)
            .with_finnhub_key("test\r\nx-test: invalid")
            .is_err());
        let quotes = feed(&upstream, &upstream)
            .with_finnhub_key("synthetic-secret")
            .unwrap();
        let p = position();
        let v = &rows(&quotes, &p, &["aapl"]).await[0];
        assert!(v.market_value.is_none());
        assert_eq!(upstream.requests.lock().unwrap().len(), 5);
    }
    assert!(trap.requests.lock().unwrap().is_empty());
}

#[tokio::test]
async fn no_more_sources_started_after_deadline() {
    let server = mock(vec![ok(NONE), ok(NONE), "slow".into(), ok(NASDAQ)]).await;
    let quotes = feed(&server, &server);
    let p = position();
    let result = rows(&quotes, &p, &["aapl"]).await;
    assert_eq!(result[0].reason, "query_deadline_exceeded");
    assert_eq!(server.requests.lock().unwrap().len(), 3);
}

#[tokio::test]
async fn cboe_short_year_cannot_suppress_nasdaq() {
    let mock = mock(vec![
        ok(NONE),
        ok(NONE),
        ok(&CBOE.replace("2026", "26")),
        ok(NASDAQ),
    ])
    .await;
    let p = position();
    let v = &rows(&feed(&mock, &mock), &p, &["aapl"]).await[0];
    assert_eq!(v.current_price.as_ref().unwrap().to_string(), "103.75");
}

#[tokio::test]
async fn nasdaq_short_year_cannot_suppress_finnhub() {
    let mock = mock(vec![
        ok(NONE),
        ok(NONE),
        ok("{}"),
        ok(&NASDAQ.replace("2026", "26")),
        ok(FINN),
    ])
    .await;
    let p = position();
    let quotes = feed(&mock, &mock).with_finnhub_key("synthetic").unwrap();
    let v = &rows(&quotes, &p, &["aapl"]).await[0];
    assert_eq!(
        v.current_price.as_ref().unwrap().to_string(),
        "104.123456789123456789"
    );
}
