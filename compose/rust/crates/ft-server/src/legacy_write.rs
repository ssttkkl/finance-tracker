//! 旧形状入口的写路径：账户/分类/流水维护、转账、计划、投影与成员。
//!
//! 规则与主链路一致：先按幂等键判重放，再在单事务里写事实、推进 `ledger_seq`、落收据。
//! 单语句操作（改名、软删、排序、投影）直接一条 UPDATE/DELETE，不额外开事务。

use ft_core::error::{FtError, FtResult};
use ft_core::json::sha256_hex;
use ft_core::money::Money;
use ft_core::time::LedgerTime;
use ft_store::Db;
use serde_json::{json, Value};

use crate::legacy::{exec, scalar_i64, select, Bind};
use crate::state::AppState;

fn storage(error: sqlx::Error) -> FtError {
    tracing::error!(error = %error, "storage error");
    FtError::internal("storage_unavailable")
}

fn required_str<'a>(body: &'a Value, field: &'a str) -> FtResult<&'a str> {
    body.get(field)
        .and_then(Value::as_str)
        .ok_or_else(|| FtError::bad_request("payload_invalid").with_details(json!({ "field": field })))
}

/// 幂等键：与主链路同一个收据表，`context_kind = 'edit'` 用于这些旧写入口。
pub async fn replay(state: &AppState, workspace: &str, user_id: &str, key: &str, digest: &str) -> FtResult<Option<Value>> {
    crate::cash::replay_by_context(state, workspace, user_id, "edit", key, digest).await
}

pub fn digest_of(body: &Value) -> String {
    sha256_hex(&ft_core::json::canonical_text(body))
}

async fn bump_seq(state: &AppState, workspace: &str) -> FtResult<i64> {
    let seq = scalar_i64(
        state,
        "UPDATE workspaces SET ledger_seq = ledger_seq + 1 WHERE id = ? RETURNING ledger_seq AS value",
        &[Bind::Text(workspace.to_string())],
    )
    .await?
    .ok_or_else(|| FtError::not_found("workspace_not_found"))?;
    Ok(seq)
}

async fn insert_receipt(
    state: &AppState,
    workspace: &str,
    user_id: &str,
    key: &str,
    digest: &str,
    kind: &str,
    summary: &Value,
) -> FtResult<String> {
    let receipt_id = uuid::Uuid::new_v4().to_string();
    let context_digest = sha256_hex(key);
    exec(
        state,
        "INSERT INTO cash_mutation_receipts (id, workspace_id, user_id, idempotency_key, request_digest, operation_kind, context_kind, context_digest, result_summary, created_at) VALUES (?, ?, ?, ?, ?, ?, 'edit', ?, ?{json}, ?{ts})",
        &[
            Bind::Text(receipt_id.clone()),
            Bind::Text(workspace.to_string()),
            Bind::Text(user_id.to_string()),
            Bind::Text(key.to_string()),
            Bind::Text(digest.to_string()),
            Bind::Text(kind.to_string()),
            Bind::Text(context_digest),
            Bind::Text(summary.to_string()),
            Bind::Text(LedgerTime::now().sqlite_text()),
        ],
    )
    .await?;
    Ok(receipt_id)
}

/// 写收尾（不推进版本）：计划这类预写入不动 `ledger_seq`。
async fn finish_without_bump(
    state: &AppState,
    workspace: &str,
    user_id: &str,
    key: &str,
    digest: &str,
    kind: &str,
    summary: Value,
) -> FtResult<Value> {
    let receipt_id = insert_receipt(state, workspace, user_id, key, digest, kind, &summary).await?;
    Ok(json!({ "receipt_id": receipt_id, "result_summary": summary, "replayed": false }))
}

/// 写收尾：推进版本并落收据，返回统一结果。
async fn finish(
    state: &AppState,
    workspace: &str,
    user_id: &str,
    key: &str,
    digest: &str,
    kind: &str,
    mut summary: Value,
) -> FtResult<Value> {
    let seq = bump_seq(state, workspace).await?;
    if let Some(object) = summary.as_object_mut() {
        object.insert("ledger_seq".to_string(), json!(seq));
    }
    let receipt_id = insert_receipt(state, workspace, user_id, key, digest, kind, &summary).await?;
    Ok(json!({ "receipt_id": receipt_id, "result_summary": summary, "replayed": false }))
}

async fn require_account(state: &AppState, workspace: &str, account_id: i64) -> FtResult<()> {
    let found = scalar_i64(
        state,
        "SELECT cast(count(*) AS BIGINT) AS value FROM accounts WHERE workspace_id = ? AND id = ?",
        &[Bind::Text(workspace.to_string()), Bind::Int(account_id)],
    )
    .await?
    .unwrap_or(0);
    if found == 0 {
        return Err(FtError::not_found("account_not_found"));
    }
    Ok(())
}

async fn require_transaction(state: &AppState, workspace: &str, transaction_id: i64) -> FtResult<()> {
    let found = scalar_i64(
        state,
        "SELECT cast(count(*) AS BIGINT) AS value FROM cash_transactions WHERE workspace_id = ? AND id = ? AND deleted_at IS NULL",
        &[Bind::Text(workspace.to_string()), Bind::Int(transaction_id)],
    )
    .await?
    .unwrap_or(0);
    if found == 0 {
        return Err(FtError::not_found("cash_record_not_found"));
    }
    Ok(())
}

// ---- 账户与分类 ----

