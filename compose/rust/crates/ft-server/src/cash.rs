//! 手动现金写入的最小可用路径：单事实 + `ledger_seq` 递增 + 幂等收据。

use ft_core::error::{FtError, FtResult};
use ft_core::json::{canonical_digest, object};
use ft_core::money::Money;
use ft_core::time::LedgerTime;
use ft_store::Db;
use serde::Deserialize;
use serde_json::{json, Value};

use crate::state::AppState;

#[derive(Debug, Clone, Deserialize)]
pub struct CreateCashRecord {
    pub account_id: i64,
    pub amount: String,
    pub currency: String,
    pub occurred_at: String,
    pub record_type: String,
    #[serde(default)]
    pub note: String,
}

/// 记录类型与子类型必须成对出现（DDL 有 CHECK），这里由类型推出规范子类型。
fn record_subtype_for(record_type: &str) -> &'static str {
    match record_type {
        "transfer_in" | "transfer_out" => "ordinary_transfer",
        "fx_in" | "fx_out" => "currency_exchange",
        "repayment" => "credit_repayment",
        "withdrawal_in" | "withdrawal_out" => "withdraw_to_bank",
        _ => "not_applicable",
    }
}

pub async fn create(
    state: &AppState,
    workspace: &str,
    user_id: &str,
    idempotency_key: &str,
    body: &CreateCashRecord,
) -> FtResult<Value> {
    let amount = Money::parse(&body.amount)?;
    let occurred_at = LedgerTime::parse_stored_text(&body.occurred_at)?;
    let subtype = record_subtype_for(&body.record_type);
    let currency = body.currency.trim().to_uppercase();
    if currency.chars().count() != 3 {
        return Err(FtError::bad_request("cash_currency_invalid"));
    }
    if body.note.chars().count() > 4096 {
        return Err(FtError::bad_request("cash_note_too_long"));
    }
    let digest = canonical_digest(&object([
        ("account_id", json!(body.account_id)),
        ("amount", json!(amount.canonical_text())),
        ("currency", json!(currency)),
        ("occurred_at", json!(occurred_at.wire_text())),
        ("record_type", json!(body.record_type)),
        ("note", json!(body.note)),
    ]));

    if let Some(existing) = replay(state, workspace, user_id, idempotency_key, &digest).await? {
        return Ok(existing);
    }

    let receipt_id = uuid::Uuid::new_v4().to_string();
    let now = LedgerTime::now();
    let amount_text = amount.stored_text(state.db.dialect());

    let (transaction_id, ledger_seq) = match &state.db {
        Db::Sqlite(pool) => {
            let mut tx = pool.begin().await.map_err(storage)?;
            let owned: i64 = sqlx::query_scalar("SELECT count(*) FROM accounts WHERE workspace_id = ?1 AND id = ?2 AND active = 1")
                .bind(workspace)
                .bind(body.account_id)
                .fetch_one(&mut *tx)
                .await
                .map_err(storage)?;
            if owned == 0 {
                return Err(FtError::bad_request("cash_account_invalid"));
            }
            let id: i64 = sqlx::query_scalar(
                "INSERT INTO cash_transactions (workspace_id, account_id, occurred_at, amount, currency, counterparty, note, created_at, deleted_by, delete_reason, record_type, counterparty_account, record_subtype, counterparty_account_attrs, cash_granularity, state, row_revision, record_origin) VALUES (?1, ?2, ?3, ?4, ?5, '', ?6, ?7, '', '', ?8, '', ?9, '[]', 'atomic', 'posted', 1, 'manual') RETURNING id",
            )
            .bind(workspace)
            .bind(body.account_id)
            .bind(occurred_at.sqlite_text())
            .bind(&amount_text)
            .bind(&currency)
            .bind(&body.note)
            .bind(now.sqlite_text())
            .bind(&body.record_type)
            .bind(subtype)
            .fetch_one(&mut *tx)
            .await
            .map_err(storage)?;
            sqlx::query("INSERT INTO cash_transaction_components (workspace_id, cash_transaction_id, account_id, amount, currency, ordinal, label, source_key, metadata_json) VALUES (?1, ?2, ?3, ?4, ?5, 0, '', '', '{}')")
                .bind(workspace).bind(id).bind(body.account_id).bind(&amount_text).bind(&currency)
                .execute(&mut *tx).await.map_err(storage)?;
            let seq: i64 = sqlx::query_scalar("UPDATE workspaces SET ledger_seq = ledger_seq + 1 WHERE id = ?1 RETURNING ledger_seq")
                .bind(workspace)
                .fetch_one(&mut *tx)
                .await
                .map_err(storage)?;
            insert_receipt_sqlite(&mut tx, &receipt_id, workspace, user_id, idempotency_key, &digest, id, seq, now).await?;
            tx.commit().await.map_err(storage)?;
            crate::relation::match_transactions(state, workspace, &[id]).await?;
            (id, seq)
        }
        Db::Postgres(pool) => {
            let mut tx = pool.begin().await.map_err(storage)?;
            let owned: i64 = sqlx::query_scalar("SELECT count(*) FROM accounts WHERE workspace_id = $1 AND id = $2 AND active = true")
                .bind(workspace)
                .bind(body.account_id)
                .fetch_one(&mut *tx)
                .await
                .map_err(storage)?;
            if owned == 0 {
                return Err(FtError::bad_request("cash_account_invalid"));
            }
            let id: i64 = sqlx::query_scalar(
                "INSERT INTO cash_transactions (workspace_id, account_id, occurred_at, amount, currency, counterparty, note, created_at, deleted_by, delete_reason, record_type, counterparty_account, record_subtype, counterparty_account_attrs, cash_granularity, state, row_revision, record_origin) VALUES ($1, $2, $3::timestamptz, $4::numeric, $5, '', $6, $7::timestamptz, '', '', $8, '', $9, '[]'::json, 'atomic', 'posted', 1, 'manual') RETURNING id::bigint",
            )
            .bind(workspace)
            .bind(body.account_id)
            .bind(occurred_at.sqlite_text())
            .bind(&amount_text)
            .bind(&currency)
            .bind(&body.note)
            .bind(now.sqlite_text())
            .bind(&body.record_type)
            .bind(subtype)
            .fetch_one(&mut *tx)
            .await
            .map_err(storage)?;
            sqlx::query("INSERT INTO cash_transaction_components (workspace_id, cash_transaction_id, account_id, amount, currency, ordinal, label, source_key, metadata_json) VALUES ($1, $2, $3, $4::numeric, $5, 0, '', '', '{}'::json)")
                .bind(workspace).bind(id).bind(body.account_id).bind(&amount_text).bind(&currency)
                .execute(&mut *tx).await.map_err(storage)?;
            let seq: i64 = sqlx::query_scalar("UPDATE workspaces SET ledger_seq = ledger_seq + 1 WHERE id = $1 RETURNING ledger_seq")
                .bind(workspace)
                .fetch_one(&mut *tx)
                .await
                .map_err(storage)?;
            insert_receipt_postgres(&mut tx, &receipt_id, workspace, user_id, idempotency_key, &digest, id, seq, now).await?;
            tx.commit().await.map_err(storage)?;
            crate::relation::match_transactions(state, workspace, &[id]).await?;
            (id, seq)
        }
    };

    Ok(json!({
        "receipt_id": receipt_id,
        "transaction_id": transaction_id,
        "ledger_seq": ledger_seq,
    }))
}

