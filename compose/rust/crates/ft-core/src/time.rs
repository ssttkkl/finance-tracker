//! 时间：统一 UTC 微秒；本地日期只在展示层按 `Asia/Shanghai` 换算。

use chrono::{DateTime, Datelike, NaiveDate, NaiveDateTime, SecondsFormat, TimeZone, Timelike, Utc};
use chrono_tz::Asia::Shanghai;

use crate::error::{FtError, FtResult};

pub const DISPLAY_TZ: chrono_tz::Tz = Shanghai;

#[derive(Debug, Clone, Copy, PartialEq, Eq, PartialOrd, Ord)]
pub struct LedgerTime(DateTime<Utc>);

impl LedgerTime {
    /// 构造时截断到微秒（`timestamptz` 的精度）。
    pub fn from_micros(micros: i64) -> FtResult<Self> {
        let seconds = micros.div_euclid(1_000_000);
        let sub = (micros.rem_euclid(1_000_000)) as u32 * 1_000;
        let base = Utc
            .timestamp_opt(seconds, sub)
            .single()
            .ok_or_else(|| FtError::bad_request("ledger_time_out_of_range"))?;
        Ok(Self(base))
    }

    pub fn now() -> Self {
        let now = Utc::now();
        Self(now.with_nanosecond(now.timestamp_subsec_micros() * 1_000).unwrap_or(now))
    }

    pub fn micros(&self) -> i64 {
        self.0.timestamp() * 1_000_000 + i64::from(self.0.timestamp_subsec_micros())
    }

    pub fn utc(&self) -> DateTime<Utc> {
        self.0
    }

    /// 线上格式：`YYYY-MM-DDTHH:MM:SS[.ffffff]`（UTC，微秒非零时带小数）。
    pub fn wire_text(&self) -> String {
        if self.0.timestamp_subsec_micros() == 0 {
            self.0.format("%Y-%m-%dT%H:%M:%S").to_string()
        } else {
            self.0.to_rfc3339_opts(SecondsFormat::Micros, true)
        }
    }

    /// 落库文本（SQLite 存 ISO 文本，PostgreSQL 用 `timestamptz`）。
    pub fn sqlite_text(&self) -> String {
        if self.0.timestamp_subsec_micros() == 0 {
            self.0.format("%Y-%m-%dT%H:%M:%S").to_string()
        } else {
            self.0.format("%Y-%m-%dT%H:%M:%S%.6f").to_string()
        }
    }

    /// 解析落库文本，接受 `T` 或空格分隔、可带微秒。
    pub fn parse_stored_text(text: &str) -> FtResult<Self> {
        let normalized = text.trim().replace(' ', "T");
        // Postgres 的 `timestamptz::text` 会给出 `+00` 这种两位数偏移，RFC 3339 要求 `+00:00`。
        let normalized = if normalized.len() > 3 {
            let tail = &normalized[normalized.len() - 3..];
            let mut chars = tail.chars();
            let sign = chars.next().unwrap_or(' ');
            let digits_ok = chars.all(|c| c.is_ascii_digit());
            if (sign == '+' || sign == '-') && digits_ok {
                format!("{normalized}:00")
            } else {
                normalized
            }
        } else {
            normalized
        };
        let with_zone = if normalized.ends_with('Z') || normalized.ends_with("+00:00") {
            normalized.clone()
        } else {
            format!("{normalized}Z")
        };
        let parsed = DateTime::parse_from_rfc3339(&with_zone)
            .map_err(|_| FtError::bad_request("ledger_time_invalid"))?;
        Ok(Self(parsed.with_timezone(&Utc)))
    }

    /// 本地（Asia/Shanghai）日期，用于月度汇总与展示。
    pub fn local_date(&self) -> NaiveDate {
        self.0.with_timezone(&DISPLAY_TZ).date_naive()
    }

