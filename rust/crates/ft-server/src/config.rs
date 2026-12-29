//! 环境配置与启动校验：一次解析，失败即拒绝启动。

use axum::http::{uri::Authority, HeaderValue};
use std::net::{Ipv4Addr, Ipv6Addr, SocketAddr};

use ft_core::error::{FtError, FtResult};
use ft_store::migrate::PostgresStartup;

#[derive(Clone)]
pub struct Config {
    pub bind: SocketAddr,
    pub database_url: String,
    pub postgres_startup: PostgresStartup,
    pub session_ttl_seconds: i64,
    pub page_limit: usize,
    pub page_max_bytes: usize,
    pub r2: Option<std::sync::Arc<crate::import::R2>>,
    pub staging_ttl_seconds: i64,
    pub sweep_interval: std::time::Duration,
    pub sweep_page_size: usize,
    /// 单文件上传字节上限。
    pub max_upload_bytes: u64,
    /// 单文件行数上限。
    pub max_rows: usize,
    /// 允许跨源访问的站点来源（逗号分隔）；为空表示不开启 CORS。
    pub web_origins: Vec<HeaderValue>,
    admins: std::collections::HashSet<String>,
    pub assistant: std::sync::Arc<crate::assistant::Runtime>,
}

pub const DEFAULT_SESSION_TTL_SECONDS: i64 = 30 * 86_400;
pub const DEFAULT_PAGE_LIMIT: usize = 500;
pub const DEFAULT_PAGE_MAX_BYTES: usize = 256 * 1024;
pub const DEFAULT_MAX_UPLOAD_BYTES: u64 = 64 * 1024 * 1024;
pub const DEFAULT_MAX_ROWS: usize = 100_000;

impl Config {
    pub fn is_admin(&self, id: &str) -> bool {
        self.admins.contains(id)
    }
    pub fn from_env() -> FtResult<Self> {
        let bind = match std::env::var("FT_BIND") {
            Ok(value) => value
                .parse()
                .map_err(|_| FtError::new(500, "config_invalid_bind"))?,
            Err(_) => "127.0.0.1:8080"
                .parse()
                .map_err(|_| FtError::new(500, "config_invalid_bind"))?,
        };
        let database_url = std::env::var("FT_DATABASE_URL")
            .map_err(|_| FtError::new(500, "config_missing_database_url"))?;
        if !(database_url.starts_with("sqlite:")
            || database_url.starts_with("postgresql:")
            || database_url.starts_with("postgres:"))
        {
            return Err(FtError::new(500, "storage_config_invalid"));
        }
        let session_ttl_seconds = parse_i64("FT_SESSION_TTL_SECONDS", DEFAULT_SESSION_TTL_SECONDS)?;
        if !(60..=365 * 86_400).contains(&session_ttl_seconds) {
            return Err(FtError::new(500, "config_invalid_session_ttl"));
        }
        let page_limit = parse_i64("FT_PAGE_LIMIT", DEFAULT_PAGE_LIMIT as i64)?;
        if !(1..=5_000).contains(&page_limit) {
            return Err(FtError::new(500, "config_invalid_page_limit"));
        }
        let page_max_bytes = parse_i64("FT_PAGE_MAX_BYTES", DEFAULT_PAGE_MAX_BYTES as i64)?;
        if !(4_096..=4 * 1024 * 1024).contains(&page_max_bytes) {
            return Err(FtError::new(500, "config_invalid_page_max_bytes"));
        }
        let staging_backend = std::env::var("FT_IMPORT_STAGING_BACKEND")
            .map_err(|_| FtError::new(500, "import_session_storage_config_invalid"))?;
        if staging_backend != "memory" && staging_backend != "r2" {
            return Err(FtError::new(500, "import_session_storage_config_invalid"));
        }
        if staging_backend == "memory"
            && std::env::var("FT_IMPORT_STAGING_ALLOW_MEMORY")
                .ok()
                .as_deref()
                != Some("1")
        {
            return Err(FtError::new(500, "import_session_storage_config_invalid"));
        }
        let r2 = (staging_backend == "r2")
            .then(|| {
                crate::import::R2::load(|name| std::env::var(name).ok()).map(std::sync::Arc::new)
            })
            .transpose()?;
        let staging_ttl_seconds = parse_i64("FT_IMPORT_STAGING_TTL_SECONDS", 1_800)?;
        if !(1..=1_800).contains(&staging_ttl_seconds) {
            return Err(FtError::new(500, "import_session_storage_config_invalid"));
        }
        let invalid = || FtError::new(500, "import_session_storage_config_invalid");
        let sweep = |name, default| {
            parse_i64(name, default)
                .ok()
                .filter(|n| *n > 0)
                .ok_or_else(invalid)
        };
        let sweep_interval =
            std::time::Duration::from_secs(sweep("FT_IMPORT_STAGING_SWEEP_SECONDS", 30)? as u64);
        std::time::Instant::now()
            .checked_add(sweep_interval)
            .ok_or_else(invalid)?;
        let sweep_page_size = usize::try_from(sweep("FT_IMPORT_STAGING_SWEEP_PAGE_SIZE", 100)?)
            .map_err(|_| invalid())?;
        let max_upload_bytes = parse_i64(
            "FT_IMPORT_MAX_UPLOAD_BYTES",
            DEFAULT_MAX_UPLOAD_BYTES as i64,
        )?;
        if !(1_024..=256 * 1024 * 1024).contains(&max_upload_bytes) {
            return Err(FtError::new(500, "import_upload_limit_invalid"));
        }
        let max_rows = parse_i64("FT_IMPORT_MAX_ROWS", DEFAULT_MAX_ROWS as i64)?;
        if !(1..=1_000_000).contains(&max_rows) {
            return Err(FtError::new(500, "import_upload_limit_invalid"));
        }
        Ok(Self {
            bind,
            database_url,
            postgres_startup: if std::env::var("RENDER").as_deref() == Ok("true") {
                PostgresStartup::Upgrade
            } else {
                PostgresStartup::ValidateOnly
            },
            session_ttl_seconds,
            page_limit: page_limit as usize,
            page_max_bytes: page_max_bytes as usize,
            r2,
            staging_ttl_seconds,
            sweep_interval,
            sweep_page_size,
            max_upload_bytes: max_upload_bytes as u64,
            max_rows: max_rows as usize,
            web_origins: match std::env::var("FT_WEB_ORIGIN") {
                Ok(value) if !value.trim().is_empty() => {
                    value.split(',').map(web_origin).collect::<FtResult<_>>()?
                }
                Err(std::env::VarError::NotUnicode(_)) => return Err(invalid_origin()),
                _ => Vec::new(),
            },
            admins: std::env::var("FT_ADMIN_USER_IDS")
                .unwrap_or_default()
                .split(',')
                .map(str::trim)
                .filter(|s| !s.is_empty())
                .map(str::to_owned)
                .collect(),
            assistant: std::sync::Arc::new(crate::assistant::Runtime::from_env()?),
        })
    }
}

