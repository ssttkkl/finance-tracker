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
fn compact_date_error_keeps_the_row_for_preview_validation() {
    for stamp in ["20230229", "20230229150201", "20240229120060", "00000101000000", "00010101000000"] {
        let invalid = format!("{stamp},消费,午饭,33,P2,M2");
        for doc in [
            csv_source::parse(&[ALIPAY, VALID, &invalid].join("\n")).unwrap(),
            xlsx_source::parse(0, &sheet(&[ALIPAY, VALID, &invalid])).unwrap(),
        ] {
            assert_eq!(doc.rows.len(), 2);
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
                xlsx_source::parse(0, &sheet(&[&invalid, VALID])).is_err(),
                "{invalid}"
            );
        }
    }
}

#[test]
fn invalid_second_id_fails_entire_table_before_amount_and_time_validation() {
    for header in [ALIPAY, WECHAT] {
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
                VALID.replace("P1", id),
                VALID.replace("P1", id).replace(",20,", ",unknown,"),
            ] {
                let text = format!("{header}\n{VALID}\n{row}");
                let bad = csv_source::parse(&text).unwrap_err();
                assert_eq!(bad.code, "import_parse_failed");
                assert!(bad.details.is_none());
                let bad = xlsx_source::parse(0, &sheet(&[header, VALID, &row])).unwrap_err();
                assert_eq!(bad.code, "import_parse_failed");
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
        let parsed = xlsx_source::parse(0, &sheet(&[&header, "", &row])).unwrap();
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
            assert!(xlsx_source::parse(0, &sheet(&[&h, &row])).is_err(), "{h}");
        }
    }
}

#[test]
fn unpaid_order_must_still_provide_valid_platform_id() {
    let header = format!("{ALIPAY},交易状态,收/支");
    let row = format!("{},交易关闭,不计收支", VALID.replace("P1", "-"));
    assert!(csv_source::parse(&format!("{header}\n{row}")).is_err());
    assert!(xlsx_source::parse(0, &sheet(&[&header, &row])).is_err());
}
