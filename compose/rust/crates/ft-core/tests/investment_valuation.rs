use chrono::{DateTime, Duration, FixedOffset};
use ft_core::{
    cash::Amount,
    investment::{
        holdings::{replay, Movement, Position},
        valuation::*,
    },
};
use std::collections::{BTreeMap, BTreeSet};

fn now() -> DateTime<FixedOffset> {
    "2026-12-01T02:03:04+08:00".parse().unwrap()
}
fn position(shares: &str, cost: Option<&str>, currency: &str) -> Position {
    Position {
        shares: Amount::from_fact(shares).unwrap(),
        cost: cost.map(|v| Amount::from_fact(v).unwrap()),
        currency: currency.to_string(),
    }
}
fn key(kind: Kind, ticker: &str) -> Instrument {
    Instrument {
        kind,
        ticker: ticker.to_string(),
    }
}
fn tick(price: &str, currency: &str, age: Duration) -> Quote {
    Quote::Observed {
        price: price.into(),
        currency: Some(currency.into()),
        observed_at: Some(now() - age),
        session: Some("post_market".into()),
    }
}
fn pair(base: &str, target: &str) -> Pair {
    Pair {
        base: base.to_string(),
        target: target.to_string(),
    }
}
fn text(v: &Option<Decimal>) -> Option<String> {
    v.as_ref().map(ToString::to_string)
}
fn one<'a>(
    ticker: &'a str,
    p: &'a Position,
    quote: Quote,
    display: Option<&str>,
    rates: &BTreeMap<Pair, String>,
) -> Valued<'a> {
    let plan = Plan::new([(12, ticker, p)], &["USD"], display).unwrap();
    let quotes = plan
        .instruments()
        .iter()
        .cloned()
        .map(|k| (k, quote.clone()))
        .collect();
    plan.price(&quotes, now()).finish(rates).pop().unwrap()
}

#[test]
fn trade_to_current_value_preserves_more_than_eighteen_places() {
    let book = replay(
        &["USD"],
        &[Movement {
            kind: "trade",
            subtype: Some("security"),
            currency: "USD",
            from: "USD",
            paid: Some("100"),
            to: "AAPL.US",
            received: Some("10.000000000000000001"),
            ..Default::default()
        }],
    )
    .unwrap();
    let plan = Plan::new(
        book.iter().map(|(t, p)| (7, t.as_str(), p)),
        &["USD"],
        Some(" rmb "),
    )
    .unwrap();
    let apple = key(Kind::Security, "aapl.us");
    assert_eq!(plan.instruments(), &BTreeSet::from([apple.clone()]));
    let priced = plan.price(
        &BTreeMap::from([(apple, tick("11.00", "usd", Duration::zero()))]),
        now(),
    );
    assert_eq!(priced.fx_pairs(), &BTreeSet::from([pair("USD", "CNY")]));
    let rows = priced.finish(&BTreeMap::from([(pair("USD", "CNY"), "7.1".into())]));
    let stock = &rows[0];
    assert_eq!(stock.ticker, "AAPL.US");
    assert_eq!(stock.account_id, 7);
    assert_eq!(text(&stock.current_price).unwrap(), "11.00");
    assert_eq!(
        text(&stock.market_value).unwrap(),
        "110.00000000000000001100"
    );
    assert_eq!(text(&stock.profit).unwrap(), "10.00000000000000001100");
    assert_eq!(stock.usd_market_value, stock.market_value);
    assert_eq!(stock.observed_at, Some(now()));
    assert_eq!(stock.session.as_deref(), Some("post_market"));
    let converted = stock.display.as_ref().unwrap();
    assert_eq!(converted.currency, "CNY");
    assert_eq!(
        text(&converted.market_value).unwrap(),
        "781.000000000000000078100"
    );
    assert_eq!(text(&converted.rate).unwrap(), "7.1");
    let cash = &rows[1];
    assert_eq!(text(&cash.current_price).unwrap(), "1");
    assert_eq!(text(&cash.market_value).unwrap(), "-100");
    assert!(cash.profit.is_none());
}