fn invalid_origin() -> FtError {
    FtError::new(500, "config_invalid_web_origin")
}

fn https_host(host: &str) -> bool {
    if let Some(address) = host.strip_prefix('[').and_then(|s| s.strip_suffix(']')) {
        return !address.contains('.') && address.parse::<Ipv6Addr>().is_ok();
    }
    let domain = host.strip_suffix('.').unwrap_or(host);
    // 数字结尾的主机按浏览器规则属于 IPv4，只接受标准点分十进制。
    let last = domain
        .rsplit('.')
        .next()
        .unwrap_or_default()
        .to_ascii_lowercase();
    if last.bytes().all(|b| b.is_ascii_digit())
        || last
            .strip_prefix("0x")
            .is_some_and(|n| n.bytes().all(|b| b.is_ascii_hexdigit()))
    {
        return host.parse::<Ipv4Addr>().is_ok();
    }
    domain.len() <= 253
        && domain.split('.').all(|label| {
            (1..=63).contains(&label.len())
                && !label.starts_with('-')
                && !label.ends_with('-')
                && label
                    .bytes()
                    .all(|b| b.is_ascii_alphanumeric() || b == b'-')
        })
}

fn web_origin(raw: &str) -> FtResult<HeaderValue> {
    let raw = raw.trim();
    let origin = raw.strip_suffix('/').unwrap_or(raw);
    let (scheme, address) = origin.split_once("://").ok_or_else(invalid_origin)?;
    let authority = address.parse::<Authority>().map_err(|_| invalid_origin())?;
    let host = authority.host();
    let suffix = address.strip_prefix(host).ok_or_else(invalid_origin)?;
    let port = match suffix {
        "" => None,
        _ => {
            let value = suffix.strip_prefix(':').ok_or_else(invalid_origin)?;
            let number = value.parse::<u16>().map_err(|_| invalid_origin())?;
            if number == 0 || number.to_string() != value {
                return Err(invalid_origin());
            }
            Some(number)
        }
    };
    let allowed = match scheme.to_ascii_lowercase().as_str() {
        "https" => https_host(host),
        "http" if port.is_some() => {
            host.eq_ignore_ascii_case("localhost")
                || host
                    .parse::<Ipv4Addr>()
                    .is_ok_and(|ip| ip == Ipv4Addr::LOCALHOST || ip.is_private())
        }
        _ => false,
    };
    if !allowed {
        return Err(invalid_origin());
    }
    // 浏览器发送的是序列化后的来源，域名转小写，省略默认端口。
    let url = reqwest::Url::parse(origin).map_err(|_| invalid_origin())?;
    url.origin()
        .ascii_serialization()
        .parse()
        .map_err(|_| invalid_origin())
}

fn parse_i64(key: &str, default: i64) -> FtResult<i64> {
    match std::env::var(key) {
        Ok(value) => value
            .trim()
            .parse()
            .map_err(|_| FtError::new(500, "config_invalid_number")),
        Err(_) => Ok(default),
    }
}
