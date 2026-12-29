use crate::{FtError, FtResult};
use num_bigint::BigInt;
use std::fmt;

// 与 DecimalCharacterData.kt 的 Unicode 14 十进制数字对齐。
pub const ZEROS: &[u32] = &[
    0x30, 0x660, 0x6f0, 0x7c0, 0x966, 0x9e6, 0xa66, 0xae6, 0xb66, 0xbe6, 0xc66, 0xce6, 0xd66,
    0xde6, 0xe50, 0xed0, 0xf20, 0x1040, 0x1090, 0x17e0, 0x1810, 0x1946, 0x19d0, 0x1a80, 0x1a90,
    0x1b50, 0x1bb0, 0x1c40, 0x1c50, 0xa620, 0xa8d0, 0xa900, 0xa9d0, 0xa9f0, 0xaa50, 0xabf0, 0xff10,
    0x104a0, 0x10d30, 0x11066, 0x110f0, 0x11136, 0x111d0, 0x112f0, 0x11450, 0x114d0, 0x11650,
    0x116c0, 0x11730, 0x118e0, 0x11950, 0x11c50, 0x11d50, 0x11da0, 0x16a60, 0x16ac0, 0x16b50,
    0x1d7ce, 0x1d7d8, 0x1d7e2, 0x1d7ec, 0x1d7f6, 0x1e140, 0x1e2f0, 0x1e950, 0x1fbf0,
];

pub(super) fn normalize(c: char) -> char {
    if c.is_ascii() {
        return c;
    }
    let point = c as u32;
    let n = ZEROS.partition_point(|z| *z <= point);
    char::from_digit(point - ZEROS[n - 1], 10).unwrap_or(c)
}

/// 读取和累加使用 10⁻¹⁸ 为单位的有符号整数。只有筛选参数受 20 位整数上限约束。
#[derive(Clone, Debug, Default, Eq, PartialEq, Ord, PartialOrd)]
pub struct Amount(BigInt);

impl Amount {
    pub fn parse(raw: &str) -> FtResult<Self> {
        Self::parts(raw, false).map(|(amount, _, _)| amount)
    }

    pub(super) fn filter(raw: &str) -> FtResult<(Self, String)> {
        let (amount, scale, negative) = Self::parts(raw, false)?;
        let mut text = amount.to_string();
        if amount.is_zero() && negative {
            text.insert(0, '-');
        }
        if scale > 0 {
            if !text.contains('.') {
                text.push('.');
            }
            let length = text.split_once('.').unwrap().1.len();
            text.push_str(&"0".repeat(scale - length));
        }
        Ok((amount, text))
    }

    /// 账本事实允许去掉末尾无意义的小数零，筛选参数仍按原始位数校验。
    pub fn from_fact(raw: &str) -> FtResult<Self> {
        Self::parts(raw, true)
            .map(|(v, _, _)| v)
            .map_err(|_| FtError::internal("projection.invalid_fact"))
    }

    fn parts(raw: &str, fact: bool) -> FtResult<(Self, usize, bool)> {
        let invalid = || FtError::bad_request("invalid_filter");
        let text: String = super::trim(raw)
            .chars()
            .filter(|&c| c != '_')
            .map(normalize)
            .collect();
        let unsigned = text.strip_prefix(['+', '-']).unwrap_or(&text);
        let (base, power) = match unsigned.split_once(['e', 'E']) {
            Some((base, e)) => (base, e.parse::<i64>().map_err(|_| invalid())?),
            None => (unsigned, 0),
        };
        let (whole, frac) = base.split_once('.').unwrap_or((base, ""));
        if (whole.is_empty() && frac.is_empty())
            || !whole
                .bytes()
                .chain(frac.bytes())
                .all(|c| c.is_ascii_digit())
        {
            return Err(invalid());
        }
        let mut exp = power.checked_sub(frac.len() as i64).ok_or_else(invalid)?;
        let digits = format!("{whole}{frac}");
        let mut digits = digits.trim_start_matches('0');
        if fact && exp < -18 {
            let excess = (-18i64 - exp) as usize;
            if digits.is_empty() {
                if excess > 1 {
                    return Err(invalid());
                }
            } else {
                let len = digits.len().checked_sub(excess).ok_or_else(invalid)?;
                if !digits[len..].bytes().all(|b| b == b'0') {
                    return Err(invalid());
                }
                digits = &digits[..len];
            }
            exp = -18;
        }
        if !(-18..=999_999_999_999_999_999).contains(&exp) {
            return Err(invalid());
        }
        let scale = (-exp).max(0) as usize;
        let negative = text.starts_with('-');
        if digits.is_empty() {
            return Ok((Self::default(), scale, negative));
        }
        if exp > 20 - digits.len() as i64 {
            return Err(invalid());
        }
        // 先验证位数，再展开。此时最多补 37 个零。
        let scaled = digits.parse::<i128>().map_err(|_| invalid())? * 10i128.pow((18 + exp) as u32);
        Ok((
            Self(BigInt::from(if negative { -scaled } else { scaled })),
            scale,
            negative,
        ))
    }

