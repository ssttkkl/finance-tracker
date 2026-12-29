//! 手工记账在同一事务内保存流水、条目、关联候选、版本与收据。

mod receipts;
pub(crate) use receipts::{receipt_by_id, receipt_by_key, result_page};
mod batch;
pub(crate) use batch::Batch;
mod command;
mod investment;
pub(crate) use command::check_category;
pub use command::{command, transfer};
use ft_core::error::{FtError, FtResult};
use ft_store::Db;
pub(crate) use investment::create as create_investment;
use serde_json::{json, Value};

use crate::state::AppState;
use crate::workspace_access::{WorkspaceAccess, WorkspaceTx};

struct ActiveAccount {
    name: String,
    kind: String,
    currencies: Vec<String>,
}

impl ActiveAccount {
    fn supports(&self, currency: &str) -> bool {
        self.currencies.iter().any(|c| c == currency)
            || (self.currencies.is_empty()
                && ft_contracts::investment::ACCOUNT_TYPES.contains(&self.kind.as_str()))
    }
}

async fn active_account(tx: &mut WorkspaceTx, w: &str, id: i64) -> FtResult<Option<ActiveAccount>> {
    const QUERY: &str = "SELECT name, CAST(currencies AS TEXT),type FROM accounts
        WHERE workspace_id=$1 AND id=$2 AND active";
    type Account = (String, Option<String>, String);
    let account = match tx {
        WorkspaceTx::Sqlite(db) => sqlx::query_as::<_, Account>(QUERY)
            .bind(w)
            .bind(id)
            .fetch_optional(&mut **db)
            .await
            .map_err(storage)?,
        WorkspaceTx::Postgres(db) => sqlx::query_as::<_, Account>(
            "SELECT name, CAST(currencies AS TEXT),type FROM accounts
        WHERE workspace_id=$1 AND id=$2 AND active FOR SHARE",
        )
        .bind(w)
        .bind(id)
        .fetch_optional(&mut **db)
        .await
        .map_err(storage)?,
    };
    let Some((name, raw, kind)) = account else {
        return Ok(None);
    };
    let currencies = serde_json::from_str(raw.as_deref().unwrap_or("[]"))
        .map_err(|_| FtError::internal("storage_decode_failed"))?;
    Ok(Some(ActiveAccount {
        name,
        kind,
        currencies,
    }))
}

