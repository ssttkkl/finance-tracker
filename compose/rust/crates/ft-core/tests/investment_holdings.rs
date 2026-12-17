use ft_core::investment::holdings::{replay, Movement, Position};
use std::collections::BTreeMap;

fn leg<'a>(kind: &'a str, ticker: &'a str, amount: &'a str) -> Movement<'a> {
    Movement {
        kind,
        currency: "USD",
        to: ticker,
        received: Some(amount),
        ..Default::default()
    }
}
fn trade<'a>(
    from: &'a str,
    paid: &'a str,
    to: &'a str,
    received: &'a str,
    asset: &'a str,
    fee: &'a str,
) -> Movement<'a> {
    Movement {
        from,
        paid: Some(paid),
        fee_asset: asset,
        fee: Some(fee),
        ..leg("trade", to, received)
    }
}
fn check(
    book: &BTreeMap<String, Position>,
    ticker: &str,
    shares: &str,
    cost: Option<&str>,
    currency: &str,
) {
    let p = &book[ticker];
    assert_eq!(p.shares.to_string(), shares);
    assert_eq!(p.cost.as_ref().map(ToString::to_string).as_deref(), cost);
    assert_eq!(p.currency, currency);
}

#[test]
fn buy_partial_sale_and_close_keep_net_cash_and_release_average_cost() {
    let mut events = vec![
        leg("funding", "USD", "10000"),
        trade("usd", "1990.40", "MRVL.US", "10", "USD", "3.92"),
    ];
    let run = |events: &[Movement]| replay(&["USD"], events).unwrap();
    let book = run(&events);
    check(&book, "USD", "8005.68", None, "USD");
    check(&book, "MRVL.US", "10", Some("1994.32"), "USD");
    events.push(trade("mrvl.us", "3", "usd", "840", "USD", "0.2"));
    let book = run(&events);
    check(&book, "USD", "8845.48", None, "USD");
    check(&book, "MRVL.US", "7", Some("1396.024"), "USD");
    events.push(trade("mrvl.us", "7", "USD", "1960", "", "0"));
    check(&run(&events), "MRVL.US", "0", Some("0"), "USD");
}
#[test]
fn base_exchange_and_fee_in_third_asset_do_not_mix_units() {
    let book = replay(
        &["usd", " HKD ", "usdt"],
        &[
            leg("funding", "USD", "100"),
            trade("USD", "20", "HKD", "156", "USD", "1"),
            Movement {
                currency: "HKD",
                ..trade("HKD", "100", "ABC", "10", "USDT", "0.1")
            },
            trade("USD", "19", "XYZ", "2", "xyz", "0.01"),
        ],
    )
    .unwrap();
    check(&book, "USD", "60", None, "USD");
    check(&book, "HKD", "56", None, "HKD");
    check(&book, "USDT", "-0.1", None, "USDT");
    check(&book, "ABC", "10", Some("100"), "HKD");
    check(&book, "XYZ", "1.99", Some("19"), "USD");
}
#[test]
fn exact_average_release_rounds_half_up_and_leaves_no_residual() {
    let input = [
        trade("USD", "1.000000000000000001", "X", "2", "", "0"),
        trade("X", "1", "USD", "0.1", "", "0"),
        trade("X", "1", "USD", "0.1", "", "0"),
    ];
    check(
        &replay(&["USD"], &input[..2]).unwrap(),
        "X",
        "1",
        Some("0.5"),
        "USD",
    );
    check(
        &replay(&["USD"], &input).unwrap(),
        "X",
        "0",
        Some("0"),
        "USD",
    );
    let large = [
        trade(
            "USD",
            "99999999999999999999.999999999999999999",
            "X",
            "3",
            "",
            "0",
        ),
        trade("X", "1", "USD", "0.1", "", "0"),
    ];
    check(
        &replay(&["USD"], &large).unwrap(),
        "X",
        "2",
        Some("66666666666666666666.666666666666666666"),
        "USD",
    );
}
#[test]
fn snapshots_replace_in_order_and_prefer_total_cost() {
    let priced = Movement {
        price: Some("12.5"),
        ..leg("snapshot", "A", "2")
    };
    let explicit = Movement {
        total_cost: Some("17"),
        ..priced
    };
    check(
        &replay(&["USD"], &[explicit, priced]).unwrap(),
        "A",
        "2",
        Some("25"),
        "USD",
    );
    check(
        &replay(&["USD"], &[priced, explicit]).unwrap(),
        "A",
        "2",
        Some("17"),
        "USD",
    );
    check(
        &replay(&["USD"], &[priced, leg("snapshot", "A", "7")]).unwrap(),
        "A",
        "7",
        Some("0"),
        "USD",
    );
}
#[test]
fn ordinary_flows_and_stock_dividend_use_separate_assets() {
    let mut events = vec![
        leg("funding", "", "1.000000000000000001"),
        leg("income", "A", "2"),
    ];
    for kind in ["expense", "subscription"] {
        events.push(Movement {
            kind,
            currency: "USD",
            paid: Some("0.5"),
            ..Default::default()
        });
    }
    for kind in ["reversal", "adjustment"] {
        events.push(leg(kind, "", "0.1"));
    }
    let book = replay(&["USD"], &events).unwrap();
    check(&book, "USD", "0.200000000000000001", None, "USD");
    check(&book, "A", "2", Some("0"), "USD");
}
#[test]
fn incompatible_costs_malformed_direction_precision_and_overflow_are_rejected() {
    let buy = trade("USD", "1", "A", "2", "USD", "0");
    let second = Movement {
        currency: "CNY",
        from: "CNY",
        ..buy
    };
    assert!(replay(&["USD", "CNY"], &[buy, second]).is_err());
    for invalid in [
        Movement { from: "", ..buy },
        Movement { to: " ", ..buy },
        Movement { from: "a", ..buy },
        Movement { kind: "BUY", ..buy },
        Movement { paid: None, ..buy },
        Movement {
            received: None,
            ..buy
        },
        Movement {
            fee: Some("-1"),
            ..buy
        },
        Movement {
            fee_asset: "",
            fee: Some("0.1"),
            ..buy
        },
        Movement {
            price: Some("1e-18"),
            ..leg("snapshot", "X", "0.1")
        },
    ] {
        assert!(replay(&["USD"], &[invalid]).is_err(), "{invalid:?}");
    }
    for bad in ["NaN", "1e9223372036854775807", "1e-19", "1e20", "-1", "1_0"] {
        assert!(
            replay(
                &["USD"],
                &[Movement {
                    paid: Some(bad),
                    ..buy
                }]
            )
            .is_err(),
            "{bad}"
        );
    }
    assert!(replay(
        &["USD"],
        &[
            leg("funding", "USD", "99999999999999999999"),
            leg("income", "usd", "1")
        ]
    )
    .is_err());
}