pub async fn delete_account(state: &AppState, workspace: &str, account_id: i64) -> FtResult<Value> {
    require_account(state, workspace, account_id).await?;
    let in_use = scalar_i64(
        state,
        "SELECT cast(count(*) AS BIGINT) AS value FROM cash_transactions WHERE workspace_id = ? AND account_id = ? AND deleted_at IS NULL",
        &[Bind::Text(workspace.to_string()), Bind::Int(account_id)],
    )
    .await?
    .unwrap_or(0);
    if in_use > 0 {
        return Err(FtError::conflict("account_in_use").with_details(json!({ "transactions": in_use })));
    }
    exec(
        state,
        "DELETE FROM accounts WHERE workspace_id = ? AND id = ?",
        &[Bind::Text(workspace.to_string()), Bind::Int(account_id)],
    )
    .await?;
    Ok(json!({ "deleted": account_id }))
}

pub async fn rename_workspace(state: &AppState, workspace: &str, body: &Value) -> FtResult<Value> {
    let name = required_str(body, "name")?.trim();
    if name.is_empty() {
        return Err(FtError::bad_request("workspace_name_invalid"));
    }
    let affected = exec(
        state,
        "UPDATE workspaces SET name = ? WHERE id = ?",
        &[Bind::Text(name.to_string()), Bind::Text(workspace.to_string())],
    )
    .await?;
    if affected == 0 {
        return Err(FtError::not_found("workspace_not_found"));
    }
    Ok(json!({ "id": workspace, "name": name }))
}


/// 删除工作区前的显式清理顺序：子表在前、父表在后。
///
/// `workspaces` 上的 `ON DELETE CASCADE` 逻辑上覆盖这些表，但「关系 → 组成项/交易」与
/// 「分类 → 父分类」这些 `ON DELETE RESTRICT` 边要求删除顺序确定，而级联的实际执行顺序在
/// SQLite 与 PostgreSQL 之间并不一致（按建表顺序 vs 依赖图），只靠级联会撞外键。
const WORKSPACE_PURGE_ORDER: &[&str] = &[
    "cash_entry_members",
    "cash_entries",
    "cash_issue_candidates",
    "cash_transaction_issues",
    "cash_source_bindings",
    "cash_relation_candidates",
    "transaction_relations",
    "cash_investment_funding_relations",
    "cash_transaction_components",
    "cash_transactions",
    "investment_events",
    "statement_account_mappings",
    "sync_cursors",
    "accounts",
    "cash_category_states",
    "cash_source_empty_pages",
    "cash_mutation_results",
    "cash_mutation_receipts",
    "cash_mutation_plans",
    "cash_import_confirmations",
    "cash_import_batches",
    "account_aliases",
];

/// 自引用分类的最后一步：反复删除没有子节点的行，避免撞 `fk_cash_categories_workspace_parent`。
const CATEGORY_LEAVES: &str = "DELETE FROM cash_categories WHERE workspace_id = ?1 AND id NOT IN (SELECT parent_id FROM cash_categories WHERE workspace_id = ?2 AND parent_id IS NOT NULL)";
const CATEGORY_LEAVES_PG: &str = "DELETE FROM cash_categories WHERE workspace_id = $1 AND id NOT IN (SELECT parent_id FROM cash_categories WHERE workspace_id = $2 AND parent_id IS NOT NULL)";

async fn purge_workspace(state: &AppState, workspace: &str) -> FtResult<()> {
    match &state.db {
        Db::Sqlite(pool) => {
            let mut tx = pool.begin().await.map_err(storage)?;
            for table in WORKSPACE_PURGE_ORDER {
                sqlx::query(sqlx::AssertSqlSafe(format!("DELETE FROM {table} WHERE workspace_id = ?1")))
                    .bind(workspace)
                    .execute(&mut *tx)
                    .await
                    .map_err(storage)?;
            }
            for _ in 0..32 {
                let affected = sqlx::query(CATEGORY_LEAVES)
                    .bind(workspace)
                    .bind(workspace)
                    .execute(&mut *tx)
                    .await
                    .map_err(storage)?
                    .rows_affected();
                if affected == 0 {
                    break;
                }
            }
            tx.commit().await.map_err(storage)?;
        }
        Db::Postgres(pool) => {
            let mut tx = pool.begin().await.map_err(storage)?;
            for table in WORKSPACE_PURGE_ORDER {
                sqlx::query(sqlx::AssertSqlSafe(format!("DELETE FROM {table} WHERE workspace_id = $1")))
                    .bind(workspace)
                    .execute(&mut *tx)
                    .await
                    .map_err(storage)?;
            }
            for _ in 0..32 {
                let affected = sqlx::query(CATEGORY_LEAVES_PG)
                    .bind(workspace)
                    .bind(workspace)
                    .execute(&mut *tx)
                    .await
                    .map_err(storage)?
                    .rows_affected();
                if affected == 0 {
                    break;
                }
            }
            tx.commit().await.map_err(storage)?;
        }
    }
    Ok(())
}

