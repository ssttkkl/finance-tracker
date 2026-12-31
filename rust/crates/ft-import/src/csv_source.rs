//! CSV 账单解析：先按表头识别来源，列对位复用 `tabular`。

use ft_core::error::{FtError, FtResult};

use crate::tabular::{detect, unrecognized, Columns, SourceTable, HEADER_BYTES, HEADER_ROWS};
use crate::{ParsedDocument, SourcePosition};

pub fn parse(text: &str) -> FtResult<ParsedDocument> {
    parse_bytes(text.as_bytes())
}

pub fn parse_bytes(bytes: &[u8]) -> FtResult<ParsedDocument> {
    let bytes = bytes.strip_prefix(&[0xef, 0xbb, 0xbf]).unwrap_or(bytes);
    let probe = &bytes[..bytes.len().min(HEADER_BYTES)];
    let mut reader = csv::ReaderBuilder::new()
        .flexible(true)
        .has_headers(false)
        .from_reader(probe);
    let invalid = || FtError::bad_request("import_parse_failed");
    let mut found = None;
    let mut record = csv::ByteRecord::new();
    for index in 0..HEADER_ROWS {
        if !reader
            .read_byte_record(&mut record)
            .map_err(|_| invalid())?
            || (probe.len() < bytes.len() && reader.position().byte() as usize == probe.len())
        {
            break;
        }
        let row: Vec<_> = record
            .iter()
            .map(|cell| crate::decode_text(cell).0)
            .collect();
        if let Some(source) = detect(&row)? {
            found = Some((index, source));
            break;
        }
    }
    let (offset, source_type) = found.ok_or_else(unrecognized)?;
    // 表头和业务行必须使用相同编码。部分 GB18030 词语的字节恰好也是有效 UTF-8。
    let (text, fallback) = crate::decode_text(bytes);
    let mut reader = csv::ReaderBuilder::new()
        .flexible(true)
        .has_headers(false)
        .from_reader(text.as_bytes());
    let mut records = reader.records();
    let mut prefix = Vec::with_capacity(offset);
    for record in records.by_ref().take(offset) {
        prefix.push(
            record
                .map_err(|_| invalid())?
                .iter()
                .map(str::to_string)
                .collect(),
        );
    }
    let header: Vec<_> = records
        .next()
        .ok_or_else(invalid)?
        .map_err(|_| invalid())?
        .iter()
        .map(|cell| cell.trim().to_owned())
        .collect();
    if detect(&header)? != Some(source_type) {
        return Err(invalid());
    }
    let columns = Columns::locate(&header, source_type).ok_or_else(invalid)?;
    let mut table = SourceTable::new(&header, source_type, columns)?;
    let mut document = ParsedDocument {
        position: Some(SourcePosition::CsvRecord(prefix.len())),
        source_type: Some(source_type),
        owner: crate::funding::header_owner(source_type, &prefix),
        ..Default::default()
    };
    if fallback {
        document
            .warnings
            .push("encoding_fallback:gb18030".to_string());
    }
    for (index, record) in records.enumerate() {
        let record = record.map_err(|_| invalid())?;
        let cells: Vec<_> = record.iter().map(str::to_string).collect();
        table.push(&mut document, index + 2, &cells, 0, &Default::default())?;
    }
    crate::classify_rows(source_type, &mut document);
    crate::split_ccb_counterparty(source_type, &mut document);
    crate::drop_unpaid(source_type, &mut document);
    crate::coverage::verify(&mut document, &prefix);
    Ok(document)
}

#[cfg(test)]
mod tests {
    #[test]
    fn credit_csv_never_substitutes_transaction_columns() {
        let csv = "入账日期,交易卡号,收支,交易币种,交易金额,入账金额,入账币种\n20250101,0000000000000101,借,人民币,70.07,10.01,USD";
        for column in ["入账金额", "入账币种"] {
            assert!(super::parse(&csv.replace(column, "其他")).is_err());
        }
        let doc = super::parse(csv).unwrap();
        assert_eq!(doc.rows[0].currency, "USD");
        assert_eq!(doc.rows[0].amount, "-10.01");
    }

    use super::*;
    use crate::SourceType;

    const WECHAT: &str = "微信支付账单明细\n交易时间,交易类型,交易对方,商品,收/支,金额(元),支付方式,当前状态,交易单号,商户单号,备注\n\
2023-06-12 08:00:00,商户消费,星巴克,咖啡,支出,¥28.00,零钱,已支付,W1,M1,\n\
2023-06-13 09:00:00,转账,张三,转账,收入,100.00,零钱,已收钱,W2,M2,备注\n";

