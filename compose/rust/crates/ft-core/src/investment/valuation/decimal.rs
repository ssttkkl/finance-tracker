//! 估值乘积可超过账本的 18 位小数。每次运算按 28 位有效数字舍入到偶数。
use crate::cash::{trim, Amount};
use num_bigint::{BigInt, Sign};
use std::fmt;

const PRECISION: i32 = 28;
const MAX_INPUT: usize = 256;

#[derive(Clone, Debug, PartialEq, Eq)]
pub struct Decimal {
    coefficient: BigInt,
    exponent: i32,
    negative_zero: bool,
}

fn ten(n: i32) -> BigInt {
    debug_assert!(n >= 0);
    BigInt::from(10u8).pow(n as u32)
}

impl Decimal {
    pub(super) fn one() -> Self {
        Self {
            coefficient: BigInt::from(1),
            exponent: 0,
            negative_zero: false,
        }
    }

    // 上游即使返回极端指数，也不会触发无界的补零或幂运算。
    pub(super) fn price(raw: &str) -> Option<Self> {
        if raw.len() > MAX_INPUT {
            return None;
        }
        let raw = trim(raw);
        let negative = raw.starts_with('-');
        let unsigned = raw.strip_prefix(['+', '-']).unwrap_or(raw);
        let (mantissa, power) = match unsigned.split_once(['e', 'E']) {
            Some((m, p)) => (m, p.parse::<i32>().ok()?),
            None => (unsigned, 0),
        };
        let (whole, frac) = mantissa.split_once('.').unwrap_or((mantissa, ""));
        let digits = format!("{whole}{frac}");
        if digits.is_empty() || !digits.bytes().all(|c| c.is_ascii_digit()) {
            return None;
        }
        let exponent = power.checked_sub(frac.len() as i32)?;
        if exponent.unsigned_abs() > MAX_INPUT as u32 {
            return None;
        }
        let coefficient = digits.parse::<BigInt>().ok()?;
        Some(Self {
            negative_zero: negative && coefficient == BigInt::ZERO,
            coefficient: if negative { -coefficient } else { coefficient },
            exponent,
        })
    }

    pub(super) fn rate(raw: &str) -> Option<Self> {
        let rate = Self::price(raw)?;
        let value = Amount::from_fact(raw).ok()?;
        (!value.negative() && !value.is_zero()).then_some(rate)
    }

    fn negative(&self) -> bool {
        self.negative_zero || self.coefficient.sign() == Sign::Minus
    }

    fn rounded(coefficient: BigInt, mut exponent: i32, negative_zero: bool) -> Self {
        if coefficient == BigInt::ZERO {
            return Self {
                coefficient,
                exponent,
                negative_zero,
            };
        }
        let excess = coefficient.magnitude().to_str_radix(10).len() as i32 - PRECISION;
        let mut result = coefficient;
        if excess > 0 {
            let factor = ten(excess);
            let remainder = (&result % &factor).magnitude() * 2u8;
            result /= &factor;
            if &remainder > factor.magnitude()
                || (&remainder == factor.magnitude() && result.magnitude().bit(0))
            {
                result += if result.sign() == Sign::Minus { -1 } else { 1 };
            }
            exponent += excess;
            if result.magnitude().to_str_radix(10).len() as i32 > PRECISION {
                result /= 10;
                exponent += 1;
            }
        }
        Self {
            coefficient: result,
            exponent,
            negative_zero: false,
        }
    }

    pub(super) fn multiply(&self, other: &Self) -> Self {
        Self::rounded(
            &self.coefficient * &other.coefficient,
            self.exponent + other.exponent,
            self.negative() != other.negative(),
        )
    }

    pub(super) fn subtract(&self, other: &Self) -> Self {
        let exp = self.exponent.min(other.exponent);
        let a = &self.coefficient * ten(self.exponent - exp);
        let b = &other.coefficient * ten(other.exponent - exp);
        Self::rounded(a - b, exp, self.negative() && !other.negative())
    }
}

impl From<&Amount> for Decimal {
    fn from(value: &Amount) -> Self {
        let mut coefficient = value.scaled_units().clone();
        let mut exponent = -18;
        while exponent < 0 && (&coefficient % 10u8) == BigInt::ZERO {
            coefficient /= 10u8;
            exponent += 1;
        }
        Self {
            coefficient,
            exponent,
            negative_zero: false,
        }
    }
}

impl fmt::Display for Decimal {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        if self.negative() {
            f.write_str("-")?;
        }
        let digits = self.coefficient.magnitude().to_str_radix(10);
        if self.exponent >= 0 {
            f.write_str(&digits)?;
            if self.coefficient != BigInt::ZERO {
                f.write_str(&"0".repeat(self.exponent as usize))?;
            }
            return Ok(());
        }
        let scale = (-self.exponent) as usize;
        if scale >= digits.len() {
            return write!(f, "0.{}{}", "0".repeat(scale - digits.len()), digits);
        }
        let (whole, frac) = digits.split_at(digits.len() - scale);
        write!(f, "{whole}.{frac}")
    }
}
