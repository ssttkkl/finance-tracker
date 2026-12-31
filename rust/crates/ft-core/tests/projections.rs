use ft_core::{
    cash::{
        projection::{build, Fact, Relation},
        Amount,
    },
    LedgerTime,
};
use serde_json::{json, Value};

fn text<'a>(v: &'a Value, k: &str) -> &'a str {
    v[k].as_str().unwrap_or_default()
}
fn fact(v: &Value) -> ft_core::FtResult<Fact> {
    let time = |k: &str| {
        v[k].as_str().map(|s| {
            LedgerTime::from_micros(
                chrono::DateTime::parse_from_rfc3339(s)
                    .unwrap()
                    .timestamp_micros(),
            )
            .unwrap()
        })
    };
    Ok(Fact {
        id: v["id"].as_i64().unwrap(),
        account: v["account_id"].as_i64(),
        occurred: time("occurred_at"),
        created: time("created_at"),
        amount: v["amount"].as_str().map(Amount::from_fact).transpose()?,
        currency: v["currency"].as_str().map(String::from),
        source: text(v, "source_type").into(),
        imported: v["record_origin"] == "import",
        source_key: vec![
            text(v, "source_type").into(),
            "provider-v1".into(),
            text(v, "record_id").into(),
        ],
        funding: v["funding_relation_id"].as_i64(),
        aggregate: v["cash_granularity"] == "aggregate",
        draft: v["state"] == "draft",
        attention: v["needs_attention"] == true,
        record_type: text(v, "record_type").into(),
        subtype: text(v, "record_subtype").into(),
    })
}
fn relation(v: &Value) -> Relation {
    Relation {
        id: v["id"].to_string().parse().unwrap(),
        kind: text(v, "kind").parse().unwrap(),
        primary: v["primary_fact_id"].as_i64().unwrap(),
        secondary: v["secondary_fact_id"].as_i64().unwrap(),
        applied: v["applied_amount"]
            .as_str()
            .map(|s| Amount::parse(s).unwrap()),
        allocation: v["refund_allocation_key"]
            .as_array()
            .map(|a| (a[0].as_str().unwrap().into(), a[1].as_str().unwrap().into())),
    }
}

#[test]
fn original_projection_oracle() {
    let bytes = std::fs::read(concat!(
        env!("CARGO_MANIFEST_DIR"),
        "/../../../compose/business-domain/src/commonTest/resources/oracles/python-projection-rules.json"
    ))
    .unwrap();
    let cases: Vec<Value> = serde_json::from_slice(&bytes).unwrap();
    assert_eq!(cases.len(), 2592);
    for (i, case) in cases.iter().enumerate() {
        let facts: ft_core::FtResult<Vec<_>> =
            case["facts"].as_array().unwrap().iter().map(fact).collect();
        let relations: Vec<_> = case["relations"]
            .as_array()
            .unwrap()
            .iter()
            .filter(|r| r["status"].is_null() || r["status"] == "accepted")
            .map(relation)
            .collect();
        let result = facts.and_then(|facts| build(&facts, &relations));
        check(i, case, result);
    }
}

