//! 解析进程不初始化数据库、HTTP 或日志。输入只包含本次解析所需的数据。
use crate::parsed_document::{document, Document};
use ft_core::{FtError, FtResult};
use ft_import::ParsedDocument;
use serde::{Deserialize, Serialize};
use std::{
    env,
    io::{self, Read, Write},
    process::Stdio,
    time::Duration,
};
use tokio::io::{AsyncReadExt, AsyncWriteExt};

const HEADER: usize = 16 * 1024;
const OUTPUT: usize = 64 * 1024 * 1024;
const INPUT: usize = 256 * 1024 * 1024;
const TIMEOUT_MS: u64 = 60_000;

#[derive(Serialize, Deserialize, Clone, Copy, PartialEq)]
#[serde(rename_all = "lowercase")]
pub(crate) enum Kind {
    Pdf,
    Xls,
    Xlsx,
    Probe,
}
impl Kind {
    fn arg(self) -> &'static str {
        match self {
            Self::Pdf | Self::Probe => "pdf",
            Self::Xls | Self::Xlsx => "xls",
        }
    }
}

#[derive(Serialize, Deserialize)]
#[serde(deny_unknown_fields)]
struct Header {
    kind: Kind,
    size: usize,
    max_rows: usize,
    password: Option<String>,
}

#[derive(Serialize, Deserialize)]
#[serde(untagged)]
enum Response<T> {
    Error { code: String },
    Document(T),
}

fn failed() -> FtError {
    FtError::new(503, "worker_failed")
}
fn unavailable() -> FtError {
    FtError::new(503, "pdfium_unavailable")
}
fn too_many() -> FtError {
    FtError::new(422, "import_rows_too_large")
}
fn too_large() -> FtError {
    FtError::new(413, "import_file_too_large")
}
fn worker_error(code: &str) -> FtError {
    const ERRORS: &[(u16, &str)] = &[
        (400, "import_parse_failed"),
        (400, "import_archive_bomb"),
        (400, "import_channel_unrecognized"),
        (413, "import_file_too_large"),
        (422, "import_pdf_password_required"),
        (422, "import_pdf_password_invalid"),
        (422, "import_pdf_invalid"),
        (422, "import_pdf_unreadable"),
        (422, "import_pdf_rows_empty"),
        (422, "import_rows_too_large"),
        (422, "import_session_draft_too_large"),
        (503, "pdfium_unavailable"),
        (503, "worker_timeout"),
    ];
    ERRORS
        .iter()
        .find(|(_, name)| *name == code)
        .map(|(status, name)| FtError::new(*status, name))
        .unwrap_or_else(failed)
}

fn timeout_ms() -> FtResult<u64> {
    match env::var("FT_PARSE_TIMEOUT_MS") {
        Err(env::VarError::NotPresent) => Ok(TIMEOUT_MS),
        value => value
            .ok()
            .and_then(|v| v.parse().ok())
            .filter(|v| (1..=TIMEOUT_MS).contains(v))
            .ok_or_else(|| FtError::internal("config_invalid_parse_timeout")),
    }
}

// 文件读取与解析共用名额。公开的就绪检查不占用上传容量。
static FILES: tokio::sync::Semaphore = tokio::sync::Semaphore::const_new(4);
static PROBE: tokio::sync::Semaphore = tokio::sync::Semaphore::const_new(1);

pub struct Input {
    _permit: tokio::sync::SemaphorePermit<'static>,
}

fn busy() -> FtError {
    FtError::new(503, "worker_busy")
}

impl Input {
    pub fn reserve() -> FtResult<Self> {
        Ok(Self {
            _permit: FILES.try_acquire().map_err(|_| busy())?,
        })
    }

    pub async fn read(&self, body: axum::body::Body, limit: usize) -> FtResult<axum::body::Bytes> {
        tokio::time::timeout(Duration::from_secs(60), axum::body::to_bytes(body, limit))
            .await
            .map_err(|_| FtError::new(408, "import_upload_timeout"))?
            .map_err(|_| too_large())
    }

