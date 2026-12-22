//! 金额：`rust_decimal::Decimal` 的领域包装。
//!
//! 口径（对齐既有实现）：
//! - 精度上限 28 位有效数字（`Decimal` 的 96 位尾数），小数位上限 18（对齐 `numeric(38,18)`）。
//! - 规范化文本不使用指数形式；负零保留符号位。
//! - 比较按数值，`PartialEq` 按规范化文本（`1.0` 与 `1.00` 视为同一金额）。

use std::fmt;
use std::str::FromStr;

use rust_decimal::Decimal;

use crate::error::{FtError, FtResult};

/// 小数位上限，对齐 `numeric(38,18)`。
pub const MAX_SCALE: u32 = 18;
/// 有效数字上限，来自 `Decimal` 的尾数位宽。
pub const MAX_PRECISION: u32 = 28;

/// 金额。`rust_decimal::Decimal` 会把 `-0` 归一成 `0`，而账本要保留负零的符号位，
/// 因此额外携带一个 `negative_zero` 标记。
#[derive(Debug, Clone, Copy)]
pub struct Money {
    value: Decimal,
    negative_zero: bool,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum Dialect {
    Sqlite,
    Postgres,
}

impl Money {
    pub fn zero() -> Self {
        Self {
            value: Decimal::ZERO,
            negative_zero: false,
        }
    }

    pub fn from_decimal(value: Decimal) -> FtResult<Self> {
        check_limits(value)?;
        Ok(Self {
            value,
            negative_zero: false,
        })
    }

    /// 解析十进制文本。接受指数形式（`1E+3`、`1e-3`），拒绝 NaN/∞/空串。
    pub fn parse(text: &str) -> FtResult<Self> {
        let trimmed = text.trim();
        if trimmed.is_empty() {
            return Err(FtError::bad_request("cash_amount_invalid"));
        }
        let value = Decimal::from_str(trimmed)
            .or_else(|_| Decimal::from_scientific(trimmed))
            .or_else(|_| Decimal::from_str_exact(trimmed))
            .map_err(|_| FtError::bad_request("cash_amount_invalid"))?;
        check_limits(value)?;
        let negative_zero = value.is_zero() && trimmed.starts_with('-');
        Ok(Self {
            value,
            negative_zero,
        })
    }

    pub fn decimal(&self) -> Decimal {
        self.value
    }

    pub fn is_zero(&self) -> bool {
        self.value.is_zero()
    }

    pub fn is_negative(&self) -> bool {
        self.negative_zero || self.value.is_sign_negative()
    }

    /// 规范化文本：无指数形式；零值按符号位输出 `0` 或 `-0`。
    pub fn canonical_text(&self) -> String {
        let normalized = self.value.normalize();
        if normalized.is_zero() {
            return if self.negative_zero {
                "-0".to_string()
            } else {
                "0".to_string()
            };
        }
        let sign = if self.value.is_sign_negative() {
            "-"
        } else {
            ""
        };
        format!("{sign}{}", normalized.abs())
    }

    /// 落库文本：SQLite 直接存规范化文本；PostgreSQL 零值统一写 `0`（`numeric` 不保留负零）。
    pub fn stored_text(&self, dialect: Dialect) -> String {
        match dialect {
            Dialect::Sqlite => self.canonical_text(),
            Dialect::Postgres => {
                let normalized = self.value.normalize();
                if normalized.is_zero() {
                    "0".to_string()
                } else {
                    let sign = if self.value.is_sign_negative() {
                        "-"
                    } else {
                        ""
                    };
                    format!("{sign}{}", normalized.abs())
                }
            }
        }
    }

    /// 从数据库读回的文本。`numeric` 可能带尾零，统一走解析再规范化。
    pub fn from_stored_text(text: &str) -> FtResult<Self> {
        Self::parse(text)
    }

    /// 转 18 位小数文本（投资读取路径的既有口径）。
    pub fn scaled_18_text(&self) -> String {
        let mut value = self.value;
        if value.scale() < MAX_SCALE {
            value.rescale(MAX_SCALE);
        }
        let sign = if self.is_negative() { "-" } else { "" };
        format!("{sign}{}", value.abs())
    }
}

fn check_limits(value: Decimal) -> FtResult<()> {
    if value.scale() > MAX_SCALE {
        return Err(FtError::bad_request("cash_amount_out_of_range"));
    }
    // 有效数字：去掉小数位后的整数位数 + 小数位数
    let mantissa_digits = digits(value.mantissa().unsigned_abs());
    if mantissa_digits > MAX_PRECISION {
        return Err(FtError::bad_request("cash_amount_out_of_range"));
    }
    Ok(())
}

fn digits(mut value: u128) -> u32 {
    if value == 0 {
        return 1;
    }
    let mut count = 0;
    while value > 0 {
        value /= 10;
        count += 1;
    }
    count
}

impl PartialEq for Money {
    fn eq(&self, other: &Self) -> bool {
        self.canonical_text() == other.canonical_text()
    }
}

impl Eq for Money {}

impl fmt::Display for Money {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str(&self.canonical_text())
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn parses_plain_and_scientific() {
        assert_eq!(Money::parse("1234.5").unwrap().canonical_text(), "1234.5");
        assert_eq!(Money::parse("1E+3").unwrap().canonical_text(), "1000");
        assert_eq!(Money::parse("1.500").unwrap().canonical_text(), "1.5");
        assert_eq!(Money::parse(" 7 ").unwrap().canonical_text(), "7");
    }

    #[test]
    fn keeps_negative_zero() {
        let value = Money::parse("-0").unwrap();
        assert!(value.is_zero());
        assert!(value.is_negative());
        assert_eq!(value.canonical_text(), "-0");
        assert_eq!(value.stored_text(Dialect::Postgres), "0");
        assert_eq!(value.stored_text(Dialect::Sqlite), "-0");
    }

    #[test]
    fn equality_is_by_value() {
        assert_eq!(Money::parse("1.0").unwrap(), Money::parse("1.00").unwrap());
        assert_ne!(Money::parse("1").unwrap(), Money::parse("-1").unwrap());
    }

    #[test]
    fn rejects_out_of_range() {
        // 29 位有效数字超过 Decimal 尾数
        assert_eq!(
            Money::parse("12345678901234567890123456789")
                .unwrap_err()
                .code,
            "cash_amount_out_of_range"
        );
        // 19 位小数超过 numeric(38,18)
        assert_eq!(
            Money::parse("0.1234567890123456789").unwrap_err().code,
            "cash_amount_out_of_range"
        );
    }

    #[test]
    fn rejects_garbage() {
        for text in ["", "   ", "abc", "NaN", "Infinity"] {
            assert_eq!(
                Money::parse(text).unwrap_err().code,
                "cash_amount_invalid",
                "{text}"
            );
        }
    }

    #[test]
    fn scales_to_18_places() {
        assert_eq!(
            Money::parse("2.5").unwrap().scaled_18_text(),
            "2.500000000000000000"
        );
        assert_eq!(
            Money::parse("-0").unwrap().scaled_18_text(),
            "-0.000000000000000000"
        );
    }
}
