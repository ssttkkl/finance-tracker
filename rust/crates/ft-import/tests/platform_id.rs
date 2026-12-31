use ft_import::{csv_source, xlsx_source};
use rust_xlsxwriter::Workbook;

fn sheet(cells: &[&str]) -> Vec<u8> {
    let mut book = Workbook::new();
    let sheet = book.add_worksheet();
    for (row, line) in cells.iter().enumerate() {
        for (col, value) in line.split(',').enumerate() {
            sheet.write_string(row as u32, col as u16, value).unwrap();
        }
    }
    book.save_to_buffer().unwrap()
}

const ALIPAY: &str = "交易时间,交易分类,商品说明,金额,交易订单号,商家订单号";
const WECHAT: &str = "交易时间,交易类型,商品,金额(元),交易单号,商户单号";
const VALID: &str = "2025-04-03 00:01:02,消费,咖啡,20,P1,M1";

#[test]
fn compact_date_error_is_reported_in_processing() {
    for stamp in [
        "20230229",
        "20230229150201",
        "20240229120060",
        "00000101000000",
        "00010101000000",
    ] {
        let invalid = format!("{stamp},消费,午饭,33,P2,M2");
        for doc in [
            csv_source::parse(&[ALIPAY, VALID, &invalid].join("\n")).unwrap(),
            xlsx_source::parse_xlsx(&sheet(&[ALIPAY, VALID, &invalid])).unwrap(),
        ] {
            assert_eq!(doc.rows.len(), 2);
            assert_eq!(doc.rows[1].skip_reason(), Some("import_row_time_invalid"));
            let time = &doc.rows[1].occurred_at;
            assert!(ft_core::LedgerTime::local_wall_clock_to_utc(time).is_none());
        }
    }
}

#[test]
fn merchant_or_similarly_named_column_cannot_supply_platform_identity() {
    for (header, key) in [(ALIPAY, "交易订单号"), (WECHAT, "交易单号")] {
        for wrong in ["原始编号", "其他交易单号", "交易订单号说明"] {
            let invalid = header.replace(key, wrong);
            assert!(
                csv_source::parse(&format!("{invalid}\n{VALID}")).is_err(),
                "{invalid}"
            );
            assert!(
                xlsx_source::parse_xlsx(&sheet(&[&invalid, VALID])).is_err(),
                "{invalid}"
            );
        }
    }
}

#[test]
fn invalid_second_id_only_skips_that_row() {
    for header in [ALIPAY, WECHAT] {
        let header = &format!("{header},收/支");
        let valid = &format!("{VALID},支出");
        for id in [
            "",
            "  ",
            " / ",
            "-",
            "--",
            "\u{1c}--\u{1f}",
            &"界".repeat(513),
        ] {
            for row in [
                valid.replace("P1", id),
                valid.replace("P1", id).replace(",20,", ",unknown,"),
            ] {
                let text = format!("{header}\n{valid}\n{row}");
                for doc in [
                    csv_source::parse(&text).unwrap(),
                    xlsx_source::parse_xlsx(&sheet(&[header, valid, &row])).unwrap(),
                ] {
                    assert_eq!(doc.rows[0].skip_reason(), None);
                    assert_eq!(doc.rows[1].skip_reason(), Some("provider_id_invalid"));
                }
            }
        }
    }
}

#[test]
fn exact_platform_column_preserves_original_text_and_unicode_limit() {
    for (header, key) in [(ALIPAY, "交易订单号"), (WECHAT, "交易单号")] {
        let value = "单".repeat(512);
        let header = header.replace(key, &format!("旧{key},{key}"));
        let row = VALID.replace("P1", &format!("other, {value} "));
        let parsed = csv_source::parse(&format!("{header}\n\n{row}")).unwrap();
        assert_eq!(parsed.rows[0].provider_id, value);
        assert!(parsed.rows[0]
            .original
            .json()
            .unwrap()
            .contains(&format!(" {value} ")));
        let parsed = xlsx_source::parse_xlsx(&sheet(&[&header, "", &row])).unwrap();
        assert_eq!(parsed.rows[0].provider_id, value);
    }
}