pub async fn delete_workspace(state: &AppState, workspace: &str, user_id: &str) -> FtResult<Value> {
    let admins = scalar_i64(
        state,
        "SELECT cast(count(*) AS BIGINT) AS value FROM workspace_memberships WHERE workspace_id = ? AND role = 'admin'",
        &[Bind::Text(workspace.to_string())],
    )
    .await?
    .unwrap_or(0);
    let others = scalar_i64(
        state,
        "SELECT cast(count(*) AS BIGINT) AS value FROM workspace_memberships WHERE workspace_id = ? AND user_id <> ?",
        &[Bind::Text(workspace.to_string()), Bind::Text(user_id.to_string())],
    )
    .await?
    .unwrap_or(0);
    if admins == 0 {
        return Err(FtError::forbidden("workspace_admin_required"));
    }
    if others > 0 {
        return Err(FtError::conflict("workspace_has_members").with_details(json!({ "members": others })));
    }
    purge_workspace(state, workspace).await?;
    exec(state, "DELETE FROM workspaces WHERE id = ?", &[Bind::Text(workspace.to_string())]).await?;
    exec(
        state,
        "UPDATE user_sessions SET active_workspace_id = NULL WHERE active_workspace_id = ?",
        &[Bind::Text(workspace.to_string())],
    )
    .await?;
    Ok(json!({ "deleted": workspace }))
}

pub async fn delete_category(state: &AppState, workspace: &str, category_id: &str) -> FtResult<Value> {
    let children = scalar_i64(
        state,
        "SELECT cast(count(*) AS BIGINT) AS value FROM cash_categories WHERE workspace_id = ? AND parent_id = ?",
        &[Bind::Text(workspace.to_string()), Bind::Text(category_id.to_string())],
    )
    .await?
    .unwrap_or(0);
    if children > 0 {
        return Err(FtError::conflict("category_has_children").with_details(json!({ "children": children })));
    }
    let used = scalar_i64(
        state,
        "SELECT cast(count(*) AS BIGINT) AS value FROM cash_transactions WHERE workspace_id = ? AND category_id = ? AND deleted_at IS NULL",
        &[Bind::Text(workspace.to_string()), Bind::Text(category_id.to_string())],
    )
    .await?
    .unwrap_or(0);
    if used > 0 {
        return Err(FtError::conflict("category_in_use").with_details(json!({ "transactions": used })));
    }
    exec(
        state,
        "DELETE FROM cash_categories WHERE workspace_id = ? AND id = ?",
        &[Bind::Text(workspace.to_string()), Bind::Text(category_id.to_string())],
    )
    .await?;
    Ok(json!({ "deleted": category_id }))
}

pub async fn reorder_category(state: &AppState, workspace: &str, category_id: &str, body: &Value) -> FtResult<Value> {
    let sort_order = body
        .get("sort_order")
        .and_then(Value::as_i64)
        .ok_or_else(|| FtError::bad_request("payload_invalid").with_details(json!({ "field": "sort_order" })))?;
    let affected = exec(
        state,
        "UPDATE cash_categories SET sort_order = ?, revision = revision + 1, updated_at = ?{ts} WHERE workspace_id = ? AND id = ?",
        &[
            Bind::Int(sort_order),
            Bind::Text(LedgerTime::now().sqlite_text()),
            Bind::Text(workspace.to_string()),
            Bind::Text(category_id.to_string()),
        ],
    )
    .await?;
    if affected == 0 {
        return Err(FtError::not_found("category_not_found"));
    }
    Ok(json!({ "id": category_id, "sort_order": sort_order }))
}

// ---- 流水 ----

pub async fn delete_cash_record(
    state: &AppState,
    workspace: &str,
    user_id: &str,
    transaction_id: i64,
    key: &str,
) -> FtResult<Value> {
    let body = json!({ "transaction_id": transaction_id });
    let digest = digest_of(&body);
    if let Some(existing) = replay(state, workspace, user_id, key, &digest).await? {
        return Ok(existing);
    }
    require_transaction(state, workspace, transaction_id).await?;
    let now = LedgerTime::now().sqlite_text();
    exec(
        state,
        "UPDATE cash_transactions SET deleted_at = ?{ts}, deleted_by = ?, delete_reason = ? WHERE workspace_id = ? AND id = ?",
        &[
            Bind::Text(now),
            Bind::Text(user_id.to_string()),
            Bind::Text("legacy_delete".to_string()),
            Bind::Text(workspace.to_string()),
            Bind::Int(transaction_id),
        ],
    )
    .await?;
    finish(
        state,
        workspace,
        user_id,
        key,
        &digest,
        "cash_delete",
        json!({ "transaction_id": transaction_id }),
    )
    .await
}

pub async fn patch_draft(
    state: &AppState,
    workspace: &str,
    user_id: &str,
    transaction_id: i64,
    body: &Value,
    key: &str,
) -> FtResult<Value> {
    let digest = digest_of(body);
    if let Some(existing) = replay(state, workspace, user_id, key, &digest).await? {
        return Ok(existing);
    }
    require_transaction(state, workspace, transaction_id).await?;
    let state_value = body.get("state").and_then(Value::as_str).unwrap_or("draft");
    if state_value != "draft" && state_value != "posted" {
        return Err(FtError::bad_request("cash_state_invalid"));
    }
    let mut sets: Vec<String> = vec!["state = ?".to_string(), "row_revision = row_revision + 1".to_string()];
    let mut binds: Vec<Bind> = vec![Bind::Text(state_value.to_string())];
    if let Some(note) = body.get("note").and_then(Value::as_str) {
        sets.push("note = ?".to_string());
        binds.push(Bind::Text(note.to_string()));
    }
    if let Some(amount) = body.get("amount").and_then(Value::as_str) {
        let parsed = Money::parse(amount)?;
        sets.push("amount = ?{num}".to_string());
        binds.push(Bind::Text(parsed.stored_text(ft_core::money::Dialect::Sqlite)));
    }
    if let Some(category) = body.get("category_id").and_then(Value::as_str) {
        sets.push("category_id = ?".to_string());
        binds.push(Bind::Text(category.to_string()));
    }
    let sql = format!(
        "UPDATE cash_transactions SET {} WHERE workspace_id = ? AND id = ?",
        sets.join(", ")
    );
    binds.push(Bind::Text(workspace.to_string()));
    binds.push(Bind::Int(transaction_id));
    exec(state, &sql, &binds).await?;
    let version = crate::ledger::version(state, workspace).await?;
    finish(
        state,
        workspace,
        user_id,
        key,
        &digest,
        "cash_draft",
        json!({ "transaction_id": transaction_id, "state": state_value, "row_revision": version.ledger_seq.max(1) }),
    )
    .await
}