    pub async fn parse(
        &self,
        kind: Kind,
        bytes: &[u8],
        password: Option<String>,
        max_rows: usize,
    ) -> FtResult<ParsedDocument> {
        run(kind, bytes, password, max_rows).await
    }
}

pub async fn probe() -> FtResult<()> {
    let _permit = PROBE.try_acquire().map_err(|_| busy())?;
    run(Kind::Probe, &[], None, 1).await.map(|_| ())
}

async fn run(
    kind: Kind,
    bytes: &[u8],
    password: Option<String>,
    max_rows: usize,
) -> FtResult<ParsedDocument> {
    if bytes.len() > INPUT
        || (kind == Kind::Pdf && bytes.len() > ft_import::pdf_source::MAX_PDF_BYTES)
    {
        return Err(too_large());
    }
    if password
        .as_ref()
        .is_some_and(|p| p.contains('\0') || p.chars().count() > 1024)
    {
        return Err(FtError::bad_request("import_files_invalid"));
    }
    let header = Header {
        kind,
        size: bytes.len(),
        password,
        max_rows,
    };
    let message = serde_json::to_vec(&header).map_err(|_| failed())?;
    if message.len() > HEADER {
        return Err(too_large());
    }
    let timeout = Duration::from_millis(timeout_ms()?);
    let mut command = tokio::process::Command::new(env::current_exe().map_err(|_| failed())?);
    command
        .env_clear()
        .args(["worker", "--kind", kind.arg()])
        .stdin(Stdio::piped())
        .stdout(Stdio::piped())
        .stderr(Stdio::null())
        .kill_on_drop(true);
    if let Some(path) = env::var_os("FT_PDFIUM_LIBRARY_PATH") {
        command.env("FT_PDFIUM_LIBRARY_PATH", path);
    }
    let mut child = command.spawn().map_err(|_| failed())?;
    let mut input = child.stdin.take().ok_or_else(failed)?;
    let mut output = child.stdout.take().ok_or_else(failed)?;
    let exchange = async {
        input.write_u32(message.len() as u32).await?;
        input.write_all(&message).await?;
        input.write_all(bytes).await?;
        drop(input);
        let size = output.read_u32().await? as usize;
        if size > OUTPUT {
            return Err(io::ErrorKind::InvalidData.into());
        }
        let mut buf = vec![0; size];
        output.read_exact(&mut buf).await?;
        if output
            .read_u8()
            .await
            .is_err_and(|e| e.kind() == io::ErrorKind::UnexpectedEof)
            && child.wait().await?.success()
        {
            Ok::<_, io::Error>(buf)
        } else {
            Err(io::ErrorKind::InvalidData.into())
        }
    };
    let buf = tokio::time::timeout(timeout, exchange)
        .await
        .map_err(|_| FtError::new(503, "worker_timeout"))?
        .map_err(|_| failed())?;
    match serde_json::from_slice::<Response<Document>>(&buf).map_err(|_| failed())? {
        Response::Document(doc) => doc.unpack(max_rows),
        Response::Error { code } => Err(worker_error(&code)),
    }
}

#[cfg(target_os = "macos")]
fn initial_mapping() -> io::Result<u64> {
    // macOS 启动时已映射共享缓存和大块保留地址空间，限制额外分配。
    let mut info = std::mem::MaybeUninit::<libc::proc_taskinfo>::uninit();
    let size = std::mem::size_of::<libc::proc_taskinfo>() as i32;
    // SAFETY: 查询当前进程，只有内核填满整个结构体后才读取。
    unsafe {
        if libc::proc_pidinfo(
            std::process::id() as i32,
            libc::PROC_PIDTASKINFO,
            0,
            info.as_mut_ptr().cast(),
            size,
        ) != size
        {
            return Err(io::Error::last_os_error());
        }
        Ok(info.assume_init().pti_virtual_size)
    }
}