#[test]
fn another_platforms_order_column_cannot_switch_the_source() {
    for (header, order, wrong) in [
        (WECHAT, "交易单号", "交易订单号"),
        (ALIPAY, "交易订单号", "交易单号"),
    ] {
        for (h, row) in [
            (header.replace(order, wrong), VALID.to_owned()),
            (
                header.replace(order, &format!("{order},{wrong}")),
                VALID.replace("P1", ",other"),
            ),
        ] {
            assert!(csv_source::parse(&format!("{h}\n{row}")).is_err(), "{h}");
            assert!(xlsx_source::parse_xlsx(&sheet(&[&h, &row])).is_err(), "{h}");
        }
    }
}

#[test]
fn unpaid_order_must_still_provide_valid_platform_id() {
    let header = format!("{ALIPAY},交易状态,收/支");
    let row = format!("{},交易关闭,不计收支", VALID.replace("P1", "-"));
    for doc in [
        csv_source::parse(&format!("{header}\n{row}")).unwrap(),
        xlsx_source::parse_xlsx(&sheet(&[&header, &row])).unwrap(),
    ] {
        assert_eq!(doc.rows[0].skip_reason(), Some("provider_id_invalid"));
    }
}

#[test]
fn invalid_rows_never_supply_accounts_or_replace_valid_rows() {
    let lines = [
        "入账日期,交易卡号,收支,交易币种,交易金额,入账金额,入账币种",
        "20250101,0000000000000101,,人民币,70.07,10.01,USD",
        "20250101,0000000000000101,贷,人民币,70.07,-10.01,USD",
        "20250101,0000000000000101,借贷,人民币,70.07,10.01,USD",
        "20250101,0000000000000101,借,人民币,70.07,?,USD",
        "20250101,0000000000000102,借,人民币,70.07,10.01,USD",
    ];
    let extra = csv_source::parse(&format!("{}\n{},多余", lines[0], lines[5])).unwrap();
    assert_eq!(extra.rows[0].skip_reason(), Some("row_invalid"));
    for doc in [
        csv_source::parse(&lines.join("\n")).unwrap(),
        xlsx_source::parse_xlsx(&sheet(&lines)).unwrap(),
    ] {
        let reasons: Vec<_> = doc.rows.iter().map(|r| r.skip_reason()).collect();
        assert_eq!(
            reasons,
            [
                Some("direction_unrecognized"),
                Some("direction_conflict"),
                Some("direction_unrecognized"),
                Some("amount_invalid"),
                None
            ]
        );
        let scan = ft_import::funding::scan(&[doc]).unwrap();
        assert_eq!(scan.groups.len(), 1);
        assert_eq!(scan.lines.iter().filter(|l| !l.parts.is_empty()).count(), 1);
    }
}

#[test]
fn invalid_cells_are_not_repaired_into_other_transactions() {
    for header in [WECHAT, ALIPAY] {
        let mut rows = vec![format!("{header},收/支"), format!("{VALID},支出")];
        for (from, to) in [
            ("00:01:02", "xx:30:00"),
            ("00:01:02", "10:30:00:99"),
            ("00:01:02", "10:30:00x"),
            (",20,", ",1$2,"),
            (",20,", ",1 2,"),
            ("支出", "未知"),
            ("支出", "借贷"),
            ("支出", ""),
        ] {
            rows.push(rows[1].replace(from, to));
        }
        let doc = csv_source::parse(&rows.join("\n")).unwrap();
        assert!(doc.rows[0].issue.is_none());
        assert!(doc.rows[1..].iter().all(|r| r.issue.is_some()));
    }
    assert_eq!(ft_import::parse_amount("1,2"), None);
}

#[test]
fn pdf_print_time_is_not_an_invalid_row() {
    let text = "中国工商银行交易卡号交易场所\
        2025-01-0110:00:010000000000000101借人民币70.07美元10.01-10.01消费测试甲\
        打印时间：2025-01-0412:00:00";
    let doc = ft_import::pdf_source::parse_pages(std::iter::once(Ok(text.into()))).unwrap();
    assert_eq!(doc.rows.len(), 1);
}