    pub fn is_zero(&self) -> bool {
        self.0.sign() == num_bigint::Sign::NoSign
    }
}

impl std::ops::AddAssign<&Self> for Amount {
    fn add_assign(&mut self, rhs: &Self) {
        self.0 += &rhs.0;
    }
}

impl fmt::Display for Amount {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        if self.0.sign() == num_bigint::Sign::Minus {
            f.write_str("-")?;
        }
        let digits = format!("{:019}", self.0.magnitude());
        let (whole, frac) = digits.split_at(digits.len() - 18);
        f.write_str(whole)?;
        let frac = frac.trim_end_matches('0');
        if !frac.is_empty() {
            write!(f, ".{frac}")?;
        }
        Ok(())
    }
}

impl Amount {
    pub fn magnitude(&self) -> Self {
        Self(BigInt::from(self.0.magnitude().clone()))
    }
    pub fn negative(&self) -> bool {
        self.0.sign() == num_bigint::Sign::Minus
    }
}

impl std::ops::SubAssign<&Self> for Amount {
    fn sub_assign(&mut self, rhs: &Self) {
        self.0 -= &rhs.0;
    }
}

impl Amount {
    pub(crate) fn scaled_units(&self) -> &BigInt {
        &self.0
    }

    pub(crate) fn fits_fact(&self) -> bool {
        self.0.magnitude() < &num_bigint::BigUint::from(10u128.pow(38))
    }

    pub(crate) fn exact_product(&self, rhs: &Self) -> Option<Self> {
        let product = &self.0 * &rhs.0;
        let unit = 10u64.pow(18);
        (&product % unit == BigInt::ZERO).then(|| Self(product / unit))
    }

    /// 平均成本先按 40 位有效数字舍入到偶数，再按小数 18 位四舍五入。
    pub(crate) fn released_cost(&self, sold: &Self, shares: &Self) -> Option<Self> {
        if shares.negative() || shares.is_zero() || sold.negative() {
            return None;
        }
        let numerator = self.0.magnitude() * sold.0.magnitude();
        let divisor = shares.0.magnitude();
        let whole = &numerator / divisor;
        let digits = if whole == num_bigint::BigUint::ZERO {
            0
        } else {
            whole.to_str_radix(10).len()
        };
        // 允许释放成本暂时超出持仓范围。超过 40 位时，即使扣除原成本和费用也必然溢出。
        if digits > 40 {
            return None;
        }
        // 整数部分为零时，只有接近半个最小单位的值能影响最终结果。
        let factor = num_bigint::BigUint::from(10u8).pow(40 - digits as u32);
        let scaled = numerator * &factor;
        let mut value = &scaled / divisor;
        let twice = (scaled % divisor) * 2u8;
        if &twice > divisor || (&twice == divisor && value.bit(0)) {
            value += 1u8;
        }
        let rounded = (value + &factor / 2u8) / factor;
        Some(Self(BigInt::from_biguint(self.0.sign(), rounded)))
    }
}
