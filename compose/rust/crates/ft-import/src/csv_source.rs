//! CSV 账单解析：先按表头识别来源，列对位复用 `tabular`。

use ft_core::error::{FtError, FtResult};

use crate::tabular::Columns;
use crate::{ParsedDocument, SourceType};

pub(crate) fn detect(header: &[String]) -> FtResult<Option<SourceType>> {
    let joined = header.join(",");
    // 建行借记卡导出：`序号,摘要,币别,钞汇,交易日期,交易金额,账户余额,交易地点/附言,对方账号与户名`。
    // 工行借记的表头里也有「钞汇」，所以不能只凭它判建行，必须凑齐建行的必填列。
    let has_all = |names: &[&str]| names.iter().all(|name| joined.contains(name));
    if has_all(&["序号", "交易日期", "交易金额", "账户余额", "对方账号与户名"]) {
        return Ok(Some(SourceType::CcbDebit));
    }
    // 先识别渠道，再由 SourceTable 校验该渠道的交易号。错列不能改变整份账单的来源。
    let has = |name: &str| header.iter().any(|cell| cell == name);
    let alipay = ["交易分类", "商品说明", "收/付款方式", "商家订单号"]
        .iter().filter(|name| has(name)).count() >= 2;
    let wechat = has("交易时间") && (has("金额(元)")
        || (has("商品") && (has("交易类型") || has("支付方式") || has("商户单号"))));
    let alipay_id = has("交易订单号");
    let wechat_id = has("交易单号");
    if (alipay || alipay_id) && (wechat || wechat_id) {
        return Err(FtError::bad_request("import_parse_failed"));
    }
    if alipay || alipay_id {
        return Ok(Some(SourceType::Alipay));
    }
    if wechat || wechat_id || joined.contains("微信支付") {
        return Ok(Some(SourceType::Wechat));
    }
    // 工行信用卡：入账日期 + 交易卡号；工行借记：交易日期 + 收入/支出金额
    if joined.contains("入账日期") && joined.contains("交易卡号") {
        return Ok(Some(SourceType::IcbcCredit));
    }
    if joined.contains("收入/支出金额") || (joined.contains("交易日期") && joined.contains("储种")) {
        return Ok(Some(SourceType::IcbcDebit));
    }
    Ok(None)
}

/// 字节入口：先解码（UTF-8 → GB18030 回退），再解析。
pub fn parse_bytes(bytes: &[u8]) -> ft_core::error::FtResult<ParsedDocument> {
    let (text, fallback) = crate::decode_text(bytes);
    let mut document = parse(&text)?;
    if fallback {
        document.warnings.push("encoding_fallback:gb18030".to_string());
    }
    Ok(document)
}

/// 解析 CSV 文本；首部说明行与末尾说明行都不参与事实提取。
pub fn parse(text: &str) -> FtResult<ParsedDocument> {
    let text = text.trim_start_matches('\u{feff}');
    let lines: Vec<Vec<String>> = text
        .lines()
        .map(|line| line.split(',').map(str::to_string).collect())
        .collect();
    // 找不到特征表头时回退到第一行，让 `detect` 判定来源（未知来源报 import_source_unknown）。
    let offset = crate::tabular::header_offset(&lines).unwrap_or(0);
    let body = &text[text.split_inclusive('\n').take(offset).map(str::len).sum::<usize>()..];

    let mut reader = csv::ReaderBuilder::new().flexible(true).from_reader(body.as_bytes());
    let header: Vec<String> = reader
        .headers()
        .map_err(|_| FtError::bad_request("import_parse_failed"))?
        .iter()
        .map(|cell| cell.trim().to_string())
        .collect();
    let source_type = detect(&header)?.ok_or_else(|| FtError::bad_request("import_source_unknown"))?;
    let columns = Columns::locate(&header, source_type)
        .ok_or_else(|| FtError::bad_request("import_parse_failed"))?;

    let mut table = crate::tabular::SourceTable::new(&header, source_type, columns)?;
    let prefix = &text[..text.len() - body.len()];
    let records = csv::ReaderBuilder::new().flexible(true).has_headers(false)
        .from_reader(prefix.as_bytes()).byte_records().count();
    let mut document = ParsedDocument { position: Some(crate::SourcePosition::CsvRecord(records)), source_type: Some(source_type), owner: crate::funding::header_owner(source_type, &lines[..offset]), ..Default::default() };
    for (index, record) in reader.records().enumerate() {
        let record = record.map_err(|_| FtError::bad_request("import_parse_failed"))?;
        let cells: Vec<String> = record.iter().map(str::to_string).collect();
        table.push(&mut document, index + 2, &cells)?;
    }
    crate::classify_rows(source_type, &mut document);
    crate::split_ccb_counterparty(source_type, &mut document);
    crate::drop_unpaid(source_type, &mut document);
    crate::coverage::verify(&mut document, &lines[..offset]);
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
    fn location_counts_records_before_header_without_changing_cli_lines() {
        let bill = format!("\"first\nsecond\"\n{WECHAT}");
        let doc = parse(&bill).unwrap();
        assert!(matches!(doc.position, Some(crate::SourcePosition::CsvRecord(2))));
        assert_eq!(doc.rows[0].line, 2);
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
        assert_eq!(err.code, "import_source_unknown");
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
        assert!(document.warnings.iter().any(|w| w == "skipped_unpaid_rows:2"));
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
        let body = "交易时间,交易单号,金额,交易对方,商品,备注,\n2025-10-31 11:00:00,T1,28, 店 , 茶 ,A,B";
        let doc = parse(body).unwrap();
        let original: serde_json::Value = serde_json::from_str(doc.rows[0].original.json().unwrap()).unwrap();
        assert_eq!(original[""],"B");
        assert_eq!(original["备注"],"A");
        assert!(!serde_json::to_string(&doc.rows[0]).unwrap().contains("备注"));
        assert_eq!(doc.rows[0].counterparty, " 店 ");
        assert_eq!(doc.rows[0].note, " 茶 ");
        let missing = parse("交易时间,交易单号,金额,备注\n2025-10-31 11:00:00,T1,28,A").unwrap();
        assert!(missing.rows[0].note.is_empty());
    }
}