#[test]
fn no_channel_or_multiple_channels_never_select_the_first_parser() {
    for header in [
        "无来源",
        &format!("{ALIPAY},交易单号"),
        &format!("{WECHAT},序号,交易日期,交易金额,账户余额,对方账号与户名"),
    ] {
        for result in [
            csv_source::parse(header),
            xlsx_source::parse_xlsx(&sheet(&[header])),
        ] {
            assert_eq!(result.unwrap_err().code, "import_channel_unrecognized");
        }
    }
    let mut book = Workbook::new();
    for header in [WECHAT, ALIPAY] {
        let tab = book.add_worksheet();
        for (col, field) in header.split(',').enumerate() {
            tab.write_string(0, col as u16, field).unwrap();
        }
    }
    assert_eq!(
        xlsx_source::parse_xlsx(&book.save_to_buffer().unwrap())
            .unwrap_err()
            .code,
        "import_channel_unrecognized"
    );
}

#[test]
fn a_header_in_the_body_is_not_a_format_signature() {
    let mut rows = vec!["说明"; 1024];
    rows.extend([WECHAT, VALID]);
    for result in [
        csv_source::parse(&rows.join("\n")),
        xlsx_source::parse_xlsx(&sheet(&rows)),
    ] {
        assert_eq!(result.unwrap_err().code, "import_channel_unrecognized");
    }
}

#[test]
fn encoding_and_channel_are_properties_of_the_statement() {
    let csv = "交易时间,金额,交易单号,商品\n2026-01-01 01:02:03,28,T1,雪\n";
    let bytes = encoding_rs::GB18030.encode(csv).0;
    assert_eq!(csv_source::parse_bytes(&bytes).unwrap().rows[0].note, "雪");
    let preamble = format!("交易单号\n{csv}");
    assert_eq!(csv_source::parse(&preamble).unwrap().rows[0].note, "雪");
}

#[test]
fn columns_keep_their_positions_when_the_header_is_indented() {
    let mut book = Workbook::new();
    let sheet = book.add_worksheet();
    sheet.write_row(3, 2, WECHAT.split(',')).unwrap();
    sheet.write_row(4, 2, VALID.split(',')).unwrap();
    sheet.write_string(5, 2, "2025-04-03 00:01:02").unwrap();
    sheet.write_string(5, 5, "22").unwrap();
    sheet.write_string(5, 6, "P2").unwrap();
    sheet.write_string(6, 0, "不属于表头").unwrap();
    sheet.write_row(6, 2, VALID.split(',')).unwrap();
    let doc = xlsx_source::parse_xlsx(&book.save_to_buffer().unwrap()).unwrap();
    assert_eq!(doc.rows[0].provider_id, "P1");
    assert_eq!(doc.rows[1].provider_id, "P2");
    assert_eq!(doc.rows[2].skip_reason(), Some("row_invalid"));
}

#[test]
fn wechat_withdrawal_uses_wallet_and_keeps_the_destination_in_the_original() {
    let lines = [
        "交易时间,交易类型,交易对方,商品,收/支,金额(元),支付方式,当前状态,交易单号,商户单号",
        "2026-02-01 10:00:00,零钱提现,银行,提现,/,8,建设银行储蓄卡(1234),提现已到账,W1,M1",
        "2026-02-01 10:00:01,零钱提现,银行,提现,支出,7,工商银行(5678),提现成功,W2,M2",
        "2026-02-01 10:00:02,商户消费,商户,零钱提现,支出,6,零钱,支付成功,W3,M3",
        "2026-02-01 10:00:03,零钱提现,银行,提现,收入,5,工商银行(5678),提现成功,W4,M4",
    ];
    for doc in [
        csv_source::parse(&lines.join("\n")).unwrap(),
        xlsx_source::parse_xlsx(&sheet(&lines)).unwrap(),
    ] {
        assert_eq!(doc.rows.len(), 4);
        for (r, amount, bank, tail) in [
            (&doc.rows[0], "-8", "建设银行储蓄卡(1234)", "1234"),
            (&doc.rows[1], "-7", "工商银行(5678)", "5678"),
        ] {
            assert_eq!(r.counterparty_account, tail);
            assert_eq!(r.counterparty_account_attrs, ["tail"]);
            assert_eq!(r.amount, amount);
            assert_eq!(r.record_type, "withdrawal_out");
            assert_eq!(r.record_subtype, "withdraw_to_bank");
            assert!(r.original.json().unwrap().contains(bank));
            let value =
                ft_import::effects::initial(ft_import::SourceType::Wechat, r, None).unwrap();
            let info: serde_json::Value = serde_json::from_str(value.get()).unwrap();
            assert_eq!(info["payment_method"], "零钱");
        }
        assert_eq!(doc.rows[2].record_type, "consumption");
        assert!(doc.rows[2..]
            .iter()
            .all(|row| row.counterparty_account.is_empty()));
        assert_eq!(
            doc.rows[3].issue,
            Some(ft_import::RowIssue::DirectionConflict)
        );
        let scan = ft_import::funding::scan(&[doc]).unwrap();
        assert_eq!(scan.groups.len(), 1);
        assert_eq!(scan.groups[0].name, "微信零钱");
        assert_eq!(scan.groups[0].count, 3);
    }
}

