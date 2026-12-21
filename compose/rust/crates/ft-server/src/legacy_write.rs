//! 账户别名、投资同步与融资扫描。

use ft_core::error::{FtError, FtResult};
use ft_core::json::sha256_hex;
use ft_core::time::LedgerTime;
use serde_json::{json, Value};

use crate::legacy::{exec, scalar_i64, select, Bind};
use crate::state::AppState;
use crate::workspace_access::WorkspaceAccess;

fn required_str<'a>(body: &'a Value, field: &'a str) -> FtResult<&'a str> {
    body.get(field)
        .and_then(Value::as_str)
        .ok_or_else(|| FtError::bad_request("payload_invalid").with_details(json!({ "field": field })))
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

pub async fn operations_sync(
    state: &AppState,
    access: &WorkspaceAccess,
    body: &Value,
    key: &str,
) -> FtResult<Value> {
    let batch = crate::cash::Batch::new(access, key, "operations_sync", body);
    let (tx, saved) = batch.begin(state).await?;
    tx.commit().await?;
    if let Some(saved) = saved {
        return Ok(saved);
    }
    let operations = body["operations"]
        .as_array()
        .ok_or_else(|| FtError::bad_request("payload_invalid"))?;
    if operations.iter().any(|operation| operation["type"] == "transfer") {
        return Err(FtError::bad_request("invalid_sync_operation"));
    }
    let mut results = Vec::new();
    for (index, operation) in operations.iter().enumerate() {
        let kind = operation.get("type").and_then(Value::as_str).unwrap_or("");
        let mut sub_key = format!("{key}#{index}");
        if sub_key.len() > 255 {
            sub_key = sha256_hex(&sub_key);
        }
        let result = match kind {
            "investment_import" => {
                let child = batch.child(&sub_key, "investment_import", index);
                crate::invest::import_batch(state, child, operation).await?
            }
            other => json!({ "skipped": other }),
        };
        results.push(result);
    }
    let (tx, saved) = batch.begin(state).await?;
    if let Some(saved) = saved {
        tx.commit().await?;
        return Ok(saved);
    }
    batch.finish(tx, json!({ "applied": results.len(), "results": results })).await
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
    if let Some(existing) = crate::cash::replay_by_context(state, workspace, user_id, "funding_scan", key, &digest).await? {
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
