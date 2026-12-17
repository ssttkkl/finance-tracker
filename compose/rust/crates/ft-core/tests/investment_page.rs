use ft_core::{
    investment::{Event, Inputs, Page},
    LedgerTime,
};
use serde_json::{json, Value};

fn inputs(values: Value) -> Inputs {
    serde_json::from_value(values).unwrap()
}
fn page(values: Value) -> Page {
    inputs(values).start("work", 17).unwrap()
}
fn event(id: i64, at: &str) -> Event<'static> {
    Event {
        id,
        occurred: LedgerTime::parse_stored_text(at).unwrap(),
        account_id: 3,
        account_type: "security",
        record_type: "trade",
        from_ticker: "",
        to_ticker: "沪A%_X",
    }
}

#[test]
fn local_days_are_not_fixed_hours() {
    for (day, first, last, next) in [
        (
            "2024-03-10",
            "2024-03-10T05:00:00Z",
            "2024-03-11T03:59:59.999999Z",
            "2024-03-11T04:00:00Z",
        ),
        (
            "2024-11-03",
            "2024-11-03T04:00:00Z",
            "2024-11-04T04:59:59.999999Z",
            "2024-11-04T05:00:00Z",
        ),
    ] {
        let mut p = page(json!({"date_from":day,"date_to":day,"timezone":"America/New_York"}));
        let start = event(1, first);
        p.consider(event(2, last));
        p.consider(event(3, next));
        p.consider(Event {
            occurred: LedgerTime::from_micros(start.occurred.micros() - 1).unwrap(),
            ..event(4, first)
        });
        p.consider(start);
        assert_eq!(p.finish().unwrap().ids, [2, 1]);
    }
    let mut p =
        page(json!({"date_from":"20111230","date_to":"20111230","timezone":"Pacific/Apia"}));
    p.consider(event(5, "2011-12-30T10:00:00Z"));
    assert!(p.finish().unwrap().ids.is_empty());
}

#[test]
fn literal_both_sides_and_filters() {
    let mut p = page(
        json!({"account_id":" +０_3 ","ticker":" A%_x ","record_type":"trade","date_from":"2025-W01","timezone":" Asia/Shanghai "}),
    );
    let item = |id| event(id, "2024-12-29T16:00:00Z");
    p.consider(item(1));
    p.consider(Event {
        account_type: "crypto",
        from_ticker: "aa%_x",
        to_ticker: "",
        ..item(2)
    });
    p.consider(Event {
        account_type: "cash",
        ..item(3)
    });
    p.consider(Event {
        account_id: 4,
        ..item(4)
    });
    p.consider(Event {
        record_type: "income",
        ..item(5)
    });
    p.consider(Event {
        to_ticker: "abzx",
        ..item(6)
    });
    p.consider(event(7, "2024-12-29T15:59:59.999999Z"));
    let result = p.finish().unwrap();
    assert_eq!(result.ids, [2, 1]);
    assert_eq!(result.page_size, 50);
    assert!(result.next_cursor.is_none());
    assert_eq!(
        serde_json::to_value(result.filters).unwrap(),
        json!({"account_id":"3","date_from":"2024-12-30","date_to":null,"record_type":"trade","ticker":"a%_x","timezone":"Asia/Shanghai"})
    );
}

#[test]
fn stable_order_without_offset() {
    let mut cursor = None::<String>;
    let mut all = Vec::new();
    for n in 0..3 {
        let mut p = page(json!({"cursor":cursor,"limit":if n==0 {"2"} else {"1"}}));
        for (id, at) in [
            (8, "2025-01-01T01:00:00+01:00"),
            (3, "2025-01-01T00:00:00Z"),
            (1, "2025-01-01T00:00:00.000001Z"),
            (5, "2025-01-01T00:00:00Z"),
        ] {
            p.consider(event(id, at));
        }
        let result = p.finish().unwrap();
        all.extend(result.ids);
        cursor = result.next_cursor;
        assert_eq!(cursor.is_none(), n == 2);
    }
    assert_eq!(all, [1, 8, 5, 3]);
}