fn check(
    i: usize,
    case: &Value,
    result: ft_core::FtResult<Vec<ft_core::cash::projection::Projection>>,
) {
    assert_eq!(
        result.as_ref().err().map(|e| e.code),
        case["error"].as_str(),
        "case {i}"
    );
    let Ok(rows) = result else {
        return;
    };
    let expected = case["result"]["projections"].as_array().unwrap();
    assert_eq!(rows.len(), expected.len(), "case {i}");
    for (row, p) in rows.iter().zip(expected) {
        let value = &p["net_amount"];
        let amount = value["coefficient"].as_str().map(|digits| {
            Amount::from_fact(&format!(
                "{}{}e{}",
                if value["negative"] == true { "-" } else { "" },
                digits,
                value["exponent"]
            ))
            .unwrap()
        });
        assert_eq!(row.amount, amount, "case {i}");
        for (name, actual) in [
            ("projection_id", json!(format!("cash:{}", row.root))),
            ("economic_type", json!(row.economic)),
            ("visible", json!(row.visible)),
            ("hidden_reason", json!(row.hidden)),
            ("business_label", json!(row.label)),
            ("member_ids", json!(row.members)),
            ("compositions", json!(row.compositions)),
            ("funding_relation_id", json!(row.funding)),
            ("state", json!(row.state)),
            ("statistics_eligible", json!(row.eligible)),
            ("attention_count", json!(row.attention)),
            ("economic_root_ids", json!(row.roots)),
            ("occurred_at", json!(row.occurred.map(|t| t.micros()))),
            ("sort_at", json!(row.sort_at.micros())),
            ("confirmation_status", json!(row.confirmation())),
        ] {
            assert_eq!(actual, p[name], "case {i} {name}");
        }
        for (id, m) in row.members.iter().zip(p["members"].as_array().unwrap()) {
            assert_eq!(json!(row.roles[id]), m[1], "case {i} roles");
        }
        assert_eq!(
            row.relations,
            p["relations"]
                .as_array()
                .unwrap()
                .iter()
                .map(|r| r["id"].to_string().parse::<i128>().unwrap())
                .collect::<Vec<_>>()
        );
    }
}

fn sample(id: i64, source: &str, amount: &str) -> Fact {
    fact(&json!({"id":id,"source_type":source,"record_id":format!("ref-{id}"),"amount":amount,"currency":"CNY",
        "occurred_at":"2026-07-08T08:00:00+08:00"})).unwrap()
}

fn edge(id: i64, kind: &str, a: i64, b: i64) -> Relation {
    relation(&json!({"id":id,"kind":kind,"primary_fact_id":a,"secondary_fact_id":b}))
}

#[test]
fn payment_and_refund_mirrors_reduce_the_expense_once() {
    let mut facts = [
        sample(1, "bank", "-100"),
        sample(2, "alipay", "-100"),
        sample(3, "bank", "30"),
        sample(4, "alipay", "30"),
    ];
    facts[3].attention = true;
    let mut edges = [
        edge(1, "payment_mirror", 1, 2),
        edge(2, "payment_mirror", 3, 4),
        edge(3, "refund_offset", 1, 3),
        edge(4, "refund_offset", 2, 4),
    ];
    for r in &mut edges[2..] {
        r.applied = Some(Amount::from_fact("30").unwrap());
        r.allocation = Some(("payment".into(), "refund".into()));
    }
    let rows = build(&facts, &edges).unwrap();
    assert_eq!(rows.len(), 1);
    assert_eq!(rows[0].root, 2);
    assert_eq!(rows[0].roots, [1, 2]);
    assert_eq!(rows[0].confirmation(), "pending");
    assert_eq!(rows[0].amount.as_ref().unwrap().to_string(), "-70");
    facts.reverse();
    edges.reverse();
    assert_eq!(build(&facts, &edges).unwrap()[0].root, 2);
    edges[0].applied = Some(Amount::from_fact("15").unwrap());
    assert_eq!(
        build(&facts, &edges).unwrap_err().code,
        "projection.invalid_relation"
    );
    edges[1].applied = edges[0].applied.clone();
    edges[1].allocation = Some(("second".into(), "refund".into()));
    assert_eq!(
        build(&facts, &edges).unwrap()[0]
            .amount
            .as_ref()
            .unwrap()
            .to_string(),
        "-70"
    );
}

#[test]
fn source_identity_is_mandatory_for_groups_and_transfers_have_no_external_income() {
    let mut facts = [sample(1, "bank", "-100"), sample(2, "bank", "100")];
    facts[1].record_type = "repayment".into();
    let edge = edge(1, "transfer_pair", 1, 2);
    let row = build(&facts, std::slice::from_ref(&edge))
        .unwrap()
        .remove(0);
    assert_eq!(row.label, Some("credit_repayment"));
    assert_eq!(row.economic, Some("internal_transfer"));
    assert!(row.amount.unwrap().is_zero());
    facts[0].source_key.clear();
    assert_eq!(
        build(&facts, &[edge]).unwrap_err().code,
        "projection.invalid_fact"
    );
}

