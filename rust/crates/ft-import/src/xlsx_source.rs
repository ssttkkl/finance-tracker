//! XLSX/XLS 解析：calamine 读表后复用 `tabular` 的列对位。

use std::io::{Cursor, Read};

use calamine::{Data, DataRef, Reader, SheetType};
use ft_core::error::{FtError, FtResult};

use crate::tabular::{
    detect, unrecognized, CellInfo, Columns, SourceTable, HEADER_BYTES, HEADER_ROWS,
};
use crate::{ParsedDocument, SourcePosition, SourceType};

/// 声明和实际解压量共用同一预算。
pub const MAX_UNCOMPRESSED_BYTES: u64 = 64 * 1024 * 1024;
/// 大于 1 MiB 时才检查压缩比。
pub const MAX_COMPRESSION_RATIO: u64 = 200;

/// 解压比守卫：只看 zip 中央目录声明的体积，不真正解压。
pub fn guard_archive(bytes: &[u8]) -> FtResult<()> {
    guard_archive_with_limits(bytes, MAX_UNCOMPRESSED_BYTES, MAX_COMPRESSION_RATIO)
}

pub fn guard_archive_with_limits(
    bytes: &[u8],
    max_uncompressed: u64,
    max_ratio: u64,
) -> FtResult<()> {
    let mut archive = zip::ZipArchive::new(Cursor::new(bytes))
        .map_err(|_| FtError::bad_request("import_parse_failed"))?;
    let mut declared: u64 = 0;
    let mut compressed: u64 = 0;
    for index in 0..archive.len() {
        let entry = archive
            .by_index_raw(index)
            .map_err(|_| FtError::bad_request("import_parse_failed"))?;
        declared = declared.checked_add(entry.size()).ok_or_else(invalid)?;
        compressed = compressed
            .checked_add(entry.compressed_size())
            .ok_or_else(invalid)?;
    }
    if declared > max_uncompressed {
        return Err(FtError::bad_request("import_archive_bomb"));
    }
    if compressed > 0 && declared / compressed.max(1) > max_ratio && declared > 1024 * 1024 {
        return Err(FtError::bad_request("import_archive_bomb"));
    }
    Ok(())
}

/// 工作表读取器在 sheetData 结束时停止。完整性检查还要读到各条目末尾，校验长度和 CRC。
fn validate_archive(bytes: &[u8]) -> FtResult<()> {
    let mut archive = zip::ZipArchive::new(Cursor::new(bytes)).map_err(|_| invalid())?;
    let mut remaining = MAX_UNCOMPRESSED_BYTES;
    let mut data = Vec::new();
    for index in 0..archive.len() {
        let entry = archive.by_index(index).map_err(|_| invalid())?;
        let declared = entry.size();
        let name = entry.name().map_err(|_| invalid())?;
        let xml = name.ends_with(".xml") || name.ends_with(".rels");
        data.clear();
        entry
            .take(remaining + 1)
            .read_to_end(&mut data)
            .map_err(|_| invalid())?;
        remaining = remaining
            .checked_sub(data.len() as u64)
            .ok_or_else(|| FtError::bad_request("import_archive_bomb"))?;
        if data.len() as u64 != declared {
            return Err(invalid());
        }
        if xml {
            validate_xml(&data)?;
        }
    }
    Ok(())
}