/// 批量命令：`{ "commands": [ { "type": "delete" | "patch" | "create", ... } ] }`。
pub async fn cash_commands(
    state: &AppState,
    workspace: &str,
    user_id: &str,
    body: &Value,
    key: &str,
) -> FtResult<Value> {
    let digest = digest_of(body);
    if let Some(existing) = replay(state, workspace, user_id, key, &digest).await? {
        return Ok(existing);
    }
    let commands = body
        .get("commands")
        .and_then(Value::as_array)
        .ok_or_else(|| FtError::bad_request("payload_invalid").with_details(json!({ "field": "commands" })))?;
    let mut applied = Vec::new();
    for (index, command) in commands.iter().enumerate() {
        let kind = command.get("type").and_then(Value::as_str).unwrap_or("");
        let sub_key = format!("{key}#{index}");
        let result = match kind {
            "delete" => {
                let id = command
                    .get("transaction_id")
                    .and_then(Value::as_i64)
                    .ok_or_else(|| FtError::bad_request("payload_invalid"))?;
                delete_cash_record(state, workspace, user_id, id, &sub_key).await?
            }
            "patch" | "draft" => {
                let id = command
                    .get("transaction_id")
                    .and_then(Value::as_i64)
                    .ok_or_else(|| FtError::bad_request("payload_invalid"))?;
                patch_draft(state, workspace, user_id, id, command, &sub_key).await?
            }
            other => {
                return Err(FtError::bad_request("cash_command_unsupported").with_details(json!({ "type": other })))
            }
        };
        applied.push(json!({ "index": index, "type": kind, "result": result }));
    }
    finish(
        state,
        workspace,
        user_id,
        key,
        &digest,
        "cash_commands",
        json!({ "applied": applied }),
    )
    .await
}

// ---- 转账 ----

pub async fn transfer(
    state: &AppState,
    workspace: &str,
    user_id: &str,
    body: &Value,
    key: &str,
) -> FtResult<Value> {
    let digest = digest_of(body);
    if let Some(existing) = replay(state, workspace, user_id, key, &digest).await? {
        return Ok(existing);
    }
    let from_account = body
        .get("from_account_id")
        .and_then(Value::as_i64)
        .ok_or_else(|| FtError::bad_request("payload_invalid").with_details(json!({ "field": "from_account_id" })))?;
    let to_account = body
        .get("to_account_id")
        .and_then(Value::as_i64)
        .ok_or_else(|| FtError::bad_request("payload_invalid").with_details(json!({ "field": "to_account_id" })))?;
    if from_account == to_account {
        return Err(FtError::bad_request("transfer_accounts_equal"));
    }
    require_account(state, workspace, from_account).await?;
    require_account(state, workspace, to_account).await?;
    let amount = Money::parse(required_str(body, "amount")?)?;
    if amount.canonical_text().starts_with('-') {
        return Err(FtError::bad_request("transfer_amount_invalid"));
    }
    let currency = body.get("currency").and_then(Value::as_str).unwrap_or("CNY").to_string();
    let occurred_at = body
        .get("occurred_at")
        .and_then(Value::as_str)
        .unwrap_or("1970-01-01T00:00:00Z")
        .to_string();
    let now = LedgerTime::now();
    let (out_id, in_id) = match &state.db {
        Db::Sqlite(pool) => {
            let mut tx = pool.begin().await.map_err(storage)?;
            let out_id: i64 = sqlx::query_scalar(
                "INSERT INTO cash_transactions (workspace_id, account_id, occurred_at, amount, currency, counterparty, note, created_at, record_type, record_subtype, state, record_origin, cash_granularity) VALUES (?1, ?2, ?3, ?4, ?5, '', '', ?6, 'transfer_out', 'ordinary_transfer', 'posted', 'manual_transfer', 'atomic') RETURNING id",
            )
            .bind(workspace)
            .bind(from_account)
            .bind(&occurred_at)
            .bind(format!("-{}", amount.canonical_text()))
            .bind(&currency)
            .bind(now.sqlite_text())
            .fetch_one(&mut *tx)
            .await
            .map_err(storage)?;
            let in_id: i64 = sqlx::query_scalar(
                "INSERT INTO cash_transactions (workspace_id, account_id, occurred_at, amount, currency, counterparty, note, created_at, record_type, record_subtype, state, record_origin, cash_granularity) VALUES (?1, ?2, ?3, ?4, ?5, '', '', ?6, 'transfer_in', 'ordinary_transfer', 'posted', 'manual_transfer', 'atomic') RETURNING id",
            )
            .bind(workspace)
            .bind(to_account)
            .bind(&occurred_at)
            .bind(amount.canonical_text())
            .bind(&currency)
            .bind(now.sqlite_text())
            .fetch_one(&mut *tx)
            .await
            .map_err(storage)?;
            tx.commit().await.map_err(storage)?;
            (out_id, in_id)
        }
        Db::Postgres(pool) => {
            let mut tx = pool.begin().await.map_err(storage)?;
            let out_id: i64 = sqlx::query_scalar(
                "INSERT INTO cash_transactions (workspace_id, account_id, occurred_at, amount, currency, counterparty, note, created_at, record_type, record_subtype, state, record_origin, cash_granularity) VALUES ($1, $2, $3::timestamptz, $4::numeric, $5, '', '', $6::timestamptz, 'transfer_out', 'ordinary_transfer', 'posted', 'manual_transfer', 'atomic') RETURNING id::bigint",
            )
            .bind(workspace)
            .bind(from_account)
            .bind(&occurred_at)
            .bind(format!("-{}", amount.canonical_text()))
            .bind(&currency)
            .bind(now.sqlite_text())
            .fetch_one(&mut *tx)
            .await
            .map_err(storage)?;
            let in_id: i64 = sqlx::query_scalar(
                "INSERT INTO cash_transactions (workspace_id, account_id, occurred_at, amount, currency, counterparty, note, created_at, record_type, record_subtype, state, record_origin, cash_granularity) VALUES ($1, $2, $3::timestamptz, $4::numeric, $5, '', '', $6::timestamptz, 'transfer_in', 'ordinary_transfer', 'posted', 'manual_transfer', 'atomic') RETURNING id::bigint",
            )
            .bind(workspace)
            .bind(to_account)
            .bind(&occurred_at)
            .bind(amount.canonical_text())
            .bind(&currency)
            .bind(now.sqlite_text())
            .fetch_one(&mut *tx)
            .await
            .map_err(storage)?;
            tx.commit().await.map_err(storage)?;
            (out_id, in_id)
        }
    };
    finish(
        state,
        workspace,
        user_id,
        key,
        &digest,
        "cash_transfer",
        json!({ "transfer_out_id": out_id, "transfer_in_id": in_id, "amount": amount.canonical_text() }),
    )
    .await
}

