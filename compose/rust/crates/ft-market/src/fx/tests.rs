use super::*;
use crate::test_server::{self, ok};
use crate::{Batch, Budget, Provider};
use ft_core::{
    cash::Amount,
    investment::{
        holdings::Position,
        valuation::{Kind, Plan, Status},
    },
};
use tokio::time::{sleep, Duration};

struct Server {
    fx: FxRates,
    http: test_server::Server,
}

async fn mock(responses: Vec<String>) -> Server {
    let http = test_server::mock(responses).await;
    let mut fx = FxRates::new().unwrap();
    fx.endpoint = format!("{}/v1", http.endpoint);
    Server { fx, http }
}

fn pair(base: &str, target: &str) -> Pair {
    Pair {
        base: base.into(),
        target: target.into(),
    }
}
fn day() -> NaiveDate {
    NaiveDate::from_ymd_opt(2026, 1, 1).unwrap()
}
async fn rate(server: &Server, base: &str, target: &str) -> Option<String> {
    server
        .fx
        .fx(&pair(base, target), day(), Budget::start().deadline())
        .await
}
struct NoQuotes;
impl Provider for NoQuotes {
    async fn quotes(
        &self,
        _: Kind,
        _: &[&str],
        _: &mut Batch<'_>,
        _: Instant,
    ) -> Result<(), SourceError> {
        panic!("现金无需查询行情")
    }
}

#[tokio::test]
async fn exact_number_utc_day_and_same_pair_cache_in_current_valuation() {
    let server = mock(vec![ok(
        r#"{"date":"2025-12-31","amount":1.0,"base":"USD","rates":{"CNY":7.123456789012345678}}"#,
    )])
    .await;
    let p = Position {
        shares: Amount::from_fact("2").unwrap(),
        cost: None,
        currency: "USD".into(),
    };
    let plan = Plan::new([(1, "USD", &p)], &[], Some("CNY")).unwrap();
    let rows = Budget::start()
        .current(
            &NoQuotes,
            &server.fx,
            plan,
            "2026-01-02T03:00:00+08:00".parse().unwrap(),
        )
        .await;
    assert_eq!(rows[0].status, Status::Complete);
    assert_eq!(
        rows[0]
            .display
            .as_ref()
            .unwrap()
            .market_value
            .as_ref()
            .unwrap()
            .to_string(),
        "14.246913578024691356"
    );
    assert_eq!(
        rate(&server, "usd", "cny").await.as_deref(),
        Some("7.123456789012345678")
    );
    let log = server.http.requests.lock().unwrap();
    assert_eq!(log.len(), 1);
    assert_eq!(
        log[0].lines().next(),
        Some("GET /v1/2026-01-01?base=USD&symbols=CNY HTTP/1.1")
    );
    let headers = log[0].to_lowercase();
    assert!(
        headers.contains("user-agent: ft-fx/1.0") && headers.contains("accept: application/json")
    );
    assert!(!headers.contains("authorization") && !headers.contains("cookie"));
}