#[test]
fn mixed_case_currency_does_not_change_refund_eligibility() {
    let mut facts = [sample(1, "bank", "-100"), sample(2, "bank", "100")];
    facts[0].currency = Some("cny".into());
    let rows = build(&facts, &[edge(1, "refund_offset", 1, 2)]).unwrap();
    assert!(rows[0].amount.as_ref().unwrap().is_zero());
    assert_eq!(rows[0].economic, Some("expense"));
    assert!(rows[0].visible);
}

#[test]
fn temporal_boundaries_on_both_fact_times() {
    for micros in [-62135596800000001, 253402300800000000] {
        let bad = Some(LedgerTime::from_micros(micros).unwrap());
        let valid = sample(1, "wechat", "-1");
        for f in [
            Fact {
                occurred: bad,
                ..valid.clone()
            },
            Fact {
                created: bad,
                ..valid
            },
        ] {
            assert_eq!(
                build(&[f], &[]).unwrap_err().code,
                "projection.invalid_fact"
            );
        }
    }
}

#[test]
fn representative_uses_instant_then_utf16_source_order() {
    let mut facts = [sample(1, "bank", "-20"), sample(2, "bank", "-20")];
    let edge = edge(1, "payment_mirror", 1, 2);
    let root = |facts: &[Fact]| build(facts, std::slice::from_ref(&edge)).unwrap()[0].root;
    facts[0].source_key = vec!["\u{10000}".into()];
    facts[1].source_key = vec!["\u{e000}".into()];
    assert_eq!(root(&facts), 1);
    for (early, late) in [(0, 1000), (1000, 1001)] {
        facts[0].occurred = Some(LedgerTime::from_micros(late).unwrap());
        facts[1].occurred = Some(LedgerTime::from_micros(early).unwrap());
        assert_eq!(root(&facts), 2);
        facts.reverse();
        assert_eq!(root(&facts), 2);
        facts.reverse();
    }
}

use ft_core::cash::graph::{self, Edge, Part};
use ft_core::{FtError, FtResult};

fn graph_case(case: &Value) -> FtResult<Vec<ft_core::cash::projection::Projection>> {
    let invalid = || FtError::internal("relation_data_invalid");
    let rows = |k: &str| case[k].as_array().ok_or_else(invalid);
    let mut facts = vec![];
    for row in rows("facts")? {
        let mut f = row["fields"].clone();
        for k in ["occurred_at", "created_at"] {
            f[k] = f[k]["datetime"].clone();
        }
        f["amount"] = f["amount"]["decimal"].clone();
        facts.push(fact(&f)?);
    }
    let parts = rows("components")?
        .iter()
        .map(|item| {
            let p = &item["fields"];
            Part {
                id: text(p, "component_id").parse().unwrap(),
                parent: text(p, "transaction_id").parse().unwrap(),
                account: text(p, "account_id").parse().unwrap(),
                currency: text(p, "currency").into(),
                amount: Amount::from_fact(text(&p["amount"], "decimal")).unwrap(),
                record_type: text(p, "record_type").into(),
                subtype: text(p, "record_subtype").into(),
            }
        })
        .collect::<Vec<_>>();
    let mut edges = vec![];
    for row in rows("relations")? {
        let e = &row["fields"];
        let id = |k: &str| text(e, k).parse::<i64>().map_err(|_| invalid());
        let amount = if e["applied_amount"].is_null() {
            None
        } else {
            Some(
                Amount::from_fact(text(&e["applied_amount"], "decimal"))
                    .map_err(|_| FtError::internal("relation_amount_invalid"))?,
            )
        };
        edges.push(Edge {
            id: e["id"].to_string().parse().map_err(|_| invalid())?,
            kind: text(e, "kind").parse().map_err(|_| invalid())?,
            primary: id("primary_transaction_id")?,
            secondary: id("secondary_transaction_id")?,
            from: id("primary_component_id")?,
            to: id("secondary_component_id")?,
            roles: (
                text(e, "primary_role").into(),
                text(e, "secondary_role").into(),
            ),
            applied: amount,
            active: e["active"].as_bool().ok_or_else(invalid)?,
            state: e["state"].as_str().ok_or_else(invalid)?.into(),
        });
    }
    let funding = rows("funding")?
        .iter()
        .map(|v| {
            v.as_str()
                .map(|s| s.parse().unwrap_or(-1))
                .ok_or_else(invalid)
        })
        .collect::<FtResult<Vec<_>>>()?;
    graph::derive(&facts, &parts, &edges, &funding)
}

