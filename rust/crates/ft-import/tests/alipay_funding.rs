use ft_import::{csv_source, funding, ParsedDocument, RowIssue};

fn document(methods: &[&str]) -> ParsedDocument {
    let mut csv =
        String::from("交易时间,交易分类,商品说明,收/支,金额,收/付款方式,交易状态,交易订单号\n");
    for (n, method) in methods.iter().enumerate() {
        csv.push_str(&format!(
            "2026-03-01 08:00:00,购物,商品,支出,20,\"{method}\",交易成功,test-{n}\n"
        ));
    }
    csv_source::parse(&csv).unwrap()
}

#[test]
fn only_contradictory_or_broken_single_account_rows_are_rejected() {
    let doc = document(&[
        "余额(2元)",
        "花呗¥2,0",
        "花呗¥999999999999999999999999999999999",
        "余额（¥20.0000000000000000000001）",
        "余额¥10&账户余额¥1",
        "花呗¥20",
        "余额&商家立减3元",
        "余额&账户余额",
        "花呗¥3&花呗分期(3期)¥17",
        "余额¥12&花呗¥8",
        "账户余额（¥20.00）",
        "花呗¥1.2.3",
        "余额【¥】",
    ]);
    let issues: Vec<_> = doc
        .rows
        .iter()
        .map(|r| r.issue.map(RowIssue::code))
        .collect();
    let invalid = Some("payment_amount_invalid");
    let mismatch = Some("payment_amount_mismatch");
    assert_eq!(
        issues,
        [
            mismatch, invalid, invalid, invalid, mismatch, None, None, None, None, None, None,
            invalid, invalid
        ]
    );
    let scan = funding::scan(&[doc]).unwrap();
    assert_eq!(scan.groups.iter().map(|g| g.count).sum::<usize>(), 7);
    assert!(scan.lines[..5].iter().all(|l| l.parts.is_empty()));
}

#[test]
fn single_payment_never_recovers_a_broken_amount_by_renaming_the_account() {
    let doc = document(&[
        "余额(20元)坏",
        "余额¥8¥12",
        "余额(3元)(17元)",
        "余额[20元)",
        "未识别方式(2元)",
        "花呗（20元）",
        "工商银行信用卡(1234) 20元",
        "花呗分期(3期)￥2e1",
    ]);
    assert_eq!(
        doc.rows.iter().map(|r| r.issue).collect::<Vec<_>>(),
        [
            Some(RowIssue::PaymentAmount),
            Some(RowIssue::PaymentAmount),
            Some(RowIssue::PaymentAmount),
            Some(RowIssue::PaymentAmount),
            Some(RowIssue::PaymentTotal),
            None,
            None,
            None
        ]
    );
}

#[test]
fn composite_preserves_position_and_amount_without_guessing_an_account() {
    let doc = document(&[
        "余额(2元)&未知钱包(18元)",
        "多元钱包(18元)&余额(2元)",
        "余额&未知钱包",
        "花呗¥12&余额【8元】",
        "花呗¥1,2&余额[8元]",
        "余额¥8&花呗¥6&账户余额¥6",
        "余额¥1,200.00&花呗￥8",
        "余额&红包&政府补贴",
        "多元钱包",
        "账户余额（¥2.50）&花呗分期(3期)（17.5元）",
        "余额¥1&花呗¥999999999999999999999999999999999",
        "余额¥50000000000000000000&花呗¥1&账户余额¥50000000000000000000",
    ]);
    assert!(doc.rows.iter().all(|r| r.issue.is_none()));
    let scan = funding::scan(&[doc]).unwrap();
    assert_eq!(
        scan.groups
            .iter()
            .map(|g| g.name.as_str())
            .collect::<Vec<_>>(),
        ["支付宝余额", "花呗"]
    );
    let amounts = |i: usize| {
        scan.lines[i]
            .parts
            .iter()
            .map(|p| p.amount.as_deref())
            .collect::<Vec<_>>()
    };
    assert_eq!(amounts(0), [Some("2"), Some("18")]);
    assert_eq!(amounts(1), [Some("18"), Some("2")]);
    assert_eq!(amounts(2), [None, None]);
    assert_eq!(amounts(3), [Some("12"), Some("8")]);
    assert_eq!(amounts(4), [None, Some("8")]);
    assert_eq!(amounts(5), [Some("14"), Some("6")]);
    assert_eq!(amounts(6), [Some("1200"), Some("8")]);
    assert_eq!(amounts(7), [None]);
    assert_eq!(amounts(8), [None]);
    assert_eq!(amounts(9), [Some("2.5"), Some("17.5")]);
    assert_eq!(amounts(10), [Some("1"), None]);
    assert_eq!(amounts(11), [None, Some("1")]);
}
#[test]
fn a_partial_amount_for_the_same_account_cannot_exceed_the_total() {
    let doc = document(&[
        "余额(25元)&账户余额",
        "账户余额&余额(25元)",
        "余额(12元)&账户余额&余额(10元)",
        "余额(2元)&账户余额",
        "余额&余额(20元)",
        "余额&余额&账户余额",
        "花呗1，20元",
        "花呗1a20元",
        "余额 2 0元",
    ]);
    use RowIssue::{PaymentAmount as invalid, PaymentTotal as mismatch};
    assert_eq!(
        doc.rows.iter().map(|r| r.issue).collect::<Vec<_>>(),
        [
            Some(mismatch),
            Some(mismatch),
            Some(mismatch),
            None,
            None,
            None,
            Some(invalid),
            Some(invalid),
            Some(invalid)
        ]
    );
}

#[test]
fn a_broken_amount_cannot_become_part_of_the_account_name() {
    for raw in [
        "花呗（十二元）",
        "花呗(2十元)",
        "花呗（2十元 ）",
        "花呗１20元",
        "花呗e20元",
        "花呗1二20元",
        "花呗xx20元",
    ] {
        assert_eq!(
            document(&[raw]).rows[0].issue,
            Some(RowIssue::PaymentAmount),
            "{raw}"
        );
    }
}

#[test]
fn card_names_and_four_digit_tails_are_not_amounts() {
    let doc = document(&[
        "中国银行美元信用卡(1234)",
        "中国银行美元信用卡(1234) 20元",
        "中国银行美元信用卡(1234)¥20",
        "中国银行美元信用卡(1234)(20元)",
        "工商银行信用卡尾号1234 20元",
        "工商银行信用卡1234 12元&花呗8元",
        "工商银行信用卡(1234)12元&花呗8元",
        "工商银行信用卡分期(1234) 3期 12元&花呗8元",
        "工商银行信用卡分期(1234) 3期12元&花呗8元",
        "工商银行信用卡(1234)(12元)分期3期&花呗(¥8)分期",
    ]);
    assert!(doc.rows.iter().all(|r| r.issue.is_none()));
    let scan = funding::scan(&[doc]).unwrap();
    assert_eq!(
        scan.groups
            .iter()
            .map(|g| (g.name.as_str(), g.count))
            .collect::<Vec<_>>(),
        [
            ("中国银行美元信用卡(1234)", 4),
            ("工商银行信用卡(1234)", 6),
            ("花呗", 5)
        ]
    );
    for line in &scan.lines[5..] {
        assert_eq!(line.parts[0].amount.as_deref(), Some("12"));
        assert_eq!(line.parts[1].amount.as_deref(), Some("8"));
    }
}