#[test]
fn normalize_and_deduplicate_without_sharing_costs_or_balances() {
    let first = position("2", Some("6"), "USD");
    let second = position("3", Some("4"), "HKD");
    let zero = position("0", Some("1"), "USD");
    let plan = Plan::new(
        [
            (1, " ABC.US ", &first),
            (2, "abc.us", &second),
            (3, "zero", &zero),
            (4, "btc", &first),
            (5, "pm:test:yes", &first),
            (6, "USDT", &first),
        ],
        &["USDT"],
        None,
    )
    .unwrap();
    let stock = key(Kind::Security, "abc.us");
    let crypto = key(Kind::Crypto, "btc");
    let prediction = key(Kind::PredictionMarket, "pm:test:yes");
    assert_eq!(
        plan.instruments(),
        &BTreeSet::from([stock.clone(), crypto.clone(), prediction.clone()])
    );
    let quotes = BTreeMap::from([
        (stock, tick("5", "USD", Duration::zero())),
        (crypto, Quote::Deadline),
        (prediction, Quote::ProviderError),
    ]);
    let rows = plan.price(&quotes, now()).finish(&BTreeMap::new());
    assert_eq!(rows.len(), 5);
    assert_eq!(text(&rows[0].market_value).unwrap(), "10");
    assert_eq!(text(&rows[0].profit).unwrap(), "4");
    assert_eq!(text(&rows[1].market_value).unwrap(), "15");
    assert!(rows[1].profit.is_none());
    assert_eq!(rows[2].reason, "query_deadline_exceeded");
    assert_eq!(rows[3].reason, "provider_error");
    assert_eq!(rows[4].status, Status::Unsupported);
    assert!(rows[2..]
        .iter()
        .all(|r| r.market_value.is_none() && r.current_price.is_none()));
}

#[test]
fn quote_age_depends_on_asset_class_with_inclusive_thresholds() {
    let p = position("2", Some("6"), "USD");
    for (name, fresh, usable) in [("btc", 1, 7), ("ABC", 5, 30), ("pm:question:no", 5, 30)] {
        for (days, extra, status) in [
            (fresh, 0, Status::Complete),
            (fresh, 1, Status::Stale),
            (usable, 0, Status::Stale),
            (usable, 1, Status::Partial),
            (-1, 0, Status::Complete),
        ] {
            let age = Duration::days(days) + Duration::microseconds(extra);
            let v = one(name, &p, tick("2", "USD", age), None, &BTreeMap::new());
            assert_eq!(v.status, status);
            assert_eq!(v.observed_at, Some(now() - age));
            assert_eq!(v.market_value.is_some(), status != Status::Partial);
            assert!(v.display.is_none());
        }
    }
}

#[test]
fn invalid_fx_is_local_and_never_erases_the_original() {
    let p = position("1", Some("100"), "HKD");
    assert!(Plan::new([(1, "x", &p)], &[], Some("XX")).is_err());
    for rate in ["0", "-1", "NaN", "1e-1000000000", "1.0000000000000000001"] {
        let rates = BTreeMap::from([
            (pair("HKD", "USD"), "0.125".into()),
            (pair("HKD", "CNY"), rate.into()),
        ]);
        let v = one(
            "0700.hk",
            &p,
            tick("300", "HKD", Duration::zero()),
            Some("CNY"),
            &rates,
        );
        assert_eq!(text(&v.market_value).unwrap(), "300");
        assert_eq!(text(&v.usd_market_value).unwrap(), "37.500");
        let conversion = v.display.unwrap();
        assert_eq!(conversion.status, FxStatus::Partial);
        assert_eq!(conversion.reason, "fx_unavailable");
        assert!(conversion.rate.is_none() && conversion.market_value.is_none());
    }
    let v = one(
        "0700.hk",
        &p,
        tick("1", "HKD", Duration::zero()),
        Some("HKD"),
        &BTreeMap::new(),
    );
    assert_eq!(text(&v.display.unwrap().rate).unwrap(), "1");
    assert!(v.usd_market_value.is_none());
}

