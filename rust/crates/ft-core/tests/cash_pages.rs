use ft_core::cash::{Amount, Entry, PageRequest, Row, Scope};
use ft_core::LedgerTime;
use std::collections::BTreeMap;

fn scope() -> Scope {
    Scope::new(
        "w",
        9007199254740993,
        jiff::tz::TimeZone::UTC,
        &BTreeMap::from([("counterparty".into(), Some("茶".into()))]),
    )
}

fn entry<'a>(id: &'a str, micros: i64, amount: &'a Amount) -> Entry<'a> {
    let time = LedgerTime::from_micros(micros).unwrap();
    Entry {
        id,
        sort_at: time,
        missing_time: false,
        row: Row {
            occurred: Some(time),
            economic: Some("income"),
            currency: Some("CNY"),
            amount: Some(amount),
            eligible: true,
            attention: 0,
        },
    }
}

/// 缺少发生时间的流水排在一切有日期的流水之前，并独占首个月份区间。
fn undated_entry<'a>(id: &'a str, created_micros: i64, amount: &'a Amount) -> Entry<'a> {
    Entry {
        missing_time: true,
        row: Row {
            occurred: None,
            economic: None,
            currency: None,
            amount: None,
            eligible: false,
            attention: 1,
        },
        ..entry(id, created_micros, amount)
    }
}

#[test]
fn cursor_round_trip_and_changes() {
    let a = Amount::parse("1").unwrap();
    let entries = [entry("𐐀", 1, &a), entry("b", 2, &a), entry("a", 1, &a)];
    let mut req = PageRequest {
        limit: 2,
        ..Default::default()
    };
    let first = scope().select(&entries, &req).unwrap();
    assert_eq!(first.indices, [1, 0]);
    assert_eq!(first.totals.summaries[0].currencies[0].income, "3");
    req.cursor = first.next;
    assert!(req.cursor.is_some());
    let last = scope().select(&entries, &req).unwrap();
    assert_eq!(last.indices, [2]);
    assert!(last.next.is_none());
    assert_eq!(last.totals.total, 3);
    let filters = BTreeMap::from([("counterparty".into(), Some("茶".into()))]);
    for (workspace, version, zone, code) in [
        (
            "w",
            9007199254740994,
            jiff::tz::TimeZone::UTC,
            "read_snapshot_changed",
        ),
        (
            "x",
            9007199254740993,
            jiff::tz::TimeZone::UTC,
            "invalid_cursor",
        ),
        (
            "w",
            9007199254740993,
            jiff::tz::TimeZone::get("Asia/Shanghai").unwrap(),
            "invalid_cursor",
        ),
    ] {
        assert_eq!(
            Scope::new(workspace, version, zone, &filters)
                .select(&entries, &req)
                .err()
                .unwrap()
                .code,
            code
        );
    }
    assert_eq!(
        Scope::new(
            "w",
            9007199254740993,
            jiff::tz::TimeZone::UTC,
            &BTreeMap::new()
        )
        .select(&entries, &req)
        .err()
        .unwrap()
        .code,
        "invalid_cursor"
    );
}