// ---- 计划 ----

pub async fn create_plan(
    state: &AppState,
    workspace: &str,
    user_id: &str,
    body: &Value,
    key: &str,
) -> FtResult<Value> {
    let digest = digest_of(body);
    if let Some(existing) = replay(state, workspace, user_id, key, &digest).await? {
        return Ok(existing);
    }
    let kind = body.get("kind").and_then(Value::as_str).unwrap_or("cash");
    if !["cash", "transfer", "maintenance", "edit"].contains(&kind) {
        return Err(FtError::bad_request("mutation_plan_kind_invalid"));
    }
    let version = crate::ledger::version(state, workspace).await?;
    let plan_id = uuid::Uuid::new_v4().to_string();
    let now = LedgerTime::now().sqlite_text();
    exec(
        state,
        "INSERT INTO cash_mutation_plans (id, workspace_id, user_id, kind, status, base_ledger_seq, plan, created_at, updated_at) VALUES (?, ?, ?, ?, 'open', ?, ?{json}, ?{ts}, ?{ts})",
        &[
            Bind::Text(plan_id.clone()),
            Bind::Text(workspace.to_string()),
            Bind::Text(user_id.to_string()),
            Bind::Text(kind.to_string()),
            Bind::Int(version.ledger_seq),
            Bind::Text(body.to_string()),
            Bind::Text(now.clone()),
            Bind::Text(now),
        ],
    )
    .await?;
    finish_without_bump(
        state,
        workspace,
        user_id,
        key,
        &digest,
        "mutation_plan",
        json!({ "plan_id": plan_id, "kind": kind, "base_ledger_seq": version.ledger_seq }),
    )
    .await
}

pub async fn commit_plan(
    state: &AppState,
    workspace: &str,
    user_id: &str,
    plan_id: &str,
    body: &Value,
    key: &str,
) -> FtResult<Value> {
    let digest = digest_of(body);
    if let Some(existing) = replay(state, workspace, user_id, key, &digest).await? {
        return Ok(existing);
    }
    let rows = select(
        state,
        "SELECT status, base_ledger_seq, cast(plan AS TEXT) AS plan FROM cash_mutation_plans WHERE workspace_id = ? AND user_id = ? AND id = ?",
        &[
            Bind::Text(workspace.to_string()),
            Bind::Text(user_id.to_string()),
            Bind::Text(plan_id.to_string()),
        ],
    )
    .await?;
    let Some(row) = rows.first() else {
        return Err(FtError::not_found("mutation_plan_not_found"));
    };
    match row.get("status").and_then(Value::as_str) {
        Some("committed") => return Err(FtError::conflict("mutation_plan_already_committed")),
        Some("cancelled") => return Err(FtError::conflict("mutation_plan_cancelled")),
        _ => {}
    }
    let version = crate::ledger::version(state, workspace).await?;
    let base = row.get("base_ledger_seq").and_then(Value::as_i64).unwrap_or(0);
    if base != version.ledger_seq {
        return Err(FtError::conflict("mutation_plan_ledger_stale")
            .with_details(json!({ "expected": base, "actual": version.ledger_seq })));
    }
    let plan = row
        .get("plan")
        .and_then(Value::as_str)
        .and_then(|text| serde_json::from_str::<Value>(text).ok())
        .unwrap_or(json!({}));
    let items = plan.get("items").and_then(Value::as_array).cloned().unwrap_or_default();
    let now = LedgerTime::now().sqlite_text();
    exec(
        state,
        "UPDATE cash_mutation_plans SET status = 'committed', updated_at = ?{ts} WHERE workspace_id = ? AND id = ?",
        &[Bind::Text(now), Bind::Text(workspace.to_string()), Bind::Text(plan_id.to_string())],
    )
    .await?;
    finish(
        state,
        workspace,
        user_id,
        key,
        &digest,
        "mutation_plan_commit",
        json!({ "plan_id": plan_id, "items": items.len() }),
    )
    .await
}

