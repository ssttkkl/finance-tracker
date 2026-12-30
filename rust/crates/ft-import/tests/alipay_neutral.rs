use ft_import::csv_source;

fn parse(line: &str) -> ft_import::ParsedRow {
    let csv = format!(
        "交易时间,交易分类,交易对方,商品说明,收/支,金额,收/付款方式,交易状态,备注,交易订单号\n2026-01-01 10:00:00,{line},id1"
    );
    csv_source::parse(&csv).unwrap().rows.remove(0)
}

#[test]
fn mybank_outflow_preserves_source_and_sign() {
    for raw in ["12.3456", "-12.3456"] {
        let row = parse(&format!(
            "其他,网商银行,转出到网商银行,不计收支,{raw},账户余额,交易成功,"
        ));
        assert_eq!(row.amount, "-12.3456");
        assert_eq!(row.record_type, "transfer_out");
        assert_eq!(row.record_subtype, "internal_account_transfer");
        let original: serde_json::Value =
            serde_json::from_str(row.original.json().unwrap()).unwrap();
        assert_eq!(original["金额"], raw);
    }
}

#[test]
fn zero_hold_is_other_for_any_merchant() {
    let row = parse("生活服务,租赁商户,租伞,不计收支,0.00,,芝麻免押下单成功,");
    assert_eq!(row.amount, "0");
    assert_eq!(row.record_type, "other");
    assert_eq!(row.record_subtype, "not_applicable");
}

#[test]
fn ambiguous_rows_stay_unclassified() {
    for line in [
        "其他,网商银行,转出到网商银行,不计收支,12,账户余额,处理中,",
        "其他,其他商户,转出到网商银行,不计收支,12,账户余额,交易成功,",
        "其他,网商银行,转出到网商银行,不计收支,0,账户余额,交易成功,",
        "交通出行,商户,预授权,不计收支,12,,芝麻免押下单成功,",
        "交通出行,商户,预授权,不计收支,0,,交易成功,",
    ] {
        let row = parse(line);
        assert!(row.record_type.is_empty());
        assert!(!row.amount.starts_with('-'));
    }
    let doc = csv_source::parse(
        "交易时间,交易分类,交易对方,备注,收/支,金额,收/付款方式,交易状态,交易订单号\n2026-01-01 10:00:00,其他,网商银行,转出到网商银行,不计收支,12,账户余额,交易成功,id1"
    ).unwrap();
    assert!(doc.rows[0].record_type.is_empty());
    assert_eq!(doc.rows[0].amount, "12");
}

#[test]
fn hold_default_respects_explicit_type_and_direction() {
    let repayment = parse("信用借还,商户,还款,不计收支,0,,芝麻免押下单成功,");
    assert_eq!(repayment.record_type, "repayment");
    let income = parse("其他,网商银行,转出到网商银行,收入,12,账户余额,交易成功,");
    assert_eq!(income.record_type, "income");
    assert_eq!(income.amount, "12");
}