#[test]
fn bad_provider_values_are_bounded_and_do_not_become_fictitious_prices() {
    let p = position("2", Some("10"), "USD");
    for price in [
        "NaN",
        "-Infinity",
        ".",
        "1e9999999999999999",
        "1e-9223372036854775808",
        "1e2560000",
        "2.0.2",
    ] {
        let v = one(
            "X",
            &p,
            tick(price, "USD", Duration::zero()),
            Some("USD"),
            &BTreeMap::new(),
        );
        assert_eq!(v.status, Status::Partial);
        assert!(v.market_value.is_none() && v.current_price.is_none() && v.profit.is_none());
        assert_eq!(v.display.unwrap().status, FxStatus::NotApplicable);
    }
    let q = Quote::Observed {
        price: "1.2".into(),
        currency: None,
        observed_at: None,
        session: None,
    };
    let v = one("X", &p, q, Some("USD"), &BTreeMap::new());
    assert_eq!(v.reason, "quote_time_unknown");
    assert_eq!(text(&v.market_value).unwrap(), "2.4");
    assert!(v.profit.is_none() && v.usd_market_value.is_none());
    assert_eq!(v.display.unwrap().status, FxStatus::NotApplicable);
}

#[test]
fn arithmetic_rounds_half_even_and_retains_the_scale_of_the_result() {
    let p = position("1", Some("0"), "USD");
    for (input, expected) in [
        (
            "1234567890123456789012345678.5",
            "1234567890123456789012345678",
        ),
        (
            "1234567890123456789012345679.5",
            "1234567890123456789012345680",
        ),
        (
            "-1234567890123456789012345678.51",
            "-1234567890123456789012345679",
        ),
        (
            "9999999999999999999999999999.9",
            "10000000000000000000000000000",
        ),
        ("1.234e-34", "0.0000000000000000000000000000000001234"),
    ] {
        let v = one(
            "X",
            &p,
            tick(input, "USD", Duration::zero()),
            None,
            &BTreeMap::new(),
        );
        assert_eq!(text(&v.market_value).unwrap(), expected);
    }
}

#[test]
fn thirty_holdings_share_requests_but_fail_independently() {
    let p = position("2", Some("4"), "USD");
    let names: Vec<_> = (0..27)
        .map(|i| format!("security-{i}.us"))
        .chain(["SECURITY-0.US", "ETH", "pm:one:yes"].map(str::to_owned))
        .collect();
    let plan = Plan::new(
        names
            .iter()
            .enumerate()
            .map(|(i, s)| (i as i64 + 1, s.as_str(), &p)),
        &[],
        Some("usd"),
    )
    .unwrap();
    assert_eq!(plan.instruments().len(), 29);
    let quotes = plan
        .instruments()
        .iter()
        .filter_map(|instrument| {
            let value = match instrument.kind {
                Kind::Crypto => Quote::Deadline,
                Kind::PredictionMarket => Quote::Unsupported,
                Kind::Security if instrument.ticker == "security-1.us" => return None,
                Kind::Security => tick("3", "HKD", Duration::days(6)),
            };
            Some((instrument.clone(), value))
        })
        .collect();
    let priced = plan.price(&quotes, now());
    assert_eq!(priced.fx_pairs(), &BTreeSet::from([pair("HKD", "USD")]));
    let rows = priced.finish(&BTreeMap::from([(pair("HKD", "USD"), "0.125".into())]));
    assert_eq!(rows.len(), 30);
    assert_eq!(rows[1].reason, "empty_provider_response");
    assert_eq!(rows[28].reason, "query_deadline_exceeded");
    assert_eq!(rows[29].status, Status::Unsupported);
    assert_eq!(
        rows.iter().filter(|v| v.status == Status::Stale).count(),
        27
    );
    for row in rows.iter().filter(|v| v.status == Status::Stale) {
        assert_eq!(text(&row.usd_market_value).unwrap(), "0.750");
        assert_eq!(
            row.usd_market_value,
            row.display.as_ref().unwrap().market_value
        );
    }
}