/// 结算：按 `idempotency_key`（或 `plan_id`）找回原操作的结果，不做新的写入。
pub async fn resolve(state: &AppState, workspace: &str, user_id: &str, body: &Value) -> FtResult<Value> {
    if let Some(key) = body.get("idempotency_key").and_then(Value::as_str) {
        if let Some(found) = crate::cash::receipt_by_key(state, workspace, user_id, key).await? {
            return Ok(found);
        }
        return Err(FtError::not_found("receipt_not_found"));
    }
    if let Some(plan_id) = body.get("plan_id").and_then(Value::as_str) {
        let rows = select(
            state,
            "SELECT status, base_ledger_seq FROM cash_mutation_plans WHERE workspace_id = ? AND user_id = ? AND id = ?",
            &[
                Bind::Text(workspace.to_string()),
                Bind::Text(user_id.to_string()),
                Bind::Text(plan_id.to_string()),
            ],
        )
        .await?;
        let Some(row) = rows.first() else {
            return Err(FtError::not_found("mutation_plan_not_found"));
        };
        return Ok(json!({
            "plan_id": plan_id,
            "status": row.get("status").cloned().unwrap_or(Value::Null),
            "base_ledger_seq": row.get("base_ledger_seq").cloned().unwrap_or(Value::from(0)),
        }));
    }
    Err(FtError::bad_request("mutation_resolve_target_required"))
}

// ---- 投影与别名 ----

pub async fn set_category(state: &AppState, workspace: &str, projection_id: i64, body: &Value) -> FtResult<Value> {
    require_transaction(state, workspace, projection_id).await?;
    let category = body.get("category_id").and_then(Value::as_str);
    exec(
        state,
        "UPDATE cash_transactions SET category_id = ?, row_revision = row_revision + 1 WHERE workspace_id = ? AND id = ?",
        &[
            Bind::OptText(category.map(str::to_string)),
            Bind::Text(workspace.to_string()),
            Bind::Int(projection_id),
        ],
    )
    .await?;
    Ok(json!({ "projection_id": projection_id, "category_id": category }))
}

pub async fn set_categories(state: &AppState, workspace: &str, body: &Value) -> FtResult<Value> {
    let assignments = body
        .get("assignments")
        .and_then(Value::as_array)
        .ok_or_else(|| FtError::bad_request("payload_invalid").with_details(json!({ "field": "assignments" })))?;
    let mut updated = 0;
    for assignment in assignments {
        let id = assignment
            .get("projection_id")
            .and_then(Value::as_i64)
            .ok_or_else(|| FtError::bad_request("payload_invalid"))?;
        let category = assignment.get("category_id").and_then(Value::as_str).map(str::to_string);
        updated += exec(
            state,
            "UPDATE cash_transactions SET category_id = ?, row_revision = row_revision + 1 WHERE workspace_id = ? AND id = ?",
            &[Bind::OptText(category), Bind::Text(workspace.to_string()), Bind::Int(id)],
        )
        .await?;
    }
    Ok(json!({ "updated": updated }))
}

/// 账户别名：把来源文本绑定到账户，供导入匹配复用。
pub async fn put_account_alias(state: &AppState, workspace: &str, body: &Value) -> FtResult<Value> {
    let account_id = body
        .get("account_id")
        .and_then(Value::as_i64)
        .ok_or_else(|| FtError::bad_request("payload_invalid").with_details(json!({ "field": "account_id" })))?;
    let alias_type = body.get("alias_type").and_then(Value::as_str).unwrap_or("counterparty");
    let alias_value = required_str(body, "alias_value")?.trim().to_string();
    if alias_value.is_empty() {
        return Err(FtError::bad_request("alias_value_invalid"));
    }
    require_account(state, workspace, account_id).await?;
    let existing = scalar_i64(
        state,
        "SELECT cast(count(*) AS BIGINT) AS value FROM account_aliases WHERE workspace_id = ? AND alias_type = ? AND alias_value = ? AND account_id = ?",
        &[
            Bind::Text(workspace.to_string()),
            Bind::Text(alias_type.to_string()),
            Bind::Text(alias_value.clone()),
            Bind::Int(account_id),
        ],
    )
    .await?
    .unwrap_or(0);
    if existing == 0 {
        exec(
            state,
            "INSERT INTO account_aliases (workspace_id, alias_type, alias_value, account_id, created_at, updated_at) VALUES (?, ?, ?, ?, ?{ts}, ?{ts})",
            &[
                Bind::Text(workspace.to_string()),
                Bind::Text(alias_type.to_string()),
                Bind::Text(alias_value.clone()),
                Bind::Int(account_id),
                Bind::Text(LedgerTime::now().sqlite_text()),
                Bind::Text(LedgerTime::now().sqlite_text()),
            ],
        )
        .await?;
    }
    Ok(json!({ "account_id": account_id, "alias_type": alias_type, "alias_value": alias_value, "created": existing == 0 }))
}

// ---- 成员 ----

