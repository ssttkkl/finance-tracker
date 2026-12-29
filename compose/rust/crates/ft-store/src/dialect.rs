//! 方言绑定：金额、时间、JSON 的读写约定集中在此。
//!
//! SQLite：金额与时间都以文本存；JSON 存紧凑文本。
//! PostgreSQL：金额 `numeric`、时间 `timestamptz`、JSON `json`，参数一律以文本传入并在
//! SQL 里显式 `cast`，读出一律 `::text` 再解析——避免驱动做隐式定点化。

use ft_core::money::{Dialect, Money};
use ft_core::time::LedgerTime;

/// 金额列读取：`numeric` 读 `::text`，SQLite 读原文。
pub fn read_money(text: &str) -> ft_core::error::FtResult<Money> {
    Money::from_stored_text(text)
}

/// 时间列读取。
pub fn read_time(text: &str) -> ft_core::error::FtResult<LedgerTime> {
    LedgerTime::parse_stored_text(text)
}

/// 金额参数的 SQL 片段（PostgreSQL 需要显式 cast 到 numeric）。
pub fn money_param(dialect: Dialect, index: usize) -> String {
    match dialect {
        Dialect::Sqlite => "?".to_string(),
        Dialect::Postgres => format!("${index}::numeric"),
    }
}

pub fn time_param(dialect: Dialect, index: usize) -> String {
    match dialect {
        Dialect::Sqlite => "?".to_string(),
        Dialect::Postgres => format!("${index}::timestamptz"),
    }
}

pub fn json_param(dialect: Dialect, index: usize) -> String {
    match dialect {
        Dialect::Sqlite => "?".to_string(),
        Dialect::Postgres => format!("${index}::json"),
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn money_roundtrips_via_text() {
        let money = Money::parse("-1234.50").unwrap();
        for dialect in [Dialect::Sqlite, Dialect::Postgres] {
            let text = money.stored_text(dialect);
            assert_eq!(read_money(&text).unwrap(), money);
        }
    }

    #[test]
    fn placeholders_follow_dialect() {
        assert_eq!(money_param(Dialect::Sqlite, 1), "?");
        assert_eq!(money_param(Dialect::Postgres, 3), "$3::numeric");
        assert_eq!(time_param(Dialect::Postgres, 1), "$1::timestamptz");
        assert_eq!(json_param(Dialect::Postgres, 2), "$2::json");
    }
}