#[tokio::test]
async fn fallback_stops_after_five_days_and_keys_are_directional() {
    let mut bodies = vec![ok("null"); 5];
    bodies.push(ok(r#"{"rates":{"CNY":"7.100"}}"#));
    bodies.extend(vec!["404 Missing\r\n\r\n".into(); 6]);
    bodies.push(ok(r#"{"rates":{"CNY":7.2}}"#));
    let server = mock(bodies).await;
    for _ in 0..2 {
        assert_eq!(rate(&server, "USD", "CNY").await.as_deref(), Some("7.100"));
        assert_eq!(rate(&server, "CNY", "USD").await, None);
    }
    let next = server
        .fx
        .fx(
            &pair("USD", "CNY"),
            day().succ_opt().unwrap(),
            Budget::start().deadline(),
        )
        .await;
    assert_eq!(next.as_deref(), Some("7.2"));
    let log = server.http.requests.lock().unwrap();
    assert_eq!(log.len(), 13);
    assert!(log[5].starts_with("GET /v1/2025-12-27?base=USD&symbols=CNY "));
    assert!(log[6].starts_with("GET /v1/2026-01-01?base=CNY&symbols=USD "));
}

#[tokio::test]
async fn invalid_pairs_never_leave_process() {
    let server = mock(vec![]).await;
    assert_eq!(rate(&server, "USD", "usd").await.as_deref(), Some("1"));
    for name in ["", "UŞD", "USD&", "A#1", "../", "0NY", " usd", "ＵＳＤ"] {
        assert_eq!(rate(&server, name, "CNY").await, None);
        assert_eq!(rate(&server, "USD", name).await, None);
    }
    assert!(server.http.requests.lock().unwrap().is_empty());
}

#[tokio::test]
async fn a_table_with_no_usable_rate_does_not_start_a_lookback() {
    for body in [
        r#"{"rates":{"CNY":1,"CNY":7}}"#,
        r#"{"base":null,"rates":{"CNY":7}}"#,
        r#"{"amount":null,"rates":{"CNY":7}}"#,
        r#"{"date":null,"rates":{"CNY":7}}"#,
        r#"{"rates":{"JPY":10}}"#,
        r#"{"rates":{"CNY":0}}"#,
        r#"{"rates":{"CNY":-3}}"#,
        r#"{"rates":{"CNY":"NaN"}}"#,
        r#"{"rates":{"CNY":1e9000}}"#,
        r#"{"base":"GBP","rates":{"CNY":7}}"#,
        r#"{"amount":2,"rates":{"CNY":7}}"#,
        r#"{"date":"2026-01-02","rates":{"CNY":7}}"#,
    ] {
        let server = mock(vec![ok(body)]).await;
        assert_eq!(rate(&server, "USD", "CNY").await, None, "{body}");
        assert_eq!(server.http.requests.lock().unwrap().len(), 1, "{body}");
    }
}

#[tokio::test]
async fn redirect_rate_limit_and_oversize_do_not_poison_cache() {
    for response in [
        "302 Found\r\nLocation: /unexpected\r\n\r\n".to_owned(),
        "429 Slow Down\r\n\r\n".into(),
        ok(&format!(r#"{{"rates":{{"CNY":9}}}}{}"#, " ".repeat(65536))),
    ] {
        let server = mock(vec![response, ok(r#"{"rates":{"CNY":7}}"#)]).await;
        assert_eq!(rate(&server, "USD", "CNY").await, None);
        assert_eq!(rate(&server, "USD", "CNY").await.as_deref(), Some("7"));
        assert_eq!(server.http.requests.lock().unwrap().len(), 2);
    }
}

#[tokio::test]
async fn deadline_closes_slow_socket_and_allows_next_request() {
    let server = mock(vec![
        ok("null"),
        "slow".into(),
        ok(r#"{"rates":{"CNY":7}}"#),
    ])
    .await;
    let deadline = Instant::now() + Duration::from_millis(200);
    assert_eq!(
        server.fx.fx(&pair("USD", "CNY"), day(), deadline).await,
        None
    );
    sleep(Duration::from_millis(20)).await;
    assert_eq!(server.http.requests.lock().unwrap().len(), 2);
    assert_eq!(rate(&server, "USD", "CNY").await.as_deref(), Some("7"));
}

#[tokio::test]
async fn missing_rate_keeps_exact_face_value_and_server_failures_can_recover() {
    let mut bodies = vec!["503 Unavailable\r\n\r\n".to_owned(); 6];
    bodies.push(ok(r#"{"rates":{"CNY":7}}"#));
    let server = mock(bodies).await;
    let p = Position {
        shares: Amount::from_fact("121.14").unwrap(),
        cost: None,
        currency: "USD".into(),
    };
    let plan = Plan::new([(1, "USD", &p)], &[], Some("CNY")).unwrap();
    let rows = Budget::start()
        .current(
            &NoQuotes,
            &server.fx,
            plan,
            "2026-01-01T03:00:00+00:00".parse().unwrap(),
        )
        .await;
    assert_eq!(rows[0].market_value.as_ref().unwrap().to_string(), "121.14");
    let converted = rows[0].display.as_ref().unwrap();
    assert!(converted.market_value.is_none() && converted.rate.is_none());
    assert_eq!(converted.reason, "fx_unavailable");
    assert_eq!(rate(&server, "USD", "CNY").await.as_deref(), Some("7"));
}

#[tokio::test]
async fn cache_is_bounded_and_recently_used_keys_survive() {
    let server = mock(vec![ok(r#"{"rates":{"CNY":7}}"#)]).await;
    let key = pair("USD", "CNY");
    let oldest = day().succ_opt().unwrap();
    {
        let mut cache = server.fx.cache.lock().unwrap();
        for n in 0..CACHE_SIZE {
            cache.insert((day() + chrono::Days::new(n as u64), key.clone()), None);
        }
    }
    assert_eq!(rate(&server, "USD", "CNY").await, None);
    let result = server
        .fx
        .fx(&key, day().pred_opt().unwrap(), Budget::start().deadline())
        .await;
    assert_eq!(result.as_deref(), Some("7"));
    let cache = server.fx.cache.lock().unwrap();
    assert_eq!(cache.len(), CACHE_SIZE);
    assert!(cache.contains_key(&(day(), key.clone())));
    assert!(!cache.contains_key(&(oldest, key)));
}

#[tokio::test]
async fn effective_rate_must_be_inside_original_five_day_window() {
    for (date, expected) in [("2025-12-27", Some("7")), ("2025-12-26", None)] {
        let server = mock(vec![
            ok("null"),
            ok(&format!(r#"{{"date":"{date}","rates":{{"CNY":7}}}}"#)),
        ])
        .await;
        assert_eq!(rate(&server, "USD", "CNY").await.as_deref(), expected);
    }
}

#[tokio::test]
async fn transient_then_missing_symbol_does_not_cache_miss() {
    let server = mock(vec![
        "503 Unavailable\r\n\r\n".into(),
        ok(r#"{"rates":{}}"#),
        ok(r#"{"rates":{"CNY":7}}"#),
    ])
    .await;
    assert_eq!(rate(&server, "USD", "CNY").await, None);
    assert_eq!(rate(&server, "USD", "CNY").await.as_deref(), Some("7"));
}

#[tokio::test]
async fn disconnected_truncated_or_empty_response_looks_back_one_day() {
    for broken in [
        "disconnect".into(),
        "200 OK\r\nContent-Length: 9\r\n\r\n{".into(),
        ok(""),
    ] {
        let server = mock(vec![broken, ok(r#"{"rates":{"CNY":7}}"#)]).await;
        assert_eq!(rate(&server, "USD", "CNY").await.as_deref(), Some("7"));
        assert!(server.http.requests.lock().unwrap()[1].starts_with("GET /v1/2025-12-31?"));
    }
}