#[test]
fn original_component_graphs() {
    let bytes=std::fs::read(concat!(env!("CARGO_MANIFEST_DIR"),"/../../../compose/business-domain/src/commonTest/resources/oracles/python-cash-relation-graphs.json")).unwrap();
    let cases: Vec<Value> = serde_json::from_slice(&bytes).unwrap();
    assert_eq!(cases.len(), 1766);
    for (i, case) in cases.iter().enumerate() {
        check(i, case, graph_case(case));
    }
}

fn debit(id: i64, parent: i64, account: i64, amount: &str) -> Part {
    Part {
        id,
        parent,
        account,
        currency: "CNY".into(),
        amount: Amount::from_fact(amount).unwrap(),
        record_type: "consumption".into(),
        subtype: "not_applicable".into(),
    }
}

fn mirror(id: i128, from: i64, to: i64) -> Edge {
    Edge {
        id,
        primary: 1,
        secondary: 2,
        kind: "payment_mirror".parse().unwrap(),
        from,
        to,
        roles: ("expense".into(), "expense".into()),
        applied: None,
        active: true,
        state: "confirmed".into(),
    }
}

fn repayment(id: i64, parent: i64, account: i64, amount: &str) -> Part {
    Part {
        record_type: "repayment".into(),
        subtype: "credit_repayment".into(),
        ..debit(id, parent, account, amount)
    }
}

#[test]
fn repayment_mirror_requires_one_complete_matching_debit() {
    use ft_core::cash::projection::Kind::*;
    let paid = repayment(11, 1, 1, "-30");
    let charge = debit(21, 2, 1, "-30.00");
    for (a, b) in [(&paid, &charge), (&charge, &paid)] {
        let edge = graph::propose(PaymentMirror, a, b).unwrap();
        assert_eq!((edge.from, edge.to), (a.id, b.id));
        assert_eq!(edge.roles, ("expense".into(), "expense".into()));
    }
    for other in [
        debit(21, 2, 1, "-30.000000000000000001"),
        debit(21, 2, 2, "-30"),
        Part {
            currency: "USD".into(),
            ..debit(21, 2, 1, "-30")
        },
        Part {
            record_type: "refund".into(),
            ..debit(21, 2, 1, "-30")
        },
        repayment(21, 2, 1, "-30"),
        debit(21, 2, 1, "30"),
    ] {
        assert!(graph::propose(PaymentMirror, &paid, &other).is_err());
        assert!(graph::propose(PaymentMirror, &other, &paid).is_err());
    }
    let returned = Part {
        record_type: "refund".into(),
        ..debit(31, 3, 1, "30")
    };
    assert!(graph::propose(RefundOffset, &paid, &returned).is_err());
    assert!(graph::propose(PaymentMirror, &repayment(11, 1, 1, "30"), &charge).is_err());
}

#[test]
fn repayment_mirrors_keep_the_whole_payment_and_reserve_each_charge_once() {
    let mut facts = [
        sample(1, "alipay", "-100"),
        sample(2, "bank", "-30"),
        sample(3, "bank", "-70"),
        sample(4, "bank", "-30"),
    ];
    for (f, account) in facts.iter_mut().zip([None, Some(1), Some(2), Some(1)]) {
        f.imported = true;
        f.account = account;
    }
    facts[0].aggregate = true;
    let parts = [
        repayment(11, 1, 1, "-30"),
        repayment(12, 1, 2, "-70"),
        debit(21, 2, 1, "-30"),
        debit(31, 3, 2, "-70"),
        debit(41, 4, 1, "-30"),
    ];
    let first = mirror(1, 11, 21);
    let second = Edge {
        primary: 3,
        secondary: 1,
        ..mirror(2, 31, 12)
    };
    for edges in [vec![first.clone()], vec![second, first.clone()]] {
        let rows = graph::derive(&facts, &parts, &edges, &[]).unwrap();
        let merged = rows.iter().find(|p| p.members.contains(&1)).unwrap();
        assert_eq!(merged.members.len(), edges.len() + 1);
        assert_eq!(merged.amount.as_ref().unwrap().to_string(), "-100");
        assert_eq!(merged.economic, Some("expense"));
    }
    for extra in [
        Edge {
            secondary: 4,
            ..mirror(3, 11, 41)
        },
        Edge {
            primary: 2,
            secondary: 4,
            ..mirror(3, 21, 41)
        },
    ] {
        for edges in [[extra.clone(), first.clone()], [first.clone(), extra]] {
            assert!(graph::derive(&facts, &parts, &edges, &[]).is_err());
        }
    }
    assert!(graph::derive(&facts, &parts, std::slice::from_ref(&first), &[21]).is_err());
    facts[1].imported = false;
    assert!(graph::derive(&facts, &parts, std::slice::from_ref(&first), &[]).is_err());
    facts[1].imported = true;
    facts[1].aggregate = true;
    facts[1].account = None;
    assert!(graph::derive(&facts, &parts, &[first], &[]).is_err());
}

