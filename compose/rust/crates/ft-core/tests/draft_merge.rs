use ft_core::{
    cash::{
        draft_merge::{match_components, Funds, Record},
        Amount,
    },
    LedgerTime,
};
use std::collections::BTreeMap;

fn funds(account: i64, value: &str) -> Funds {
    Funds {
        account: Some(account),
        amount: Some(Amount::from_fact(value).unwrap()),
        currency: Some("CNY".into()),
    }
}

fn record(parts: impl IntoIterator<Item = (i64, Funds)>) -> Record {
    Record {
        funds: Funds {
            account: None,
            ..funds(1, "-100")
        },
        occurred: Some(LedgerTime::parse_stored_text("2026-01-01T00:00:00+08:00").unwrap()),
        aggregate: true,
        components: BTreeMap::from_iter(parts),
    }
}

fn conflict(left: &Record, right: &Record) {
    let failure = match_components(left, right).unwrap_err();
    assert_eq!(
        (failure.status, failure.code),
        (422, "fixed_field_conflict")
    );
}

#[test]
fn parent_facts_compare_exact_values_and_instants() {
    let mut source = record([]);
    let mut target = record([]);
    target.occurred = Some(LedgerTime::parse_stored_text("2025-12-31T16:00:00Z").unwrap());
    source.funds = funds(3, "-100.000");
    target.funds = funds(3, "-100.0");
    assert!(match_components(&source, &target).unwrap().is_empty());
    target.funds = funds(3, "-100.000000000000000001");
    conflict(&source, &target);
    target.funds = funds(4, "-100");
    conflict(&source, &target);
    target.funds = Funds {
        currency: Some("USD".into()),
        ..funds(3, "-100")
    };
    conflict(&source, &target);
    target.funds = Funds::default();
    assert!(match_components(&source, &target).unwrap().is_empty());
    target.occurred = Some(LedgerTime::from_micros(source.occurred.unwrap().micros() + 1).unwrap());
    conflict(&source, &target);
}

#[test]
fn unique_accounts_resolve_equal_amounts_regardless_of_order() {
    let source = record([(1, funds(3, "-50.00")), (2, funds(4, "-50"))]);
    let mut target = record([(91, funds(4, "-50")), (92, funds(3, "-50"))]);
    assert_eq!(
        match_components(&source, &target).unwrap(),
        BTreeMap::from([(1, 92), (2, 91)])
    );
    target
        .components
        .insert(92, funds(3, "-50.000000000000000001"));
    conflict(&source, &target);
    target.components.insert(92, funds(3, "-50"));
    target.aggregate = false;
    conflict(&source, &target);
}

#[test]
fn insufficient_evidence_never_selects_a_first_match() {
    let full = record([(1, funds(3, "-50")), (2, funds(4, "-50"))]);
    let duplicates = record([(91, funds(3, "-50")), (92, funds(3, "-50"))]);
    assert!(match_components(&duplicates, &full).unwrap().is_empty());
    let one = record([(21, funds(3, "-50"))]);
    assert!(match_components(&one, &duplicates).unwrap().is_empty());
    let partial = record([
        (91, funds(3, "-50")),
        (
            92,
            Funds {
                account: None,
                ..funds(3, "-50")
            },
        ),
    ]);
    assert!(match_components(&one, &partial).unwrap().is_empty());
    let placeholder = record([(
        31,
        Funds {
            account: None,
            ..funds(3, "-100")
        },
    )]);
    assert!(match_components(&placeholder, &full).unwrap().is_empty());
    let contradictory = record([(
        31,
        Funds {
            account: None,
            ..funds(3, "-60")
        },
    )]);
    conflict(&contradictory, &full);
}

#[test]
fn large_partial_splits_do_not_guess_component_ids() {
    let left = record((1..=10000).map(|i| {
        (
            i,
            Funds {
                amount: None,
                ..funds(i, "-0.01")
            },
        )
    }));
    let right = record((1..=10000).map(|i| (i + 20000, funds(10001 - i, "-0.01"))));
    assert!(match_components(&left, &right).unwrap().is_empty());
    let mut missing = right;
    missing.components.remove(&20001);
    conflict(&left, &missing);
}

#[test]
fn all_missing_field_combinations_agree_with_direct_comparison() {
    fn sample(mask: u8, different: bool) -> Funds {
        let mut part = if different {
            funds(2, "-25")
        } else {
            funds(1, "-50")
        };
        if different {
            part.currency = Some("USD".into());
        }
        if mask & 1 == 0 {
            part.account = None;
        }
        if mask & 2 == 0 {
            part.amount = None;
        }
        if mask & 4 == 0 {
            part.currency = None;
        }
        part
    }
    for left in 0..8 {
        for right in 0..8 {
            for different in [false, true] {
                let lhs = sample(left, false);
                let rhs = sample(right, different);
                let compatible = (lhs.account.is_none()
                    || rhs.account.is_none()
                    || lhs.account == rhs.account)
                    && (lhs.amount.is_none() || rhs.amount.is_none() || lhs.amount == rhs.amount)
                    && (lhs.currency.is_none()
                        || rhs.currency.is_none()
                        || lhs.currency == rhs.currency);
                let result = match_components(&record([(1, lhs)]), &record([(2, rhs)]));
                if compatible {
                    let mapping = result.unwrap();
                    assert_eq!(mapping.contains_key(&1), left == 7 && right == 7);
                } else {
                    assert_eq!(result.unwrap_err().code, "fixed_field_conflict");
                }
            }
        }
    }
}

#[test]
fn malformed_stored_currencies_cannot_prove_a_match() {
    for code in ["", "cny", "US", "123", "USD "] {
        let part = Funds {
            currency: Some(code.into()),
            ..funds(3, "-100")
        };
        let mut left = record([(1, part.clone())]);
        let right = record([(2, part.clone())]);
        conflict(&left, &right);
        left.funds = part;
        left.components.clear();
        conflict(&left, &record([]));
    }
}

#[test]
fn invalid_account_or_component_id_is_not_an_unknown_value() {
    let target = record([(2, funds(3, "-100"))]);
    conflict(&record([(0, funds(3, "-100"))]), &target);
    conflict(
        &record([(1, funds(0, "-100"))]),
        &record([(2, funds(0, "-100"))]),
    );
}
