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
        Data::String(text) => text.trim().to_string(),
        Data::Float(value) => {
            // 表格里的整数被读成浮点，去掉多余的小数位
            if value.fract() == 0.0 {
                format!("{}", *value as i64)
            } else {
                value.to_string()
            }
        }
        Data::Int(value) => value.to_string(),
        Data::DateTime(value) => value
            .as_datetime()
            .map(|stamp| stamp.format("%Y-%m-%d %H:%M:%S").to_string())
            .unwrap_or_default(),
        Data::Empty => String::new(),
        other => other.to_string(),
    }
}

fn grid(path_kind: u8, bytes: &[u8]) -> FtResult<Vec<Vec<Vec<String>>>> {
    let cursor = Cursor::new(bytes);
    let mut sheets: Vec<Vec<Vec<String>>> = Vec::new();
    if path_kind == 0 {
        let mut workbook = calamine::open_workbook_from_rs::<calamine::Xlsx<_>, _>(cursor)
            .map_err(|_| FtError::bad_request("import_parse_failed"))?;
        for name in workbook.sheet_names().to_vec() {
            if let Some(range) = workbook.worksheet_range(&name).ok() {
                sheets.push(range.rows().map(|row| row.iter().map(cell_text).collect()).collect());
            }
        }
    } else {
        let mut workbook = calamine::open_workbook_from_rs::<calamine::Xls<_>, _>(cursor)
            .map_err(|_| FtError::bad_request("import_parse_failed"))?;
        for name in workbook.sheet_names().to_vec() {
            if let Some(range) = workbook.worksheet_range(&name).ok() {
                sheets.push(range.rows().map(|row| row.iter().map(cell_text).collect()).collect());
            }
        }
    }
    Ok(sheets)
}

/// `kind`: 0 = xlsx，1 = xls。取第一个能定位表头的工作表。
pub fn parse(kind: u8, bytes: &[u8]) -> FtResult<ParsedDocument> {
    let sheets = grid(kind, bytes)?;
    for sheet in sheets {
        let Some(offset) = crate::tabular::header_offset(&sheet) else { continue };
        let header = sheet[offset].clone();
        let Some(source_type) = csv_source::detect(&header) else { continue };
        let Some(columns) = Columns::locate(&header) else { continue };
        let mut document = ParsedDocument { source_type: Some(source_type), owner: crate::funding::header_owner(source_type, &sheet[..offset]), ..Default::default() };
        for (index, row) in sheet.iter().enumerate().skip(offset + 1) {
            match columns.row(index + 1, row) {
                Ok(parsed) => document.rows.push(parsed),
                Err(reason) => {
                    if row.iter().any(|cell| !cell.trim().is_empty()) {
                        document.warnings.push(reason);
                    }
                }
            }
        }
        crate::classify_rows(source_type, &mut document);
        crate::split_ccb_counterparty(source_type, &mut document);
        crate::drop_unpaid(source_type, &mut document);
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
        let mut book = rust_xlsxwriter::Workbook::new();
        let sheet = book.add_worksheet();
        sheet.write_string(0, 0, "交易时间").unwrap();
        sheet.write_string(0, 1, "金额").unwrap();
        sheet.write_string(0, 2, "交易单号").unwrap();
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
    fn accepts_real_workbook() {
        assert!(guard_archive(&workbook()).is_ok());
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