/// 手工记账绑定请求摘要，导入确认绑定唯一的预览批次。
pub(crate) enum Replay<'a> {
    Lookup,
    Account(&'a str, &'a str),
    Creation(&'a str, &'a str),
    Batch(&'a str, &'a str),
    InvestmentCash(&'a str),
    Import(&'a str),
    OnlineImport(String),
}

pub(crate) async fn replay(
    tx: &mut WorkspaceTx,
    workspace: &str,
    user_id: &str,
    key: &str,
    request: Replay<'_>,
) -> FtResult<Option<Value>> {
    type Receipt = (
        String,
        String,
        String,
        Option<String>,
        Option<String>,
        String,
    );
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
    let summary: Value =
        serde_json::from_str(&summary).map_err(|_| FtError::internal("storage_decode_failed"))?;
    // 原键已被其他批次或操作占用时，本次确认没有写入。
    if let Replay::Import(expected) = request {
        if operation != "import_confirm" || plan.as_deref() != Some(expected) {
            return Err(FtError::conflict("mutation_idempotency_conflict")
                .with_details(json!({"commit_state":"not_committed"})));
        }
    }
    if operation == "import_confirm" && matches!(request, Replay::Lookup | Replay::Import(_)) {
        let invalid = || FtError::internal("storage_decode_failed");
        let batch = plan.as_deref().ok_or_else(invalid)?;
        let context = context.ok_or_else(invalid)?;
        if context == ft_core::json::sha256_hex(batch) {
            let receipt = crate::import::confirmation::batch_receipt(&id, batch, summary)?;
            return Ok(Some(json!(receipt)));
        }
        // 在线提交绑定会话，不能当成同一计划的终端确认。
        let session = summary["session_id"].as_str().ok_or_else(invalid)?;
        if context != ft_core::json::sha256_hex(session) || summary["plan_id"] != batch {
            return Err(invalid());
        }
    }
    match request {
        Replay::Account(kind, expected) if operation != kind || digest != expected => {
            Err(FtError::conflict("mutation_idempotency_conflict"))
        }
        Replay::Lookup | Replay::Account(_, _)
            if matches!(
                operation.as_str(),
                "account_create" | "account_update" | "account_delete"
            ) =>
        {
            if summary["receipt_id"] != id
                || summary["operation_kind"] != operation
                || summary["account"]["receipt_id"] != id
                || summary["committed"] != true
            {
                return Err(FtError::internal("storage_decode_failed"));
            }
            Ok(Some(summary))
        }
        Replay::Lookup
            if (operation == "mutation"
                && plan.as_deref().is_some_and(crate::cash_page::draft::ours))
                || (operation == "save_draft" && plan.is_none()) =>
        {
            if summary["receipt_id"] != id
                || summary["plan_id"].as_str() != plan.as_deref()
                || summary["operation_kind"] != operation
                || summary["committed"] != true
            {
                return Err(FtError::internal("storage_decode_failed"));
            }
            Ok(Some(summary))
        }
        Replay::Lookup
            if !matches!(
                operation.as_str(),
                "cash_create_manual" | "cash_create_transfer"
            ) =>
        {
            Ok(Some(json!({
                "receipt_id": id, "request_digest": digest, "result_summary": summary
            })))
        }
        Replay::Creation(kind, expected) if operation != kind || digest != expected => {
            Err(FtError::conflict("mutation_idempotency_conflict"))
        }
        Replay::Lookup | Replay::Creation(_, _) => {
            let receipt: ft_contracts::cash_ledger::CashCreationReceipt =
                serde_json::from_value(summary)
                    .map_err(|_| FtError::internal("storage_decode_failed"))?;
            if receipt.receipt_id != id || receipt.operation_kind != operation || !receipt.committed
            {
                return Err(FtError::internal("storage_decode_failed"));
            }
            Ok(Some(json!(receipt)))
        }
        Replay::Batch(kind, expected) if operation == kind && digest == expected => {
            Ok(Some(json!({
                "receipt_id": id, "result_summary": summary, "replayed": true
            })))
        }
        Replay::InvestmentCash(expected) if operation == "manual_create" && digest == expected => {
            Ok(Some(json!({
                "receipt_id": id, "transaction_id": summary["transaction_id"],
                "ledger_seq": summary["ledger_seq"], "replayed": true
            })))
        }
        Replay::OnlineImport(expected) if operation == "import_confirm" && digest == expected => {
            if summary["receipt_id"] != id
                || summary["committed"] != true
                || summary["plan_id"].as_str() != plan.as_deref()
            {
                return Err(FtError::internal("storage_decode_failed"));
            }
            Ok(Some(summary))
        }
        _ => Err(FtError::conflict("mutation_idempotency_conflict")),
    }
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
    Ok(Some(
        json!({ "receipt_id": receipt_id, "result_summary": summary, "replayed": true }),
    ))
}

pub(crate) fn storage(error: sqlx::Error) -> FtError {
    if let Some(failure) = crate::import::diagnostic::storage(&error) {
        return failure;
    }
    let kind = error.as_database_error().map(|db| db.kind());
    tracing::error!(?kind, "storage error");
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

#[derive(Clone, Default, serde::Serialize, serde::Deserialize)]
pub(crate) struct Standalone {
    pub category_id: Option<String>,
    pub note: String,
    pub counterparty: String,
    pub counterparty_account: String,
    pub counterparty_account_attrs: Vec<String>,
}

impl Standalone {
    pub fn new(note: &str, party: &str) -> Self {
        Self {
            note: note.into(),
            counterparty: party.into(),
            ..Self::default()
        }
    }
}

pub(crate) async fn standalone_sqlite(
    tx: &mut sqlx::Transaction<'_, sqlx::Sqlite>,
    workspace: &str,
    transaction_id: i64,
    fields: &Standalone,
    manual: &[String],
) -> FtResult<()> {
    let entry_id = uuid::Uuid::new_v4().to_string();
    let marked = json!(manual).to_string();
    sqlx::query("INSERT INTO cash_entries (id, workspace_id, root_transaction_id, revision, category_id, note, counterparty, counterparty_account, counterparty_account_attrs, manual_fields, split_inherit, identity_transaction_id) VALUES (?1, ?2, ?3, 1, ?6, ?4, ?5, ?7, ?8, ?9, 1, ?3)")
        .bind(&entry_id)
        .bind(workspace)
        .bind(transaction_id)
        .bind(&fields.note)
        .bind(&fields.counterparty)
        .bind(&fields.category_id)
        .bind(&fields.counterparty_account)
        .bind(json!(fields.counterparty_account_attrs).to_string())
        .bind(&marked)
        .execute(&mut **tx)
        .await
        .map_err(storage)?;
    sqlx::query("INSERT INTO cash_entry_members (workspace_id, transaction_id, entry_id, standalone_values, standalone_manual_fields) VALUES (?1, ?2, ?3, ?4, ?5)")
        .bind(workspace)
        .bind(transaction_id)
        .bind(&entry_id)
        .bind(json!(fields).to_string())
        .bind(&marked)
        .execute(&mut **tx)
        .await
        .map_err(storage)?;
    Ok(())
}

pub(crate) async fn standalone_postgres(
    tx: &mut sqlx::Transaction<'_, sqlx::Postgres>,
    workspace: &str,
    transaction_id: i64,
    fields: &Standalone,
    manual: &[String],
) -> FtResult<()> {
    let entry_id = uuid::Uuid::new_v4().to_string();
    let marked = json!(manual).to_string();
    sqlx::query("INSERT INTO cash_entries (id, workspace_id, root_transaction_id, revision, category_id, note, counterparty, counterparty_account, counterparty_account_attrs, manual_fields, split_inherit, identity_transaction_id) VALUES ($1, $2, $3, 1, $6, $4, $5, $7, $8::json, $9::json, true, $3)")
        .bind(&entry_id)
        .bind(workspace)
        .bind(transaction_id)
        .bind(&fields.note)
        .bind(&fields.counterparty)
        .bind(&fields.category_id)
        .bind(&fields.counterparty_account)
        .bind(json!(fields.counterparty_account_attrs).to_string())
        .bind(&marked)
        .execute(&mut **tx)
        .await
        .map_err(storage)?;
    sqlx::query("INSERT INTO cash_entry_members (workspace_id, transaction_id, entry_id, standalone_values, standalone_manual_fields) VALUES ($1, $2, $3, $4::json, $5::json)")
        .bind(workspace)
        .bind(transaction_id)
        .bind(&entry_id)
        .bind(json!(fields).to_string())
        .bind(&marked)
        .execute(&mut **tx)
        .await
        .map_err(storage)?;
    Ok(())
}
