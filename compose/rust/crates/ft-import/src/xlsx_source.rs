//! XLSX/XLS 解析：calamine 读表后复用 `tabular` 的列对位。

use std::io::Cursor;

use calamine::{Data, Reader};
use ft_core::error::{FtError, FtResult};

use crate::tabular::Columns;
use crate::{csv_source, ParsedDocument, SourceType};

/// 声明解压体积上限：一个账单工作簿不会有这么多内容。
pub const MAX_UNCOMPRESSED_BYTES: u64 = 64 * 1024 * 1024;
/// 解压比上限：正常 xlsx 的 xml 文本压缩比在 10–20 之间，上千必然是构造出来的炸弹。
pub const MAX_COMPRESSION_RATIO: u64 = 200;

/// 解压比守卫：只看 zip 中央目录声明的体积，不真正解压。
pub fn guard_archive(bytes: &[u8]) -> FtResult<()> {
    guard_archive_with_limits(bytes, MAX_UNCOMPRESSED_BYTES, MAX_COMPRESSION_RATIO)
}

pub fn guard_archive_with_limits(bytes: &[u8], max_uncompressed: u64, max_ratio: u64) -> FtResult<()> {
    let mut archive = zip::ZipArchive::new(Cursor::new(bytes))
        .map_err(|_| FtError::bad_request("import_parse_failed"))?;
    let mut declared: u64 = 0;
    let mut compressed: u64 = 0;
    for index in 0..archive.len() {
        let entry = archive
            .by_index_raw(index)
            .map_err(|_| FtError::bad_request("import_parse_failed"))?;
        declared += entry.size();
        compressed += entry.compressed_size();
    }
    if declared > max_uncompressed {
        return Err(FtError::bad_request("import_archive_bomb"));
    }
    if compressed > 0 && declared / compressed.max(1) > max_ratio && declared > 1024 * 1024 {
        return Err(FtError::bad_request("import_archive_bomb"));
    }
    Ok(())
}

fn cell_text(cell: &Data) -> String {
    match cell {
        Data::String(text) => text.clone(),
        Data::Float(value) => value.to_string(),
        Data::Int(value) => value.to_string(),
        Data::DateTime(value) => value
            .as_datetime()
            .map(|stamp| stamp.format("%Y-%m-%d %H:%M:%S").to_string())
            .unwrap_or_default(),
        Data::Empty => String::new(),
        other => other.to_string(),
    }
}

type Sheet = (usize, Vec<Vec<String>>);

fn grid(path_kind: u8, bytes: &[u8]) -> FtResult<Vec<Sheet>> {
    let cursor = Cursor::new(bytes);
    let mut sheets: Vec<Sheet> = Vec::new();
    if path_kind == 0 {
        let mut workbook = calamine::open_workbook_from_rs::<calamine::Xlsx<_>, _>(cursor)
            .map_err(|_| FtError::bad_request("import_parse_failed"))?;
        for name in workbook.sheet_names().to_vec() {
            if let Some(range) = workbook.worksheet_range(&name).ok() {
                let start = range.start().map_or(0, |(row, _)| row as usize);
                sheets.push((start, range.rows().map(|row| row.iter().map(cell_text).collect()).collect()));
            }
        }
    } else {
        let mut workbook = calamine::open_workbook_from_rs::<calamine::Xls<_>, _>(cursor)
            .map_err(|_| FtError::bad_request("import_parse_failed"))?;
        for name in workbook.sheet_names().to_vec() {
            if let Some(range) = workbook.worksheet_range(&name).ok() {
                let start = range.start().map_or(0, |(row, _)| row as usize);
                sheets.push((start, range.rows().map(|row| row.iter().map(cell_text).collect()).collect()));
            }
        }
    }
    Ok(sheets)
}

/// `kind`: 0 = xlsx，1 = xls。取第一个能定位表头的工作表。
pub fn parse(kind: u8, bytes: &[u8]) -> FtResult<ParsedDocument> {
    let sheets = grid(kind, bytes)?;
    for (start, sheet) in sheets {
        let Some(offset) = crate::tabular::header_offset(&sheet) else { continue };
        let header: Vec<_> = sheet[offset].iter().map(|name| name.trim().to_owned()).collect();
        let Some(source_type) = csv_source::detect(&header)? else { continue };
        let Some(columns) = Columns::locate(&header, source_type) else { continue };
        let mut table = crate::tabular::SourceTable::new(&header, source_type, columns)?;
        let mut document = ParsedDocument { position: Some(crate::SourcePosition::WorksheetRow(start)), source_type: Some(source_type), owner: crate::funding::header_owner(source_type, &sheet[..offset]), ..Default::default() };
        for (index, row) in sheet.iter().enumerate().skip(offset + 1) {
            table.push(&mut document, index + 1, row)?;
        }
        crate::classify_rows(source_type, &mut document);
        crate::split_ccb_counterparty(source_type, &mut document);
        crate::drop_unpaid(source_type, &mut document);
        crate::coverage::verify(&mut document, &sheet[..offset]);
        return Ok(document);
    }
    Err(FtError::bad_request("import_source_unknown"))
}

