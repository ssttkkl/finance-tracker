use super::*;
use crate::{
    test_server::{mock, ok, Server},
    Budget, FxRates,
};
use chrono::Utc;
use ft_core::{
    cash::Amount,
    investment::{
        holdings::Position,
        valuation::{Plan, Status},
    },
};
use tokio::time::Duration;

fn feed(server: &Server) -> CryptoQuotes {
    let mut feed = CryptoQuotes::new().unwrap();
    feed.endpoint = format!("{}/api/v3/simple/price", server.endpoint);
    feed
}

#[tokio::test]
async fn crypto_deduplicates_across_accounts_and_preserves_decimal_prices() {
    let server=mock(vec![ok(r#"{"bitcoin":{"usd":12.34567890123456789123},"ethereum":{"usd":"4.25"},"extra":{"usd":3}}"#)]).await;
    let p = Position {
        shares: Amount::from_fact("2").unwrap(),
        cost: Some(Amount::from_fact("1234.56").unwrap()),
        currency: "USD".into(),
    };
    let plan = Plan::new(
        [
            (82741, " BTC ", &p),
            (93652, "btc", &p),
            (82741, "ETH", &p),
            (93652, "SOL", &p),
            (93652, "my-secret-key", &p),
        ],
        &[],
        Some("USD"),
    )
    .unwrap();
    let start = Utc::now().fixed_offset();
    let rows = Budget::start()
        .current(&feed(&server), &FxRates::new().unwrap(), plan, start)
        .await;
    for r in &rows[..2] {
        assert_eq!(r.status, Status::Complete);
        assert_eq!(
            r.market_value.as_ref().unwrap().to_string(),
            "24.69135780246913578246"
        );
        assert!(r.observed_at.unwrap() >= start);
        assert_eq!(r.currency.as_deref(), Some("USD"));
    }
    assert_eq!(rows[2].market_value.as_ref().unwrap().to_string(), "8.50");
    assert_eq!(rows[3].reason, "empty_provider_response");
    assert_eq!(rows[4].status, Status::Unsupported);
    let log = server.requests.lock().unwrap();
    assert_eq!(log.len(), 1);
    assert_eq!(
        log[0].lines().next(),
        Some("GET /api/v3/simple/price?ids=bitcoin%2Cethereum%2Csolana&vs_currencies=usd HTTP/1.1")
    );
    for secret in [
        "82741",
        "93652",
        "1234.56",
        "my-secret-key",
        "authorization:",
        "cookie:",
    ] {
        assert!(!log[0].to_lowercase().contains(secret));
    }
}

#[tokio::test]
async fn only_static_asset_ids_are_allowed() {
    let server = mock(vec![ok("{}")]).await;
    let budget = Budget::start();
    let request = vec![
        "ada",
        "bnb",
        "btc",
        "doge",
        "eth",
        "sol",
        "usdc",
        "usdt",
        "xrp",
        "z&address=private",
    ];
    let result = budget
        .group(&feed(&server), Kind::Crypto, request, &|_, _| {})
        .await;
    assert!(matches!(result.values().next(), Some(Quote::Unsupported)));
    let log = server.requests.lock().unwrap();
    assert_eq!(log.len(), 1);
    assert!(log[0].contains("ids=cardano%2Cbinancecoin%2Cbitcoin%2Cdogecoin%2Cethereum%2Csolana%2Cusd-coin%2Ctether%2Cripple&vs_currencies=usd"));
    assert!(!log[0].contains("private"));
}

#[tokio::test]
async fn bad_symbol_cannot_hide_good_quote_or_turn_into_zero() {
    for malformed in [
        r#"{"usd":1,"usd":2}"#,
        r#"{"usd":true}"#,
        r#"{"usd":null}"#,
        r#"{"usd":"1e999999"}"#,
        "null",
        "[]",
    ] {
        let server = mock(vec![ok(&format!(
            r#"{{"bitcoin":{malformed},"ethereum":{{"usd":0}}}}"#
        ))])
        .await;
        let result = Budget::start()
            .group(&feed(&server), Kind::Crypto, vec!["btc", "eth"], &|_, _| {})
            .await;
        let key = |ticker: &str| ft_core::investment::valuation::Instrument {
            ticker: ticker.into(),
            kind: Kind::Crypto,
        };
        assert!(
            !matches!(result.get(&key("btc")), Some(Quote::Observed { .. })),
            "{malformed}"
        );
        assert!(
            matches!(result.get(&key("eth")), Some(Quote::Observed {price, ..}) if price == "0")
        );
    }
}

#[tokio::test]
async fn failures_are_bounded_and_do_not_redirect_or_retry() {
    for response in [
        "302 Found\r\nLocation: /alternate\r\n\r\n".into(),
        "429 Limit\r\n\r\n".into(),
        "disconnect".into(),
        ok(r#"{"bitcoin":{"usd":2},"bitcoin":{"usd":3}}"#),
        ok("not-json"),
        ok(&format!(
            r#"{{"bitcoin":{{"usd":1}},"x":"{}"}}"#,
            "x".repeat(65536)
        )),
    ] {
        let server = mock(vec![response]).await;
        let result = Budget::start()
            .group(&feed(&server), Kind::Crypto, vec!["btc"], &|_, _| {})
            .await;
        assert!(matches!(result.values().next(), Some(Quote::ProviderError)));
        assert_eq!(server.requests.lock().unwrap().len(), 1);
    }
}

#[tokio::test]
async fn shared_deadline_cancels_a_slow_response() {
    let server = mock(vec!["slow".into()]).await;
    let budget = Budget {
        deadline: Instant::now() + Duration::from_millis(180),
    };
    let result = budget
        .group(&feed(&server), Kind::Crypto, vec!["btc"], &|_, _| {})
        .await;
    assert!(matches!(result.values().next(), Some(Quote::Deadline)));
    assert_eq!(server.requests.lock().unwrap().len(), 1);
}

#[tokio::test]
async fn duplicate_ids_invalidate_only_the_ambiguous_asset() {
    for (response, valid_btc) in [
        (
            r#"{"bitcoin":{"usd":1},"ethereum":{"usd":3},"bitcoin":{"usd":2},"bitcoin":{"usd":4}}"#,
            false,
        ),
        (
            r#"{"other":1,"bitcoin":{"usd":1},"other":2,"ethereum":{"usd":3}}"#,
            true,
        ),
    ] {
        let server = mock(vec![ok(response)]).await;
        let quotes = Budget::start()
            .group(&feed(&server), Kind::Crypto, vec!["btc", "eth"], &|_, _| {})
            .await;
        assert_eq!(quotes.len(), 2);
        for (key, quote) in quotes {
            match key.ticker.as_str() {
                "btc" if !valid_btc => assert!(matches!(quote, Quote::ProviderError)),
                "btc" => assert!(matches!(quote,Quote::Observed{price,..} if price=="1")),
                "eth" => assert!(matches!(quote,Quote::Observed{price,..} if price=="3")),
                _ => panic!("unexpected symbol"),
            }
        }
    }
}