#[cfg(unix)]
fn limit_resources() -> io::Result<()> {
    let memory = 1024_u64 * 1024 * 1024;
    #[cfg(target_os = "macos")]
    let memory = initial_mapping()?.saturating_add(memory);
    for (resource, maximum) in [
        (libc::RLIMIT_CORE, 0),
        (libc::RLIMIT_CPU, 61),
        (libc::RLIMIT_AS, memory),
    ] {
        let mut limits = libc::rlimit {
            rlim_cur: 0,
            rlim_max: 0,
        };
        // SAFETY: 两次系统调用只在当前单线程解析进程内读写有效的 rlimit 结构体。
        if unsafe { libc::getrlimit(resource, &mut limits) } != 0 {
            return Err(io::Error::last_os_error());
        }
        limits.rlim_max = limits.rlim_max.min(maximum);
        limits.rlim_cur = limits.rlim_cur.min(limits.rlim_max);
        if unsafe { libc::setrlimit(resource, &limits) } != 0 {
            return Err(io::Error::last_os_error());
        }
    }
    Ok(())
}
#[cfg(not(unix))]
fn limit_resources() -> io::Result<()> {
    Err(io::ErrorKind::Unsupported.into())
}

pub fn child() -> io::Result<()> {
    limit_resources()?;
    let mut input = io::stdin().lock();
    let mut length = [0; 4];
    input.read_exact(&mut length)?;
    let size = u32::from_be_bytes(length) as usize;
    if size > HEADER {
        return Err(io::ErrorKind::InvalidData.into());
    }
    let mut header = vec![0; size];
    input.read_exact(&mut header)?;
    let request: Header = serde_json::from_slice(&header)?;
    if !env::args().skip(2).eq(["--kind", request.kind.arg()])
        || request.size > INPUT
        || request.max_rows == 0
        || request.max_rows > 1_000_000
    {
        return Err(io::ErrorKind::InvalidData.into());
    }
    let mut data = vec![0; request.size];
    input.read_exact(&mut data)?;
    if input.read(&mut [0])? != 0 {
        return Err(io::ErrorKind::InvalidData.into());
    }
    let parsed = process(request, &data);
    let mut body = io::Cursor::new(vec![0u8; OUTPUT].into_boxed_slice());
    encode(&parsed, &mut body)?;
    let n = body.position() as u32;
    let mut output = io::stdout().lock();
    output.write_all(&n.to_be_bytes())?;
    output.write_all(&body.get_ref()[..n as usize])?;
    output.flush()
}

fn encode(
    parsed: &FtResult<ParsedDocument>,
    mut body: &mut io::Cursor<Box<[u8]>>,
) -> io::Result<()> {
    let result = match parsed {
        Ok(doc) => Response::Document(document(doc)),
        Err(e) => Response::Error {
            code: e.code.to_owned(),
        },
    };
    if let Err(error) = serde_json::to_writer(&mut body, &result) {
        let code = if error.io_error_kind() == Some(io::ErrorKind::WriteZero) {
            "import_session_draft_too_large"
        } else {
            "import_parse_failed"
        };
        body.set_position(0);
        serde_json::to_writer(
            &mut body,
            &Response::<()>::Error {
                code: code.to_owned(),
            },
        )?;
    }
    Ok(())
}

fn process(header: Header, data: &[u8]) -> FtResult<ParsedDocument> {
    let doc = match header.kind {
        Kind::Pdf | Kind::Probe => pdf(&header, data)?,
        Kind::Xls => ft_import::xlsx_source::parse_xls(data)?,
        Kind::Xlsx => ft_import::xlsx_source::parse_xlsx(data)?,
    };
    if doc.rows.len() > header.max_rows {
        return Err(too_many());
    }
    Ok(doc)
}