fn summary(transaction_id: i64, ledger_seq: i64) -> String {
    json!({ "transaction_id": transaction_id, "ledger_seq": ledger_seq }).to_string()
}

async fn insert_receipt_sqlite(
    tx: &mut sqlx::Transaction<'_, sqlx::Sqlite>,
    receipt_id: &str,
    workspace: &str,
    user_id: &str,
    key: &str,
    digest: &str,
    transaction_id: i64,
    ledger_seq: i64,
    now: LedgerTime,
) -> FtResult<()> {
    sqlx::query("INSERT INTO cash_mutation_receipts (id, workspace_id, user_id, idempotency_key, request_digest, operation_kind, result_summary, created_at) VALUES (?1, ?2, ?3, ?4, ?5, 'manual_create', ?6, ?7)")
        .bind(receipt_id)
        .bind(workspace)
        .bind(user_id)
        .bind(key)
        .bind(digest)
        .bind(summary(transaction_id, ledger_seq))
        .bind(now.sqlite_text())
        .execute(&mut **tx)
        .await
        .map_err(storage)?;
    Ok(())
}

async fn insert_receipt_postgres(
    tx: &mut sqlx::Transaction<'_, sqlx::Postgres>,
    receipt_id: &str,
    workspace: &str,
    user_id: &str,
    key: &str,
    digest: &str,
    transaction_id: i64,
    ledger_seq: i64,
    now: LedgerTime,
) -> FtResult<()> {
    sqlx::query("INSERT INTO cash_mutation_receipts (id, workspace_id, user_id, idempotency_key, request_digest, operation_kind, result_summary, created_at) VALUES ($1, $2, $3, $4, $5, 'manual_create', $6::json, $7::timestamptz)")
        .bind(receipt_id)
        .bind(workspace)
        .bind(user_id)
        .bind(key)
        .bind(digest)
        .bind(summary(transaction_id, ledger_seq))
        .bind(now.sqlite_text())
        .execute(&mut **tx)
        .await
        .map_err(storage)?;
    Ok(())
}

