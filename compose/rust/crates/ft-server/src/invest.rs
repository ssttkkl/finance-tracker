//! 投资与同步两面：投资事件的写入与游标的读写。

mod batch;
pub(crate) mod read;
pub(crate) use batch::import_batch;
pub(crate) mod evidence;

use crate::workspace_access::{WorkspaceAccess, WorkspaceTx};
use ft_core::error::{FtError, FtResult};
use ft_core::investment::RECORD_TYPES;
use ft_core::time::LedgerTime;
use ft_store::Db;
use serde_json::{json, Value};

use crate::state::AppState;

pub struct InvestmentInput<'a> {
    pub account_id: i64,
    pub record_type: &'a str,
    pub record_subtype: &'a str,
    pub occurred_at: &'a str,
    pub currency: &'a str,
    pub note: &'a str,
    pub from_ticker: &'a str,
    pub from_amount: Option<&'a str>,
    pub to_ticker: &'a str,
    pub to_amount: Option<&'a str>,
    pub commission: Option<&'a str>,
    pub commission_asset: &'a str,
    pub payload: Value,
}

pub async fn create_event(
    state: &AppState,
    access: &WorkspaceAccess,
    input: &InvestmentInput<'_>,
) -> FtResult<Value> {
    let workspace = access.workspace.as_str();
    let mut tx = access.begin_write(state).await?;
    let (id, occurred_at) = insert_event(&mut tx, workspace, input).await?;
    tx.publish(workspace).await?;
    Ok(json!({
        "id": id,
        "account_id": input.account_id,
        "record_type": input.record_type,
        "record_subtype": input.record_subtype,
        "occurred_at": occurred_at,
        "currency": input.currency,
    }))
}

async fn insert_event(
    tx: &mut WorkspaceTx,
    workspace: &str,
    input: &InvestmentInput<'_>,
) -> FtResult<(i64, String)> {
    if !RECORD_TYPES.contains(&input.record_type) {
        return Err(FtError::bad_request("investment_record_type_invalid"));
    }
    let occurred_at = LedgerTime::parse_stored_text(input.occurred_at)?.wire_text();
    let now = LedgerTime::now();
    crate::catalog::require_account(tx, workspace, input.account_id).await?;
    let id = match tx {
        WorkspaceTx::Sqlite(pool) => sqlx::query_scalar::<_, i64>(
            "INSERT INTO investment_events (workspace_id, account_id, occurred_at, record_type, record_subtype, currency, note, from_ticker, from_amount, to_ticker, to_amount, commission, commission_asset, payload, created_at) VALUES (?1, ?2, ?3, ?4, ?5, ?6, ?7, ?8, ?9, ?10, ?11, ?12, ?13, ?14, ?15) RETURNING id",
        )
        .bind(workspace)
        .bind(input.account_id)
        .bind(&occurred_at)
        .bind(input.record_type)
        .bind(input.record_subtype)
        .bind(input.currency)
        .bind(input.note)
        .bind(input.from_ticker)
        .bind(input.from_amount)
        .bind(input.to_ticker)
        .bind(input.to_amount)
        .bind(input.commission)
        .bind(input.commission_asset)
        .bind(input.payload.to_string())
        .bind(now.sqlite_text())
        .fetch_one(&mut **pool)
        .await
        .map_err(storage)?,
        WorkspaceTx::Postgres(pool) => sqlx::query_scalar::<_, i64>(
            "INSERT INTO investment_events (workspace_id, account_id, occurred_at, record_type, record_subtype, currency, note, from_ticker, from_amount, to_ticker, to_amount, commission, commission_asset, payload, created_at) VALUES ($1, $2, $3::timestamptz, $4, $5, $6, $7, $8, $9::numeric, $10, $11::numeric, $12::numeric, $13, $14::json, $15::timestamptz) RETURNING id::bigint",
        )
        .bind(workspace)
        .bind(input.account_id)
        .bind(&occurred_at)
        .bind(input.record_type)
        .bind(input.record_subtype)
        .bind(input.currency)
        .bind(input.note)
        .bind(input.from_ticker)
        .bind(input.from_amount)
        .bind(input.to_ticker)
        .bind(input.to_amount)
        .bind(input.commission)
        .bind(input.commission_asset)
        .bind(input.payload.to_string())
        .bind(now.sqlite_text())
        .fetch_one(&mut **pool)
        .await
        .map_err(storage)?,
    };
    Ok((id, occurred_at))
}