#[test]
fn display_source_cannot_drop_the_unmirrored_part() {
    let mut facts = [sample(1, "bank", "-30"), sample(2, "other", "-100")];
    facts[0].account = Some(1);
    facts[1].account = None;
    facts[1].aggregate = true;
    let parts = [
        debit(11, 1, 1, "-30"),
        debit(21, 2, 1, "-30"),
        debit(22, 2, 2, "-70"),
    ];
    for (source, expected_root) in [("other", 1), ("alipay", 2)] {
        facts[1].source = source.into();
        let projection = graph::derive(&facts, &parts, &[mirror(1, 11, 21)], &[])
            .unwrap()
            .remove(0);
        assert_eq!(projection.root, expected_root);
        assert_eq!(projection.amount.unwrap().to_string(), "-100");
        assert_eq!(facts[0].amount.as_ref().unwrap().to_string(), "-30");
    }
}

#[test]
fn reject_crossed_aggregates_and_duplicate_coverage() {
    let mut facts = [sample(1, "bank", "-60"), sample(2, "other", "-100")];
    for f in &mut facts {
        f.aggregate = true;
        f.account = None;
    }
    let parts = [
        debit(11, 1, 1, "-30"),
        debit(12, 1, 1, "-30"),
        debit(21, 2, 1, "-30"),
        debit(22, 2, 2, "-70"),
    ];
    for edges in [
        vec![mirror(1, 11, 21)],
        vec![mirror(1, 11, 21), mirror(2, 12, 21)],
    ] {
        assert_eq!(
            graph::derive(&facts, &parts, &edges, &[]).unwrap_err().code,
            "relation_endpoint_incompatible"
        );
    }
}

#[test]
fn part_cannot_reclassify_parent() {
    let mut facts = [sample(1, "wechat", "-30"), sample(2, "bank", "-30")];
    for f in &mut facts {
        f.account = Some(1);
    }
    let parts = [debit(11, 1, 1, "-30"), debit(21, 2, 1, "-30")];
    for (kind, subtype) in [
        ("investment_out", "not_applicable"),
        ("consumption", "credit_repayment"),
    ] {
        facts[0].record_type = kind.into();
        facts[0].subtype = subtype.into();
        assert_eq!(
            graph::derive(&facts, &parts, &[mirror(1, 11, 21)], &[])
                .unwrap_err()
                .code,
            "relation_endpoint_incompatible"
        );
    }
}

fn refund(id: i128, parent: i64, from: i64, to: i64) -> Edge {
    Edge {
        kind: "refund_offset".parse().unwrap(),
        primary: parent,
        secondary: 3,
        roles: ("expense".into(), "refund".into()),
        ..mirror(id, from, to)
    }
}