/// 幂等重放：同键同摘要返回原收据；同键不同摘要视为冲突。
pub async fn replay(
    state: &AppState,
    workspace: &str,
    user_id: &str,
    key: &str,
    digest: &str,
) -> FtResult<Option<Value>> {
    const SQL: &str = "SELECT id, request_digest, result_summary FROM cash_mutation_receipts WHERE workspace_id = ?1 AND user_id = ?2 AND idempotency_key = ?3";
    const SQL_PG: &str = "SELECT id, request_digest, result_summary::text AS result_summary FROM cash_mutation_receipts WHERE workspace_id = $1 AND user_id = $2 AND idempotency_key = $3";
    let found = match &state.db {
        Db::Sqlite(pool) => sqlx::query(SQL)
            .bind(workspace)
            .bind(user_id)
            .bind(key)
            .fetch_optional(pool)
            .await
            .map_err(storage)?
            .map(decode_receipt)
            .transpose()?,
        Db::Postgres(pool) => sqlx::query(SQL_PG)
            .bind(workspace)
            .bind(user_id)
            .bind(key)
            .fetch_optional(pool)
            .await
            .map_err(storage)?
            .map(decode_receipt)
            .transpose()?,
    };
    let Some((receipt_id, stored_digest, summary_text)) = found else {
        return Ok(None);
    };
    if stored_digest != digest {
        return Err(FtError::conflict("mutation_idempotency_conflict"));
    }
    let summary: Value = serde_json::from_str(&summary_text).unwrap_or(Value::Null);
    Ok(Some(json!({
        "receipt_id": receipt_id,
        "transaction_id": summary.get("transaction_id").cloned().unwrap_or(Value::Null),
        "ledger_seq": summary.get("ledger_seq").cloned().unwrap_or(Value::Null),
        "replayed": true,
    })))
}

fn decode_receipt<R>(row: R) -> FtResult<(String, String, String)>
where
    R: sqlx::Row,
    for<'a> String: sqlx::Decode<'a, R::Database> + sqlx::Type<R::Database>,
    for<'a> &'a str: sqlx::ColumnIndex<R>,
{
    Ok((
        ft_store::rows::get_str(&row, "id")?,
        ft_store::rows::get_str(&row, "request_digest")?,
        ft_store::rows::get_str(&row, "result_summary")?,
    ))
}

/// 按 id 读收据：跨工作区不可见（404），同工作区他人收据 403。
pub async fn receipt_by_id(
    state: &AppState,
    workspace: &str,
    user_id: &str,
    receipt_id: &str,
) -> FtResult<Value> {
    const SQL: &str = "SELECT id, workspace_id, user_id, request_digest, result_summary FROM cash_mutation_receipts WHERE id = ?1";
    const SQL_PG: &str = "SELECT id, workspace_id, user_id, request_digest, result_summary::text AS result_summary FROM cash_mutation_receipts WHERE id = $1";
    let found = match &state.db {
        Db::Sqlite(pool) => sqlx::query(SQL).bind(receipt_id).fetch_optional(pool).await.map_err(storage)?.map(decode_receipt_row).transpose()?,
        Db::Postgres(pool) => sqlx::query(SQL_PG).bind(receipt_id).fetch_optional(pool).await.map_err(storage)?.map(decode_receipt_row).transpose()?,
    };
    let Some((id, stored_workspace, stored_user, digest, summary_text)) = found else {
        return Err(FtError::not_found("receipt_not_found"));
    };
    if stored_workspace != workspace {
        return Err(FtError::not_found("receipt_not_found"));
    }
    if stored_user != user_id {
        return Err(FtError::forbidden("receipt_access_denied"));
    }
    Ok(json!({
        "receipt_id": id,
        "request_digest": digest,
        "result_summary": serde_json::from_str::<Value>(&summary_text).unwrap_or(Value::Null),
    }))
}