    const ALIPAY: &str = "支付宝交易记录明细查询\n交易时间,交易分类,交易对方,商品说明,收/支,金额,收/付款方式,交易状态,交易订单号,商家订单号,备注\n2023-06-12 08:00:00,餐饮美食,星巴克,咖啡,支出,28.00,零钱,交易成功,A1,M1,自带杯\n2023-06-13 09:00:00,转账,张三,转账,收入,100.00,余额,交易成功,A2,M2,\n";

    #[test]
    fn parses_alipay_rows_with_real_header() {
        let document = parse(ALIPAY).unwrap();
        assert_eq!(document.source_type, Some(SourceType::Alipay));
        assert_eq!(document.row_count(), 2);
        // 备注取「商品说明」，不回退「备注」（cash-import-redesign-contracts.md:361）
        assert_eq!(document.rows[0].note, "咖啡");
        assert_eq!(document.rows[0].amount, "-28");
        assert_eq!(document.rows[0].category, "餐饮美食");
        assert_eq!(document.rows[1].amount, "100");
        assert_eq!(document.rows[1].note, "转账");
    }

    #[test]
    fn source_position_counts_records_before_header_and_preserves_relative_line() {
        let bill = format!("\"first\nsecond\"\n{WECHAT}");
        let doc = parse(&bill).unwrap();
        assert!(matches!(
            doc.position,
            Some(crate::SourcePosition::CsvRecord(2))
        ));
        assert_eq!(doc.rows[0].line, 2);
        assert_eq!(doc.rows[0].source_line(doc.position), 4);
    }

    #[test]
    fn parses_wechat_rows() {
        let document = parse(WECHAT).unwrap();
        assert_eq!(document.source_type, Some(SourceType::Wechat));
        assert_eq!(document.row_count(), 2);
        assert_eq!(document.rows[0].amount, "-28");
        assert_eq!(document.rows[0].counterparty, "星巴克");
        assert_eq!(document.rows[1].amount, "100");
        // 微信备注取「商品」，不回退「备注」（cash-import-flow.md:115）
        assert_eq!(document.rows[0].note, "咖啡");
        assert_eq!(document.rows[1].note, "转账");
    }

    #[test]
    fn rejects_unknown_source() {
        let err = parse("a,b,c\n1,2,3\n").unwrap_err();
        assert_eq!(err.code, "import_channel_unrecognized");
    }
}

#[cfg(test)]
mod unpaid_tests {
    use super::*;

    const ALIPAY: &str = "支付宝交易记录明细查询\n交易时间,交易分类,交易对方,商品说明,收/支,金额,收/付款方式,交易状态,交易订单号,商家订单号,备注\n\
2023-06-12 08:00:00,日用百货,某店,纸巾,不计收支,0.00,,交易关闭,A1,M1,\n\
2023-06-12 09:00:00,餐饮美食,星巴克,咖啡,支出,28.00,零钱,交易成功,A2,M2,\n\
2023-06-12 10:00:00,信用借还,某行,还款,不计收支,0.00,,还款失败,A3,M3,\n\
2023-06-12 11:00:00,日用百货,某店,纸巾,支出,9.90,零钱,已关闭,A4,M4,\n";

    #[test]
    fn unpaid_and_closed_rows_are_dropped() {
        let document = parse(ALIPAY).unwrap();
        // 关闭且无收付款方式 → 丢；还款失败 → 丢；有收付款方式的关闭流水（钱动过）→ 留。
        assert_eq!(document.row_count(), 2);
        assert_eq!(document.rows[0].provider_id, "A2");
        assert_eq!(document.rows[1].provider_id, "A4");
        assert!(document
            .warnings
            .iter()
            .any(|w| w == "skipped_unpaid_rows:2"));
    }
}

#[cfg(test)]
mod original_fields_tests {
    use super::*;

    #[test]
    fn repeated_header_rejects_file() {
        let body = "交易时间,交易单号,金额,商品,商品\n2025-10-31 11:00:00,T1,28,咖啡,茶";
        assert!(parse(body).is_err());
    }

    #[test]
    fn wechat_note_never_uses_remark_or_strips_spaces() {
        let body =
            "交易时间,交易单号,金额,交易对方,商品,备注,\n2025-10-31 11:00:00,T1,28, 店 , 茶 ,A,B";
        let doc = parse(body).unwrap();
        let original: serde_json::Value =
            serde_json::from_str(doc.rows[0].original.json().unwrap()).unwrap();
        assert_eq!(original[""], "B");
        assert_eq!(original["备注"], "A");
        assert!(!serde_json::to_string(&doc.rows[0])
            .unwrap()
            .contains("备注"));
        assert_eq!(doc.rows[0].counterparty, " 店 ");
        assert_eq!(doc.rows[0].note, " 茶 ");
        let missing = parse("交易时间,交易单号,金额,备注\n2025-10-31 11:00:00,T1,28,A").unwrap();
        assert!(missing.rows[0].note.is_empty());
    }
}
