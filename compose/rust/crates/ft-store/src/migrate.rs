//! 权威 DDL 的幂等初始化与版本校验。
//!
//! 结构变化一律以「空库初始化」表达（D7）：库中已有表但缺少 `ft_schema_version`，
//! 说明这是一个历史库或外来库，直接拒绝启动，不做任何就地修补。

use ft_core::error::{FtError, FtResult};
use ft_core::time::LedgerTime;

use crate::{Db, Row};

pub const SCHEMA_VERSION: i64 = 8;

const SCHEMA_SQLITE: &str = include_str!("../../../schema/sqlite.sql");
const SCHEMA_POSTGRES: &str = include_str!("../../../schema/postgresql.sql");

/// 以 `;` 结尾的语句切分；跳过注释行残留。
pub fn statements(sql: &str) -> Vec<String> {
    sql.split(";\n")
        .map(|chunk| {
            chunk
                .lines()
                .filter(|line| !line.trim_start().starts_with("--"))
                .collect::<Vec<_>>()
                .join("\n")
                .trim()
                .to_string()
        })
        .filter(|chunk| !chunk.is_empty())
        .collect()
}

pub async fn migrate(db: &Db) -> FtResult<()> {
    match db {
        Db::Sqlite(pool) => {
            let exists: i64 = sqlx::query_scalar(
                "SELECT count(*) FROM sqlite_master WHERE type = 'table' AND name = 'ft_schema_version'",
            )
            .fetch_one(pool)
            .await
            .map_err(|_| FtError::new(500, "storage_unavailable"))?;
            let other_tables: i64 = sqlx::query_scalar(
                "SELECT count(*) FROM sqlite_master WHERE type = 'table' AND name NOT LIKE 'sqlite_%' AND name <> 'ft_schema_version'",
            )
            .fetch_one(pool)
            .await
            .map_err(|_| FtError::new(500, "storage_unavailable"))?;

            if exists == 0 {
                if other_tables > 0 {
                    return Err(FtError::new(500, "storage_schema_mismatch"));
                }
                let mut tx = pool
                    .begin()
                    .await
                    .map_err(|_| FtError::new(500, "storage_unavailable"))?;
                sqlx::raw_sql(SCHEMA_SQLITE)
                    .execute(&mut *tx)
                    .await
                    .map_err(|error| {
                        tracing::error!(%error, "sqlite 初始化失败");
                        FtError::new(500, "storage_schema_init_failed")
                    })?;
                sqlx::query("INSERT INTO ft_schema_version (version, applied_at) VALUES (?1, ?2)")
                    .bind(SCHEMA_VERSION)
                    .bind(LedgerTime::now().sqlite_text())
                    .execute(&mut *tx)
                    .await
                    .map_err(|_| FtError::new(500, "storage_schema_init_failed"))?;
                tx.commit()
                    .await
                    .map_err(|_| FtError::new(500, "storage_unavailable"))?;
                return Ok(());
            }
            check_version_sqlite(pool).await
        }
        Db::Postgres(pool) => {
            let exists: i32 = sqlx::query_scalar(
                "SELECT (to_regclass('public.ft_schema_version') IS NOT NULL)::int4",
            )
            .fetch_one(pool)
            .await
            .map_err(|_| FtError::new(500, "storage_unavailable"))?;
            let other_tables: i64 = sqlx::query_scalar(
                "SELECT count(*) FROM information_schema.tables WHERE table_schema = 'public' AND table_type = 'BASE TABLE' AND table_name <> 'ft_schema_version'",
            )
            .fetch_one(pool)
            .await
            .map_err(|_| FtError::new(500, "storage_unavailable"))?;

            if exists == 0 {
                if other_tables > 0 {
                    return Err(FtError::new(500, "storage_schema_mismatch"));
                }
                let mut tx = pool
                    .begin()
                    .await
                    .map_err(|_| FtError::new(500, "storage_unavailable"))?;
                sqlx::raw_sql(SCHEMA_POSTGRES)
                    .execute(&mut *tx)
                    .await
                    .map_err(|error| {
                        tracing::error!(%error, "postgres 初始化失败");
                        FtError::new(500, "storage_schema_init_failed")
                    })?;
                sqlx::query("INSERT INTO ft_schema_version (version, applied_at) VALUES ($1, $2::timestamptz)")
                    .bind(SCHEMA_VERSION)
                    .bind(LedgerTime::now().sqlite_text())
                    .execute(&mut *tx)
                    .await
                    .map_err(|_| FtError::new(500, "storage_schema_init_failed"))?;
                tx.commit()
                    .await
                    .map_err(|_| FtError::new(500, "storage_unavailable"))?;
                return Ok(());
            }
            let version: i64 =
                sqlx::query_scalar("SELECT version::bigint FROM ft_schema_version LIMIT 1")
                    .fetch_one(pool)
                    .await
                    .map_err(|_| FtError::new(500, "storage_schema_mismatch"))?;
            if version != SCHEMA_VERSION {
                return Err(FtError::new(500, "storage_schema_mismatch"));
            }
            Ok(())
        }
    }
}

async fn check_version_sqlite(pool: &sqlx::SqlitePool) -> FtResult<()> {
    let row = sqlx::query("SELECT version FROM ft_schema_version LIMIT 1")
        .fetch_one(pool)
        .await
        .map_err(|_| FtError::new(500, "storage_schema_mismatch"))?;
    let version: i64 = row
        .try_get("version")
        .map_err(|_| FtError::new(500, "storage_schema_mismatch"))?;
    if version != SCHEMA_VERSION {
        return Err(FtError::new(500, "storage_schema_mismatch"));
    }
    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn splits_statements() {
        let sql = "-- 注释\nCREATE TABLE a (id INTEGER);\n\nCREATE TABLE b (id INTEGER);\n";
        assert_eq!(statements(sql).len(), 2);
    }

    #[test]
    fn schema_has_all_business_tables() {
        for (name, sql) in [("sqlite", SCHEMA_SQLITE), ("postgres", SCHEMA_POSTGRES)] {
            let tables: Vec<String> = statements(sql)
                .into_iter()
                .filter(|s| s.starts_with("CREATE TABLE"))
                .collect();
            assert!(
                !sql.contains("cash_import_confirmations"),
                "{name} 不能创建旧确认队列"
            );
            assert_eq!(tables.len(), 29, "{name} 表数");
            assert!(tables
                .iter()
                .any(|t| t.starts_with("CREATE TABLE system_settings ")));
            let business = tables
                .iter()
                .filter(|s| !s.contains("ft_schema_version"))
                .count();
            assert_eq!(business, 28, "{name} 业务表数");
        }
    }
}