#[test]
fn crypto_exchanges_release_source_basis_and_charge_other_asset_once() {
    let events = [
        Movement {
            currency: "USDT",
            ..trade("USDT", "5000", "BTC", "0.1", "", "0")
        },
        Movement {
            currency: "USDT",
            total_cost: Some("3000"),
            ..leg("snapshot", "BNB", "10")
        },
        Movement {
            currency: "USDT",
            ..trade("BTC", "0.05", "ETH", "1.5", "BNB", "0.01")
        },
    ];
    let book = replay(&[], &events).unwrap();
    check(&book, "BTC", "0.05", Some("2500"), "USDT");
    check(&book, "ETH", "1.5", Some("2500"), "USDT");
    check(&book, "BNB", "9.99", Some("2999.99"), "USDT");
    check(&book, "USDT", "-5000", None, "USDT");
}

#[test]
fn oversell_and_reopen_after_closing() {
    let short = replay(&[], &[trade("AAPL", "1", "USD", "40", "", "0")]).unwrap();
    check(&short, "AAPL", "-1", Some("-1"), "USD");
    let reopened = replay(
        &[],
        &[
            trade("USD", "1", "X", "3", "", "0"),
            trade("X", "3", "USD", "2", "", "0"),
            Movement {
                currency: "CNY",
                ..trade("CNY", "8", "X", "1", "", "0")
            },
        ],
    )
    .unwrap();
    check(&reopened, "X", "1", Some("8"), "CNY");
}

#[test]
fn reject_invalid_subtypes_and_ambiguous_amounts() {
    let buy = trade("USD", "100", "ABC", "2", "", "0");
    for event in [
        Movement {
            subtype: Some("tax"),
            ..buy
        },
        Movement {
            currency: "JPY",
            ..buy
        },
        Movement {
            from: "USD",
            paid: Some("1"),
            ..leg("funding", "USD", "1")
        },
        Movement {
            fee: Some("3"),
            fee_asset: "ABC",
            ..buy
        },
    ] {
        assert!(replay(&["USD"], &[event]).is_err(), "{event:?}");
    }
}

#[test]
fn release_may_exceed_the_stored_precision_before_subtraction() {
    let initial = Movement {
        total_cost: Some("60000000000000000000"),
        ..leg("snapshot", "X", "1")
    };
    let book = replay(&[], &[initial, trade("X", "2", "USD", "1", "", "0")]).unwrap();
    check(&book, "X", "-1", Some("-60000000000000000000"), "USD");
    for qty in ["3", "20"] {
        let err = replay(&[], &[initial, trade("X", qty, "USD", "1", "", "0")]).unwrap_err();
        assert_eq!(err.code, "investment_position_overflow");
    }
    let negative = Movement {
        total_cost: Some("-60000000000000000000"),
        ..initial
    };
    let book = replay(
        &[],
        &[
            negative,
            trade("X", "3", "USD", "1", "X", "30000000000000000000"),
        ],
    )
    .unwrap();
    check(
        &book,
        "X",
        "-30000000000000000002",
        Some("90000000000000000000"),
        "USD",
    );
}

#[test]
fn canonical_one_way_amounts_never_change_direction_by_sign() {
    let negative_income = leg("funding", "USD", "-5");
    let negative_expense = Movement {
        kind: "expense",
        currency: "USD",
        paid: Some("-5"),
        ..Default::default()
    };
    for invalid in [negative_income, negative_expense] {
        assert!(replay(&[], &[invalid]).is_err(), "{invalid:?}");
    }
    check(
        &replay(&[], &[leg("snapshot", "USD", "-5")]).unwrap(),
        "USD",
        "-5",
        None,
        "USD",
    );
}