fn pdf(header: &Header, data: &[u8]) -> FtResult<ParsedDocument> {
    use pdfium_render::prelude::*;
    let path = match env::var_os("FT_PDFIUM_LIBRARY_PATH") {
        Some(path) => std::path::PathBuf::from(path),
        None => env::current_exe()
            .map_err(|_| unavailable())?
            .with_file_name(Pdfium::pdfium_platform_library_name()),
    };
    if !path.is_absolute() {
        return Err(unavailable());
    }
    let pdfium = Pdfium::new(Pdfium::bind_to_library(path).map_err(|_| unavailable())?);
    if header.kind == Kind::Probe {
        return Ok(ParsedDocument::default());
    }
    if !data.starts_with(b"%PDF-") {
        return Err(FtError::new(422, "import_pdf_invalid"));
    }
    let password = header.password.as_deref().filter(|p| !p.is_empty());
    let unreadable = || FtError::new(422, "import_pdf_unreadable");
    let doc = pdfium
        .load_pdf_from_byte_slice(data, password)
        .map_err(|err| match err {
            PdfiumError::PdfiumLibraryInternalError(PdfiumInternalError::PasswordError) => {
                FtError::new(
                    422,
                    if password.is_some() {
                        "import_pdf_password_invalid"
                    } else {
                        "import_pdf_password_required"
                    },
                )
            }
            _ => unreadable(),
        })?;
    let mut remaining = OUTPUT;
    ft_import::pdf_source::parse_positioned_pages((0..doc.pages().len()).map(|index| {
        let page = doc.pages().get(index).map_err(|_| unreadable())?;
        let text = page.text().map_err(|_| unreadable())?;
        // 显示尺寸与旋转前的文字坐标不同。按内容顺序读取整页，避免裁掉末列。
        let count = usize::try_from(text.len()).map_err(|_| unreadable())?;
        // chars() 为该页分配一组 i32 索引。索引和取出的文字均受原有预算限制。
        if count >= remaining || count > OUTPUT / size_of::<i32>() {
            return Err(too_large());
        }
        remaining -= 1;
        let mut content = ft_import::pdf_source::Page::default();
        let mut run = String::new();
        let (mut first, mut last) = ([0.; 2], [0.; 2]);
        for glyph in text.chars().iter() {
            let ch = glyph.unicode_char().ok_or_else(unreadable)?;
            remaining = remaining.checked_sub(ch.len_utf8()).ok_or_else(too_large)?;
            if matches!(ch, '\n' | '\r')
                || (ch == ' ' && glyph.is_generated().map_err(|_| unreadable())?)
            {
                content.add_run(&run, first, last)?;
                run.clear();
                continue;
            }
            let (x, y) = glyph.origin().map_err(|_| unreadable())?;
            last = [x.value, y.value];
            if run.is_empty() {
                first = last;
            }
            run.push(ch);
        }
        content.add_run(&run, first, last)?;
        Ok(content)
    }))
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn worker_distinguishes_missing_original_from_full_output() {
        let csv = "微信支付账单明细
交易时间,交易类型,交易对方,商品,收/支,金额(元),支付方式,当前状态,交易单号,商户单号,备注
2023-01-31 18:47:09,转账,朋友,午饭,,7.40,银行卡,转账成功,WX01,M01,";
        let mut doc = ft_import::csv_source::parse_bytes(csv.as_bytes()).unwrap();
        let error = |doc, size| {
            let mut buf = io::Cursor::new(vec![0u8; size].into_boxed_slice());
            encode(&Ok(doc), &mut buf).unwrap();
            match serde_json::from_slice::<Response<Document>>(
                &buf.get_ref()[..buf.position() as usize],
            )
            .unwrap()
            {
                Response::Error { code } => code,
                _ => panic!("expected worker error"),
            }
        };
        assert_eq!(error(doc.clone(), 128), "import_session_draft_too_large");
        doc.rows[0].original = Default::default();
        assert_eq!(error(doc, 4096), "import_parse_failed");
    }
}
