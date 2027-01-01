use ft_core::cash::{Amount, Fields, Filters, Query, Row};
use ft_core::LedgerTime;

fn query(raw: serde_json::Value, zone: Option<&str>) -> ft_core::FtResult<Query> {
    serde_json::from_value::<Filters>(raw)
        .unwrap()
        .normalize(zone)
}

use serde_json::json;

#[test]
fn normalized_public_filter_values() {
    let q=query(json!({"account_id":" +٠_０9  ","counterparty":" literal%_\\ ","category_id":" root ",
        "currency":"𐐨ab","amount_min":"-0.000","amount_max":"+0010_0.2500e+1","hide_zero_amount":"FALSE",
        "economic_type":"bank_security_transfer"}),None).unwrap();
    for (field, expected) in [
        ("account_id", "9"),
        ("currency", "𐐀AB"),
        ("amount_min", "-0.000"),
        ("amount_max", "1002.500"),
        ("category_id", "root"),
        ("state", "all"),
        ("timezone", "UTC"),
        ("counterparty", "literal%_\\"),
        ("economic_type", "internal_transfer"),
        ("business_label", "bank_security_transfer"),
        ("hide_zero_amount", "False"),
    ] {
        assert_eq!(q.filters()[field].as_deref(), Some(expected), "{field}");
    }
    assert_eq!(q.filters().len(), 16);
}

#[test]
fn malformed_and_conflicting_inputs_fail() {
    for raw in [
        json!({"account_id":"4_"}),
        json!({"account_id":"0"}),
        json!({"account_id":"1".repeat(4301)}),
        json!({"category_id":"root","uncategorized":"yes"}),
        json!({"currency":"ĆY"}),
        json!({"currency":" CNY"}),
        json!({"business_label":"x","economic_type":"income"}),
        json!({"composition":"other"}),
        json!({"hide_zero_amount":"yes"}),
        json!({"amount_min":"10","amount_max":"9"}),
        json!({"business_label":" "}),
        json!({"state":"other"}),
        json!({"confirmation_status":"unknown"}),
        json!({"import_transaction_ids":["01"]}),
        json!({"date_from":"2026-02-30"}),
        json!({"date_from":"2026-02-03","date_to":"20260202"}),
        json!({"date_from":"2026W000"}),
        json!({"date_from":"2026-1-1"}),
    ] {
        assert_eq!(
            query(raw.clone(), None).err().unwrap().code,
            "invalid_filter",
            "{raw}"
        );
    }
    assert_eq!(
        query(json!({"uncategorized":"yes "}), None)
            .err()
            .unwrap()
            .code,
        "bool_parsing"
    );
    for zone in ["utc", "   ", "UT", "UTC+01:00", "Not/A_Zone"] {
        assert_eq!(
            query(json!({}), Some(zone)).err().unwrap().code,
            "invalid_filter"
        );
    }
}

#[test]
fn local_days_follow_zone_transitions() {
    for (date, zone, hours) in [
        ("2026W107", "America/New_York", 23),
        ("20261101", "US/Eastern", 25),
        ("2011-12-30", "Pacific/Apia", 0),
        ("2026-W10-7", "EST", 24),
    ] {
        let q = query(json!({"date_from":date,"date_to":date}), Some(zone)).unwrap();
        let (start, end) = q.bounds();
        assert_eq!(
            end.unwrap().micros() - start.unwrap().micros(),
            hours * 3600000000
        );
    }
}