#[test]
fn base_stablecoins_are_cash_only_in_the_owning_account() {
    let cash = position("12345678901234567890.123456789012345678", None, "USDT");
    let foreign = position("8", Some("8"), "USD");
    let plan = Plan::new(
        [(11, "usdt", &cash), (12, "USDT", &foreign)],
        &["USDT"],
        Some("USD"),
    )
    .unwrap();
    assert!(plan.instruments().is_empty());
    let priced = plan.price(&BTreeMap::new(), now());
    assert_eq!(priced.fx_pairs(), &BTreeSet::from([pair("USDT", "USD")]));
    let rows = priced.finish(&BTreeMap::new());
    assert_eq!(
        text(&rows[0].market_value).unwrap(),
        "12345678901234567890.123456789012345678"
    );
    assert_eq!(rows[0].display.as_ref().unwrap().status, FxStatus::Partial);
    assert_eq!(rows[1].status, Status::Unsupported);
    assert!(rows[1].market_value.is_none());
}

#[test]
fn non_base_fiat_uses_face_value_but_keeps_its_cost_basis() {
    let priced = position("100", Some("80"), "HKD");
    let foreign = position("100", Some("80"), "USD");
    let base = position("100", None, "HKD");
    let plan = Plan::new(
        [(1, "HKD", &priced), (2, "HKD", &foreign), (3, "HKD", &base)],
        &["USD", "HKD"],
        None,
    )
    .unwrap();
    assert!(plan.instruments().is_empty());
    let rows = plan.price(&BTreeMap::new(), now()).finish(&BTreeMap::new());
    for row in &rows {
        assert_eq!(text(&row.market_value).unwrap(), "100");
        assert_eq!(row.currency.as_deref(), Some("HKD"));
    }
    assert_eq!(text(&rows[0].profit).as_deref(), Some("20"));
    assert!(rows[1].profit.is_none() && rows[2].profit.is_none());
}

#[test]
fn merge_market_aliases_before_batching_without_changing_positions() {
    let p = position("1", Some("5"), "USD");
    let identities = [
        "AAPL",
        "aapl.us",
        "00700.HK",
        "700.hk",
        "0700.HK",
        "600000.sh",
        "600000.ss",
        "7203.jp",
        "7203.T",
        "005930.kr",
        "005930.ks",
        "2330.tw",
        "2330.TWO",
        "005930.kq",
        "002001.sz",
        "BRK-B.US",
        "btc.us",
        "BTC",
        "12",
        "secret?user=12.us",
        "A/B.US",
        ".HK",
        "123.unsupported",
    ];
    let plan = Plan::new(
        identities
            .iter()
            .enumerate()
            .map(|(i, t)| (i as i64, *t, &p)),
        &[],
        None,
    )
    .unwrap();
    let mut expected = [
        "aapl.us",
        "0700.hk",
        "600000.ss",
        "7203.t",
        "005930.ks",
        "2330.tw",
        "005930.kq",
        "002001.sz",
        "brk-b.us",
        "btc.us",
    ]
    .map(|s| key(Kind::Security, s))
    .into_iter()
    .collect::<BTreeSet<_>>();
    expected.insert(key(Kind::Crypto, "btc"));
    assert_eq!(plan.instruments(), &expected);
    let quotes = expected
        .into_iter()
        .map(|s| (s, tick("2", "USD", Duration::zero())))
        .collect();
    let rows = plan.price(&quotes, now()).finish(&BTreeMap::new());
    assert_eq!(rows.len(), identities.len());
    for (i, row) in rows.iter().enumerate() {
        assert_eq!(row.ticker, identities[i]);
        assert_eq!(row.account_id, i as i64);
        assert_eq!(
            row.status,
            if i < 18 {
                Status::Complete
            } else {
                Status::Unsupported
            }
        );
    }
}