pub async fn update_event_note(
    state: &AppState,
    access: &WorkspaceAccess,
    event_id: i64,
    note: &str,
) -> FtResult<Value> {
    let workspace = access.workspace.as_str();
    let mut tx = access.begin_write(state).await?;
    let affected = match &mut tx {
        WorkspaceTx::Sqlite(pool) => sqlx::query(
            "UPDATE investment_events SET note = ?1 WHERE workspace_id = ?2 AND id = ?3",
        )
        .bind(note)
        .bind(workspace)
        .bind(event_id)
        .execute(&mut **pool)
        .await
        .map_err(storage)?
        .rows_affected(),
        WorkspaceTx::Postgres(pool) => sqlx::query(
            "UPDATE investment_events SET note = $1 WHERE workspace_id = $2 AND id = $3",
        )
        .bind(note)
        .bind(workspace)
        .bind(event_id)
        .execute(&mut **pool)
        .await
        .map_err(storage)?
        .rows_affected(),
    };
    if affected == 0 {
        return Err(FtError::not_found("investment_event_not_found"));
    }
    tx.publish(workspace).await?;
    Ok(json!({ "id": event_id, "note": note }))
}

/// 游标是幂等的「最后位置」：同（账户 × 来源）只保留一行。
pub async fn put_cursor(
    state: &AppState,
    workspace: &str,
    account_id: i64,
    source_type: &str,
    cursor_value: &str,
) -> FtResult<Value> {
    if source_type.trim().is_empty() || cursor_value.trim().is_empty() {
        return Err(FtError::bad_request("sync_cursor_invalid"));
    }
    let now = LedgerTime::now();
    match &state.db {
        Db::Sqlite(pool) => {
            sqlx::query("INSERT INTO sync_cursors (workspace_id, account_id, source_type, cursor_value, updated_at) VALUES (?1, ?2, ?3, ?4, ?5) ON CONFLICT (workspace_id, account_id, source_type) DO UPDATE SET cursor_value = excluded.cursor_value, updated_at = excluded.updated_at")
                .bind(workspace)
                .bind(account_id)
                .bind(source_type)
                .bind(cursor_value)
                .bind(now.sqlite_text())
                .execute(pool)
                .await
                .map_err(storage)?;
        }
        Db::Postgres(pool) => {
            sqlx::query("INSERT INTO sync_cursors (workspace_id, account_id, source_type, cursor_value, updated_at) VALUES ($1, $2, $3, $4, $5::timestamptz) ON CONFLICT (workspace_id, account_id, source_type) DO UPDATE SET cursor_value = excluded.cursor_value, updated_at = excluded.updated_at")
                .bind(workspace)
                .bind(account_id)
                .bind(source_type)
                .bind(cursor_value)
                .bind(now.sqlite_text())
                .execute(pool)
                .await
                .map_err(storage)?;
        }
    }
    Ok(json!({
        "account_id": account_id,
        "source_type": source_type,
        "cursor_value": cursor_value,
        "updated_at": now.wire_text(),
    }))
}

pub async fn list_cursors(
    state: &AppState,
    workspace: &str,
    account_id: Option<i64>,
) -> FtResult<Value> {
    let items = match &state.db {
        Db::Sqlite(pool) => {
            let rows = sqlx::query("SELECT account_id, source_type, cursor_value, updated_at FROM sync_cursors WHERE workspace_id = ?1 AND (?2 IS NULL OR account_id = ?2) ORDER BY account_id, source_type")
                .bind(workspace)
                .bind(account_id)
                .fetch_all(pool)
                .await
                .map_err(storage)?;
            rows.iter()
                .map(decode_cursor)
                .collect::<FtResult<Vec<Value>>>()?
        }
        Db::Postgres(pool) => {
            let rows = sqlx::query("SELECT account_id::bigint AS account_id, source_type, cursor_value, updated_at::text AS updated_at FROM sync_cursors WHERE workspace_id = $1 AND ($2::bigint IS NULL OR account_id = $2) ORDER BY account_id, source_type")
                .bind(workspace)
                .bind(account_id)
                .fetch_all(pool)
                .await
                .map_err(storage)?;
            rows.iter()
                .map(decode_cursor)
                .collect::<FtResult<Vec<Value>>>()?
        }
    };
    Ok(json!({ "items": items }))
}

fn decode_cursor<R>(row: &R) -> FtResult<Value>
where
    R: ft_store::Row,
    for<'a> String: sqlx::Decode<'a, R::Database> + sqlx::Type<R::Database>,
    for<'a> i64: sqlx::Decode<'a, R::Database> + sqlx::Type<R::Database>,
    for<'a> i32: sqlx::Decode<'a, R::Database> + sqlx::Type<R::Database>,
    for<'a> &'a str: sqlx::ColumnIndex<R>,
{
    Ok(json!({
        "account_id": ft_store::rows::get_i64(row, "account_id")?,
        "source_type": ft_store::rows::get_str(row, "source_type")?,
        "cursor_value": ft_store::rows::get_str(row, "cursor_value")?,
        "updated_at": LedgerTime::parse_stored_text(&ft_store::rows::get_str(row, "updated_at")?)?.wire_text(),
    }))
}

fn storage(error: sqlx::Error) -> FtError {
    crate::cash::storage(error)
}
