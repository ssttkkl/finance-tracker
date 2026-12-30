//! 启动时初始化空库，已有 PostgreSQL 仅在显式授权时逐版升级。

use ft_core::error::{FtError, FtResult};
use ft_core::time::LedgerTime;
use sqlx::{PgConnection, PgPool, SqlitePool};

use crate::Db;

pub const SCHEMA_VERSION: i64 = 9;
const SCHEMA_SQLITE: &str = include_str!("../../../schema/sqlite.sql");
const SCHEMA_POSTGRES: &str = include_str!("../../../schema/postgresql.sql");

#[derive(Clone, Copy, PartialEq, Eq)]
pub enum PostgresStartup {
    ValidateOnly,
    Upgrade,
}

// 按目标版本递增。每个脚本只负责从前一版升级，不得自行提交事务。
const UPGRADES: &[(i64, &str)] = &[
    (
        8,
        include_str!("../../../schema/migrations/008-system-settings.sql"),
    ),
    (
        9,
        include_str!("../../../schema/migrations/009-import-pairing.sql"),
    ),
];

fn mismatch() -> FtError {
    FtError::internal("storage_schema_mismatch")
}

pub async fn migrate(db: &Db, policy: PostgresStartup) -> FtResult<()> {
    match db {
        Db::Sqlite(pool) => sqlite(pool).await,
        Db::Postgres(pool) => postgres(pool, policy).await,
    }
}

async fn sqlite(pool: &SqlitePool) -> FtResult<()> {
    let mut tx = pool
        .begin_with("BEGIN IMMEDIATE")
        .await
        .map_err(unavailable)?;
    let tables: Vec<String> = sqlx::query_scalar(
        "SELECT name FROM sqlite_master WHERE type='table' AND name NOT LIKE 'sqlite_%'",
    )
    .fetch_all(&mut *tx)
    .await
    .map_err(unavailable)?;
    if tables.is_empty() {
        sqlx::raw_sql(SCHEMA_SQLITE)
            .execute(&mut *tx)
            .await
            .map_err(init_failed)?;
        sqlx::query("INSERT INTO ft_schema_version (version, applied_at) VALUES (?1, ?2)")
            .bind(SCHEMA_VERSION)
            .bind(LedgerTime::now().sqlite_text())
            .execute(&mut *tx)
            .await
            .map_err(init_failed)?;
    } else {
        if !tables.iter().any(|name| name == "ft_schema_version") {
            return Err(mismatch());
        }
        let versions: Vec<i64> =
            sqlx::query_scalar("SELECT version FROM ft_schema_version LIMIT 2")
                .fetch_all(&mut *tx)
                .await
                .map_err(|_| mismatch())?;
        if versions != [SCHEMA_VERSION] {
            return Err(mismatch());
        }
    }
    tx.commit().await.map_err(unavailable)
}

async fn postgres(pool: &PgPool, policy: PostgresStartup) -> FtResult<()> {
    let mut tx = pool.begin().await.map_err(unavailable)?;
    // 使用事务级锁，后到的实例拿到锁后再读取已提交的版本。
    sqlx::raw_sql(
        "SET TRANSACTION ISOLATION LEVEL READ COMMITTED;
         SET LOCAL lock_timeout = '10s';
         SELECT pg_advisory_xact_lock(hashtext('finance-tracker'), hashtext('schema'));",
    )
    .execute(&mut *tx)
    .await
    .map_err(|_| FtError::internal("storage_schema_lock_failed"))?;

    let tables: Vec<String> = sqlx::query_scalar(
        "SELECT relname::text FROM pg_catalog.pg_class
         WHERE relnamespace = 'public'::regnamespace AND relkind IN ('r', 'p')",
    )
    .fetch_all(&mut *tx)
    .await
    .map_err(unavailable)?;
    if tables.is_empty() {
        sqlx::raw_sql(SCHEMA_POSTGRES)
            .execute(&mut *tx)
            .await
            .map_err(init_failed)?;
        sqlx::query("INSERT INTO ft_schema_version (version, applied_at) VALUES ($1, now())")
            .bind(SCHEMA_VERSION)
            .execute(&mut *tx)
            .await
            .map_err(init_failed)?;
    } else {
        if !tables.iter().any(|name| name == "ft_schema_version") {
            return Err(mismatch());
        }
        let versions: Vec<i64> =
            sqlx::query_scalar("SELECT version::bigint FROM public.ft_schema_version LIMIT 2")
                .fetch_all(&mut *tx)
                .await
                .map_err(|_| mismatch())?;
        let [version] = versions.as_slice() else {
            return Err(mismatch());
        };
        if *version != SCHEMA_VERSION {
            if policy == PostgresStartup::ValidateOnly {
                return Err(mismatch());
            }
            upgrade(&mut tx, *version).await?;
        }
    }
    tx.commit().await.map_err(unavailable)
}

async fn upgrade(conn: &mut PgConnection, mut current: i64) -> FtResult<()> {
    for &(target, script) in UPGRADES {
        if target <= current {
            continue;
        }
        if current != target - 1 || target > SCHEMA_VERSION {
            return Err(mismatch());
        }
        sqlx::raw_sql(script)
            .execute(&mut *conn)
            .await
            .map_err(|_| migration_failed(target))?;
        let updated = sqlx::query(
            "UPDATE public.ft_schema_version SET version=$1, applied_at=now() WHERE version=$2",
        )
        .bind(target)
        .bind(current)
        .execute(&mut *conn)
        .await
        .map_err(|_| migration_failed(target))?;
        if updated.rows_affected() != 1 {
            return Err(migration_failed(target));
        }
        current = target;
    }
    if current != SCHEMA_VERSION {
        return Err(mismatch());
    }
    Ok(())
}

fn unavailable(_: sqlx::Error) -> FtError {
    FtError::internal("storage_unavailable")
}

fn init_failed(_: sqlx::Error) -> FtError {
    FtError::internal("storage_schema_init_failed")
}

fn migration_failed(target: i64) -> FtError {
    tracing::error!(target_version = target, "数据库升级失败");
    FtError::internal("storage_schema_migration_failed")
}

#[cfg(test)]
fn statements(sql: &str) -> Vec<String> {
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

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn splits_statements() {
        let sql = "-- 注释\nCREATE TABLE a (id INTEGER);\n\nCREATE TABLE b (id INTEGER);\n";
        assert_eq!(statements(sql).len(), 2);
    }

    #[test]
    fn postgres_upgrades_cover_every_version_since_seven() {
        let targets: Vec<_> = UPGRADES.iter().map(|(target, _)| *target).collect();
        assert_eq!(targets, (8..=SCHEMA_VERSION).collect::<Vec<_>>());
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