#[test]
fn withdrawal_tail_requires_a_single_bank_and_four_unbroken_digits() {
    let header = "交易时间,交易类型,交易对方,商品,收/支,金额(元),交易单号,收/付款方式";
    for (method, expected) in [
        ("云闪付-中国工商银行 储蓄卡（尾号 0012）", "0012"),
        ("建行借记卡尾号 0112", "0112"),
        ("招商银行1234", "1234"),
        ("工行(12 34)", ""),
        ("工行(123)", ""),
        ("工行(1234", ""),
        ("工行(1234)和建行(5678)", ""),
        ("工商银行或建设银行(1234)", ""),
        ("建行信用卡和工行储蓄卡(1234)", ""),
        ("建设银行储蓄卡和工商银行(1234)", ""),
        ("工行和建行(1234)", ""),
        ("云闪付-云闪付-中行(1234)", ""),
        ("银行卡(1234)", ""),
        ("余额(1234)", ""),
        ("其他账户尾号1234", ""),
        ("工商银行(123456)", ""),
        ("工商银行****1234", ""),
        ("中国银行积分卡(1234)", ""),
        ("/", ""),
        ("", ""),
    ] {
        let row =
            format!("2026-02-01 10:00:00,零钱提现,建行(3333),工行(4567),支出,6,WX-OUT,{method}");
        let doc = csv_source::parse(&format!("{header}\n{row}")).unwrap();
        let r = &doc.rows[0];
        assert_eq!(r.counterparty_account, expected, "{method}");
        assert_eq!(
            r.counterparty_account_attrs.len(),
            usize::from(!expected.is_empty())
        );
        assert_eq!(r.record_type, "withdrawal_out");
        assert_eq!(
            ft_import::funding::scan(&[doc]).unwrap().groups[0].name,
            "微信零钱"
        );
    }
}

