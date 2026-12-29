use super::*;
use crate::cash::storage;
use ft_store::Db;

#[derive(Default)]
pub(super) struct Row {
    pub value: Option<String>,
    pub cipher: Option<String>,
    pub version: i64,
    pub time: i64,
    pub actor: String,
}
type Stored = (String, Option<String>, Option<String>, i64, i64, String);
const SELECT:&str="SELECT setting_key,value_plain,value_cipher,revision,updated_at_ms,updated_by FROM system_settings";
fn decode(rows: Vec<Stored>) -> Values {
    Values(
        rows.into_iter()
            .map(|(k, value, cipher, version, time, actor)| {
                (
                    k,
                    Row {
                        value,
                        cipher,
                        version,
                        time,
                        actor,
                    },
                )
            })
            .collect(),
    )
}
pub(super) async fn read(db: &Db) -> FtResult<Values> {
    let rows = match db {
        Db::Sqlite(p) => sqlx::query_as(SELECT).fetch_all(p).await,
        Db::Postgres(p) => sqlx::query_as(SELECT).fetch_all(p).await,
    }
    .map_err(storage)?;
    Ok(decode(rows))
}
const SESSION: &str =
    "SELECT CAST(expires_at AS TEXT) FROM user_sessions WHERE token_digest=$1 AND user_id=$2";
fn valid(expiry: Option<String>) -> FtResult<()> {
    let until = expiry.ok_or_else(|| FtError::unauthorized("auth_session_invalid"))?;
    if ft_core::time::LedgerTime::parse_stored_text(&until)?.micros()
        <= ft_core::time::LedgerTime::now().micros()
    {
        return Err(FtError::unauthorized("auth_session_invalid"));
    }
    Ok(())
}
pub(super) async fn recheck(db: &Db, actor: &Operator) -> FtResult<()> {
    let expiry = match db {
        Db::Sqlite(p) => {
            sqlx::query_scalar(SESSION)
                .bind(&actor.digest)
                .bind(&actor.user)
                .fetch_optional(p)
                .await
        }
        Db::Postgres(p) => {
            sqlx::query_scalar(SESSION)
                .bind(&actor.digest)
                .bind(&actor.user)
                .fetch_optional(p)
                .await
        }
    }
    .map_err(storage)?;
    valid(expiry)
}
pub(super) async fn write(
    state: &AppState,
    key: &str,
    change: &Change,
    actor: &Operator,
) -> FtResult<Values> {
    // 容量和输出上限相互约束，读取快照前先取得写锁。返回本次提交的版本。
    macro_rules! save {
        ($tx:expr,$session:expr)=>{{
            let mut tx=$tx;
            let user=&actor.user;
            valid(sqlx::query_scalar($session).bind(&actor.digest).bind(user).fetch_optional(&mut *tx).await.map_err(storage)?)?;
            let mut values=decode(sqlx::query_as(SELECT).fetch_all(&mut *tx).await.map_err(storage)?);
            let row=change.apply(&values,key,&state.config.assistant,user)?;
            let count=sqlx::query("INSERT INTO system_settings(setting_key,value_plain,value_cipher,revision,updated_at_ms,updated_by)
                VALUES ($1,$2,$3,$4,$5,$6) ON CONFLICT(setting_key) DO UPDATE SET value_plain=excluded.value_plain,
                value_cipher=excluded.value_cipher,revision=excluded.revision,updated_at_ms=excluded.updated_at_ms,
                updated_by=excluded.updated_by WHERE system_settings.revision=$7")
                .bind(key).bind(&row.value).bind(&row.cipher).bind(row.version).bind(row.time).bind(user)
                .bind(change.expected_revision).execute(&mut *tx).await.map_err(storage)?.rows_affected();
            if count!=1{return Err(FtError::conflict("system_setting_conflict"))}
            tx.commit().await.map_err(storage)?;
            values.0.insert(key.to_owned(),row);
            Ok(values)
        }}
    }
    match &state.db {
        Db::Sqlite(p) => save!(
            p.begin_with("BEGIN IMMEDIATE").await.map_err(storage)?,
            SESSION
        ),
        Db::Postgres(p) => {
            let mut tx = p.begin().await.map_err(storage)?;
            sqlx::query("LOCK TABLE system_settings IN SHARE ROW EXCLUSIVE MODE")
                .execute(&mut *tx)
                .await
                .map_err(storage)?;
            save!(tx, "SELECT CAST(expires_at AS TEXT) FROM user_sessions WHERE token_digest=$1 AND user_id=$2 FOR SHARE")
        }
    }
}