fn validate_xml(data: &[u8]) -> FtResult<()> {
    use quick_xml::events::Event;
    let mut xml = quick_xml::Reader::from_reader(data);
    let mut depth = 0usize;
    let mut root = false;
    loop {
        match xml.read_event().map_err(|_| invalid())? {
            Event::DocType(_) => return Err(invalid()),
            Event::Eof => {
                return if root && depth == 0 {
                    Ok(())
                } else {
                    Err(invalid())
                }
            }
            event @ (Event::Start(_) | Event::Empty(_)) => {
                if depth == 0 && std::mem::replace(&mut root, true) {
                    return Err(invalid());
                }
                depth += usize::from(matches!(event, Event::Start(_)));
            }
            Event::End(_) => depth = depth.checked_sub(1).ok_or_else(invalid)?,
            Event::Text(text) if depth == 0 && !text.as_ref().trim().is_empty() => {
                return Err(invalid())
            }
            _ => {}
        }
    }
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

fn invalid() -> FtError {
    FtError::bad_request("import_parse_failed")
}

// Excel 数值日期没有文字精度。只有能无损回到整秒且秒数非零时，才可证明提供了秒。
// 仅传递判定结果，保留原有的单元格文本和去重身份。
fn imprecise(cell: &impl calamine::DataType, text: &str) -> bool {
    let Some(value) = cell.get_datetime() else {
        return (cell.is_int() || cell.is_float()) && text.len() == 14 && text.ends_with("00");
    };
    let days = value.as_f64();
    let seconds = (days * 86_400.0).round();
    seconds % 60.0 == 0.0 || seconds / 86_400.0 != days
}

type Row = (usize, Vec<String>, CellInfo);

/// 逐行读取，不能按工作表声明的最大坐标分配整张矩形表。
fn rows<'a>(
    cells: impl Iterator<Item = FtResult<(usize, usize, String, bool)>> + 'a,
) -> impl Iterator<Item = FtResult<Row>> + 'a {
    let mut cells = cells.peekable();
    std::iter::from_fn(move || {
        let (line, col, value, coarse) = match cells.next()? {
            Ok(cell) => cell,
            Err(error) => return Some(Err(error)),
        };
        let mut row = Vec::new();
        let mut info = CellInfo::default();
        let mut cell = (col, value, coarse);
        loop {
            let (col, value, coarse) = cell;
            if coarse {
                info.imprecise.push(col);
            }
            if col >= 16_384 || col < row.len() {
                return Some(Err(invalid()));
            }
            info.missing.extend(row.len()..col);
            row.resize(col, String::new());
            row.push(value);
            match cells.next_if(|next| matches!(next, Ok((n, ..)) if *n == line)) {
                Some(Ok((_, col, value, coarse))) => cell = (col, value, coarse),
                _ => break,
            }
        }
        Some(Ok((line, row, info)))
    })
}

mod binary;

fn xml_sheet<'a, 'b>(
    book: &'a mut calamine::Xlsx<Cursor<&'b [u8]>>,
    name: &str,
    mut remaining: usize,
) -> FtResult<impl Iterator<Item = FtResult<Row>> + 'a + use<'a, 'b>> {
    let mut reader = book.worksheet_cells_reader(name).map_err(|_| invalid())?;
    let cells =
        std::iter::from_fn(move || reader.next_cell().transpose()).filter_map(move |item| {
            let cell = match item {
                Err(_) => return Some(Err(invalid())),
                Ok(cell) if matches!(cell.get_value(), calamine::DataRef::Empty) => return None,
                Ok(cell) => cell,
            };
            let (line, col) = cell.get_position();
            let value = match cell.get_value() {
                DataRef::String(text) => text.as_str(),
                DataRef::SharedString(text) => *text,
                other => &cell_text(&other.clone().into()),
            };
            let Some(next) = remaining.checked_sub(value.len()) else {
                return Some(Err(FtError::new(413, "import_file_too_large")));
            };
            remaining = next;
            let coarse = imprecise(cell.get_value(), value);
            Some(Ok((line as usize, col as usize, value.to_owned(), coarse)))
        });
    Ok(rows(cells))
}

fn probe(rows: impl Iterator<Item = FtResult<Row>>) -> FtResult<Option<(usize, SourceType)>> {
    for record in rows.take(HEADER_ROWS) {
        let (line, row, _) = record?;
        if line >= HEADER_ROWS {
            break;
        }
        if let Some(source) = detect(&row)? {
            return Ok(Some((line, source)));
        }
    }
    Ok(None)
}

pub fn parse_xls(bytes: &[u8]) -> FtResult<ParsedDocument> {
    let (index, line, source) = binary::probe(bytes)?;
    let mut book = calamine::Xls::new(Cursor::new(bytes)).map_err(|_| invalid())?;
    let range = book
        .worksheet_range_at(index)
        .ok_or_else(invalid)?
        .map_err(|_| invalid())?;
    let start = range.start().ok_or_else(invalid)?.0 as usize;
    let sheet = range.rows().enumerate().map(|(i, row)| {
        let text: Vec<_> = row.iter().map(cell_text).collect();
        let mut info = CellInfo::default();
        for (col, cell) in row.iter().enumerate() {
            if matches!(cell, Data::Empty) {
                info.missing.push(col);
            } else if imprecise(cell, &text[col]) {
                info.imprecise.push(col);
            }
        }
        Ok((start + i, text, info))
    });
    parse_sheet(sheet, line, source)
}

