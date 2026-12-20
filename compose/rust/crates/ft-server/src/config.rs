//! 环境配置与启动校验：一次解析，失败即拒绝启动。

use std::net::SocketAddr;

use ft_core::error::{FtError, FtResult};

#[derive(Clone)]
pub struct Config {
    pub bind: SocketAddr,
    pub database_url: String,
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
    pub web_origins: Vec<String>,
    /// 助手推理后端；未配置时助手的两个入口都返回 503。
    pub assistant_base_url: Option<String>,
    pub assistant_max_context_bytes: usize,
}

pub const DEFAULT_SESSION_TTL_SECONDS: i64 = 30 * 86_400;
pub const DEFAULT_PAGE_LIMIT: usize = 500;
pub const DEFAULT_PAGE_MAX_BYTES: usize = 256 * 1024;
pub const DEFAULT_MAX_UPLOAD_BYTES: u64 = 64 * 1024 * 1024;
pub const DEFAULT_MAX_ROWS: usize = 100_000;

impl Config {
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
        if staging_backend == "memory" && std::env::var("FT_IMPORT_STAGING_ALLOW_MEMORY").ok().as_deref() != Some("1") {
            return Err(FtError::new(500, "import_session_storage_config_invalid"));
        }
        let r2 = (staging_backend == "r2")
            .then(|| crate::import::R2::load(|name| std::env::var(name).ok()).map(std::sync::Arc::new))
            .transpose()?;
        let staging_ttl_seconds = parse_i64("FT_IMPORT_STAGING_TTL_SECONDS", 1_800)?;
        if !(1..=1_800).contains(&staging_ttl_seconds) {
            return Err(FtError::new(500, "import_session_storage_config_invalid"));
        }
        let invalid = || FtError::new(500, "import_session_storage_config_invalid");
        let sweep = |name, default| parse_i64(name, default).ok().filter(|n| *n > 0).ok_or_else(invalid);
        let sweep_interval = std::time::Duration::from_secs(sweep("FT_IMPORT_STAGING_SWEEP_SECONDS", 30)? as u64);
        std::time::Instant::now().checked_add(sweep_interval).ok_or_else(invalid)?;
        let sweep_page_size = usize::try_from(sweep("FT_IMPORT_STAGING_SWEEP_PAGE_SIZE", 100)?).map_err(|_| invalid())?;
        let max_upload_bytes = parse_i64("FT_IMPORT_MAX_UPLOAD_BYTES", DEFAULT_MAX_UPLOAD_BYTES as i64)?;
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
            session_ttl_seconds,
            page_limit: page_limit as usize,
            page_max_bytes: page_max_bytes as usize,
            r2,
            staging_ttl_seconds,
            sweep_interval,
            sweep_page_size,
            max_upload_bytes: max_upload_bytes as u64,
            max_rows: max_rows as usize,
            web_origins: std::env::var("FT_WEB_ORIGIN")
                .ok()
                .map(|value| {
                    value
                        .split(',')
                        .map(|item| item.trim().trim_end_matches('/').to_string())
                        .filter(|item| !item.is_empty())
                        .collect()
                })
                .unwrap_or_default(),
            assistant_base_url: std::env::var("FT_ASSISTANT_BASE_URL").ok(),
            assistant_max_context_bytes: 8 * 1024 * 1024,
        })
    }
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
