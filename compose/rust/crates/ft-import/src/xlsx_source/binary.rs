//! calamine 打开 XLS 时会立即构造整份工作簿。探测只读取 BIFF8 目录、表头文本
//! 及它引用的共享字符串，日期、数字和全部业务行由正式解析器处理。
use super::{detect, invalid, unrecognized, FtResult, SourceType, HEADER_BYTES, HEADER_ROWS};
use std::io::{BufRead, Cursor, Read, Seek, SeekFrom};

const BOUND_SHEET: u16 = 0x0085;
const SST: u16 = 0x00fc;
const CONTINUE: u16 = 0x003c;
const LABEL_SST: u16 = 0x00fd;
const LABEL: u16 = 0x0204;
const RSTRING: u16 = 0x00d6;
const EOF: u16 = 0x000a;
// Number、RK、MulRK、BoolErr、Formula、Blank 和 MulBlank 都带行列位置。
const OTHER_CELLS: [u16; 7] = [0x0203, 0x027e, 0x00bd, 0x0205, 0x0006, 0x0201, 0x00be];

fn take<const N: usize>(input: &mut impl Read) -> FtResult<[u8; N]> {
    let mut buf = [0; N];
    input.read_exact(&mut buf).map_err(|_| invalid())?;
    Ok(buf)
}

fn record(input: &mut impl Read) -> FtResult<(u16, Vec<u8>)> {
    let tag = u16::from_le_bytes(take(input)?);
    let size = u16::from_le_bytes(take(input)?);
    let mut data = vec![0; size as usize];
    input.read_exact(&mut data).map_err(|_| invalid())?;
    Ok((tag, data))
}

// XLUnicodeRichExtendedString 的字符数据跨 CONTINUE 时可以切换字符宽度。
struct Strings<R> {
    stream: R,
    block: Cursor<Vec<u8>>,
    decoded: Vec<String>,
}

impl<R: Read> Strings<R> {
    fn advance(&mut self) -> FtResult<()> {
        let (tag, data) = record(&mut self.stream)?;
        if tag != CONTINUE || data.is_empty() {
            return Err(invalid());
        }
        self.block = Cursor::new(data);
        Ok(())
    }

    fn get(&mut self, index: usize) -> FtResult<&str> {
        while self.decoded.len() <= index {
            if self.block.fill_buf().map_err(|_| invalid())?.is_empty() {
                self.advance()?;
            }
            let count = u16::from_le_bytes(take(&mut self.block)?);
            let [flags] = take(&mut self.block)?;
            let runs = if flags & 8 != 0 {
                u16::from_le_bytes(take(&mut self.block)?)
            } else {
                0
            };
            let extra = if flags & 4 != 0 {
                u32::from_le_bytes(take(&mut self.block)?)
            } else {
                0
            };
            let mut wide = flags & 1 != 0;
            let mut chars = Vec::with_capacity(count.into());
            for _ in 0..count {
                if self.block.fill_buf().map_err(|_| invalid())?.is_empty() {
                    self.advance()?;
                    wide = take::<1>(&mut self.block)?[0] & 1 != 0;
                }
                chars.push(if wide {
                    u16::from_le_bytes(take(&mut self.block)?)
                } else {
                    u16::from(take::<1>(&mut self.block)?[0])
                });
            }
            let mut skip = usize::from(runs) * 4 + extra as usize;
            while skip > 0 {
                let len = self.block.fill_buf().map_err(|_| invalid())?.len();
                if len == 0 {
                    self.advance()?;
                } else {
                    let n = len.min(skip);
                    self.block.consume(n);
                    skip -= n;
                }
            }
            self.decoded
                .push(String::from_utf16(&chars).map_err(|_| invalid())?);
        }
        Ok(&self.decoded[index])
    }
}

