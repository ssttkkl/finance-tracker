//! 用真实表头的 xlsx 走完整解析：表头定位 + 列对位 + 金额规范化 + occurred_at。

use ft_import::{ParsedDocument, SourceType};

fn build_fixture() -> Vec<u8> {
    fixture_with_seconds(Some(0.0))
}

fn fixture_with_seconds(seconds: Option<f64>) -> Vec<u8> {
    use rust_xlsxwriter::{ExcelDateTime, Format, Workbook};
    let mut workbook = Workbook::new();
    let sheet = workbook.add_worksheet();
    sheet.write_string(0, 0, "微信支付账单明细").unwrap();
    // 真实微信导出表头
    let header = [
        "交易时间",
        "交易类型",
        "交易对方",
        "商品",
        "收/支",
        "金额(元)",
        "支付方式",
        "当前状态",
        "交易单号",
        "商户单号",
        "备注",
    ];
    for (index, cell) in header.iter().enumerate() {
        sheet.write_string(1, index as u16, *cell).unwrap();
    }
    let stamp = ExcelDateTime::from_ymd(2023, 6, 12)
        .unwrap()
        .and_hms(8, 0, seconds.unwrap_or_default())
        .unwrap();
    // 必须带日期数字格式，calamine 才会认成日期单元格而不是浮点数
    let date_format = Format::new().set_num_format("yyyy-mm-dd hh:mm:ss");
    if seconds.is_some() {
        sheet
            .write_datetime_with_format(2, 0, &stamp, &date_format)
            .unwrap();
    } else {
        sheet.write_number(2, 0, 20230612080000.0).unwrap();
    }
    sheet.write_string(2, 1, "商户消费").unwrap();
    sheet.write_string(2, 2, "星巴克").unwrap();
    sheet.write_string(2, 3, "咖啡").unwrap();
    sheet.write_string(2, 4, "支出").unwrap();
    sheet.write_string(2, 5, "¥28.00").unwrap();
    sheet.write_string(2, 7, "已支付").unwrap();
    sheet.write_string(2, 8, "W1").unwrap();
    workbook.save_to_buffer().unwrap()
}

#[test]
fn parses_wechat_xlsx_fixture() {
    let bytes = build_fixture();
    let document: ParsedDocument = ft_import::xlsx_source::parse_xlsx(&bytes).unwrap();
    assert_eq!(document.source_type, Some(SourceType::Wechat));
    assert_eq!(document.row_count(), 1);
    let row = &document.rows[0];
    assert_eq!(row.amount, "-28", "金额规范化");
    assert_eq!(row.counterparty, "星巴克", "列对位（交易对方）");
    assert_eq!(
        row.occurred_at, "2023-06-12 08:00:00",
        "日期单元格转真实时间"
    );
    assert!(document.warnings.is_empty(), "{:?}", document.warnings);
}

#[test]
fn binary_probe_rejects_a_late_header_before_decoding_the_rest() {
    use std::io::{Cursor, Write};
    let mut archive = cfb::CompoundFile::create(Cursor::new(Vec::new())).unwrap();
    {
        let mut stream = archive.create_stream("/Workbook").unwrap();
        // BoundSheet8，工作表从偏移 18 开始。首个文本单元格位于第 1025 行。
        stream
            .write_all(&[0x85, 0, 10, 0, 18, 0, 0, 0, 0, 0, 1, 0, 65, 0, 10, 0, 0, 0])
            .unwrap();
        stream
            .write_all(&[0xfd, 0, 10, 0, 0, 4, 0, 0, 0, 0, 0, 0, 0, 0])
            .unwrap();
        // 表头预算以外的损坏记录不能触发正式解析。
        stream.write_all(&[0xfd, 0, 10, 0, 1]).unwrap();
    }
    let bytes = archive.into_inner().into_inner();
    let err = ft_import::xlsx_source::parse_xls(&bytes).unwrap_err();
    assert_eq!(err.code, "import_channel_unrecognized");
}

#[test]
fn chart_pages_do_not_compete_with_the_statement() {
    use rust_xlsxwriter::{Chart, ChartType, Workbook};
    let mut book = Workbook::new();
    let sheet = book.add_worksheet();
    sheet
        .write_row(0, 0, ["交易时间", "金额", "交易单号"])
        .unwrap();
    sheet
        .write_row(1, 0, ["2025-10-31 11:00:00", "28", "W1"])
        .unwrap();
    let mut chart = Chart::new(ChartType::Column);
    chart.add_series().set_values("Sheet1!$B$2:$B$2");
    book.add_chartsheet().insert_chart(0, 0, &chart).unwrap();
    let doc = ft_import::xlsx_source::parse_xlsx(&book.save_to_buffer().unwrap()).unwrap();
    assert_eq!(doc.rows[0].provider_id, "W1");
}

#[test]
fn numeric_clock_does_not_invent_precision_for_payment_evidence() {
    for (seconds, expected) in [
        (Some(0.0), false),
        (Some(4.0), true),
        (Some(5.125), false),
        (None, false),
    ] {
        let document = ft_import::xlsx_source::parse_xlsx(&fixture_with_seconds(seconds)).unwrap();
        let row = &document.rows[0];
        let metadata = ft_import::effects::initial(SourceType::Wechat, row, None).unwrap();
        let info: serde_json::Value = serde_json::from_str(metadata.get()).unwrap();
        assert_eq!(
            info["payment_time_to_second"] == true,
            expected,
            "{seconds:?}"
        );
    }
}
