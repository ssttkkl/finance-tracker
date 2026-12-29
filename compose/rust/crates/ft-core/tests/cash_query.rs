use ft_core::cash::{Amount, Monthly, Row};

#[test]
fn exact_bounds() {
    let max = "99999999999999999999.999999999999999999";
    assert_eq!(Amount::parse(max).unwrap().to_string(), max);
}

#[test]
fn expanded_precision_before_padding() {
    for raw in [
        "1e2147483647",
        "1e-2147483647",
        "1e-9223372036854775808",
        "1e20",
        "1e-19",
        "1.0000000000000000000",
        "0e-19",
        "NaN",
        "Infinity",
        "1e",
        "1e+",
        "-.",
        ".",
        "1.1.1",
        "1e2e3",
    ] {
        assert_eq!(
            Amount::parse(raw).unwrap_err().code,
            "invalid_filter",
            "{raw}"
        );
    }
    for (raw, expected) in [
        ("００1_2.0E+１", "120"),
        (".1e-17", "0.000000000000000001"),
        ("-12.300", "-12.3"),
        ("0e2147483647", "0"),
        ("-0.0", "0"),
    ] {
        assert_eq!(Amount::parse(raw).unwrap().to_string(), expected);
    }
}

#[test]
fn totals_cover_all_rows_in_local_months() {
    let max = Amount::parse("99999999999999999999.999999999999999999").unwrap();
    let small = Amount::parse("-0.000000000000000001").unwrap();
    let mut stats = Monthly::new(jiff::tz::TimeZone::get("Asia/Shanghai").unwrap());
    let mut row = Row {
        occurred: Some(ft_core::LedgerTime::from_micros(1706716800000000).unwrap()),
        economic: Some("income"),
        amount: Some(&max),
        currency: Some("cny"),
        eligible: true,
        attention: 2,
    };
    stats.add(&row).unwrap();
    row.attention = 0;
    stats.add(&row).unwrap();
    row.economic = Some("expense");
    row.amount = Some(&small);
    stats.add(&row).unwrap();
    row.currency = Some("AUD");
    stats.add(&row).unwrap();
    row.occurred = Some(ft_core::LedgerTime::from_micros(1706716799999999).unwrap());
    row.economic = Some("internal_transfer");
    stats.add(&row).unwrap();
    row.occurred = None;
    row.eligible = false;
    row.attention = 3;
    stats.add(&row).unwrap();
    let result = stats.finish();
    assert_eq!((result.total, result.pending), (6, 2));
    assert_eq!(
        serde_json::to_value(result.summaries).unwrap(),
        serde_json::json!([
            {"month":"2024-02","currencies":[
                {"currency":"AUD","income":"0","expense":"-0.000000000000000001"},
                {"currency":"CNY","income":"199999999999999999999.999999999999999998","expense":"-0.000000000000000001"}]},
            {"month":"2024-01","currencies":[]}
        ])
    );
    assert_eq!(
        serde_json::to_value(result.positions).unwrap(),
        serde_json::json!([
            {"month":"2024-02","start_index":0,"end_index":4},
            {"month":"2024-01","start_index":4,"end_index":5},
            {"month":"unknown","start_index":5,"end_index":6}
        ])
    );
}

#[test]
fn currency_whitespace_drafts_and_interrupted_months() {
    let mut stats = Monthly::new(jiff::tz::TimeZone::UTC);
    let one = Amount::parse("1.000").unwrap();
    let minus = Amount::parse("-1.0").unwrap();
    let at = Some(ft_core::LedgerTime::from_micros(0).unwrap());
    let mut row = Row {
        occurred: at,
        economic: Some("income"),
        currency: Some(" usd\u{1c}"),
        amount: Some(&one),
        eligible: true,
        attention: 0,
    };
    stats.add(&row).unwrap();
    row.eligible = false;
    stats.add(&row).unwrap();
    row.occurred = None;
    stats.add(&row).unwrap();
    row.occurred = at;
    row.eligible = true;
    row.amount = Some(&minus);
    row.currency = Some("USD");
    stats.add(&row).unwrap();
    let result = stats.finish();
    assert_eq!(result.positions.len(), 3);
    assert_eq!(result.positions[2].start_index, 3);
    assert_eq!(result.summaries[0].currencies.len(), 1);
    assert_eq!(result.summaries[0].currencies[0].income, "0");
    row.amount = None;
    let mut stats = Monthly::new(jiff::tz::TimeZone::UTC);
    assert_eq!(stats.add(&row).unwrap_err().code, "cash_amount_missing");
    assert!(stats.finish().summaries.is_empty());
}
