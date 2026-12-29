//! 连接池、方言与数据库选择。
//!
//! 刻意不使用 `sqlx::Any`：它会丢掉 `numeric`/`json` 等方言类型，金额与 JSON 列
//! 会被迫走字符串转换。两个具体池由一个枚举包住，差异集中在 `dialect` 模块。

pub mod dialect;
pub mod investment;
pub mod migrate;
pub mod rows;

use std::str::FromStr;

use ft_core::error::{FtError, FtResult};
use ft_core::money::Dialect;
use sqlx::postgres::PgPoolOptions;
use sqlx::sqlite::{SqliteConnectOptions, SqliteJournalMode, SqlitePoolOptions};
use sqlx::{PgPool, SqlitePool};

pub use sqlx::Row;

#[derive(Clone)]
pub enum Db {
    Sqlite(SqlitePool),
    Postgres(PgPool),
}

impl Db {
    pub async fn connect(url: &str) -> FtResult<Self> {
        if url.starts_with("sqlite:") {
            let options = SqliteConnectOptions::from_str(url)
                .map_err(|_| FtError::new(500, "storage_config_invalid"))?
                .create_if_missing(true)
                .foreign_keys(true)
                .journal_mode(SqliteJournalMode::Wal);
            let pool = SqlitePoolOptions::new()
                .max_connections(8)
                .connect_with(options)
                .await
                .map_err(|_| FtError::new(500, "storage_unavailable"))?;
            Ok(Db::Sqlite(pool))
        } else if url.starts_with("postgresql:") || url.starts_with("postgres:") {
            let pool = PgPoolOptions::new()
                .max_connections(16)
                // 会话时区必须是 UTC：写入按 UTC 存储、读出按 Asia/Shanghai 渲染，
                // 否则同一行在不同会话时区下会被解释成不同的绝对时刻。
                .after_connect(|connection, _| {
                    Box::pin(async move {
                        // 业务查询和启动迁移必须命中同一 schema，不能随登录角色改变。
                        sqlx::raw_sql("SET search_path TO public; SET TIME ZONE 'UTC';")
                            .execute(connection)
                            .await?;
                        Ok(())
                    })
                })
                .connect(url)
                .await
                .map_err(|_| FtError::new(500, "storage_unavailable"))?;
            Ok(Db::Postgres(pool))
        } else {
            Err(FtError::new(500, "storage_config_invalid"))
        }
    }

    pub fn dialect(&self) -> Dialect {
        match self {
            Db::Sqlite(_) => Dialect::Sqlite,
            Db::Postgres(_) => Dialect::Postgres,
        }
    }

    pub fn is_sqlite(&self) -> bool {
        matches!(self, Db::Sqlite(_))
    }

    pub async fn ping(&self) -> FtResult<()> {
        match self {
            Db::Sqlite(pool) => sqlx::query("SELECT 1")
                .execute(pool)
                .await
                .map(|_| ())
                .map_err(|_| FtError::new(503, "storage_unavailable")),
            Db::Postgres(pool) => sqlx::query("SELECT 1")
                .execute(pool)
                .await
                .map(|_| ())
                .map_err(|_| FtError::new(503, "storage_unavailable")),
        }
    }
}