pub(super) fn probe(bytes: &[u8]) -> FtResult<(usize, usize, SourceType)> {
    let mut file = cfb::CompoundFile::open(Cursor::new(bytes)).map_err(|_| invalid())?;
    let path = if file.is_stream("/Workbook") {
        "/Workbook"
    } else {
        "/Book"
    };
    let mut globals = file
        .open_stream(path)
        .map_err(|_| invalid())?
        .take(HEADER_BYTES as u64);
    let mut offsets = Vec::new();
    let table = loop {
        let (tag, data) = record(&mut globals)?;
        match tag {
            BOUND_SHEET => {
                let offset = u32::from_le_bytes(take(&mut data.as_slice())?);
                offsets.push((*data.get(5).ok_or_else(invalid)? == 0).then_some(offset));
            }
            SST => break data.get(8..).ok_or_else(invalid)?.to_vec(),
            EOF => break Vec::new(),
            _ => {}
        }
    };
    let mut strings = Strings {
        stream: globals,
        block: Cursor::new(table),
        decoded: Vec::new(),
    };
    let mut sheet = file.open_stream(path).map_err(|_| invalid())?;
    let mut selected = None;
    for (index, offset) in offsets.into_iter().enumerate() {
        let Some(offset) = offset else { continue };
        sheet
            .seek(SeekFrom::Start(offset.into()))
            .map_err(|_| invalid())?;
        let mut input = (&mut sheet).take(HEADER_BYTES as u64);
        let mut line = 0;
        let mut labels = Vec::new();
        let mut remaining = HEADER_BYTES;
        while input.limit() >= 4 {
            let (tag, data) = match record(&mut input) {
                Err(_) if input.limit() == 0 => break,
                result => result?,
            };
            // 只看带位置的单元格。ROW 元数据可能先于一整组单元格出现。
            let text = matches!(tag, LABEL_SST | LABEL | RSTRING);
            if !text && tag != EOF && !OTHER_CELLS.contains(&tag) {
                continue;
            }
            let mut data = data.as_slice();
            let row = if tag == EOF {
                HEADER_ROWS
            } else {
                u16::from_le_bytes(take(&mut data)?) as usize
            };
            if row != line || tag == EOF {
                if let Some(source) = detect(&labels)? {
                    match selected {
                        Some((_, _, previous)) if previous != source => return Err(unrecognized()),
                        None => selected = Some((index, line, source)),
                        _ => {}
                    }
                    break;
                }
                if row >= HEADER_ROWS {
                    break;
                }
                labels.clear();
                line = row;
            }
            if !text {
                continue;
            }
            let _column_and_style = take::<4>(&mut data)?;
            let mut inline;
            let value = if tag == LABEL_SST {
                strings.get(u32::from_le_bytes(take(&mut data)?) as usize)?
            } else {
                inline = Strings {
                    stream: std::io::empty(),
                    block: Cursor::new(data.to_vec()),
                    decoded: Vec::new(),
                };
                inline.get(0)?
            };
            remaining = remaining
                .checked_sub(value.len())
                .ok_or_else(unrecognized)?;
            labels.push(value.to_owned());
        }
    }
    selected.ok_or_else(unrecognized)
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::io::Write;

    #[test]
    fn shared_string_continuation_respects_the_probe_budget() {
        // 同一个字符串首段是单字节 A，后半段为双字节“雪”。
        let continuation = [0x3c, 0, 3, 0, 1, 0xea, 0x96];
        let strings = |limit| Strings {
            stream: continuation.as_slice().take(limit),
            block: Cursor::new(vec![2, 0, 0, b'A']),
            decoded: Vec::new(),
        };
        assert_eq!(strings(7).get(0).unwrap(), "A雪");
        assert_eq!(strings(6).get(0).unwrap_err().code, "import_parse_failed");
    }

    #[test]
    fn header_ends_before_numeric_rows_and_ignores_chart_sheets() {
        let mut archive = cfb::CompoundFile::create(Cursor::new(Vec::new())).unwrap();
        {
            let mut stream = archive.create_stream("/Workbook").unwrap();
            for (start, kind) in [(255, 2), (32, 0)] {
                stream
                    .write_all(&[0x85, 0, 10, 0, start, 0, 0, 0, 0, kind, 1, 0, 65, 0])
                    .unwrap();
            }
            stream.write_all(&[10, 0, 0, 0]).unwrap();
            for (i, label) in ["交易时间", "金额", "交易单号"].iter().enumerate() {
                let chars = label.encode_utf16();
                let len = chars.clone().count() as u8;
                stream
                    .write_all(&[4, 2, 9 + len * 2, 0, 0, 0, i as u8, 0, 0, 0, len, 0, 1])
                    .unwrap();
                for ch in chars {
                    stream.write_all(&ch.to_le_bytes()).unwrap();
                }
            }
            // 第一条数值单元格应结束表头探测。正式解析时才读取后续记录。
            stream
                .write_all(&[3, 2, 14, 0, 1, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0])
                .unwrap();
        }
        let bytes = archive.into_inner().into_inner();
        assert_eq!(probe(&bytes).unwrap(), (1, 0, SourceType::Wechat));
    }
}
