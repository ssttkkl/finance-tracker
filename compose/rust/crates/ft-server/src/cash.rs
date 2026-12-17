//! 手工记账在同一事务内保存流水、条目、关联候选、版本与收据。

mod batch;
pub(crate) use batch::Batch;
mod command;
pub use command::{command, transfer};
use ft_core::error::{FtError, FtResult};
use ft_core::json::{canonical_digest, object};
use ft_core::money::Money;
use ft_core::time::LedgerTime;
use ft_store::Db;
use serde::Deserialize;
use serde_json::{json, Value};

use crate::state::AppState;
use crate::workspace_access::{WorkspaceAccess, WorkspaceTx};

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
    access: &WorkspaceAccess,
    idempotency_key: &str,
    body: &CreateCashRecord,
) -> FtResult<Value> {
    let workspace = access.workspace.as_str();
    let user_id = access.user_id.as_str();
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

    let mut locked = access.begin_write(state).await?;
    if let Some(existing) = replay(&mut locked, workspace, user_id, idempotency_key, Replay::Manual(&digest)).await? {
        return Ok(existing);
    }

    let receipt_id = uuid::Uuid::new_v4().to_string();
    let now = LedgerTime::now();
    let amount_text = amount.stored_text(state.db.dialect());

    let (transaction_id, ledger_seq) = match &mut locked {
        WorkspaceTx::Sqlite(tx) => {
            let owned: i64 = sqlx::query_scalar("SELECT count(*) FROM accounts WHERE workspace_id = ?1 AND id = ?2 AND active = 1")
                .bind(workspace)
                .bind(body.account_id)
                .fetch_one(&mut **tx)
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
            .fetch_one(&mut **tx)
            .await
            .map_err(storage)?;
            sqlx::query("INSERT INTO cash_transaction_components (workspace_id, cash_transaction_id, account_id, amount, currency, ordinal, label, source_key, metadata_json) VALUES (?1, ?2, ?3, ?4, ?5, 0, '', '', '{}')")
                .bind(workspace).bind(id).bind(body.account_id).bind(&amount_text).bind(&currency)
                .execute(&mut **tx).await.map_err(storage)?;
            standalone_sqlite(tx, workspace, id, &body.note, "").await?;
            let seq: i64 = sqlx::query_scalar("UPDATE workspaces SET ledger_seq = ledger_seq + 1 WHERE id = ?1 RETURNING ledger_seq")
                .bind(workspace)
                .fetch_one(&mut **tx)
                .await
                .map_err(storage)?;
            insert_receipt_sqlite(tx, &receipt_id, workspace, user_id, idempotency_key, &digest, id, seq, now).await?;
            (id, seq)
        }
        WorkspaceTx::Postgres(tx) => {
            let owned = sqlx::query("SELECT id FROM accounts WHERE workspace_id = $1 AND id = $2 AND active = true FOR SHARE")
                .bind(workspace)
                .bind(body.account_id)
                .fetch_optional(&mut **tx)
                .await
                .map_err(storage)?;
            if owned.is_none() {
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
            .fetch_one(&mut **tx)
            .await
            .map_err(storage)?;
            sqlx::query("INSERT INTO cash_transaction_components (workspace_id, cash_transaction_id, account_id, amount, currency, ordinal, label, source_key, metadata_json) VALUES ($1, $2, $3, $4::numeric, $5, 0, '', '', '{}'::json)")
                .bind(workspace).bind(id).bind(body.account_id).bind(&amount_text).bind(&currency)
                .execute(&mut **tx).await.map_err(storage)?;
            standalone_postgres(tx, workspace, id, &body.note, "").await?;
            let seq: i64 = sqlx::query_scalar("UPDATE workspaces SET ledger_seq = ledger_seq + 1 WHERE id = $1 RETURNING ledger_seq")
                .bind(workspace)
                .fetch_one(&mut **tx)
                .await
                .map_err(storage)?;
            insert_receipt_postgres(tx, &receipt_id, workspace, user_id, idempotency_key, &digest, id, seq, now).await?;
            (id, seq)
        }
    };

    // 普通手工记录不能参与外部配对。
    locked.commit().await?;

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

/// 手工记账绑定请求摘要，导入确认绑定唯一的预览批次。
pub(crate) enum Replay<'a> {
    Lookup,
    Account(&'a str, &'a str),
    Creation(&'a str, &'a str),
    Batch(&'a str, &'a str),
    Manual(&'a str),
    Import(&'a str),
}

pub(crate) async fn replay(
    tx: &mut WorkspaceTx,
    workspace: &str,
    user_id: &str,
    key: &str,
    request: Replay<'_>,
) -> FtResult<Option<Value>> {
    type Receipt = (String, String, String, Option<String>, Option<String>, String);
    let found = match tx {
        WorkspaceTx::Sqlite(conn) => sqlx::query_as::<_, Receipt>(
            "SELECT id, operation_kind, request_digest, plan_id, context_digest, result_summary
             FROM cash_mutation_receipts WHERE workspace_id=?1 AND user_id=?2 AND idempotency_key=?3")
            .bind(workspace).bind(user_id).bind(key)
            .fetch_optional(&mut **conn).await.map_err(storage)?,
        WorkspaceTx::Postgres(conn) => sqlx::query_as::<_, Receipt>(
            "SELECT id, operation_kind, request_digest, plan_id, context_digest, result_summary::text
             FROM cash_mutation_receipts WHERE workspace_id=$1 AND user_id=$2 AND idempotency_key=$3")
            .bind(workspace).bind(user_id).bind(key)
            .fetch_optional(&mut **conn).await.map_err(storage)?,
    };
    let Some((id, operation, digest, plan, context, summary)) = found else {
        return Ok(None);
    };
    let summary: Value = serde_json::from_str(&summary)
        .map_err(|_| FtError::internal("storage_decode_failed"))?;
    match request {
        Replay::Account(kind, expected) if operation != kind || digest != expected =>
            Err(FtError::conflict("mutation_idempotency_conflict")),
        Replay::Lookup | Replay::Account(_, _) if matches!(operation.as_str(), "account_create" | "account_update" | "account_delete") => {
            if summary["receipt_id"] != id || summary["operation_kind"] != operation ||
               summary["account"]["receipt_id"] != id || summary["committed"] != true {
                return Err(FtError::internal("storage_decode_failed"));
            }
            Ok(Some(summary))
        }
        Replay::Lookup if (operation == "mutation" && plan.as_deref().is_some_and(crate::cash_page::draft::ours))
            || (operation == "save_draft" && plan.is_none()) => {
            if summary["receipt_id"] != id || summary["plan_id"].as_str() != plan.as_deref()
                || summary["operation_kind"] != operation || summary["committed"] != true {
                return Err(FtError::internal("storage_decode_failed"));
            }
            Ok(Some(summary))
        }
        Replay::Lookup if !matches!(operation.as_str(), "cash_create_manual" | "cash_create_transfer") => Ok(Some(json!({
            "receipt_id": id, "request_digest": digest, "result_summary": summary
        }))),
        Replay::Creation(kind, expected) if operation != kind || digest != expected =>
            Err(FtError::conflict("mutation_idempotency_conflict")),
        Replay::Lookup | Replay::Creation(_, _) => {
            let receipt: ft_contracts::cash_ledger::CashCreationReceipt = serde_json::from_value(summary)
                .map_err(|_| FtError::internal("storage_decode_failed"))?;
            if receipt.receipt_id != id || receipt.operation_kind != operation || !receipt.committed {
                return Err(FtError::internal("storage_decode_failed"));
            }
            Ok(Some(json!(receipt)))
        }
        Replay::Batch(kind, expected) if operation == kind && digest == expected => {
            Ok(Some(json!({
                "receipt_id": id, "result_summary": summary, "replayed": true
            })))
        }
        Replay::Manual(expected) if operation == "manual_create" && digest == expected => Ok(Some(json!({
            "receipt_id": id, "transaction_id": summary["transaction_id"],
            "ledger_seq": summary["ledger_seq"], "replayed": true
        }))),
        Replay::Import(batch) if operation == "import_confirm" && plan.as_deref() == Some(batch)
            && context == Some(ft_core::json::sha256_hex(batch)) => Ok(Some(json!({
                "receipt_id": id, "result_summary": summary, "replayed": true
            }))),
        _ => Err(FtError::conflict("mutation_idempotency_conflict")),
    }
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

/// 同键须匹配操作类型和摘要，避免将其他操作的结果作为本次收据。
pub async fn replay_by_context(
    state: &AppState,
    workspace: &str,
    user_id: &str,
    operation: &str,
    key: &str,
    digest: &str,
) -> FtResult<Option<Value>> {
    type Receipt = (String, String, String, String);
    let found = match &state.db {
        Db::Sqlite(pool) => sqlx::query_as::<_, Receipt>(
            "SELECT id, operation_kind, request_digest, result_summary FROM cash_mutation_receipts
             WHERE workspace_id=$1 AND user_id=$2 AND idempotency_key=$3")
            .bind(workspace).bind(user_id).bind(key)
            .fetch_optional(pool).await.map_err(storage)?,
        Db::Postgres(pool) => sqlx::query_as::<_, Receipt>(
            "SELECT id, operation_kind, request_digest, result_summary::text FROM cash_mutation_receipts
             WHERE workspace_id=$1 AND user_id=$2 AND idempotency_key=$3")
            .bind(workspace).bind(user_id).bind(key)
            .fetch_optional(pool).await.map_err(storage)?,
    };
    let Some((receipt_id, stored_operation, stored_digest, summary_text)) = found else {
        return Ok(None);
    };
    if stored_operation != operation || stored_digest != digest {
        return Err(FtError::conflict("mutation_idempotency_conflict"));
    }
    let summary: Value = serde_json::from_str(&summary_text)
        .map_err(|_| FtError::internal("storage_decode_failed"))?;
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

fn standalone_values(note: &str, counterparty: &str) -> String {
    json!({
        "category_id": null,
        "note": note,
        "counterparty": counterparty,
        "counterparty_account": "",
        "counterparty_account_attrs": [],
    }).to_string()
}

pub(crate) async fn standalone_sqlite(
    tx: &mut sqlx::Transaction<'_, sqlx::Sqlite>,
    workspace: &str,
    transaction_id: i64,
    note: &str,
    counterparty: &str,
) -> FtResult<()> {
    let entry_id = uuid::Uuid::new_v4().to_string();
    sqlx::query("INSERT INTO cash_entries (id, workspace_id, root_transaction_id, revision, category_id, note, counterparty, counterparty_account, counterparty_account_attrs, manual_fields, split_inherit, identity_transaction_id) VALUES (?1, ?2, ?3, 1, NULL, ?4, ?5, '', '[]', '[]', 1, ?3)")
        .bind(&entry_id)
        .bind(workspace)
        .bind(transaction_id)
        .bind(note)
        .bind(counterparty)
        .execute(&mut **tx)
        .await
        .map_err(storage)?;
    sqlx::query("INSERT INTO cash_entry_members (workspace_id, transaction_id, entry_id, standalone_values, standalone_manual_fields) VALUES (?1, ?2, ?3, ?4, '[]')")
        .bind(workspace)
        .bind(transaction_id)
        .bind(&entry_id)
        .bind(standalone_values(note, counterparty))
        .execute(&mut **tx)
        .await
        .map_err(storage)?;
    Ok(())
}

pub(crate) async fn standalone_postgres(
    tx: &mut sqlx::Transaction<'_, sqlx::Postgres>,
    workspace: &str,
    transaction_id: i64,
    note: &str,
    counterparty: &str,
) -> FtResult<()> {
    let entry_id = uuid::Uuid::new_v4().to_string();
    sqlx::query("INSERT INTO cash_entries (id, workspace_id, root_transaction_id, revision, category_id, note, counterparty, counterparty_account, counterparty_account_attrs, manual_fields, split_inherit, identity_transaction_id) VALUES ($1, $2, $3, 1, NULL, $4, $5, '', '[]'::json, '[]'::json, true, $3)")
        .bind(&entry_id)
        .bind(workspace)
        .bind(transaction_id)
        .bind(note)
        .bind(counterparty)
        .execute(&mut **tx)
        .await
        .map_err(storage)?;
    sqlx::query("INSERT INTO cash_entry_members (workspace_id, transaction_id, entry_id, standalone_values, standalone_manual_fields) VALUES ($1, $2, $3, $4::json, '[]'::json)")
        .bind(workspace)
        .bind(transaction_id)
        .bind(&entry_id)
        .bind(standalone_values(note, counterparty))
        .execute(&mut **tx)
        .await
        .map_err(storage)?;
    Ok(())
}