fn decode_receipt_row<R>(row: R) -> FtResult<(String, String, String, String, String)>
where
    R: sqlx::Row,
    for<'a> String: sqlx::Decode<'a, R::Database> + sqlx::Type<R::Database>,
    for<'a> &'a str: sqlx::ColumnIndex<R>,
{
    Ok((
        ft_store::rows::get_str(&row, "id")?,
        ft_store::rows::get_str(&row, "workspace_id")?,
        ft_store::rows::get_str(&row, "user_id")?,
        ft_store::rows::get_str(&row, "request_digest")?,
        ft_store::rows::get_str(&row, "result_summary")?,
    ))
}

/// 按上下文（导入批次）重放：同键同摘要返回原收据，异摘要 409。
pub async fn replay_by_context(
    state: &AppState,
    workspace: &str,
    user_id: &str,
    context_kind: &str,
    key: &str,
    digest: &str,
) -> FtResult<Option<Value>> {
    const SQL: &str = "SELECT id, request_digest, result_summary FROM cash_mutation_receipts WHERE workspace_id = ?1 AND user_id = ?2 AND idempotency_key = ?3 AND context_kind = ?4";
    const SQL_PG: &str = "SELECT id, request_digest, result_summary::text AS result_summary FROM cash_mutation_receipts WHERE workspace_id = $1 AND user_id = $2 AND idempotency_key = $3 AND context_kind = $4";
    let found = match &state.db {
        Db::Sqlite(pool) => sqlx::query(SQL).bind(workspace).bind(user_id).bind(key).bind(context_kind).fetch_optional(pool).await.map_err(storage)?.map(decode_receipt).transpose()?,
        Db::Postgres(pool) => sqlx::query(SQL_PG).bind(workspace).bind(user_id).bind(key).bind(context_kind).fetch_optional(pool).await.map_err(storage)?.map(decode_receipt).transpose()?,
    };
    let Some((receipt_id, stored_digest, summary_text)) = found else {
        return Ok(None);
    };
    if stored_digest != digest {
        return Err(FtError::conflict("mutation_idempotency_conflict"));
    }
    let summary: Value = serde_json::from_str(&summary_text).unwrap_or(Value::Null);
    Ok(Some(json!({ "receipt_id": receipt_id, "result_summary": summary, "replayed": true })))
}

/// 按幂等键读收据（不比对摘要）：弃用入口的状态读取用。
pub async fn receipt_by_key(
    state: &AppState,
    workspace: &str,
    user_id: &str,
    key: &str,
) -> FtResult<Option<Value>> {
    const SQL: &str = "SELECT id, request_digest, result_summary FROM cash_mutation_receipts WHERE workspace_id = ?1 AND user_id = ?2 AND idempotency_key = ?3 ORDER BY created_at DESC LIMIT 1";
    const SQL_PG: &str = "SELECT id, request_digest, result_summary::text AS result_summary FROM cash_mutation_receipts WHERE workspace_id = $1 AND user_id = $2 AND idempotency_key = $3 ORDER BY created_at DESC LIMIT 1";
    let found = match &state.db {
        Db::Sqlite(pool) => sqlx::query(SQL).bind(workspace).bind(user_id).bind(key).fetch_optional(pool).await.map_err(storage)?.map(decode_receipt).transpose()?,
        Db::Postgres(pool) => sqlx::query(SQL_PG).bind(workspace).bind(user_id).bind(key).fetch_optional(pool).await.map_err(storage)?.map(decode_receipt).transpose()?,
    };
    let Some((receipt_id, digest, summary_text)) = found else {
        return Ok(None);
    };
    let summary: Value = serde_json::from_str(&summary_text).unwrap_or(Value::Null);
    Ok(Some(json!({ "receipt_id": receipt_id, "request_digest": digest, "result_summary": summary })))
}

pub(crate) fn storage(error: sqlx::Error) -> FtError {
    let constraint = error
        .as_database_error()
        .and_then(|db| db.constraint().map(str::to_string))
        .unwrap_or_default();
    tracing::error!(error = %error, constraint = %constraint, "storage error");
    FtError::new(503, "storage_unavailable")
}

pub(crate) fn is_unique_violation(error: &sqlx::Error) -> bool {
    match error {
        sqlx::Error::Database(db) => {
            let code = db.code().map(|code| code.to_string()).unwrap_or_default();
            // SQLite: 2067/1555；PostgreSQL: 23505
            code == "2067" || code == "1555" || code == "23505"
        }
        _ => false,
    }
}