/// 只允许一个渠道。相同渠道仍读取第一个匹配的工作表。
pub fn parse_xlsx(bytes: &[u8]) -> FtResult<ParsedDocument> {
    let cursor = Cursor::new(bytes);
    guard_archive(bytes)?;
    let mut book = calamine::Xlsx::new(cursor).map_err(|_| invalid())?;
    let mut selected = None;
    let names: Vec<_> = book
        .sheets_metadata()
        .iter()
        .filter(|sheet| sheet.typ == SheetType::WorkSheet)
        .map(|sheet| sheet.name.clone())
        .collect();
    for name in names {
        if let Some((line, source)) = probe(xml_sheet(&mut book, &name, HEADER_BYTES)?)? {
            match &selected {
                Some((_, _, previous)) if *previous != source => return Err(unrecognized()),
                None => selected = Some((name, line, source)),
                _ => {}
            }
        }
    }
    let (name, line, source) = selected.ok_or_else(unrecognized)?;
    validate_archive(bytes)?;
    let rows = xml_sheet(&mut book, &name, MAX_UNCOMPRESSED_BYTES as usize)?;
    parse_sheet(rows, line, source)
}

fn parse_sheet(
    mut sheet: impl Iterator<Item = FtResult<Row>>,
    line: usize,
    source: SourceType,
) -> FtResult<ParsedDocument> {
    let mut prefix = Vec::new();
    let (start, mut row, _) = sheet.next().ok_or_else(invalid)??;
    let mut index = start;
    let (first_column, header) = loop {
        if index > line {
            return Err(invalid());
        }
        if index == line {
            if detect(&row)? != Some(source) {
                return Err(invalid());
            }
            let first = row
                .iter()
                .position(|s| !s.trim().is_empty())
                .ok_or_else(invalid)?;
            let last = row
                .iter()
                .rposition(|s| !s.trim().is_empty())
                .ok_or_else(invalid)?;
            break (
                first,
                row[first..=last]
                    .iter()
                    .map(|value| value.trim().to_owned())
                    .collect::<Vec<_>>(),
            );
        }
        prefix.push(row);
        (index, row, _) = sheet.next().ok_or_else(invalid)??;
    };
    let columns = Columns::locate(&header, source).ok_or_else(invalid)?;
    let mut table = SourceTable::new(&header, source, columns)?;
    let mut document = ParsedDocument {
        position: Some(SourcePosition::WorksheetRow(start)),
        source_type: Some(source),
        owner: crate::funding::header_owner(source, &prefix),
        ..Default::default()
    };
    let mut last = line;
    for record in sheet {
        let (index, row, info) = record?;
        if index <= last {
            return Err(invalid());
        }
        last = index;
        table.push(&mut document, index - start + 1, &row, first_column, &info)?;
    }
    crate::classify_rows(source, &mut document);
    crate::split_ccb_counterparty(source, &mut document);
    crate::drop_unpaid(source, &mut document);
    crate::coverage::verify(&mut document, &prefix);
    Ok(document)
}

#[cfg(test)]
mod guard_tests {
    use super::*;
    use std::io::Write as _;

    fn workbook() -> Vec<u8> {
        workbook_at(0)
    }

    fn workbook_at(start: u32) -> Vec<u8> {
        let mut book = rust_xlsxwriter::Workbook::new();
        let sheet = book.add_worksheet();
        sheet.write_string(start, 0, "交易时间").unwrap();
        sheet.write_string(start, 1, "金额").unwrap();
        sheet.write_string(start, 2, "交易单号").unwrap();
        sheet.write_string(start, 3, "商品").unwrap();
        sheet
            .write_string(start + 1, 0, "2025-10-31 11:00:00")
            .unwrap();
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
        sheet
            .write_row(
                0,
                0,
                [
                    "入账日期",
                    "交易卡号",
                    "收\n支",
                    "交易金额",
                    "入账币种",
                    "交易币种",
                    "入账金额",
                ],
            )
            .unwrap();
        sheet
            .write_row(
                1,
                0,
                [
                    "20250101",
                    "0000000000000101",
                    "借",
                    "70.07",
                    "美元",
                    "人民币",
                    "10.01",
                ],
            )
            .unwrap();
        sheet
            .write_row(
                2,
                0,
                [
                    "20250102",
                    "0000000000000101",
                    "贷",
                    "2.50",
                    "人民币",
                    "美元",
                    "17.51",
                ],
            )
            .unwrap();
        let doc = parse_xlsx(&book.save_to_buffer().unwrap()).unwrap();
        assert_eq!(
            doc.rows
                .iter()
                .map(|r| (r.amount.as_str(), r.currency.as_str()))
                .collect::<Vec<_>>(),
            [("-10.01", "USD"), ("17.51", "CNY")]
        );
        let original: serde_json::Value =
            serde_json::from_str(doc.rows[0].original.json().unwrap()).unwrap();
        assert_eq!(original["交易金额"], "70.07");
        assert_eq!(original["入账币种"], "美元");
    }