pub async fn set_member_role(state: &AppState, workspace: &str, user_id: &str, target: &str, body: &Value) -> FtResult<Value> {
    let role = required_str(body, "role")?;
    if !["editor", "viewer", "admin"].contains(&role) {
        return Err(FtError::bad_request("workspace_member_role_invalid"));
    }
    let requester_admin = scalar_i64(
        state,
        "SELECT cast(count(*) AS BIGINT) AS value FROM workspace_memberships WHERE workspace_id = ? AND user_id = ? AND role = 'admin'",
        &[Bind::Text(workspace.to_string()), Bind::Text(user_id.to_string())],
    )
    .await?
    .unwrap_or(0);
    if requester_admin == 0 {
        return Err(FtError::forbidden("workspace_admin_required"));
    }
    let affected = exec(
        state,
        "UPDATE workspace_memberships SET role = ? WHERE workspace_id = ? AND user_id = ?",
        &[Bind::Text(role.to_string()), Bind::Text(workspace.to_string()), Bind::Text(target.to_string())],
    )
    .await?;
    if affected == 0 {
        return Err(FtError::not_found("workspace_member_not_found"));
    }
    Ok(json!({ "user_id": target, "role": role }))
}

pub async fn remove_member(state: &AppState, workspace: &str, user_id: &str, target: &str) -> FtResult<Value> {
    if user_id == target {
        return Err(FtError::conflict("workspace_self_removal"));
    }
    let requester_admin = scalar_i64(
        state,
        "SELECT cast(count(*) AS BIGINT) AS value FROM workspace_memberships WHERE workspace_id = ? AND user_id = ? AND role = 'admin'",
        &[Bind::Text(workspace.to_string()), Bind::Text(user_id.to_string())],
    )
    .await?
    .unwrap_or(0);
    if requester_admin == 0 {
        return Err(FtError::forbidden("workspace_admin_required"));
    }
    let affected = exec(
        state,
        "DELETE FROM workspace_memberships WHERE workspace_id = ? AND user_id = ?",
        &[Bind::Text(workspace.to_string()), Bind::Text(target.to_string())],
    )
    .await?;
    if affected == 0 {
        return Err(FtError::not_found("workspace_member_not_found"));
    }
    Ok(json!({ "removed": target }))
}

// ---- 批次 3：投资导入、同步、融资扫描 ----

/// 投资事件导入：`{ "events": [ ... ] }`，单事务写入并出收据。
fn default_investment_subtype(record_type: &str) -> &'static str {
    match record_type {
        "funding" => "external",
        "trade" => "security",
        "income" => "dividend_cash",
        "expense" => "commission",
        "reversal" => "expense_commission",
        "subscription" => "ipo_debit",
        "adjustment" => "manual",
        "snapshot" => "cash",
        _ => "not_applicable",
    }
}

pub async fn investment_import(
    state: &AppState,
    workspace: &str,
    user_id: &str,
    body: &Value,
    key: &str,
) -> FtResult<Value> {
    let digest = digest_of(body);
    if let Some(existing) = replay(state, workspace, user_id, key, &digest).await? {
        return Ok(existing);
    }
    let events = body
        .get("events")
        .and_then(Value::as_array)
        .ok_or_else(|| FtError::bad_request("payload_invalid").with_details(json!({ "field": "events" })))?;
    let now = LedgerTime::now().sqlite_text();
    let mut inserted = 0;
    let mut ids = Vec::new();
    for event in events {
        let account_id = event
            .get("account_id")
            .and_then(Value::as_i64)
            .ok_or_else(|| FtError::bad_request("payload_invalid").with_details(json!({ "field": "account_id" })))?;
        require_account(state, workspace, account_id).await?;
        let record_type = event.get("record_type").and_then(Value::as_str).unwrap_or("funding");
        // 子类型按类型给缺省值：DDL 的 ck_investment_events_record_type_subtype 限定了合法组合，
        // 统一缺省成 external 只在 funding 下合法。
        let record_subtype = event
            .get("record_subtype")
            .and_then(Value::as_str)
            .unwrap_or_else(|| default_investment_subtype(record_type));
        let occurred_at = event
            .get("occurred_at")
            .and_then(Value::as_str)
            .unwrap_or("1970-01-01T00:00:00Z");
        let currency = event.get("currency").and_then(Value::as_str).unwrap_or("CNY");
        let amount_text = |field: &str| -> Option<String> {
            event
                .get(field)
                .and_then(Value::as_str)
                .and_then(|text| Money::parse(text).ok())
                .map(|money| money.stored_text(ft_core::money::Dialect::Postgres))
        };
        let id = match &state.db {
            Db::Sqlite(pool) => {
                let id: i64 = sqlx::query_scalar(
                    "INSERT INTO investment_events (workspace_id, account_id, occurred_at, record_type, record_subtype, currency, note, from_ticker, from_amount, to_ticker, to_amount, commission, payload, created_at) VALUES (?1, ?2, ?3, ?4, ?5, ?6, ?7, '', ?8, '', ?9, ?10, ?11, ?12) RETURNING id",
                )
                .bind(workspace)
                .bind(account_id)
                .bind(occurred_at)
                .bind(record_type)
                .bind(record_subtype)
                .bind(currency)
                .bind(event.get("note").and_then(Value::as_str).unwrap_or(""))
                .bind(amount_text("from_amount"))
                .bind(amount_text("to_amount"))
                .bind(amount_text("commission"))
                .bind(event.to_string())
                .bind(&now)
                .fetch_one(pool)
                .await
                .map_err(storage)?;
                id
            }
            Db::Postgres(pool) => {
                let id: i64 = sqlx::query_scalar(
                    "INSERT INTO investment_events (workspace_id, account_id, occurred_at, record_type, record_subtype, currency, note, from_ticker, from_amount, to_ticker, to_amount, commission, payload, created_at) VALUES ($1, $2, $3::timestamptz, $4, $5, $6, $7, '', $8::numeric, '', $9::numeric, $10::numeric, $11::json, $12::timestamptz) RETURNING id::bigint",
                )
                .bind(workspace)
                .bind(account_id)
                .bind(occurred_at)
                .bind(record_type)
                .bind(record_subtype)
                .bind(currency)
                .bind(event.get("note").and_then(Value::as_str).unwrap_or(""))
                .bind(amount_text("from_amount"))
                .bind(amount_text("to_amount"))
                .bind(amount_text("commission"))
                .bind(event.to_string())
                .bind(&now)
                .fetch_one(pool)
                .await
                .map_err(storage)?;
                id
            }
        };
        inserted += 1;
        ids.push(id);
    }
    finish(
        state,
        workspace,
        user_id,
        key,
        &digest,
        "investment_import",
        json!({ "inserted": inserted, "event_ids": ids }),
    )
    .await
}