#[test]
fn refund_uses_the_complete_payment_and_cannot_cross_economic_roots() {
    let mut facts = [
        sample(1, "bank", "-30"),
        sample(2, "other", "-100"),
        sample(3, "bank", "40"),
    ];
    facts[0].account = Some(1);
    for f in &mut facts[1..] {
        f.account = None;
        f.aggregate = true;
    }
    let parts = [
        debit(11, 1, 1, "-30"),
        debit(21, 2, 1, "-30"),
        debit(22, 2, 2, "-70"),
        Part {
            record_type: "refund".into(),
            ..debit(31, 3, 1, "20")
        },
        Part {
            record_type: "refund".into(),
            ..debit(32, 3, 2, "20")
        },
    ];
    let edges = [
        mirror(1, 11, 21),
        refund(2, 1, 11, 31),
        refund(3, 2, 22, 32),
    ];
    let row = graph::derive(&facts, &parts, &edges, &[])
        .unwrap()
        .remove(0);
    assert_eq!(row.root, 1);
    assert_eq!(row.amount.unwrap().to_string(), "-60");
    assert_eq!(
        graph::derive(&facts, &parts, &edges[1..], &[])
            .unwrap_err()
            .code,
        "relation_endpoint_occupied"
    );
}

#[test]
fn return_roles_accept_ordinary_outgoing_transfers_and_legacy_returns_only() {
    use ft_core::cash::{
        graph::{propose, Part},
        projection::Kind::RefundOffset,
    };
    let side = |id, kind: &str, subtype: &str, amount: &str| Part {
        id,
        parent: id,
        account: 1,
        currency: "CNY".into(),
        amount: Amount::from_fact(amount).unwrap(),
        record_type: kind.into(),
        subtype: subtype.into(),
    };
    let back = side(2, "transfer_reversal", "not_applicable", "8");
    for (kind, subtype, ok) in [
        ("transfer_out", "ordinary_transfer", true),
        ("transfer_reversal", "not_applicable", true),
        ("transfer_out", "cross_border_remittance", false),
        ("transfer_out", "internal_account_transfer", false),
        ("consumption", "not_applicable", false),
        ("withdrawal_out", "withdraw_to_bank", false),
    ] {
        let sent = side(1, kind, subtype, "-8");
        for edge in [
            propose(RefundOffset, &sent, &back),
            propose(RefundOffset, &back, &sent),
        ] {
            assert_eq!(edge.is_ok(), ok, "{kind} {subtype}");
            if let Ok(edge) = edge {
                assert_eq!(edge.roles, ("p2p_out".into(), "p2p_in".into()));
                assert_eq!((edge.primary, edge.secondary), (1, 2));
            }
        }
    }
}

#[test]
fn explicit_internal_transfers_keep_their_balance_amount_without_external_income() {
    for (kind, amount) in [("transfer_in", "8"), ("transfer_out", "-8")] {
        let mut f = sample(1, "alipay", amount);
        f.record_type = kind.into();
        f.subtype = "internal_account_transfer".into();
        let row = build(std::slice::from_ref(&f), &[]).unwrap().remove(0);
        assert!(row.visible);
        assert_eq!(row.amount, f.amount);
        assert_eq!(row.economic, Some("internal_transfer"));
        assert!(row.relations.is_empty());
        f.subtype = "ordinary_transfer".into();
        let ordinary = build(&[f], &[]).unwrap().remove(0);
        assert_eq!(
            ordinary.economic,
            Some(if kind == "transfer_in" {
                "income"
            } else {
                "expense"
            })
        );
    }
}

#[test]
fn zero_business_is_visible_only_with_an_import_origin_and_source_evidence() {
    for (origin, with_key, visible) in [
        ("import", true, true),
        ("import", false, false),
        ("manual", true, false),
        ("manual_transfer", true, false),
    ] {
        let mut f=fact(&json!({"id":1,"source_type":"alipay","record_id":"ref-1","amount":"0",
            "currency":"CNY","record_origin":origin,"record_type":"other","record_subtype":"not_applicable",
            "occurred_at":"2026-07-08T08:00:00+08:00"})).unwrap();
        if !with_key {
            f.source_key.clear();
        }
        let row = build(&[f], &[]).unwrap().remove(0);
        assert_eq!(row.visible, visible, "{origin} {with_key}");
        assert_eq!(row.label, (!visible).then_some("balance_adjustment"));
        assert_eq!(row.hidden, (!visible).then_some("balance_adjustment"));
        if visible {
            assert_eq!(row.economic, None);
        }
    }
}