#[allow(dead_code)]
fn _assert_source_type(_: SourceType) {}

#[cfg(test)]
mod guard_tests {
    use super::*;
    use std::io::Write as _;

    fn workbook() -> Vec<u8> {
        workbook_at(0)
    }

    fn workbook_at(start:u32) -> Vec<u8> {
        let mut book = rust_xlsxwriter::Workbook::new();
        let sheet = book.add_worksheet();
        sheet.write_string(start, 0, "交易时间").unwrap();
        sheet.write_string(start, 1, "金额").unwrap();
        sheet.write_string(start, 2, "交易单号").unwrap();
        sheet.write_string(start, 3, "商品").unwrap();
        sheet.write_string(start + 1, 0, "2025-10-31 11:00:00").unwrap();
        sheet.write_string(start + 1, 1, "28.00").unwrap();
        sheet.write_string(start + 1, 2, "T1").unwrap();
        sheet.write_string(start + 1, 3, " 咖啡 ").unwrap();
        sheet.write_string(start, 4, "商户单号").unwrap();
        sheet.write_number(start + 1, 4, 1e20).unwrap();
        book.save_to_buffer().unwrap()
    }

    fn stored_archive(payload: usize) -> Vec<u8> {
        let mut buffer = Vec::new();
        {
            let mut writer = zip::ZipWriter::new(Cursor::new(&mut buffer));
            let options = zip::write::SimpleFileOptions::default()
                .compression_method(zip::CompressionMethod::Stored);
            writer.start_file("sheet.bin", options).unwrap();
            writer.write_all(&vec![0u8; payload]).unwrap();
            writer.finish().unwrap();
        }
        buffer
    }

    #[test]
    fn credit_workbook_uses_settlement_even_with_reordered_columns() {
        let mut book = rust_xlsxwriter::Workbook::new();
        let sheet = book.add_worksheet();
        sheet.write_row(0, 0, ["入账日期", "交易卡号", "收\n支", "交易金额", "入账币种", "交易币种", "入账金额"]).unwrap();
        sheet.write_row(1, 0, ["20250101", "0000000000000101", "借", "70.07", "美元", "人民币", "10.01"]).unwrap();
        sheet.write_row(2, 0, ["20250102", "0000000000000101", "贷", "2.50", "人民币", "美元", "17.51"]).unwrap();
        let doc = parse(0, &book.save_to_buffer().unwrap()).unwrap();
        assert_eq!(doc.rows.iter().map(|r| (r.amount.as_str(), r.currency.as_str())).collect::<Vec<_>>(),
            [("-10.01", "USD"), ("17.51", "CNY")]);
        let original: serde_json::Value = serde_json::from_str(doc.rows[0].original.json().unwrap()).unwrap();
        assert_eq!(original["交易金额"], "70.07");
        assert_eq!(original["入账币种"], "美元");
    }

    #[test]
    fn debit_workbook_uses_currency_from_each_row() {
        let mut book = rust_xlsxwriter::Workbook::new();
        let sheet = book.add_worksheet();
        sheet.write_row(0, 0, ["序号", "币别", "交易日期", "交易金额", "账户余额", "对方账号与户名"]).unwrap();
        for (index, name) in ["人民币元", "美元", "港币", "日元"].iter().enumerate() {
            sheet.write_row(index as u32 + 1, 0, ["1", *name, "20260103", "-28", "", "9900/茶馆"]).unwrap();
        }
        let doc = parse(0, &book.save_to_buffer().unwrap()).unwrap();
        assert_eq!(doc.rows.iter().map(|r| r.currency.as_str()).collect::<Vec<_>>(), ["CNY", "USD", "HKD", "JPY"]);
    }

    #[test]
    fn worksheet_location_keeps_leading_blank_rows() {
        let doc = parse(0, &workbook_at(9)).unwrap();
        assert!(matches!(doc.position, Some(crate::SourcePosition::WorksheetRow(9))));
        assert_eq!(doc.rows[0].line, 2);
    }

    #[test]
    fn accepts_real_workbook() {
        assert!(guard_archive(&workbook()).is_ok());
        let doc = parse(0, &workbook()).unwrap();
        assert_eq!(doc.rows[0].note, " 咖啡 ");
        assert!(doc.rows[0].original.json().unwrap().contains("28.00"));
        assert!(doc.rows[0].original.json().unwrap().contains("100000000000000000000"));
    }

    #[test]
    fn rejects_declared_volume_over_limit() {
        let err = guard_archive_with_limits(&workbook(), 1024, MAX_COMPRESSION_RATIO).unwrap_err();
        assert_eq!(err.code, "import_archive_bomb");
    }

    #[test]
    fn rejects_high_ratio() {
        let err = guard_archive_with_limits(&stored_archive(2 * 1024 * 1024), MAX_UNCOMPRESSED_BYTES, 0).unwrap_err();
        assert_eq!(err.code, "import_archive_bomb");
    }

    #[test]
    fn rejects_non_zip_bytes() {
        let err = guard_archive(b"not a zip").unwrap_err();
        assert_eq!(err.code, "import_parse_failed");
    }
}