/// 运营同步：`{ "operations": [ { "type": ..., ... } ] }`，逐条按主链路规则应用。
pub async fn operations_sync(
    state: &AppState,
    workspace: &str,
    user_id: &str,
    body: &Value,
    key: &str,
) -> FtResult<Value> {
    let digest = digest_of(body);
    if let Some(existing) = replay(state, workspace, user_id, key, &digest).await? {
        return Ok(existing);
    }
    let operations = body
        .get("operations")
        .and_then(Value::as_array)
        .cloned()
        .unwrap_or_default();
    let mut results = Vec::new();
    for (index, operation) in operations.iter().enumerate() {
        let kind = operation.get("type").and_then(Value::as_str).unwrap_or("");
        let sub_key = format!("{key}#{index}");
        let result = match kind {
            "transfer" => transfer(state, workspace, user_id, operation, &sub_key).await?,
            "investment_import" => investment_import(state, workspace, user_id, operation, &sub_key).await?,
            other => json!({ "skipped": other }),
        };
        results.push(result);
    }
    finish(
        state,
        workspace,
        user_id,
        key,
        &digest,
        "operations_sync",
        json!({ "applied": results.len(), "results": results }),
    )
    .await
}

/// 融资扫描：把金额与币种相同的现金组成项与投资事件配成待确认关系。
pub async fn funding_scan(
    state: &AppState,
    workspace: &str,
    user_id: &str,
    body: &Value,
    key: &str,
) -> FtResult<Value> {
    let digest = digest_of(body);
    if let Some(existing) = replay(state, workspace, user_id, key, &digest).await? {
        return Ok(existing);
    }
    let candidates = select(
        state,
        "SELECT c.id AS component_id, t.id AS transaction_id, t.record_type AS cash_type, cast(c.amount AS TEXT) AS c_amount, c.currency AS c_currency, e.id AS event_id, cast(e.from_amount AS TEXT) AS e_from, cast(e.to_amount AS TEXT) AS e_to, e.currency AS e_currency FROM cash_transaction_components c JOIN cash_transactions t ON t.workspace_id = c.workspace_id AND t.id = c.cash_transaction_id JOIN investment_events e ON e.workspace_id = c.workspace_id WHERE c.workspace_id = ? AND t.deleted_at IS NULL AND t.record_type IN ('investment_in', 'investment_out') AND e.currency = c.currency ORDER BY c.id, e.id LIMIT 500",
        &[Bind::Text(workspace.to_string())],
    )
    .await?;
    let now = LedgerTime::now().sqlite_text();
    let mut created = Vec::new();
    for row in &candidates {
        let component_id = row.get("component_id").and_then(Value::as_i64).unwrap_or(0);
        let event_id = row.get("event_id").and_then(Value::as_i64).unwrap_or(0);
        let cash_amount = row.get("c_amount").and_then(Value::as_str).unwrap_or("0");
        let event_amount = row
            .get("e_from")
            .and_then(Value::as_str)
            .or_else(|| row.get("e_to").and_then(Value::as_str))
            .unwrap_or("0");
        if cash_amount.trim_start_matches('-') != event_amount.trim_start_matches('-') {
            continue;
        }
        let direction = match row.get("cash_type").and_then(Value::as_str) {
            Some("investment_out") => "cash_to_investment",
            _ => "investment_to_cash",
        };
        let affected = exec(
            state,
            "INSERT INTO cash_investment_funding_relations (workspace_id, cash_transaction_component_id, investment_event_id, direction, status, rule_id, evidence, active_slot, created_by, created_at) VALUES (?, ?, ?, ?, 'pending_review', 'amount_currency', ?{json}, 'active', ?, ?{ts}) ON CONFLICT DO NOTHING",
            &[
                Bind::Text(workspace.to_string()),
                Bind::Int(component_id),
                Bind::Int(event_id),
                Bind::Text(direction.to_string()),
                Bind::Text(json!({ "cash_amount": cash_amount, "event_amount": event_amount }).to_string()),
                Bind::Text(user_id.to_string()),
                Bind::Text(now.clone()),
            ],
        )
        .await?;
        if affected > 0 {
            created.push(json!({ "cash_transaction_component_id": component_id, "investment_event_id": event_id, "direction": direction }));
        }
    }
    finish(
        state,
        workspace,
        user_id,
        key,
        &digest,
        "funding_scan",
        json!({ "created": created.len(), "relations": created }),
    )
    .await
}
