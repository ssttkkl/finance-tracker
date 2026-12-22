//! 统一错误：状态码 + 稳定错误码 + 可选细节。
//!
//! 错误码统一 `snake_case`，按域前缀分组（`auth_*`、`ledger_*`、`import_*`、`storage_*`）。

use serde_json::Value;

pub type FtResult<T> = Result<T, FtError>;

#[derive(Debug, Clone)]
pub struct FtError {
    pub status: u16,
    pub code: &'static str,
    pub details: Option<Value>,
}

impl FtError {
    pub fn new(status: u16, code: &'static str) -> Self {
        Self {
            status,
            code,
            details: None,
        }
    }

    pub fn bad_request(code: &'static str) -> Self {
        Self::new(400, code)
    }

    pub fn unauthorized(code: &'static str) -> Self {
        Self::new(401, code)
    }

    pub fn forbidden(code: &'static str) -> Self {
        Self::new(403, code)
    }

    pub fn not_found(code: &'static str) -> Self {
        Self::new(404, code)
    }

    pub fn conflict(code: &'static str) -> Self {
        Self::new(409, code)
    }

    pub fn internal(code: &'static str) -> Self {
        Self::new(500, code)
    }

    pub fn with_details(mut self, details: Value) -> Self {
        self.details = Some(details);
        self
    }
}

impl std::fmt::Display for FtError {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        write!(f, "{} ({})", self.code, self.status)
    }
}

impl std::error::Error for FtError {}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn keeps_status_and_code() {
        let err = FtError::conflict("ledger_version_mismatch");
        assert_eq!(err.status, 409);
        assert_eq!(err.code, "ledger_version_mismatch");
    }
}