    #[test]
    fn debit_workbook_uses_currency_from_each_row() {
        let mut book = rust_xlsxwriter::Workbook::new();
        let sheet = book.add_worksheet();
        sheet
            .write_row(
                0,
                0,
                [
                    "序号",
                    "币别",
                    "交易日期",
                    "交易金额",
                    "账户余额",
                    "对方账号与户名",
                ],
            )
            .unwrap();
        for (index, name) in ["人民币元", "美元", "港币", "日元"].iter().enumerate() {
            sheet
                .write_row(
                    index as u32 + 1,
                    0,
                    ["1", *name, "20260103", "-28", "", "9900/茶馆"],
                )
                .unwrap();
        }
        let doc = parse_xlsx(&book.save_to_buffer().unwrap()).unwrap();
        assert_eq!(
            doc.rows
                .iter()
                .map(|r| r.currency.as_str())
                .collect::<Vec<_>>(),
            ["CNY", "USD", "HKD", "JPY"]
        );
    }

    #[test]
    fn worksheet_location_keeps_leading_blank_rows() {
        let doc = parse_xlsx(&workbook_at(9)).unwrap();
        assert!(matches!(
            doc.position,
            Some(crate::SourcePosition::WorksheetRow(9))
        ));
        assert_eq!(doc.rows[0].line, 2);
        assert_eq!(doc.rows[0].source_line(doc.position), 11);
    }

    #[test]
    fn accepts_real_workbook() {
        assert!(guard_archive(&workbook()).is_ok());
        let doc = parse_xlsx(&workbook()).unwrap();
        assert_eq!(doc.rows[0].note, " 咖啡 ");
        assert!(doc.rows[0].original.json().unwrap().contains("28.00"));
        assert!(doc.rows[0]
            .original
            .json()
            .unwrap()
            .contains("100000000000000000000"));
    }

    #[test]
    fn rejects_declared_volume_over_limit() {
        let err = guard_archive_with_limits(&workbook(), 1024, MAX_COMPRESSION_RATIO).unwrap_err();
        assert_eq!(err.code, "import_archive_bomb");
    }

    #[test]
    fn rejects_high_ratio() {
        let err =
            guard_archive_with_limits(&stored_archive(2 * 1024 * 1024), MAX_UNCOMPRESSED_BYTES, 0)
                .unwrap_err();
        assert_eq!(err.code, "import_archive_bomb");
    }

    #[test]
    fn rejects_non_zip_bytes() {
        let err = guard_archive(b"not a zip").unwrap_err();
        assert_eq!(err.code, "import_parse_failed");
    }

    #[test]
    fn broken_xml_after_data_and_doctype_are_not_accepted() {
        let input = workbook();
        for doctype in [false, true] {
            let mut original = zip::ZipArchive::new(Cursor::new(&input)).unwrap();
            let mut copy = zip::ZipWriter::new(Cursor::new(Vec::new()));
            for i in 0..original.len() {
                let mut entry = original.by_index(i).unwrap();
                if entry.name().unwrap() != "xl/worksheets/sheet1.xml" {
                    copy.raw_copy_file(entry).unwrap();
                    continue;
                }
                let mut xml = String::new();
                std::io::Read::read_to_string(&mut entry, &mut xml).unwrap();
                let changed = if doctype {
                    xml.replace("<worksheet ", "<!DOCTYPE worksheet><worksheet ")
                } else {
                    xml.replace("</worksheet>", "</wrong>")
                };
                assert_ne!(xml, changed);
                copy.start_file(
                    entry.name().unwrap(),
                    zip::write::SimpleFileOptions::default(),
                )
                .unwrap();
                copy.write_all(changed.as_bytes()).unwrap();
            }
            assert_eq!(
                parse_xlsx(&copy.finish().unwrap().into_inner())
                    .unwrap_err()
                    .code,
                "import_parse_failed"
            );
        }
    }
}