#[test]
fn cursor_bound_to_query_workspace_and_version() {
    let mut p = page(json!({"limit":"1","ticker":"沪A "}));
    for id in 1..=2 {
        p.consider(event(id, "2025-01-01T00:00:00Z"));
    }
    let c = p.finish().unwrap().next_cursor.unwrap();
    let read = |w: &str, v, filter: &str| inputs(json!({"cursor":c,"ticker":filter})).start(w, v);
    assert!(read("work", 17, "沪a").is_ok());
    for result in [
        read("work", 17, "A"),
        read("other", 17, "沪a"),
        read("other", 18, "沪a"),
    ] {
        assert_eq!(result.err().unwrap().code, "invalid_cursor");
    }
    let stale = read("work", 18, "沪a").err().unwrap();
    assert_eq!((stale.status, stale.code), (409, "investment.updated"));
    for raw in ["!", "[]", "非游标", "e30"] {
        assert_eq!(
            inputs(json!({"cursor":raw}))
                .start("work", 17)
                .err()
                .unwrap()
                .code,
            "invalid_cursor"
        );
    }
}

#[test]
fn invalid_investment_inputs_are_rejected() {
    for v in [
        json!({"date_from":"2024-02-30"}),
        json!({"date_from":"2025-01-01","date_to":"20240101"}),
        json!({"timezone":"Missing/Zone"}),
        json!({"limit":"0"}),
        json!({"limit":"51"}),
        json!({"limit":"1.1"}),
        json!({"limit":""}),
        json!({"ticker":"字".repeat(65)}),
        json!({"ticker":" "}),
        json!({"record_type":"buy"}),
        json!({"account_id":"0"}),
        json!({"account_id":"9223372036854775808"}),
    ] {
        assert_eq!(
            inputs(v).start("work", 17).err().unwrap().code,
            "invalid_filter"
        );
    }
    for ty in [
        "funding",
        "trade",
        "income",
        "expense",
        "reversal",
        "subscription",
        "adjustment",
        "snapshot",
    ] {
        let _ = page(json!({"record_type":ty,"timezone":"Factory","limit":"５０"}));
    }
}

#[test]
fn page_size_changes_across_thousands_of_unordered_rows() {
    let mut expected: Vec<_> = (1i64..=2371).map(|id| ((id * 109) % 47, id)).collect();
    expected.sort_unstable_by(|a, b| b.cmp(a));
    let expected: Vec<_> = expected.into_iter().map(|(_, id)| id).collect();
    let mut all = Vec::new();
    let mut cursor = None;
    let mut rounds = 0;
    loop {
        let limit = [50, 17, 3][rounds % 3];
        let mut p = page(json!({"cursor":cursor,"limit":limit.to_string()}));
        let base = event(1, "2025-02-28T00:00:00Z");
        for id in 1..=2371 {
            p.consider(Event {
                id,
                occurred: LedgerTime::from_micros(base.occurred.micros() + (id * 109) % 47)
                    .unwrap(),
                ..base
            });
        }
        let result = p.finish().unwrap();
        assert!(result.ids.len() <= limit);
        all.extend(result.ids);
        cursor = result.next_cursor;
        rounds += 1;
        if cursor.is_none() {
            break;
        }
        assert!(rounds < 120);
    }
    assert_eq!(all, expected);
}

#[test]
fn malformed_boundaries_do_not_become_valid_positions() {
    use base64::{engine::general_purpose::URL_SAFE_NO_PAD, Engine};
    let mut p = page(json!({"limit":"1"}));
    for id in 1..=2 {
        p.consider(event(id, "2026-01-01T00:00:00Z"));
    }
    let data = URL_SAFE_NO_PAD
        .decode(p.finish().unwrap().next_cursor.unwrap())
        .unwrap();
    let original: Value = serde_json::from_slice(&data).unwrap();
    let array = json!([
        original["scope"],
        original["version"],
        original["micros"],
        original["id"]
    ]);
    let cursor = URL_SAFE_NO_PAD.encode(serde_json::to_vec(&array).unwrap());
    let error = inputs(json!({"cursor":cursor}))
        .start("work", 17)
        .err()
        .unwrap();
    assert_eq!((error.status, error.code), (400, "invalid_cursor"));
    for (key, value) in [
        ("id", json!(0)),
        ("id", json!(true)),
        ("id", json!("1")),
        ("version", json!(-1)),
        ("micros", json!(i64::MAX)),
        ("micros", json!(253402300800000000i64)),
        ("unexpected", json!(1)),
    ] {
        let mut damaged = original.clone();
        damaged[key] = value;
        let cursor = URL_SAFE_NO_PAD.encode(serde_json::to_vec(&damaged).unwrap());
        let error = inputs(json!({"cursor":cursor}))
            .start("work", 17)
            .err()
            .unwrap();
        assert_eq!((error.status, error.code), (400, "invalid_cursor"));
    }
}