#[test]
fn filters_match_components_and_members_without_crossing_text_fields() {
    let a = Amount::parse("-2").unwrap();
    let row = Row {
        occurred: Some(LedgerTime::from_micros(0).unwrap()),
        economic: Some("expense"),
        currency: Some("CNY"),
        amount: Some(&a),
        eligible: true,
        attention: 1,
    };
    let fields = Fields {
        row: &row,
        state: "posted",
        account: Some("1"),
        relation_pending: false,
        component_accounts: &["2"],
        members: &["5", "6"],
        category_id: Some("b"),
        category_path: &["a", "b"],
        label: None,
        compositions: &["payment_mirror", "refund_offset"],
        counterparty: "Straße%_",
        note: "123",
    };
    let suggestions = query(json!({"state":"relation_pending"}), None).unwrap();
    assert!(!suggestions.accepts(&fields));
    assert!(suggestions.accepts(&Fields {
        relation_pending: true,
        ..fields
    }));
    let q=query(json!({"account_id":"2","category_id":"a","import_transaction_ids":["6"],"amount_min":"-2",
        "amount_max":"-2.0","composition":"combined","counterparty":"STRASSE%_","confirmation_status":"pending"}),None).unwrap();
    assert!(q.accepts(&fields));
    for mismatch in [
        json!({"counterparty":"_1"}),
        json!({"counterparty":"%X"}),
        json!({"import_transaction_ids":[]}),
        json!({"date_to":"1969-12-31"}),
        json!({"account_id":"5"}),
        json!({"composition":"single"}),
        json!({"state":"draft"}),
        json!({"uncategorized":"yes"}),
        json!({"confirmation_status":"confirmed"}),
        json!({"amount_min":"-1.99"}),
    ] {
        assert!(
            !query(mismatch.clone(), None).unwrap().accepts(&fields),
            "{mismatch}"
        );
    }
}

#[test]
fn original_calendar_boundaries() {
    for (zone, date, epoch) in [
        ("UTC", "0001-01-01", -62135596800i64),
        ("UTC", "9999-12-31", 253402214400i64),
        ("Asia/Tokyo", "2026-07-01", 1782831600i64),
        ("Asia/Shanghai", "0001-01-01", -62135625943i64),
        ("Europe/Berlin", "9999-07-01", 253386396000i64),
        ("America/New_York", "2026-03-08", 1772946000i64),
        ("America/New_York", "2026-11-01", 1793505600i64),
        ("America/Sao_Paulo", "2018-11-04", 1541300400i64),
        ("America/Havana", "2020-11-01", 1604203200i64),
        ("America/St_Johns", "1988-10-30", 594178200i64),
        ("Pacific/Apia", "2011-12-30", 1325239200i64),
        ("Africa/Monrovia", "1972-01-07", 63593070i64),
        ("Asia/Kathmandu", "1986-01-01", 504901800i64),
        ("Europe/Paris", "1880-01-01", -2840141361i64),
        ("Europe/Berlin", "0001-01-01", -62135600008i64),
        ("Pacific/Kwajalein", "1993-08-21", 745934400i64),
    ] {
        let q = query(json!({"date_from":date}), Some(zone))
            .unwrap_or_else(|e| panic!("{zone} {date} {e}"));
        assert_eq!(
            q.bounds().0.unwrap().micros(),
            epoch * 1000000,
            "{zone} {date}"
        );
    }
}

#[test]
fn final_calendar_day_still_has_a_month() {
    use ft_core::cash::Monthly;
    let mut stats = Monthly::new(jiff::tz::TimeZone::UTC);
    let row = Row {
        occurred: Some(LedgerTime::from_micros(253402300799999999).unwrap()),
        economic: None,
        currency: None,
        amount: None,
        eligible: false,
        attention: 0,
    };
    stats.add(&row).unwrap();
    assert_eq!(stats.finish().positions[0].month, "9999-12");
}

#[test]
fn missing_category_path_does_not_erase_an_assignment() {
    let row = Row {
        occurred: None,
        economic: None,
        currency: None,
        amount: None,
        eligible: false,
        attention: 1,
    };
    let fields = Fields {
        row: &row,
        state: "draft",
        account: None,
        relation_pending: false,
        component_accounts: &[],
        members: &["5"],
        category_id: Some("unresolved"),
        category_path: &[],
        label: None,
        compositions: &[],
        counterparty: "",
        note: "",
    };
    let q = query(json!({"uncategorized":"true"}), None).unwrap();
    assert!(!q.accepts(&fields));
    assert!(q.accepts(&Fields {
        category_id: None,
        ..fields
    }));
    let selection = query(json!({"category_id":"missing"}), None).unwrap();
    assert_eq!(
        selection.validate_category(|_| false).unwrap_err().code,
        "invalid_filter"
    );
    selection.validate_category(|id| id == "missing").unwrap();
}