    /// 账单里的本地墙钟文本（Asia/Shanghai）→ UTC 线格式。
    ///
    /// 银行/平台导出的是本地时间且不带时区，直接入库会让同一输入在 SQLite（本地 naive）
    /// 与 PostgreSQL（timestamptz 按会话时区）下得到不同的绝对时刻。
    pub fn local_wall_clock_to_utc(text: &str) -> Option<String> {
        let naive = parse_wall_clock(text)?;
        let local = DISPLAY_TZ.from_local_datetime(&naive).single()?;
        Some(Self(local.with_timezone(&Utc)).wire_text())
    }

    /// 存储的 UTC 文本 → 本地墙钟（Asia/Shanghai），用于面向用户的呈现。
    pub fn utc_to_local_wall_clock(text: &str) -> Option<String> {
        let parsed = Self::parse_stored_text(text).ok()?;
        Some(parsed.0.with_timezone(&DISPLAY_TZ).format("%Y-%m-%d %H:%M:%S").to_string())
    }

    pub fn local_month_key(&self) -> String {
        let local = self.0.with_timezone(&DISPLAY_TZ);
        format!("{:04}-{:02}", local.year(), local.month())
    }
}


/// 解析账单墙钟文本，秒缺失按 `:00` 补齐，纯日期按当日零点。
fn parse_wall_clock(text: &str) -> Option<NaiveDateTime> {
    let trimmed = text.trim();
    if trimmed.is_empty() {
        return None;
    }
    let normalized = trimmed.replace('/', "-");
    if let Ok(value) = NaiveDateTime::parse_from_str(&normalized, "%Y-%m-%d %H:%M:%S") {
        return Some(value);
    }
    if let Ok(value) = NaiveDateTime::parse_from_str(&normalized, "%Y-%m-%d %H:%M") {
        return Some(value);
    }
    for format in ["%Y-%m-%dT%H:%M:%S", "%Y-%m-%dT%H:%M"] {
        if let Ok(value) = NaiveDateTime::parse_from_str(&normalized, format) {
            return Some(value);
        }
    }
    if let Ok(date) = NaiveDate::parse_from_str(&normalized, "%Y-%m-%d") {
        return Some(date.and_hms_opt(0, 0, 0)?);
    }
    if trimmed.chars().count() == 8 && trimmed.chars().all(|ch| ch.is_ascii_digit()) {
        let date = NaiveDate::parse_from_str(trimmed, "%Y%m%d").ok()?;
        return Some(date.and_hms_opt(0, 0, 0)?);
    }
    None
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn roundtrips_micros() {
        let time = LedgerTime::from_micros(1_700_000_000_123_456).unwrap();
        assert_eq!(time.micros(), 1_700_000_000_123_456);
        assert_eq!(LedgerTime::parse_stored_text(&time.sqlite_text()).unwrap(), time);
    }

    #[test]
    fn parse_accepts_postgres_offset_text() {
        let time = LedgerTime::parse_stored_text("2026-12-09 14:04:04.251551+00").unwrap();
        assert_eq!(time.wire_text(), "2026-12-09T14:04:04.251551Z");
        let zulu = LedgerTime::parse_stored_text("2026-12-09T14:04:04.251551Z").unwrap();
        assert_eq!(zulu, time);
    }

    #[test]
    fn wire_text_drops_zero_micros() {
        let whole = LedgerTime::from_micros(1_700_000_000_000_000).unwrap();
        assert_eq!(whole.wire_text(), "2023-11-14T22:13:20");
        let fractional = LedgerTime::from_micros(1_700_000_000_000_001).unwrap();
        assert_eq!(fractional.wire_text(), "2023-11-14T22:13:20.000001Z");
    }

    #[test]
    fn local_month_uses_shanghai() {
        // 2023-12-31T16:30:00Z = 2024-01-01 00:30 Asia/Shanghai
        let time = LedgerTime::from_micros(1_704_040_200_000_000).unwrap();
        assert_eq!(time.local_month_key(), "2024-01");
    }
}
