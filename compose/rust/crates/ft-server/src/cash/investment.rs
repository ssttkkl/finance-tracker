//! 投资资金进出记录，供投资事件关联使用。

use super::{replay, standalone_postgres, standalone_sqlite, storage, Replay, Standalone};
use ft_core::error::{FtError, FtResult};
use ft_core::json::{canonical_digest, object};
use ft_core::money::Money;
use ft_core::time::LedgerTime;
use serde::Deserialize;
use serde_json::{json, Value};

use crate::state::AppState;
use crate::workspace_access::{WorkspaceAccess, WorkspaceTx};

#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
struct InvestmentCashRecord {
    account_id: i64,
    amount: String,
    currency: String,
    occurred_at: String,
    record_type: String,
    #[serde(default)]
    note: String,
}

pub(crate) async fn create(
    state: &AppState,
    access: &WorkspaceAccess,
    idempotency_key: &str,
    payload: Value,
) -> FtResult<Value> {
    if !payload.is_object() {
        return Err(FtError::bad_request("cash_payload_invalid"));
    }
    let body: InvestmentCashRecord = serde_json::from_value(payload)
        .map_err(|_| FtError::bad_request("cash_payload_invalid"))?;
    if !matches!(
        body.record_type.as_str(),
        "investment_in" | "investment_out"
    ) {
        return Err(FtError::bad_request("cash_record_type_invalid"));
    }
    let workspace = access.workspace.as_str();
    let user_id = access.user_id.as_str();
    let amount = Money::parse(&body.amount)?;
    if amount.is_zero() || amount.is_negative() != (body.record_type == "investment_out") {
        return Err(FtError::bad_request("invalid_amount"));
    }
    let occurred_at = LedgerTime::parse_stored_text(&body.occurred_at)?;
    let currency = body.currency.trim().to_ascii_uppercase();
    if currency.len() != 3 || !currency.bytes().all(|b| b.is_ascii_uppercase()) {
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
    if let Some(existing) = replay(
        &mut locked,
        workspace,
        user_id,
        idempotency_key,
        Replay::InvestmentCash(&digest),
    )
    .await?
    {
        return Ok(existing);
    }

    let account = super::active_account(&mut locked, workspace, body.account_id)
        .await?
        .ok_or_else(|| FtError::bad_request("cash_account_invalid"))?;
    if !account.supports(&currency) {
        return Err(FtError::bad_request("cash_currency_invalid"));
    }

    let receipt_id = uuid::Uuid::new_v4().to_string();
    let now = LedgerTime::now();
    let amount_text = amount.stored_text(state.db.dialect());

    let (transaction_id, ledger_seq) = match &mut locked {
        WorkspaceTx::Sqlite(tx) => {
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
            .bind("not_applicable")
            .fetch_one(&mut **tx)
            .await
            .map_err(storage)?;
            sqlx::query("INSERT INTO cash_transaction_components (workspace_id, cash_transaction_id, account_id, amount, currency, ordinal, label, source_key, metadata_json) VALUES (?1, ?2, ?3, ?4, ?5, 0, '', '', '{}')")
                .bind(workspace).bind(id).bind(body.account_id).bind(&amount_text).bind(&currency)
                .execute(&mut **tx).await.map_err(storage)?;
            standalone_sqlite(tx, workspace, id, &Standalone::new(&body.note, ""), &[]).await?;
            let seq: i64 = sqlx::query_scalar("UPDATE workspaces SET ledger_seq = ledger_seq + 1 WHERE id = ?1 RETURNING ledger_seq")
                .bind(workspace)
                .fetch_one(&mut **tx)
                .await
                .map_err(storage)?;
            insert_receipt_sqlite(
                tx,
                &receipt_id,
                workspace,
                user_id,
                idempotency_key,
                &digest,
                id,
                seq,
                now,
            )
            .await?;
            (id, seq)
        }
        WorkspaceTx::Postgres(tx) => {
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
            .bind("not_applicable")
            .fetch_one(&mut **tx)
            .await
            .map_err(storage)?;
            sqlx::query("INSERT INTO cash_transaction_components (workspace_id, cash_transaction_id, account_id, amount, currency, ordinal, label, source_key, metadata_json) VALUES ($1, $2, $3, $4::numeric, $5, 0, '', '', '{}'::json)")
                .bind(workspace).bind(id).bind(body.account_id).bind(&amount_text).bind(&currency)
                .execute(&mut **tx).await.map_err(storage)?;
            standalone_postgres(tx, workspace, id, &Standalone::new(&body.note, ""), &[]).await?;
            let seq: i64 = sqlx::query_scalar("UPDATE workspaces SET ledger_seq = ledger_seq + 1 WHERE id = $1 RETURNING ledger_seq")
                .bind(workspace)
                .fetch_one(&mut **tx)
                .await
                .map_err(storage)?;
            insert_receipt_postgres(
                tx,
                &receipt_id,
                workspace,
                user_id,
                idempotency_key,
                &digest,
                id,
                seq,
                now,
            )
            .await?;
            (id, seq)
        }
    };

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
