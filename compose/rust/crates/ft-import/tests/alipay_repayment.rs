use ft_import::csv_source;

#[test]
fn credit_repayment_uses_funding_direction_and_preserves_statement() {
    for (raw, expected) in [
        ("12345678.90123456", "-12345678.90123456"),
        ("-10.01", "-10.01"),
        ("0.00", "0"),
    ] {
        let csv = format!(
            "交易时间,交易分类,商品说明,收/支,金额,收/付款方式,交易状态,交易订单号\n\
             2026-04-03 12:00:01,信用借还,退款后还款,不计收支,{raw},余额,还款成功,ab01"
        );
        let doc = csv_source::parse(&csv).unwrap();
        let row = &doc.rows[0];
        assert_eq!(row.amount, expected);
        assert_eq!(row.record_type, "repayment");
        assert_eq!(row.record_subtype, "credit_repayment");
        let payload: serde_json::Value =
            serde_json::from_str(&row.original.json().unwrap()).unwrap();
        assert_eq!(payload["金额"], raw);
        assert_eq!(payload["收/支"], "不计收支");
        assert_eq!(payload["交易状态"], "还款成功");
        assert_eq!(payload["收/付款方式"], "余额");
    }
}

#[test]
fn repayment_sign_is_scoped_to_neutral_alipay_credit_rows() {
    let doc = csv_source::parse(
        "交易时间,交易分类,商品说明,收/支,金额,交易订单号\n\
         2026-04-03 12:00:01,信用借还,还款,收入,51,a\n\
         2026-04-03 12:00:01,其他,信用借还,不计收支,52,b\n\
         2026-04-03 12:00:01,账户存取,充值,不计收支,53,c\n\
         2026-04-03 12:00:01,投资理财,还款备用金,不计收支,54,d",
    )
    .unwrap();
    let amounts: Vec<_> = doc.rows.iter().map(|row| row.amount.as_str()).collect();
    assert_eq!(amounts, ["51", "52", "53", "54"]);
    assert_eq!(doc.rows[3].record_type, "investment_in");
    assert_ne!(doc.rows[1].record_type, "repayment");
}

#[test]
fn repayment_columns_agree_when_reading_a_saved_row() {
    for (category, direction) in [
        ("交易分类", "收/支"),
        ("分类", "收/支"),
        ("交易分类", "收支"),
        ("分类", "收支方向"),
        ("交 易分类", "收 / 付"),
    ] {
        let doc = csv_source::parse(&format!(
            "交易时间,{category},收/付款方式（支付渠道）,商品说明,{direction},金额,交易订单号\n\
             2026-04-03 12:00:01,信用借还,余额&花呗,还款,不计收支,43,a"
        ))
        .unwrap();
        let row = &doc.rows[0];
        let fields = serde_json::from_str(row.original.json().unwrap()).unwrap();
        assert!(
            ft_import::effects::neutral_credit_repayment(&fields),
            "{category} {direction}"
        );
        assert_eq!(row.amount, "-43", "{category} {direction}");
    }
}
