use super::*;
use serde_json::Value;

#[test]
fn existing_source_vectors() {
    let cases:Vec<Value>=serde_json::from_str(include_str!("../../../../../compose/business-domain/src/commonTest/resources/oracles/python-cash-source-effects.json")).unwrap();
    assert_eq!(cases.len(), 2208);
    let mut failed = 0;
    for (index, row) in cases.iter().enumerate() {
        let i = &row["input"];
        let values = &i["values"];
        let raw = values["source_payload"]
            .as_object()
            .cloned()
            .unwrap_or_default();
        let cells = serde_json::from_value(Value::Object(raw)).unwrap();
        let source = i["source"].as_str().unwrap();
        let original = serde_json::from_value(Value::Object(
            i["explanation"].as_object().cloned().unwrap_or_default(),
        ))
        .unwrap();
        let amount = values["amount"]
            .as_str()
            .map(|a| Amount::from_fact(a).unwrap());
        let patch = i["patch"].as_object().unwrap();
        let keep = patch.contains_key("note")
            || i["protected"]
                .as_array()
                .unwrap()
                .iter()
                .any(|k| k == "note");
        let note = if patch.contains_key("source_payload") && !keep {
            source_note(source, &cells)
        } else {
            values["note"].as_str().unwrap().into()
        };
        let explanation = if patch.contains_key("source_payload") || patch.contains_key("amount") {
            Value::Object(explain(source, &cells, amount.as_ref(), &original))
        } else if patch.contains_key("record_type") || patch.contains_key("record_subtype") {
            Value::Object(stored(&original))
        } else {
            Value::Null
        };
        if row["values"]["note"] != note || explanation != row["explanation"] {
            failed += 1;
            if failed <= 8 {
                eprintln!(
                    "{} {} note={:?} expected={:?} actual={} expected={}",
                    index, source, note, row["values"]["note"], explanation, row["explanation"]
                );
            }
        }
    }
    assert_eq!(failed, 0);
}

#[test]
fn bank_identity_comes_from_funding_scope() {
    use crate::SourceType::*;
    for (source, name) in [
        (IcbcCredit, "工商银行信用卡"),
        (IcbcDebit, "工商银行借记卡"),
        (CcbDebit, "建设银行"),
    ] {
        let owner = "6222000100001234";
        let actual = source_identity(source, Some(owner));
        assert_eq!(actual["_source_account_identifier"], owner);
        assert_eq!(actual["card_number"], "1234");
        assert_eq!(actual["source_display_name"], format!("{name}(1234)"));
        assert_eq!(actual.get("file_account_key").is_some(), source != CcbDebit);
        let unknown = source_identity(source, None);
        assert_eq!(unknown.len(), 1);
        assert_eq!(unknown["source_display_name"], name);
    }
    for platform in [Wechat, Alipay] {
        let identity = source_identity(platform, Some("6222000100001234"));
        assert_eq!(identity.len(), 1);
        assert!(!identity["platform_scope"]
            .as_str()
            .unwrap()
            .contains("6222000100001234"));
        assert_ne!(identity, source_identity(platform, Some("other")));
        assert!(source_identity(platform, None).is_empty());
    }
    let masked = source_identity(IcbcCredit, Some("622200******9876"));
    assert_eq!(masked["source_display_name"], "工商银行信用卡(9876)");
    assert_eq!(masked["_source_account_identifier"], "622200******9876");
    let invalid = source_identity(IcbcCredit, Some("尾号1234"));
    assert_eq!(invalid.len(), 1);
    assert_eq!(invalid["source_display_name"], "工商银行信用卡");
}

#[test]
fn conflicting_payment_references_are_detected_before_column_normalization() {
    for (source, cells) in [
        (
            "icbc_credit",
            serde_json::json!({"商户单号":"A","商户 单号":"B"}),
        ),
        (
            "wechat",
            serde_json::json!({"商户单号":"A","商家订单号":"B"}),
        ),
        (
            "alipay",
            serde_json::json!({"交易订单号":"A","交易单号":"B"}),
        ),
    ] {
        let fields = serde_json::from_value(cells).unwrap();
        let meta = explain(source, &fields, None, &Fields::new());
        assert_eq!(
            meta.get("payment_id_conflict"),
            Some(&Value::Bool(true)),
            "{source}"
        );
    }
}

#[test]
fn alipay_card_evidence_requires_one_valid_funding_source() {
    let amount = Amount::from_fact("-28").unwrap();
    let card = "建设银行储蓄卡(5678)";
    for (suffix, matches) in [
        ("(28元)", true),
        ("&银行立减", true),
        ("(28元)&优惠券", true),
        ("(2元)", false),
        ("(2..8元)", false),
        ("&余额", false),
        ("&未知出资", false),
        ("&证券账户(1元)", false),
        ("&中信证券(1元)", false),
        ("&代金券(1元)", true),
        ("&券", true),
        ("&未知券(1元)", false),
        ("&代金券以外出资", false),
    ] {
        let fields = serde_json::from_value(serde_json::json!({
            "交易订单号":"t", "收/付款方式":format!("{card}{suffix}")
        }))
        .unwrap();
        let m = explain("alipay", &fields, Some(&amount), &Fields::new());
        assert_eq!(
            m.get("payment_card").and_then(Value::as_str) == Some(card),
            matches,
            "{suffix}"
        );
        assert_ne!(m["payment_method"], card);
    }
}

#[test]
fn platform_evidence_distinguishes_seconds_and_merchant_aliases() {
    for (when, precise) in [
        ("2026-01-01", false),
        ("2026-01-01 12:00", false),
        ("2026-01-01 12:00:00", true),
        ("20260101120000", true),
    ] {
        let csv = format!("交易时间,交易类型,交易对方,商品,收/支,金额(元),支付方式,当前状态,交易单号,商 户 单 号\n{when},商户消费,商家,购物,支出,28,零钱,已支付,t,alias\n");
        let doc = crate::csv_source::parse(&csv).unwrap();
        let raw = initial(SourceType::Wechat, &doc.rows[0], None).unwrap();
        let m: Metadata = serde_json::from_str(raw.get()).unwrap();
        assert_eq!(
            m.get("payment_time_to_second"),
            precise.then_some(&Value::Bool(true))
        );
        assert!(!m.contains_key("merchant_order_id"));
        assert_eq!(
            m.get("payment_merchant_alias").and_then(Value::as_str),
            Some("alias")
        );
    }
}