#[test]
fn offsets_keep_counts_and_reject_stale_or_mixed_input() {
    let a = Amount::parse("1").unwrap();
    let mut entries = [entry("b", 2, &a), entry("a", 1, &a)];
    entries[0].row.attention = 3;
    entries[0].row.occurred = None;
    let mut req = PageRequest {
        limit: 1,
        start_index: Some(0),
        ..Default::default()
    };
    let page = scope().select(&entries, &req).unwrap();
    assert_eq!(
        (page.before, page.after, page.next),
        (Some(0), Some(1), None)
    );
    assert_eq!(page.totals.positions[0].month, "unknown");
    assert_eq!(page.totals.positions[1].start_index, 1);
    req.start_index = Some(99);
    req.expected_snapshot = Some(page.snapshot.unwrap());
    let filters = BTreeMap::from([("counterparty".into(), Some("茶".into()))]);
    for changed in [
        Scope::new("x", 9007199254740993, jiff::tz::TimeZone::UTC, &filters),
        Scope::new(
            "w",
            9007199254740993,
            jiff::tz::TimeZone::UTC,
            &BTreeMap::new(),
        ),
        Scope::new(
            "w",
            9007199254740993,
            jiff::tz::TimeZone::get("Asia/Shanghai").unwrap(),
            &filters,
        ),
        Scope::new("w", 9007199254740994, jiff::tz::TimeZone::UTC, &filters),
    ] {
        assert_eq!(
            changed.select(&entries, &req).err().unwrap().code,
            "read_snapshot_changed"
        );
    }
    let page = scope().select(&entries, &req).unwrap();
    assert_eq!(
        (
            page.before,
            page.after,
            page.totals.total,
            page.totals.pending
        ),
        (Some(2), Some(0), 2, 1)
    );
    assert!(
        page.indices.is_empty()
            && page.totals.positions.is_empty()
            && page.totals.summaries.is_empty()
    );
    let error = |request: &PageRequest| scope().select(&entries, request).err().unwrap().code;
    req.expected_snapshot = Some("stale".into());
    assert_eq!(error(&req), "read_snapshot_changed");
    req.start_index = None;
    assert_eq!(error(&req), "invalid_cursor");
    req.expected_snapshot = None;
    req.cursor = Some("malformed".into());
    assert_eq!(error(&req), "invalid_cursor");
    req.start_index = Some(0);
    assert_eq!(error(&req), "invalid_cursor");
    req.cursor = None;
    req.start_index = Some(-1);
    assert_eq!(error(&req), "invalid_cursor");
    for limit in [0, 51] {
        assert_eq!(
            error(&PageRequest {
                limit,
                ..Default::default()
            }),
            "invalid_filter"
        );
    }
}

#[test]
fn stale_rules_and_invalid_positions() {
    use base64::{engine::general_purpose::URL_SAFE_NO_PAD, Engine};
    use serde_json::json;
    let a = Amount::parse("1").unwrap();
    let entries = [entry("𐐀", 1, &a), entry("a", 1, &a)];
    let mut req = PageRequest {
        limit: 1,
        ..Default::default()
    };
    let cursor = scope().select(&entries, &req).unwrap().next.unwrap();
    let wire = URL_SAFE_NO_PAD.decode(&cursor).unwrap();
    assert!(!std::str::from_utf8(&wire).unwrap().contains("茶"));
    let original: serde_json::Value = serde_json::from_slice(&wire).unwrap();
    for (field, value, code) in [
        ("rules", json!("old"), "read_snapshot_changed"),
        ("projection_rules", json!("old"), "read_snapshot_changed"),
        ("id", json!(""), "invalid_cursor"),
        ("version", json!(-1), "invalid_cursor"),
        ("sort_micros", json!(i64::MAX), "invalid_cursor"),
        ("extra", json!(true), "invalid_cursor"),
    ] {
        let mut changed = original.clone();
        changed[field] = value;
        req.cursor = Some(URL_SAFE_NO_PAD.encode(changed.to_string()));
        assert_eq!(scope().select(&entries, &req).err().unwrap().code, code);
    }
}

#[test]
fn undated_rows_come_first_and_own_the_first_month_position() {
    let amount = Amount::parse("5").unwrap();
    let entries = [
        entry("newest", 3_000_000, &amount),
        undated_entry("undated", 9_000_000, &amount),
        entry("oldest", 1_000_000, &amount),
    ];
    let page = scope()
        .select(
            &entries,
            &PageRequest {
                start_index: Some(0),
                limit: 10,
                ..Default::default()
            },
        )
        .unwrap();

    assert_eq!(page.indices, [1, 0, 2]);
    assert_eq!(page.totals.positions[0].month, "unknown");
    assert_eq!(page.totals.positions[0].start_index, 0);
    assert_eq!(page.totals.positions[0].end_index, 1);
    assert_eq!(page.totals.positions[1].month, "1970-01");
    assert_eq!(page.totals.positions[1].end_index, 3);
}