#[test]
fn absent_destination_cell_is_distinct_from_explicit_blank() {
    let raw = "交易时间,交易类型,收/支,金额(元),交易单号,支付方式\n2026-02-01 10:00:01,零钱提现,支出,7,WX1\n2026-02-01 10:00:02,零钱提现,支出,7,WX2,\n";
    let doc = csv_source::parse(raw).unwrap();
    assert!(!doc.rows[0].original.json().unwrap().contains("支付方式"));
    assert!(doc.rows[1]
        .original
        .json()
        .unwrap()
        .contains(r#""支付方式":"""#));
    let scan = ft_import::funding::scan(&[doc]).unwrap();
    assert_eq!(scan.groups.len(), 1);
    assert_eq!(scan.groups[0].count, 2);
}

#[test]
fn sparse_worksheet_distinguishes_missing_destination_from_a_blank_value() {
    let lines = [
        "交易时间,交易类型,收/支,金额(元),支付方式,交易单号",
        "2026-02-01 10:00:01,零钱提现,支出,7,,WX1",
        "2026-02-01 10:00:02,零钱提现,支出,7, ,WX2",
    ];
    let doc = xlsx_source::parse_xlsx(&sheet(&lines)).unwrap();
    assert!(!doc.rows[0].original.json().unwrap().contains("支付方式"));
    assert!(doc.rows[1]
        .original
        .json()
        .unwrap()
        .contains(r#""支付方式":" ""#));
    assert_eq!(doc.rows[0].provider_id, "WX1");
}

#[test]
fn credit_card_place_keeps_its_numeric_prefix_in_the_cli() {
    let text = "中国工商银行交易卡号交易场所\
        2025-01-0110:00:010000000000000101借人民币70.07美元10.01-10.01消费3/12测试商户";
    let doc = ft_import::pdf_source::parse_pages(std::iter::once(Ok(text.into()))).unwrap();
    let row = &doc.rows[0];
    assert_eq!(row.counterparty, "3/12测试商户");
    assert_eq!(
        ft_import::tabular::cli_counterparty("icbc_credit", &row.counterparty, &row.original)
            .unwrap(),
        row.counterparty
    );
}

#[test]
fn bank_names_with_digits_and_slashes_are_not_account_fields() {
    let check = |column: &str, value: &str, expected: &str| {
        let csv = format!("入账日期,交易卡号,收支,入账币种,入账金额,账户余额,摘要,交易流水号,{column}\n2026-02-01 10:00:01,6222020012345678,借,人民币,7,800,消费,B1,{value}");
        let doc = csv_source::parse(&csv).unwrap();
        let row = &doc.rows[0];
        assert_eq!(
            ft_import::tabular::cli_counterparty("icbc_credit", &row.counterparty, &row.original)
                .unwrap(),
            expected
        );
    };
    for name in [
        "第1门店/东店",
        "第1门店/2",
        "茶社/门店42",
        "XX/东店",
        "X1/东店",
        "X1",
    ] {
        check("对方户名", name, name);
    }
    for value in [
        "1234567890123456/门店",
        "62****1290/门店",
        "62 23 0012/门店",
        "'1234567890123456/门店",
        "1234567890123456／门店",
        "６２２２０３００１２３４５６７８／门店",
        "62XXXXXX3377/门店",
        "xxxx0001/门店",
    ] {
        check("对方账号与户名", value, "门店");
    }
}

#[test]
fn missing_primary_account_uses_only_the_alias_present_in_the_row() {
    for (header, prefix, fallback) in [
        ("交易时间,交易类型,收/支,金额(元),交易单号,收/付款方式,支付方式",
         "2026-02-01 10:00:01,零钱提现,支出,7,WX1", "建行(0123)"),
        ("入账日期,交易卡号,收支,入账币种,入账金额,账户余额,摘要,交易流水号,对方账号与户名,对方账号",
         "2026-02-01 10:00:01,6222020012345678,借,人民币,7,800,消费,B1", "0123/收款人"),
    ] {
        let missing = format!("{prefix},{fallback}");
        let blank = format!("{missing}, ");
        let lines = [header, &missing, &blank];
        for document in [csv_source::parse(&lines.join("\n")).unwrap(), xlsx_source::parse_xlsx(&sheet(&lines)).unwrap()] {
            assert_eq!(document.rows[0].counterparty_account, "0123");
            assert!(document.rows[1].counterparty_account.is_empty());
        }
    }
}

#[test]
fn only_classified_withdrawals_supply_card_evidence() {
    let doc = csv_source::parse("交易时间,交易类型,收/支,金额(元),支付方式,当前状态,交易单号\n2026-02-01 10:00:01,零钱提现,支出,7,工行(1234),已退款,WX1").unwrap();
    assert_eq!(doc.rows[0].record_type, "refund");
    assert!(doc.rows[0].counterparty_account.is_empty());
}

#[test]
fn similar_column_names_cannot_supply_business_evidence() {
    let lines = [
        "交易时间,交易类型备注,交易 类型,商品,收/支,退款金额,金额(元),支付方式,当前状态,交易单号",
        "2026-02-01 10:00:00,零钱提现,商户消费,商品,支出,6,8,建设银行储蓄卡(1234),支付成功,W1",
        "2026-02-01 10:00:01,商户消费,零钱提现,提现,/,2,7,建设银行储蓄卡(1234),提现成功,W2",
    ];
    for doc in [
        csv_source::parse(&lines.join("\n")).unwrap(),
        xlsx_source::parse_xlsx(&sheet(&lines)).unwrap(),
    ] {
        let rows = &doc.rows;
        assert_eq!(rows[0].record_type, "consumption");
        assert_eq!(rows[0].amount, "-8");
        assert_eq!(rows[1].record_type, "withdrawal_out");
        assert_eq!(rows[1].amount, "-7");
        let metadata =
            ft_import::effects::initial(ft_import::SourceType::Wechat, &rows[1], None).unwrap();
        let info: serde_json::Value = serde_json::from_str(metadata.get()).unwrap();
        assert_eq!(info["payment_method"], "零钱");
        assert_eq!(ft_import::funding::scan(&[doc]).unwrap().groups.len(), 2);
    }
}

#[test]
fn missing_and_ambiguous_columns_do_not_pick_a_guessed_amount() {
    for header in ["退款金额", "金额(元),金 额(元)", "金额,金额（元）"] {
        let csv = format!(
            "交易时间,交易类型,收/支,交易单号,{header}\n2026-02-01 10:00:00,商户消费,支出,W1,9"
        );
        assert!(csv_source::parse(&csv).is_err(), "{header}");
    }
}

#[test]
fn bank_summary_ignores_account_type_and_free_text() {
    let lines = [
        "序号,账户类型,摘要,币别,交易日期,交易金额,账户余额,对方账号与户名,分类,商品,备注",
        "1,充值,代理收款,人民币,20260101,-8,20,123/茶馆,消费,缴费,网转",
    ];
    for doc in [
        csv_source::parse(&lines.join("\n")).unwrap(),
        xlsx_source::parse_xlsx(&sheet(&lines)).unwrap(),
    ] {
        assert_eq!(doc.rows[0].record_type, "");
        assert_eq!(doc.rows[0].note, "缴费");
    }
}

#[test]
fn payment_method_alias_keeps_the_account_and_the_explanation() {
    for name in [
        "支付方式",
        "收/付款方式",
        "收/付款方式(支付渠道)",
        "收/付款方式（支付渠道）",
    ] {
        let doc = csv_source::parse(&format!(
            "交易时间,交易分类,商品说明,收/支,金额,{name},交易状态,交易订单号\n2026-02-01 10:00:00,餐饮,茶,支出,8,建设银行储蓄卡(1234),交易成功,A1"
        )).unwrap();
        let row = &doc.rows[0];
        assert_eq!(row.payment_method, "建设银行储蓄卡(1234)", "{name}");
        let metadata =
            ft_import::effects::initial(ft_import::SourceType::Alipay, row, None).unwrap();
        let info: serde_json::Value = serde_json::from_str(metadata.get()).unwrap();
        assert_eq!(info["payment_method"], row.payment_method);
        let accounts = ft_import::funding::scan(&[doc]).unwrap();
        assert_eq!(accounts.groups[0].name, "建设银行储蓄卡(1234)");
    }
}

#[test]
fn bank_classification_does_not_change_legacy_identity_when_product_is_present() {
    let doc = csv_source::parse(
        "卡号：0000000000000101\n序号,摘要,币别,交易日期,交易金额,账户余额,对方账号与户名,商品\n1,消费,人民币,20260101,-8,20,123/茶馆,咖啡"
    ).unwrap();
    let current = &doc.rows[0];
    let mut previous = current.clone();
    previous.note = "咖啡".to_owned();
    let key = |r| ft_import::identity::derive("ccb_debit:test-scope", r);
    assert_eq!(key(current), key(&previous));
    assert_eq!(current.record_type, "consumption");
}

#[test]
fn wechat_refund_status_does_not_turn_the_original_expense_into_a_return() {
    let lines = [
        "交易时间,交易类型,商品,收/支,金额(元),支付方式,当前状态,交易单号",
        "2026-02-01 10:00:00,商户消费,茶,支出,28,零钱,已全额退款,E1",
        "2026-02-01 10:00:01,商户消费,茶,支出,28,零钱,已退款(¥8.00),E2",
        "2026-02-01 10:00:02,商户-退款,茶,收入,8,零钱,已退款(¥8.00),R2",
        "2026-02-01 10:00:03,微信红包（单发）,红包,支出,5,零钱,已全额退款,E3",
        "2026-02-01 10:00:04,微信红包-退款,退回,收入,5,零钱,已全额退款,R3",
        "2026-02-01 10:00:05,转账,朋友,支出,6,零钱,对方已退还,E4",
        "2026-02-01 10:00:06,转账退回,退回,收入,6,零钱,已退回,R4",
        "2026-02-01 10:00:07,退款,退货,支出,7,零钱,退款处理中,X5",
        "2026-02-01 10:00:08,商户消费,茶,支出,0,零钱,已全额退款,E6",
    ];
    for doc in [
        csv_source::parse(&lines.join("\n")).unwrap(),
        xlsx_source::parse_xlsx(&sheet(&lines)).unwrap(),
    ] {
        let expected = [
            ("consumption", "-28"),
            ("consumption", "-28"),
            ("refund", "8"),
            ("transfer_out", "-5"),
            ("transfer_reversal", "5"),
            ("transfer_out", "-6"),
            ("transfer_reversal", "6"),
            ("refund", "-7"),
            ("consumption", "0"),
        ];
        assert_eq!(doc.rows.len(), expected.len());
        for (r, (kind, amount)) in doc.rows.iter().zip(expected) {
            assert_eq!(
                (r.record_type.as_str(), r.amount.as_str()),
                (kind, amount),
                "{}",
                r.provider_id
            );
            let metadata =
                ft_import::effects::initial(ft_import::SourceType::Wechat, r, None).unwrap();
            let info: serde_json::Value = serde_json::from_str(metadata.get()).unwrap();
            assert_eq!(info["platform_status"], r.status);
            if matches!(kind, "consumption" | "transfer_out") {
                assert!(info.get("_refund_signal").is_none());
            }
        }
    }
}

#[test]
fn wechat_short_income_markers_and_other_refunded_purchases_keep_their_direction() {
    for (kind, direction, status, expected, amount) in [
        ("红包", "收", "已收款", "income", "8"),
        ("微信红包", "收", "已收款", "transfer_in", "8"),
        ("转账", "贷", "已收款", "transfer_in", "8"),
        ("微信红包", "转入", "已收款", "transfer_in", "8"),
        ("购物", "支出", "已全额退款", "consumption", "-8"),
        ("充值缴费", "支出", "已退款(¥8.00)", "consumption", "-8"),
        ("充值", "支出", "已退款(¥8.00)", "consumption", "-8"),
        ("零钱充值", "支出", "已全额退款", "consumption", "-8"),
        (
            "QQ红包-退款",
            "收入",
            "已退款(¥8.00)",
            "transfer_reversal",
            "8",
        ),
        ("QQ红包", "支出", "已全额退款", "transfer_out", "-8"),
    ] {
        let doc=csv_source::parse(&format!(
            "交易时间,交易类型,商品,收/支,金额(元),支付方式,当前状态,交易单号\n2026-02-01 10:00:00,{kind},礼物,{direction},8,零钱,{status},E1"
        )).unwrap();
        let r = &doc.rows[0];
        assert_eq!(
            (r.record_type.as_str(), r.amount.as_str()),
            (expected, amount),
            "{kind} {direction}"
        );
        let metadata = ft_import::effects::initial(ft_import::SourceType::Wechat, r, None).unwrap();
        let info: serde_json::Value = serde_json::from_str(metadata.get()).unwrap();
        assert_eq!(
            info.get("_refund_signal").is_some(),
            expected == "transfer_reversal"
        );
    }
}

#[test]
fn wechat_transfer_status_needs_positive_return_evidence() {
    use ft_import::record_type::wechat_returned_transfer;
    for (status, expected) in [
        ("已退回", true),
        ("对方已退还", true),
        ("已全额退款", true),
        ("已退款¥18", true),
        ("已完成，已退款（¥18.00）至零钱", true),
        ("已退款(失败)", false),
        ("已退款()", false),
        ("已退款", false),
        ("退款处理中", false),
        ("已支付", false),
    ] {
        assert_eq!(
            wechat_returned_transfer("转账", "支出", status),
            expected,
            "{status}"
        );
        assert!(!wechat_returned_transfer("转账", "收入", status));
        assert!(!wechat_returned_transfer("商户消费", "支出", status));
        assert!(!wechat_returned_transfer("转账退回", "支出", status));
    }
}
