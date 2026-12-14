//! 弃用写集入口（`POST /api/v1/cash-import/write-set`）。
//!
//! 目标链路是批次链路；本入口只在 Compose 迁移完成前保留，规则与事务与主链路一致，
//! 不提供新能力。移植范围见 `design.md` §5.1：本实现在服务端重建写集（不使用端侧算好的正文），
//! 只接受「新建交易 + 组成项」这一种写法，其它集合显式拒绝而不是静默忽略。

use std::collections::HashMap;
use std::sync::{Mutex, OnceLock};

use ft_core::error::{FtError, FtResult};
use ft_core::json::canonical_digest;
use ft_core::money::Money;
use ft_core::time::LedgerTime;
use ft_store::Db;
use serde_json::{json, Map, Value};
use sha2::Digest;

use crate::state::AppState;

/// `CashWriteSetDto` 的字段集合：出现集合外的键即视为客户端新增能力。
const CHANGES_KEYS: &[&str] = &[
    "transactions",
    "deleted_transactions",
    "relations",
    "relation_groups",
    "issues",
    "resolved_issues",
    "issue_resolutions",
    "entries",
    "entry_dependencies",
    "source_bindings",
    "source_empty_pages",
    "statement_account_mappings",
    "entry_split_choices",
];

/// 本实现只支持的部分；其余集合非空即拒绝（`write_set_scope_unsupported`）。
const SUPPORTED_COLLECTIONS: &[&str] = &[
    "transactions",
    "entries",
    "source_bindings",
    "relations",
    "relation_groups",
    "statement_account_mappings",
    "source_empty_pages",
    "deleted_transactions",
    "entry_split_choices",
    "entry_dependencies",
];

fn usage() -> &'static Mutex<HashMap<(String, String), u64>> {
    static USAGE: OnceLock<Mutex<HashMap<(String, String), u64>>> = OnceLock::new();
    USAGE.get_or_init(|| Mutex::new(HashMap::new()))
}

/// 按「调用方 × 小时窗」累计弃用入口调用量，供下线前确认。
fn count_usage(caller: &str) {
    let window = LedgerTime::now().wire_text().chars().take(13).collect::<String>();
    if let Ok(mut counts) = usage().lock() {
        *counts.entry((caller.to_string(), window)).or_insert(0) += 1;
    }
}

pub fn usage_report() -> Value {
    let mut items = usage()
        .lock()
        .map(|counts| {
            counts
                .iter()
                .map(|((caller, window), count)| {
                    json!({ "caller": caller, "window": window, "count": count })
                })
                .collect::<Vec<Value>>()
        })
        .unwrap_or_default();
    items.sort_by(|left, right| {
        let key = |value: &Value| {
            (
                value["caller"].as_str().unwrap_or("").to_string(),
                value["window"].as_str().unwrap_or("").to_string(),
            )
        };
        key(left).cmp(&key(right))
    });
    json!({ "items": items })
}

fn reject(code: &'static str, detail: Value) -> FtError {
    FtError::new(422, code).with_details(detail)
}

fn text<'a>(value: &'a Value, field: &str) -> FtResult<&'a str> {
    value
        .get(field)
        .and_then(Value::as_str)
        .ok_or_else(|| reject("write_set_payload_invalid", json!({ "field": field })))
}

fn optional_text<'a>(value: &'a Value, field: &str) -> Option<&'a str> {
    value.get(field).and_then(Value::as_str)
}

/// 提交写集：校验 → 幂等命中 → 单事务写入 → 收据。
pub async fn submit(
    state: &AppState,
    workspace: &str,
    user_id: &str,
    idempotency_key: &str,
    body: &Value,
) -> FtResult<Value> {
    count_usage(user_id);
    let object = body
        .as_object()
        .ok_or_else(|| reject("write_set_payload_invalid", json!({ "field": "" })))?;
    for key in object.keys() {
        if !matches!(key.as_str(), "base_ledger_seq" | "rules_version" | "changes") {
            return Err(reject("write_set_field_unsupported", json!({ "field": key })));
        }
    }
    let changes = object
        .get("changes")
        .and_then(Value::as_object)
        .ok_or_else(|| reject("write_set_payload_invalid", json!({ "field": "changes" })))?;
    for key in changes.keys() {
        if !CHANGES_KEYS.contains(&key.as_str()) {
            return Err(reject("write_set_field_unsupported", json!({ "field": key })));
        }
        let empty = changes
            .get(key)
            .and_then(Value::as_array)
            .map(|items| items.is_empty())
            .unwrap_or(true);
        if !SUPPORTED_COLLECTIONS.contains(&key.as_str()) && !empty {
            return Err(reject("write_set_scope_unsupported", json!({ "collection": key })));
        }
    }

    let rules_version = text(body, "rules_version")?;
    if rules_version != crate::ledger::RULES_VERSION.to_string() {
        return Err(FtError::conflict("rules_version_changed"));
    }
    let base_seq: i64 = text(body, "base_ledger_seq")?
        .parse()
        .map_err(|_| reject("write_set_payload_invalid", json!({ "field": "base_ledger_seq" })))?;

    let digest = canonical_digest(body);
    let context_digest = {
        let mut hasher = sha2::Sha256::new();
        hasher.update(digest.as_bytes());
        format!("{:x}", hasher.finalize())
    };
    if let Some(existing) =
        crate::cash::replay_by_context(state, workspace, user_id, "write_set", idempotency_key, &digest)
            .await?
    {
        return Ok(existing);
    }

    let transactions = changes
        .get("transactions")
        .and_then(Value::as_array)
        .cloned()
        .unwrap_or_default();
    let entry_changes = changes.get("entries").and_then(Value::as_array).cloned().unwrap_or_default();
    let binding_changes = changes
        .get("source_bindings")
        .and_then(Value::as_array)
        .cloned()
        .unwrap_or_default();
    let collection = |name: &str| -> Vec<Value> {
        changes.get(name).and_then(Value::as_array).cloned().unwrap_or_default()
    };
    let relation_changes = collection("relations");
    let group_changes = collection("relation_groups");
    let mapping_changes = collection("statement_account_mappings");
    let page_changes = collection("source_empty_pages");
    let deletion_changes = collection("deleted_transactions");
    validate_mappings(&mapping_changes)?;
    validate_empty_pages(&page_changes)?;
    validate_deletions(&deletion_changes)?;
    let receipt_id = uuid::Uuid::new_v4().to_string();
    let now = LedgerTime::now();
    let (inserted, entry_count, ledger_seq, counts) = match &state.db {
        Db::Sqlite(pool) => {
            let mut tx = pool.begin().await.map_err(storage)?;
            let current: i64 = sqlx::query_scalar("SELECT ledger_seq FROM workspaces WHERE id = ?1")
                .bind(workspace)
                .fetch_one(&mut *tx)
                .await
                .map_err(storage)?;
            if current != base_seq {
                return Err(FtError::conflict("write_set_base_ledger_stale"));
            }
            let mut inserted = 0i64;
            let mut refs: HashMap<String, i64> = HashMap::new();
            let mut component_refs: HashMap<String, i64> = HashMap::new();
            for change in &transactions {
                let id = write_transaction_sqlite(&mut tx, workspace, change, &mut component_refs).await?;
                remember_ref(change, id, &mut refs);
                inserted += 1;
            }
            let written_entries = write_entries_sqlite(&mut tx, workspace, &entry_changes, &refs).await?;
            write_bindings_sqlite(&mut tx, workspace, &binding_changes, &refs).await?;
            let groups = group_assignments(&group_changes, &receipt_id)?;
            let relations = normalize_relations(&relation_changes, &refs, &component_refs, &groups)?;
            let ids = revision_ids(&relations, &deletion_changes, &refs)?;
            let revisions = load_revisions_sqlite(&mut tx, workspace, &ids).await?;
            check_revisions(&revisions, &ids, &relation_expected(&relations, &deletion_changes, &refs)?)?;
            let written_relations = write_relations_sqlite(&mut tx, workspace, user_id, &relations).await?;
            let written_mappings = write_mappings_sqlite(&mut tx, workspace, user_id, &mapping_changes).await?;
            let written_pages = write_empty_pages_sqlite(&mut tx, workspace, &page_changes).await?;
            let written_deletions = write_deletions_sqlite(&mut tx, workspace, user_id, &deletion_changes, &refs).await?;
            let seq: i64 =
                sqlx::query_scalar("UPDATE workspaces SET ledger_seq = ledger_seq + 1 WHERE id = ?1 RETURNING ledger_seq")
                    .bind(workspace)
                    .fetch_one(&mut *tx)
                    .await
                    .map_err(storage)?;
            let summary = json!({ "inserted": inserted, "entries": written_entries, "ledger_seq": seq }).to_string();
            sqlx::query("INSERT INTO cash_mutation_receipts (id, workspace_id, user_id, idempotency_key, request_digest, operation_kind, context_kind, context_digest, result_summary, created_at) VALUES (?1, ?2, ?3, ?4, ?5, 'write_set', 'write_set', ?6, ?7, ?8)")
                .bind(&receipt_id).bind(workspace).bind(user_id).bind(idempotency_key)
                .bind(&digest).bind(&context_digest).bind(summary).bind(now.sqlite_text())
                .execute(&mut *tx).await.map_err(receipt_error)?;
            tx.commit().await.map_err(storage)?;
            (
                inserted,
                written_entries,
                seq,
                json!({ "relations": written_relations, "mappings": written_mappings, "empty_pages": written_pages, "deleted": written_deletions }),
            )
        }
        Db::Postgres(pool) => {
            let mut tx = pool.begin().await.map_err(storage)?;
            let current: i64 = sqlx::query_scalar("SELECT ledger_seq FROM workspaces WHERE id = $1")
                .bind(workspace)
                .fetch_one(&mut *tx)
                .await
                .map_err(storage)?;
            if current != base_seq {
                return Err(FtError::conflict("write_set_base_ledger_stale"));
            }
            let mut inserted = 0i64;
            let mut refs: HashMap<String, i64> = HashMap::new();
            let mut component_refs: HashMap<String, i64> = HashMap::new();
            for change in &transactions {
                let id = write_transaction_postgres(&mut tx, workspace, change, &mut component_refs).await?;
                remember_ref(change, id, &mut refs);
                inserted += 1;
            }
            let written_entries = write_entries_postgres(&mut tx, workspace, &entry_changes, &refs).await?;
            write_bindings_postgres(&mut tx, workspace, &binding_changes, &refs).await?;
            let groups = group_assignments(&group_changes, &receipt_id)?;
            let relations = normalize_relations(&relation_changes, &refs, &component_refs, &groups)?;
            let ids = revision_ids(&relations, &deletion_changes, &refs)?;
            let revisions = load_revisions_postgres(&mut tx, workspace, &ids).await?;
            check_revisions(&revisions, &ids, &relation_expected(&relations, &deletion_changes, &refs)?)?;
            let written_relations = write_relations_postgres(&mut tx, workspace, user_id, &relations).await?;
            let written_mappings = write_mappings_postgres(&mut tx, workspace, user_id, &mapping_changes).await?;
            let written_pages = write_empty_pages_postgres(&mut tx, workspace, &page_changes).await?;
            let written_deletions = write_deletions_postgres(&mut tx, workspace, user_id, &deletion_changes, &refs).await?;
            let seq: i64 =
                sqlx::query_scalar("UPDATE workspaces SET ledger_seq = ledger_seq + 1 WHERE id = $1 RETURNING ledger_seq")
                    .bind(workspace)
                    .fetch_one(&mut *tx)
                    .await
                    .map_err(storage)?;
            let summary = json!({ "inserted": inserted, "entries": written_entries, "ledger_seq": seq }).to_string();
            sqlx::query("INSERT INTO cash_mutation_receipts (id, workspace_id, user_id, idempotency_key, request_digest, operation_kind, context_kind, context_digest, result_summary, created_at) VALUES ($1, $2, $3, $4, $5, 'write_set', 'write_set', $6, $7::json, $8::timestamptz)")
                .bind(&receipt_id).bind(workspace).bind(user_id).bind(idempotency_key)
                .bind(&digest).bind(&context_digest).bind(summary).bind(now.sqlite_text())
                .execute(&mut *tx).await.map_err(receipt_error)?;
            tx.commit().await.map_err(storage)?;
            (
                inserted,
                written_entries,
                seq,
                json!({ "relations": written_relations, "mappings": written_mappings, "empty_pages": written_pages, "deleted": written_deletions }),
            )
        }
    };

    Ok(json!({
        "receipt_id": receipt_id,
        "status": "succeeded",
        "inserted": inserted,
        "entries": entry_count,
        "ledger_seq": ledger_seq,
        "relations": counts["relations"].clone(),
        "mappings": counts["mappings"].clone(),
        "empty_pages": counts["empty_pages"].clone(),
        "deleted": counts["deleted"].clone(),
    }))
}

/// 按幂等键读状态：本条入口同步完成，状态只有成功与不存在两种。
pub async fn status(state: &AppState, workspace: &str, user_id: &str, idempotency_key: &str) -> FtResult<Value> {
    match crate::cash::receipt_by_key(state, workspace, user_id, idempotency_key).await? {
        Some(receipt) => Ok(json!({
            "status": "succeeded",
            "receipt_id": receipt["receipt_id"],
            "result_summary": receipt["result_summary"],
        })),
        None => Ok(json!({ "status": "unknown" })),
    }
}

fn transaction_fields(change: &Value) -> FtResult<(&Value, &Value)> {
    let changes = change
        .as_object()
        .ok_or_else(|| reject("write_set_payload_invalid", json!({ "field": "transactions" })))?;
    for key in changes.keys() {
        if !matches!(key.as_str(), "target" | "values" | "components" | "edited_fields") {
            return Err(reject("write_set_scope_unsupported", json!({ "field": key })));
        }
    }
    let target = changes
        .get("target")
        .ok_or_else(|| reject("write_set_payload_invalid", json!({ "field": "target" })))?;
    if target.get("new").is_none() || target.get("existing").is_some() {
        return Err(reject("write_set_scope_unsupported", json!({ "field": "target" })));
    }
    let values = changes
        .get("values")
        .ok_or_else(|| reject("write_set_payload_invalid", json!({ "field": "values" })))?;
    if text(values, "state")? != "posted" {
        return Err(reject("write_set_scope_unsupported", json!({ "field": "values.state" })));
    }
    let granularity = optional_text(values, "cash_granularity").unwrap_or("atomic");
    if granularity != "atomic" {
        return Err(reject("write_set_scope_unsupported", json!({ "field": "values.cash_granularity" })));
    }
    Ok((target, values))
}

struct NormalizedTransaction {
    account_id: i64,
    occurred_at: String,
    amount: String,
    currency: String,
    counterparty: String,
    note: String,
    record_type: String,
    record_subtype: String,
    source_type: Option<String>,
    record_id: String,
    components: Vec<NormalizedComponent>,
}

struct NormalizedComponent {
    reference: Option<String>,
    amount: String,
    currency: String,
    ordinal: i64,
    label: String,
    source_key: String,
    metadata: String,
}

fn normalize(change: &Value) -> FtResult<NormalizedTransaction> {
    let (_, values) = transaction_fields(change)?;
    let account_id: i64 = optional_text(values, "account_id")
        .ok_or_else(|| reject("write_set_payload_invalid", json!({ "field": "values.account_id" })))?
        .parse()
        .map_err(|_| reject("write_set_payload_invalid", json!({ "field": "values.account_id" })))?;
    let occurred_at = LedgerTime::parse_stored_text(text(values, "occurred_at")?)?.wire_text();
    let amount = Money::parse(text(values, "amount")?).map_err(|error| error)?;
    let currency = text(values, "currency")?.trim().to_uppercase();
    if currency.chars().count() != 3 {
        return Err(reject("write_set_payload_invalid", json!({ "field": "values.currency" })));
    }
    let record_type = optional_text(values, "record_type").unwrap_or("consumption").to_string();
    let record_subtype = optional_text(values, "record_subtype").unwrap_or("not_applicable").to_string();
    let mut components = Vec::new();
    let component_items = change
        .get("components")
        .or_else(|| values.get("components"))
        .and_then(Value::as_array);
    for component in component_items.into_iter().flatten() {
        components.push(NormalizedComponent {
            reference: component
                .get("reference")
                .and_then(|reference| reference.get("new"))
                .and_then(|new| new.get("ref"))
                .and_then(Value::as_str)
                .map(str::to_string),
            amount: Money::parse(text(component, "amount")?)?.canonical_text(),
            currency: optional_text(component, "currency").unwrap_or(&currency).to_string(),
            ordinal: text(component, "ordinal")?
                .parse()
                .map_err(|_| reject("write_set_payload_invalid", json!({ "field": "components.ordinal" })))?,
            label: optional_text(component, "label").unwrap_or("").to_string(),
            source_key: optional_text(component, "source_key").unwrap_or("").to_string(),
            metadata: component
                .get("metadata_json")
                .map(|value| value.to_string())
                .unwrap_or_else(|| "{}".to_string()),
        });
    }
    Ok(NormalizedTransaction {
        account_id,
        occurred_at,
        amount: amount.canonical_text(),
        currency,
        counterparty: optional_text(values, "counterparty").unwrap_or("").to_string(),
        note: optional_text(values, "note").unwrap_or("").to_string(),
        record_type,
        record_subtype,
        source_type: optional_text(values, "source_type").map(str::to_string),
        record_id: text(values, "record_id")?.to_string(),
        components,
    })
}

fn remember_ref(change: &Value, transaction_id: i64, refs: &mut HashMap<String, i64>) {
    if let Some(reference) = change
        .get("target")
        .and_then(|target| target.get("new"))
        .and_then(|new| new.get("ref"))
        .and_then(Value::as_str)
    {
        refs.insert(reference.to_string(), transaction_id);
    }
}

/// 版本化引用 → 事务 id：`new.ref` 走本次请求的 ref 表，`existing.id` 直接解析。
fn resolve_transaction(reference: &Value, refs: &HashMap<String, i64>) -> FtResult<i64> {
    if let Some(existing) = reference.get("existing").and_then(|value| value.get("id")) {
        return existing
            .as_str()
            .and_then(|text| text.parse::<i64>().ok())
            .or_else(|| existing.as_i64())
            .ok_or_else(|| reject("write_set_payload_invalid", json!({ "field": "existing.id" })));
    }
    if let Some(new_ref) = reference.get("new").and_then(|value| value.get("ref")).and_then(Value::as_str)
    {
        return refs
            .get(new_ref)
            .copied()
            .ok_or_else(|| reject("write_set_payload_invalid", json!({ "field": "new.ref" })));
    }
    Err(reject("write_set_scope_unsupported", json!({ "field": "target" })))
}

fn entry_fields(entry: &Value) -> FtResult<(i64, Option<String>, String, String, String, String, String)> {
    let object = entry
        .as_object()
        .ok_or_else(|| reject("write_set_payload_invalid", json!({ "field": "entries" })))?;
    for key in object.keys() {
        if !matches!(
            key.as_str(),
            "root_transaction" | "category_id" | "note" | "counterparty" | "counterparty_account"
                | "counterparty_account_attrs" | "manual_fields" | "members" | "edited_fields"
        ) {
            return Err(reject("write_set_scope_unsupported", json!({ "field": key })));
        }
    }
    let attrs = object
        .get("counterparty_account_attrs")
        .map(|value| value.to_string())
        .unwrap_or_else(|| "{}".to_string());
    let manual = object
        .get("manual_fields")
        .map(|value| value.to_string())
        .unwrap_or_else(|| "[]".to_string());
    Ok((
        0,
        object.get("category_id").and_then(Value::as_str).map(str::to_string),
        optional_text(entry, "note").unwrap_or("").to_string(),
        optional_text(entry, "counterparty").unwrap_or("").to_string(),
        optional_text(entry, "counterparty_account").unwrap_or("").to_string(),
        attrs,
        manual,
    ))
}

async fn write_entries_sqlite(
    tx: &mut sqlx::Transaction<'_, sqlx::Sqlite>,
    workspace: &str,
    entries: &[Value],
    refs: &HashMap<String, i64>,
) -> FtResult<i64> {
    for entry in entries {
        let root = resolve_transaction(
            entry
                .get("root_transaction")
                .ok_or_else(|| reject("write_set_payload_invalid", json!({ "field": "root_transaction" })))?,
            refs,
        )?;
        let (_, category_id, note, counterparty, account, attrs, manual) = entry_fields(entry)?;
        let entry_id = uuid::Uuid::new_v4().to_string();
        sqlx::query("INSERT INTO cash_entries (id, workspace_id, root_transaction_id, revision, category_id, note, counterparty, counterparty_account, counterparty_account_attrs, manual_fields, split_inherit, identity_transaction_id) VALUES (?1, ?2, ?3, 1, ?4, ?5, ?6, ?7, ?8, ?9, NULL, ?3)")
            .bind(&entry_id).bind(workspace).bind(root).bind(category_id).bind(note)
            .bind(counterparty).bind(account).bind(attrs).bind(manual)
            .execute(&mut **tx).await.map_err(storage)?;
        for member in entry.get("members").and_then(Value::as_array).into_iter().flatten() {
            let member_transaction = resolve_transaction(
                member
                    .get("transaction")
                    .ok_or_else(|| reject("write_set_payload_invalid", json!({ "field": "members.transaction" })))?,
                refs,
            )?;
            sqlx::query("INSERT INTO cash_entry_members (workspace_id, transaction_id, entry_id, standalone_values, standalone_manual_fields) VALUES (?1, ?2, ?3, ?4, ?5) ON CONFLICT (workspace_id, transaction_id) DO UPDATE SET entry_id = excluded.entry_id")
                .bind(workspace).bind(member_transaction).bind(&entry_id)
                .bind(member.get("standalone_values").map(|v| v.to_string()).unwrap_or_else(|| "{}".to_string()))
                .bind(member.get("standalone_manual_fields").map(|v| v.to_string()).unwrap_or_else(|| "[]".to_string()))
                .execute(&mut **tx).await.map_err(storage)?;
        }
    }
    Ok(entries.len() as i64)
}

async fn write_entries_postgres(
    tx: &mut sqlx::Transaction<'_, sqlx::Postgres>,
    workspace: &str,
    entries: &[Value],
    refs: &HashMap<String, i64>,
) -> FtResult<i64> {
    for entry in entries {
        let root = resolve_transaction(
            entry
                .get("root_transaction")
                .ok_or_else(|| reject("write_set_payload_invalid", json!({ "field": "root_transaction" })))?,
            refs,
        )?;
        let (_, category_id, note, counterparty, account, attrs, manual) = entry_fields(entry)?;
        let entry_id = uuid::Uuid::new_v4().to_string();
        sqlx::query("INSERT INTO cash_entries (id, workspace_id, root_transaction_id, revision, category_id, note, counterparty, counterparty_account, counterparty_account_attrs, manual_fields, split_inherit, identity_transaction_id) VALUES ($1, $2, $3, 1, $4, $5, $6, $7, $8::json, $9::json, NULL, $3)")
            .bind(&entry_id).bind(workspace).bind(root).bind(category_id).bind(note)
            .bind(counterparty).bind(account).bind(attrs).bind(manual)
            .execute(&mut **tx).await.map_err(storage)?;
        for member in entry.get("members").and_then(Value::as_array).into_iter().flatten() {
            let member_transaction = resolve_transaction(
                member
                    .get("transaction")
                    .ok_or_else(|| reject("write_set_payload_invalid", json!({ "field": "members.transaction" })))?,
                refs,
            )?;
            sqlx::query("INSERT INTO cash_entry_members (workspace_id, transaction_id, entry_id, standalone_values, standalone_manual_fields) VALUES ($1, $2, $3, $4::json, $5::json) ON CONFLICT (workspace_id, transaction_id) DO UPDATE SET entry_id = excluded.entry_id")
                .bind(workspace).bind(member_transaction).bind(&entry_id)
                .bind(member.get("standalone_values").map(|v| v.to_string()).unwrap_or_else(|| "{}".to_string()))
                .bind(member.get("standalone_manual_fields").map(|v| v.to_string()).unwrap_or_else(|| "[]".to_string()))
                .execute(&mut **tx).await.map_err(storage)?;
        }
    }
    Ok(entries.len() as i64)
}

async fn write_bindings_sqlite(
    tx: &mut sqlx::Transaction<'_, sqlx::Sqlite>,
    workspace: &str,
    bindings: &[Value],
    refs: &HashMap<String, i64>,
) -> FtResult<()> {
    let now = LedgerTime::now();
    for binding in bindings {
        let transaction_id = resolve_transaction(
            binding
                .get("transaction")
                .ok_or_else(|| reject("write_set_payload_invalid", json!({ "field": "transaction" })))?,
            refs,
        )?;
        sqlx::query("INSERT INTO cash_source_bindings (workspace_id, transaction_id, source_type, source_scope_kind, source_scope_key, identity_kind, identity_key, identity_strength, stable_evidence_key, strategy_version, coverage, revision, created_at, updated_at) VALUES (?1, ?2, ?3, ?4, ?5, ?6, ?7, ?8, ?9, ?10, ?11, 1, ?12, ?12) ON CONFLICT (workspace_id, source_type, source_scope_kind, source_scope_key, identity_kind, identity_key) DO UPDATE SET transaction_id = excluded.transaction_id, revision = cash_source_bindings.revision + 1, updated_at = excluded.updated_at")
            .bind(workspace).bind(transaction_id)
            .bind(text(binding, "source_type")?)
            .bind(optional_text(binding, "source_scope_kind").unwrap_or("account"))
            .bind(text(binding, "source_scope_key")?)
            .bind(optional_text(binding, "identity_kind").unwrap_or("provider_id"))
            .bind(text(binding, "identity_key")?)
            .bind(optional_text(binding, "identity_strength").unwrap_or("provider"))
            .bind(optional_text(binding, "stable_evidence_key"))
            .bind(optional_text(binding, "strategy_version").unwrap_or("v1"))
            .bind(binding.get("coverage").map(|v| v.to_string()).unwrap_or_else(|| "{}".to_string()))
            .bind(now.sqlite_text())
            .execute(&mut **tx).await.map_err(storage)?;
    }
    Ok(())
}

async fn write_bindings_postgres(
    tx: &mut sqlx::Transaction<'_, sqlx::Postgres>,
    workspace: &str,
    bindings: &[Value],
    refs: &HashMap<String, i64>,
) -> FtResult<()> {
    let now = LedgerTime::now();
    for binding in bindings {
        let transaction_id = resolve_transaction(
            binding
                .get("transaction")
                .ok_or_else(|| reject("write_set_payload_invalid", json!({ "field": "transaction" })))?,
            refs,
        )?;
        sqlx::query("INSERT INTO cash_source_bindings (workspace_id, transaction_id, source_type, source_scope_kind, source_scope_key, identity_kind, identity_key, identity_strength, stable_evidence_key, strategy_version, coverage, revision, created_at, updated_at) VALUES ($1, $2, $3, $4, $5, $6, $7, $8, $9, $10, $11::json, 1, $12::timestamptz, $12::timestamptz) ON CONFLICT (workspace_id, source_type, source_scope_kind, source_scope_key, identity_kind, identity_key) DO UPDATE SET transaction_id = excluded.transaction_id, revision = cash_source_bindings.revision + 1, updated_at = excluded.updated_at")
            .bind(workspace).bind(transaction_id)
            .bind(text(binding, "source_type")?)
            .bind(optional_text(binding, "source_scope_kind").unwrap_or("account"))
            .bind(text(binding, "source_scope_key")?)
            .bind(optional_text(binding, "identity_kind").unwrap_or("provider_id"))
            .bind(text(binding, "identity_key")?)
            .bind(optional_text(binding, "identity_strength").unwrap_or("provider"))
            .bind(optional_text(binding, "stable_evidence_key"))
            .bind(optional_text(binding, "strategy_version").unwrap_or("v1"))
            .bind(binding.get("coverage").map(|v| v.to_string()).unwrap_or_else(|| "{}".to_string()))
            .bind(now.sqlite_text())
            .execute(&mut **tx).await.map_err(storage)?;
    }
    Ok(())
}

async fn write_transaction_sqlite(
    tx: &mut sqlx::Transaction<'_, sqlx::Sqlite>,
    workspace: &str,
    change: &Value,
    component_refs: &mut HashMap<String, i64>,
) -> FtResult<i64> {
    let row = normalize(change)?;
    let now = LedgerTime::now();
    let transaction_id: i64 = sqlx::query_scalar("INSERT INTO cash_transactions (workspace_id, account_id, source_type, record_id, occurred_at, amount, currency, counterparty, note, created_at, record_type, record_subtype, cash_granularity, state, row_revision, record_origin) VALUES (?1, ?2, ?3, ?4, ?5, ?6, ?7, ?8, ?9, ?10, ?11, ?12, 'atomic', 'posted', 1, 'import') RETURNING id")
        .bind(workspace).bind(row.account_id).bind(&row.source_type).bind(&row.record_id)
        .bind(&row.occurred_at).bind(&row.amount).bind(&row.currency).bind(&row.counterparty)
        .bind(&row.note).bind(now.sqlite_text()).bind(&row.record_type).bind(&row.record_subtype)
        .fetch_one(&mut **tx).await.map_err(storage)?;
    let entry_id = uuid::Uuid::new_v4().to_string();
    sqlx::query("INSERT INTO cash_entries (id, workspace_id, root_transaction_id, revision, category_id, note, counterparty, counterparty_account, counterparty_account_attrs, manual_fields, split_inherit, identity_transaction_id) VALUES (?1, ?2, ?3, 1, NULL, ?4, ?5, '', '{}', '{}', 1, ?3)")
        .bind(&entry_id).bind(workspace).bind(transaction_id).bind(&row.note).bind(&row.counterparty)
        .execute(&mut **tx).await.map_err(storage)?;
    if row.components.is_empty() {
        sqlx::query("INSERT INTO cash_transaction_components (workspace_id, cash_transaction_id, account_id, amount, currency, ordinal, label, source_key, metadata_json) VALUES (?1, ?2, ?3, ?4, ?5, 0, '', '', '{}')")
            .bind(workspace).bind(transaction_id).bind(row.account_id).bind(&row.amount).bind(&row.currency)
            .execute(&mut **tx).await.map_err(storage)?;
    } else {
        for component in &row.components {
            let component_id: i64 = sqlx::query_scalar("INSERT INTO cash_transaction_components (workspace_id, cash_transaction_id, account_id, amount, currency, ordinal, label, source_key, metadata_json) VALUES (?1, ?2, ?3, ?4, ?5, ?6, ?7, ?8, ?9) RETURNING id")
                .bind(workspace).bind(transaction_id).bind(row.account_id).bind(&component.amount)
                .bind(&component.currency).bind(component.ordinal).bind(&component.label)
                .bind(&component.source_key).bind(&component.metadata)
                .fetch_one(&mut **tx).await.map_err(storage)?;
            if let Some(reference) = &component.reference {
                component_refs.insert(reference.clone(), component_id);
            }
        }
    }
    sqlx::query("INSERT INTO cash_entry_members (workspace_id, transaction_id, entry_id, standalone_values, standalone_manual_fields) VALUES (?1, ?2, ?3, '{}', '{}')")
        .bind(workspace).bind(transaction_id).bind(&entry_id)
        .execute(&mut **tx).await.map_err(storage)?;
    Ok(transaction_id)
}

async fn write_transaction_postgres(
    tx: &mut sqlx::Transaction<'_, sqlx::Postgres>,
    workspace: &str,
    change: &Value,
    component_refs: &mut HashMap<String, i64>,
) -> FtResult<i64> {
    let row = normalize(change)?;
    let now = LedgerTime::now();
    let transaction_id: i64 = sqlx::query_scalar("INSERT INTO cash_transactions (workspace_id, account_id, source_type, record_id, occurred_at, amount, currency, counterparty, note, created_at, record_type, record_subtype, cash_granularity, state, row_revision, record_origin) VALUES ($1, $2, $3, $4, $5::timestamptz, $6::numeric, $7, $8, $9, $10::timestamptz, $11, $12, 'atomic', 'posted', 1, 'import') RETURNING id::bigint")
        .bind(workspace).bind(row.account_id).bind(&row.source_type).bind(&row.record_id)
        .bind(&row.occurred_at).bind(&row.amount).bind(&row.currency).bind(&row.counterparty)
        .bind(&row.note).bind(now.sqlite_text()).bind(&row.record_type).bind(&row.record_subtype)
        .fetch_one(&mut **tx).await.map_err(storage)?;
    let entry_id = uuid::Uuid::new_v4().to_string();
    sqlx::query("INSERT INTO cash_entries (id, workspace_id, root_transaction_id, revision, category_id, note, counterparty, counterparty_account, counterparty_account_attrs, manual_fields, split_inherit, identity_transaction_id) VALUES ($1, $2, $3, 1, NULL, $4, $5, '', '{}'::json, '{}'::json, true, $3)")
        .bind(&entry_id).bind(workspace).bind(transaction_id).bind(&row.note).bind(&row.counterparty)
        .execute(&mut **tx).await.map_err(storage)?;
    if row.components.is_empty() {
        sqlx::query("INSERT INTO cash_transaction_components (workspace_id, cash_transaction_id, account_id, amount, currency, ordinal, label, source_key, metadata_json) VALUES ($1, $2, $3, $4::numeric, $5, 0, '', '', '{}'::json)")
            .bind(workspace).bind(transaction_id).bind(row.account_id).bind(&row.amount).bind(&row.currency)
            .execute(&mut **tx).await.map_err(storage)?;
    } else {
        for component in &row.components {
            let component_id: i64 = sqlx::query_scalar("INSERT INTO cash_transaction_components (workspace_id, cash_transaction_id, account_id, amount, currency, ordinal, label, source_key, metadata_json) VALUES ($1, $2, $3, $4::numeric, $5, $6, $7, $8, $9::json) RETURNING id::bigint")
                .bind(workspace).bind(transaction_id).bind(row.account_id).bind(&component.amount)
                .bind(&component.currency).bind(component.ordinal).bind(&component.label)
                .bind(&component.source_key).bind(&component.metadata)
                .fetch_one(&mut **tx).await.map_err(storage)?;
            if let Some(reference) = &component.reference {
                component_refs.insert(reference.clone(), component_id);
            }
        }
    }
    sqlx::query("INSERT INTO cash_entry_members (workspace_id, transaction_id, entry_id, standalone_values, standalone_manual_fields) VALUES ($1, $2, $3, '{}'::json, '{}'::json)")
        .bind(workspace).bind(transaction_id).bind(&entry_id)
        .execute(&mut **tx).await.map_err(storage)?;
    Ok(transaction_id)
}


/// 关系、账户映射、空页与软删这几类集合的落地。
///
/// 与旧实现的差异（登记在 design.md §5.1）：关系不再由服务端重算关系图，
/// 只校验引用可达、修订号与 DDL 形状约束；`applied_amount` / 角色 / 锚点按客户端声明落库。
struct NormalizedRelation {
    kind: String,
    primary: i64,
    secondary: Option<i64>,
    primary_component: Option<i64>,
    secondary_component: Option<i64>,
    anchor: i64,
    anchor_component: Option<i64>,
    primary_role: Option<String>,
    secondary_role: Option<String>,
    state: String,
    active: bool,
    decision_group_id: Option<String>,
    decision_source: String,
    evidence: String,
    applied_amount: String,
    rule_id: String,
    decision_reason: String,
    expected: Vec<(i64, i64)>,
    candidates: Vec<NormalizedCandidate>,
}

struct NormalizedCandidate {
    transaction: i64,
    component: Option<i64>,
    evidence: String,
    validity: String,
}

fn invalid(field: &str) -> FtError {
    FtError::new(422, "invalid_field").with_details(json!({ "field": field }))
}

fn component_reference(reference: &Value, components: &HashMap<String, i64>) -> FtResult<i64> {
    if let Some(existing) = reference.get("existing").and_then(|value| value.get("id")) {
        return existing
            .as_str()
            .and_then(|text| text.parse::<i64>().ok())
            .or_else(|| existing.as_i64())
            .ok_or_else(|| reject("write_set_payload_invalid", json!({ "field": "existing.id" })));
    }
    if let Some(new_ref) = reference.get("new").and_then(|value| value.get("ref")).and_then(Value::as_str) {
        return components
            .get(new_ref)
            .copied()
            .ok_or_else(|| reject("write_set_reference_unknown", json!({ "ref": new_ref })));
    }
    Err(reject("write_set_payload_invalid", json!({ "field": "component" })))
}

fn optional_component(reference: Option<&Value>, components: &HashMap<String, i64>) -> FtResult<Option<i64>> {
    match reference {
        None | Some(Value::Null) => Ok(None),
        Some(value) => component_reference(value, components).map(Some),
    }
}

fn expected_revision(reference: Option<&Value>) -> Option<i64> {
    reference
        .and_then(|value| value.get("expected_revision"))
        .and_then(|value| value.as_str().and_then(|text| text.parse().ok()).or_else(|| value.as_i64()))
}

/// 关系分组：`relation_groups[i].relations` 里的引用必须是本次写集新建的关系。
fn group_assignments(groups: &[Value], receipt_id: &str) -> FtResult<HashMap<String, (String, Value)>> {
    let mut assigned = HashMap::new();
    for (index, group) in groups.iter().enumerate() {
        let object = group
            .as_object()
            .ok_or_else(|| reject("write_set_payload_invalid", json!({ "field": "relation_groups" })))?;
        for key in object.keys() {
            if !matches!(key.as_str(), "relations" | "common_fields") {
                return Err(reject("write_set_field_unsupported", json!({ "field": key })));
            }
        }
        let group_id = format!("{receipt_id}:{index}");
        let common = object.get("common_fields").cloned().unwrap_or_else(|| json!({}));
        for reference in object.get("relations").and_then(Value::as_array).into_iter().flatten() {
            let reference = reference
                .get("new")
                .and_then(|value| value.get("ref"))
                .and_then(Value::as_str)
                .ok_or_else(|| reject("write_set_payload_invalid", json!({ "field": "relation_groups.relations" })))?;
            assigned.insert(reference.to_string(), (group_id.clone(), common.clone()));
        }
    }
    Ok(assigned)
}

fn normalize_relations(
    items: &[Value],
    transaction_refs: &HashMap<String, i64>,
    component_refs: &HashMap<String, i64>,
    groups: &HashMap<String, (String, Value)>,
) -> FtResult<Vec<NormalizedRelation>> {
    let mut rows = Vec::new();
    for (index, item) in items.iter().enumerate() {
        let path = format!("relations[{index}]");
        let object = item.as_object().ok_or_else(|| invalid(&path))?;
        for key in object.keys() {
            if !matches!(
                key.as_str(),
                "target" | "kind" | "primary_transaction" | "secondary_transaction" | "primary_component"
                    | "secondary_component" | "anchor_transaction" | "anchor_component" | "primary_role"
                    | "secondary_role" | "state" | "active" | "decision_group_id" | "decision_source"
                    | "evidence" | "applied_amount" | "rule_id" | "decision_reason" | "candidates"
            ) {
                return Err(reject("write_set_field_unsupported", json!({ "field": key })));
            }
        }
        let kind = text(item, "kind")?.to_string();
        if !matches!(kind.as_str(), "payment_mirror" | "transfer_pair" | "refund_offset") {
            return Err(invalid(&format!("{path}.kind")));
        }
        let state = text(item, "state")?.to_string();
        if !matches!(state.as_str(), "draft" | "confirmed" | "ignored") {
            return Err(invalid(&format!("{path}.state")));
        }
        let active = item.get("active").and_then(Value::as_bool).unwrap_or(true);
        let decision_source = optional_text(item, "decision_source").unwrap_or("rule").to_string();
        if !matches!(decision_source.as_str(), "manual" | "rule") {
            return Err(invalid(&format!("{path}.decision_source")));
        }
        let primary_reference = item
            .get("primary_transaction")
            .ok_or_else(|| invalid(&format!("{path}.primary_transaction")))?;
        let primary = resolve_transaction(primary_reference, transaction_refs)?;
        let secondary_reference = item.get("secondary_transaction").filter(|value| !value.is_null());
        let secondary = secondary_reference
            .map(|reference| resolve_transaction(reference, transaction_refs))
            .transpose()?;
        let anchor_reference = item
            .get("anchor_transaction")
            .ok_or_else(|| invalid(&format!("{path}.anchor_transaction")))?;
        let anchor = resolve_transaction(anchor_reference, transaction_refs)?;
        let primary_component = optional_component(item.get("primary_component"), component_refs)?;
        let secondary_component = optional_component(item.get("secondary_component"), component_refs)?;
        let anchor_component = optional_component(item.get("anchor_component"), component_refs)?;
        let primary_role = optional_text(item, "primary_role").map(str::to_string);
        let secondary_role = optional_text(item, "secondary_role").map(str::to_string);
        if anchor != primary && Some(anchor) != secondary {
            return Err(invalid(&format!("{path}.anchor_transaction")));
        }
        if let Some(component) = anchor_component {
            if Some(component) != primary_component && Some(component) != secondary_component {
                return Err(invalid(&format!("{path}.anchor_component")));
            }
        }
        let candidates_raw = item.get("candidates").and_then(Value::as_array).cloned().unwrap_or_default();
        if state != "draft" && !candidates_raw.is_empty() {
            return Err(invalid(&format!("{path}.candidates")));
        }
        if state == "confirmed"
            && (secondary.is_none()
                || primary_component.is_none()
                || secondary_component.is_none()
                || anchor_component.is_none()
                || primary_role.is_none()
                || secondary_role.is_none())
        {
            return Err(invalid(&format!("{path}.state")));
        }
        let mut expected = Vec::new();
        for (field, reference) in [
            ("primary_transaction", Some(primary_reference)),
            ("secondary_transaction", secondary_reference),
            ("anchor_transaction", Some(anchor_reference)),
        ] {
            if let (Some(reference), Some(revision)) = (reference, expected_revision(reference)) {
                let _ = field;
                expected.push((resolve_transaction(reference, transaction_refs)?, revision));
            }
        }
        let mut candidates = Vec::new();
        for (position, candidate) in candidates_raw.iter().enumerate() {
            let candidate_path = format!("{path}.candidates[{position}]");
            let object = candidate.as_object().ok_or_else(|| invalid(&candidate_path))?;
            for key in object.keys() {
                if !matches!(key.as_str(), "transaction" | "component" | "evidence" | "validity") {
                    return Err(reject("write_set_field_unsupported", json!({ "field": key })));
                }
            }
            let candidate_reference = candidate
                .get("transaction")
                .ok_or_else(|| invalid(&format!("{candidate_path}.transaction")))?;
            let transaction = resolve_transaction(candidate_reference, transaction_refs)?;
            if let Some(revision) = expected_revision(Some(candidate_reference)) {
                expected.push((transaction, revision));
            }
            let validity = optional_text(candidate, "validity").unwrap_or("valid").to_string();
            if !matches!(validity.as_str(), "valid" | "invalid" | "stale") {
                return Err(invalid(&format!("{candidate_path}.validity")));
            }
            candidates.push(NormalizedCandidate {
                transaction,
                component: optional_component(candidate.get("component"), component_refs)?,
                evidence: candidate.get("evidence").map(|value| value.to_string()).unwrap_or_else(|| "{}".to_string()),
                validity,
            });
        }
        let target_ref = item
            .get("target")
            .and_then(|target| target.get("new"))
            .and_then(|new| new.get("ref"))
            .and_then(Value::as_str);
        let (decision_group_id, common) = match target_ref.and_then(|reference| groups.get(reference)) {
            Some((group_id, common)) => (Some(group_id.clone()), Some(common.clone())),
            None => (optional_text(item, "decision_group_id").map(str::to_string), None),
        };
        let overridden = |field: &str, fallback: String| -> String {
            common
                .as_ref()
                .and_then(|value| value.get(field))
                .and_then(Value::as_str)
                .map(str::to_string)
                .unwrap_or(fallback)
        };
        let applied_amount = overridden("applied_amount", optional_text(item, "applied_amount").unwrap_or("0").to_string());
        let applied_amount = Money::parse(&applied_amount)
            .map_err(|_| invalid(&format!("{path}.applied_amount")))?
            .canonical_text();
        rows.push(NormalizedRelation {
            kind,
            primary,
            secondary,
            primary_component,
            secondary_component,
            anchor,
            anchor_component,
            primary_role,
            secondary_role,
            state,
            active,
            decision_group_id,
            decision_source,
            evidence: item.get("evidence").map(|value| value.to_string()).unwrap_or_else(|| "{}".to_string()),
            applied_amount,
            rule_id: overridden("rule_id", optional_text(item, "rule_id").unwrap_or("").to_string()),
            decision_reason: overridden("decision_reason", optional_text(item, "decision_reason").unwrap_or("").to_string()),
            expected,
            candidates,
        });
    }
    Ok(rows)
}

/// 修订号与存活校验：引用的交易必须存在、未删除且 `row_revision` 与声明一致。
fn check_revisions(
    found: &HashMap<i64, i64>,
    referenced: &[i64],
    expected: &[(i64, i64)],
) -> FtResult<()> {
    for id in referenced {
        if !found.contains_key(id) {
            return Err(FtError::new(410, "write_set_reference_missing")
                .with_details(json!({ "transaction_id": id })));
        }
    }
    for (id, revision) in expected {
        match found.get(id) {
            None => {
                return Err(FtError::new(410, "write_set_reference_missing")
                    .with_details(json!({ "transaction_id": id })))
            }
            Some(actual) if actual != revision => {
                return Err(FtError::new(409, "write_set_revision_mismatch")
                    .with_details(json!({ "transaction_id": id, "expected": revision, "actual": actual })))
            }
            Some(_) => {}
        }
    }
    Ok(())
}

const RELATION_INSERT_SQLITE: &str = "INSERT INTO transaction_relations (workspace_id, kind, primary_component_id, secondary_component_id, applied_amount, rule_id, created_by, created_at, decided_by, decided_at, decision_reason, anchor_component_id, state, active, primary_transaction_id, secondary_transaction_id, anchor_transaction_id, primary_role, secondary_role, decision_group_id, decision_source, evidence, row_revision) VALUES (?1, ?2, ?3, ?4, ?5, ?6, ?7, ?8, ?9, ?10, ?11, ?12, ?13, ?14, ?15, ?16, ?17, ?18, ?19, ?20, ?21, ?22, 1) RETURNING id";
const RELATION_INSERT_POSTGRES: &str = "INSERT INTO transaction_relations (workspace_id, kind, primary_component_id, secondary_component_id, applied_amount, rule_id, created_by, created_at, decided_by, decided_at, decision_reason, anchor_component_id, state, active, primary_transaction_id, secondary_transaction_id, anchor_transaction_id, primary_role, secondary_role, decision_group_id, decision_source, evidence, row_revision) VALUES ($1, $2, $3, $4, $5, $6, $7, $8::timestamptz, $9, $10::timestamptz, $11, $12, $13, $14, $15, $16, $17, $18, $19, $20, $21, $22::json, 1) RETURNING id::bigint";
const CANDIDATE_INSERT_SQLITE: &str = "INSERT INTO cash_relation_candidates (workspace_id, relation_id, candidate_transaction_id, candidate_component_id, expected_row_revision, evidence, validity) VALUES (?1, ?2, ?3, ?4, ?5, ?6, ?7)";
const CANDIDATE_INSERT_POSTGRES: &str = "INSERT INTO cash_relation_candidates (workspace_id, relation_id, candidate_transaction_id, candidate_component_id, expected_row_revision, evidence, validity) VALUES ($1, $2, $3, $4, $5, $6::json, $7)";

async fn write_relations_sqlite(
    tx: &mut sqlx::Transaction<'_, sqlx::Sqlite>,
    workspace: &str,
    user_id: &str,
    rows: &[NormalizedRelation],
) -> FtResult<usize> {
    let now = LedgerTime::now().sqlite_text();
    for row in rows {
        let decided = if row.state == "draft" { "" } else { user_id };
        let relation_id: i64 = sqlx::query_scalar(RELATION_INSERT_SQLITE)
            .bind(workspace).bind(&row.kind).bind(row.primary_component).bind(row.secondary_component)
            .bind(&row.applied_amount).bind(&row.rule_id).bind(user_id).bind(&now)
            .bind(decided).bind(if row.state == "draft" { None::<String> } else { Some(now.clone()) })
            .bind(&row.decision_reason).bind(row.anchor_component).bind(&row.state)
            .bind(if row.active { 1 } else { 0 }).bind(row.primary).bind(row.secondary).bind(row.anchor)
            .bind(&row.primary_role).bind(&row.secondary_role).bind(&row.decision_group_id)
            .bind(&row.decision_source).bind(&row.evidence)
            .fetch_one(&mut **tx).await.map_err(storage)?;
        for candidate in &row.candidates {
            sqlx::query(CANDIDATE_INSERT_SQLITE)
                .bind(workspace).bind(relation_id).bind(candidate.transaction).bind(candidate.component)
                .bind(candidate.transaction).bind(&candidate.evidence).bind(&candidate.validity)
                .execute(&mut **tx).await.map_err(storage)?;
        }
    }
    Ok(rows.len())
}

async fn write_relations_postgres(
    tx: &mut sqlx::Transaction<'_, sqlx::Postgres>,
    workspace: &str,
    user_id: &str,
    rows: &[NormalizedRelation],
) -> FtResult<usize> {
    let now = LedgerTime::now().sqlite_text();
    for row in rows {
        let decided = if row.state == "draft" { "" } else { user_id };
        let relation_id: i64 = sqlx::query_scalar(RELATION_INSERT_POSTGRES)
            .bind(workspace).bind(&row.kind).bind(row.primary_component).bind(row.secondary_component)
            .bind(&row.applied_amount).bind(&row.rule_id).bind(user_id).bind(&now)
            .bind(decided).bind(if row.state == "draft" { None::<String> } else { Some(now.clone()) })
            .bind(&row.decision_reason).bind(row.anchor_component).bind(&row.state)
            .bind(row.active).bind(row.primary).bind(row.secondary).bind(row.anchor)
            .bind(&row.primary_role).bind(&row.secondary_role).bind(&row.decision_group_id)
            .bind(&row.decision_source).bind(&row.evidence)
            .fetch_one(&mut **tx).await.map_err(storage)?;
        for candidate in &row.candidates {
            sqlx::query(CANDIDATE_INSERT_POSTGRES)
                .bind(workspace).bind(relation_id).bind(candidate.transaction).bind(candidate.component)
                .bind(candidate.transaction).bind(&candidate.evidence).bind(&candidate.validity)
                .execute(&mut **tx).await.map_err(storage)?;
        }
    }
    Ok(rows.len())
}

async fn write_mappings_sqlite(
    tx: &mut sqlx::Transaction<'_, sqlx::Sqlite>,
    workspace: &str,
    user_id: &str,
    items: &[Value],
) -> FtResult<usize> {
    let now = LedgerTime::now().sqlite_text();
    for item in items {
        let account_id: i64 = text(item, "account_id")?
            .parse()
            .map_err(|_| invalid("statement_account_mappings.account_id"))?;
        require_account_sqlite(tx, workspace, account_id).await?;
        sqlx::query("INSERT INTO statement_account_mappings (workspace_id, source_type, identity_kind, source_account_key, account_id, confirmed_by, revision, created_at, updated_at) VALUES (?1, ?2, ?3, ?4, ?5, ?6, 1, ?7, ?7) ON CONFLICT (workspace_id, source_type, identity_kind, source_account_key) DO UPDATE SET account_id = excluded.account_id, confirmed_by = excluded.confirmed_by, revision = statement_account_mappings.revision + 1, updated_at = excluded.updated_at")
            .bind(workspace).bind(text(item, "source_type")?).bind(text(item, "identity_kind")?)
            .bind(text(item, "source_account_key")?).bind(account_id).bind(user_id).bind(&now)
            .execute(&mut **tx).await.map_err(storage)?;
    }
    Ok(items.len())
}

async fn write_mappings_postgres(
    tx: &mut sqlx::Transaction<'_, sqlx::Postgres>,
    workspace: &str,
    user_id: &str,
    items: &[Value],
) -> FtResult<usize> {
    let now = LedgerTime::now().sqlite_text();
    for item in items {
        let account_id: i64 = text(item, "account_id")?
            .parse()
            .map_err(|_| invalid("statement_account_mappings.account_id"))?;
        require_account_postgres(tx, workspace, account_id).await?;
        sqlx::query("INSERT INTO statement_account_mappings (workspace_id, source_type, identity_kind, source_account_key, account_id, confirmed_by, revision, created_at, updated_at) VALUES ($1, $2, $3, $4, $5, $6, 1, $7::timestamptz, $7::timestamptz) ON CONFLICT (workspace_id, source_type, identity_kind, source_account_key) DO UPDATE SET account_id = excluded.account_id, confirmed_by = excluded.confirmed_by, revision = statement_account_mappings.revision + 1, updated_at = excluded.updated_at")
            .bind(workspace).bind(text(item, "source_type")?).bind(text(item, "identity_kind")?)
            .bind(text(item, "source_account_key")?).bind(account_id).bind(user_id).bind(&now)
            .execute(&mut **tx).await.map_err(storage)?;
    }
    Ok(items.len())
}

const EMPTY_PAGE_INSERT_SQLITE: &str = "INSERT INTO cash_source_empty_pages (workspace_id, source_type, parser_version, document_key, page_number, coverage) VALUES (?1, ?2, ?3, ?4, ?5, ?6) ON CONFLICT DO NOTHING";
const EMPTY_PAGE_INSERT_POSTGRES: &str = "INSERT INTO cash_source_empty_pages (workspace_id, source_type, parser_version, document_key, page_number, coverage) VALUES ($1, $2, $3, $4, $5, $6::json) ON CONFLICT DO NOTHING";

fn empty_page_args(item: &Value) -> FtResult<(&str, &str, &str, i64, String)> {
    let source_type = text(item, "source_type")?;
    let parser_version = text(item, "parser_version")?;
    let document_key = text(item, "document_key")?;
    let page_number: i64 = item
        .get("page_number")
        .and_then(|value| value.as_i64().or_else(|| value.as_str().and_then(|text| text.parse().ok())))
        .ok_or_else(|| invalid("source_empty_pages.page_number"))?;
    let coverage = item.get("coverage").map(|value| value.to_string()).unwrap_or_else(|| "{}".to_string());
    Ok((source_type, parser_version, document_key, page_number, coverage))
}

async fn write_empty_pages_sqlite(
    tx: &mut sqlx::Transaction<'_, sqlx::Sqlite>,
    workspace: &str,
    items: &[Value],
) -> FtResult<usize> {
    for item in items {
        let (source_type, parser_version, document_key, page_number, coverage) = empty_page_args(item)?;
        sqlx::query(EMPTY_PAGE_INSERT_SQLITE)
            .bind(workspace).bind(source_type).bind(parser_version).bind(document_key)
            .bind(page_number).bind(coverage)
            .execute(&mut **tx).await.map_err(storage)?;
    }
    Ok(items.len())
}

async fn write_empty_pages_postgres(
    tx: &mut sqlx::Transaction<'_, sqlx::Postgres>,
    workspace: &str,
    items: &[Value],
) -> FtResult<usize> {
    for item in items {
        let (source_type, parser_version, document_key, page_number, coverage) = empty_page_args(item)?;
        sqlx::query(EMPTY_PAGE_INSERT_POSTGRES)
            .bind(workspace).bind(source_type).bind(parser_version).bind(document_key)
            .bind(page_number).bind(coverage)
            .execute(&mut **tx).await.map_err(storage)?;
    }
    Ok(items.len())
}

const SOFT_DELETE_SQLITE: &str = "UPDATE cash_transactions SET deleted_at = ?1, deleted_by = ?2, delete_reason = ?3, row_revision = row_revision + 1 WHERE workspace_id = ?4 AND id = ?5 AND deleted_at IS NULL";
const SOFT_DELETE_POSTGRES: &str = "UPDATE cash_transactions SET deleted_at = $1::timestamptz, deleted_by = $2, delete_reason = $3, row_revision = row_revision + 1 WHERE workspace_id = $4 AND id = $5 AND deleted_at IS NULL";

fn deletion_args(item: &Value, refs: &HashMap<String, i64>) -> FtResult<(i64, String)> {
    let target = item
        .get("target")
        .ok_or_else(|| invalid("deleted_transactions.target"))?;
    Ok((resolve_transaction(target, refs)?, optional_text(item, "reason").unwrap_or("").to_string()))
}

async fn write_deletions_sqlite(
    tx: &mut sqlx::Transaction<'_, sqlx::Sqlite>,
    workspace: &str,
    user_id: &str,
    items: &[Value],
    refs: &HashMap<String, i64>,
) -> FtResult<usize> {
    let now = LedgerTime::now().sqlite_text();
    for item in items {
        let (id, reason) = deletion_args(item, refs)?;
        let affected = sqlx::query(SOFT_DELETE_SQLITE)
            .bind(&now).bind(user_id).bind(reason).bind(workspace).bind(id)
            .execute(&mut **tx).await.map_err(storage)?.rows_affected();
        if affected == 0 {
            return Err(FtError::new(404, "transaction_not_found").with_details(json!({ "transaction_id": id })));
        }
    }
    Ok(items.len())
}

async fn write_deletions_postgres(
    tx: &mut sqlx::Transaction<'_, sqlx::Postgres>,
    workspace: &str,
    user_id: &str,
    items: &[Value],
    refs: &HashMap<String, i64>,
) -> FtResult<usize> {
    let now = LedgerTime::now().sqlite_text();
    for item in items {
        let (id, reason) = deletion_args(item, refs)?;
        let affected = sqlx::query(SOFT_DELETE_POSTGRES)
            .bind(&now).bind(user_id).bind(reason).bind(workspace).bind(id)
            .execute(&mut **tx).await.map_err(storage)?.rows_affected();
        if affected == 0 {
            return Err(FtError::new(404, "transaction_not_found").with_details(json!({ "transaction_id": id })));
        }
    }
    Ok(items.len())
}

fn revision_ids(rows: &[NormalizedRelation], deletions: &[Value], refs: &HashMap<String, i64>) -> FtResult<Vec<i64>> {
    let mut ids: Vec<i64> = rows
        .iter()
        .flat_map(|row| row.expected.iter().map(|(id, _)| *id))
        .chain(rows.iter().flat_map(|row| row.candidates.iter().map(|candidate| candidate.transaction)))
        .chain(rows.iter().flat_map(|row| {
            std::iter::once(row.primary)
                .chain(row.secondary)
                .chain(std::iter::once(row.anchor))
        }))
        .collect();
    for item in deletions {
        let target = item
            .get("target")
            .ok_or_else(|| invalid("deleted_transactions.target"))?;
        ids.push(resolve_transaction(target, refs)?);
    }
    ids.sort_unstable();
    ids.dedup();
    Ok(ids)
}

fn relation_expected(rows: &[NormalizedRelation], deletions: &[Value], refs: &HashMap<String, i64>) -> FtResult<Vec<(i64, i64)>> {
    let mut expected: Vec<(i64, i64)> = rows.iter().flat_map(|row| row.expected.iter().copied()).collect();
    for item in deletions {
        let target = item
            .get("target")
            .ok_or_else(|| invalid("deleted_transactions.target"))?;
        if let Some(revision) = expected_revision(Some(target)) {
            expected.push((resolve_transaction(target, refs)?, revision));
        }
    }
    Ok(expected)
}


async fn require_account_sqlite(
    tx: &mut sqlx::Transaction<'_, sqlx::Sqlite>,
    workspace: &str,
    account_id: i64,
) -> FtResult<()> {
    let found: i64 = sqlx::query_scalar("SELECT cast(count(*) AS INTEGER) FROM accounts WHERE workspace_id = ?1 AND id = ?2")
        .bind(workspace).bind(account_id)
        .fetch_one(&mut **tx).await.map_err(storage)?;
    if found == 0 {
        return Err(FtError::new(404, "account_not_found").with_details(json!({ "account_id": account_id })));
    }
    Ok(())
}

async fn require_account_postgres(
    tx: &mut sqlx::Transaction<'_, sqlx::Postgres>,
    workspace: &str,
    account_id: i64,
) -> FtResult<()> {
    let found: i64 = sqlx::query_scalar("SELECT count(*)::bigint FROM accounts WHERE workspace_id = $1 AND id = $2")
        .bind(workspace).bind(account_id)
        .fetch_one(&mut **tx).await.map_err(storage)?;
    if found == 0 {
        return Err(FtError::new(404, "account_not_found").with_details(json!({ "account_id": account_id })));
    }
    Ok(())
}

async fn load_revisions_sqlite(
    tx: &mut sqlx::Transaction<'_, sqlx::Sqlite>,
    workspace: &str,
    ids: &[i64],
) -> FtResult<HashMap<i64, i64>> {
    let mut found = HashMap::new();
    for id in ids {
        let row: Option<i64> = sqlx::query_scalar("SELECT row_revision FROM cash_transactions WHERE workspace_id = ?1 AND id = ?2 AND deleted_at IS NULL")
            .bind(workspace).bind(*id)
            .fetch_optional(&mut **tx).await.map_err(storage)?;
        if let Some(revision) = row {
            found.insert(*id, revision);
        }
    }
    Ok(found)
}

async fn load_revisions_postgres(
    tx: &mut sqlx::Transaction<'_, sqlx::Postgres>,
    workspace: &str,
    ids: &[i64],
) -> FtResult<HashMap<i64, i64>> {
    let mut found = HashMap::new();
    for id in ids {
        let row: Option<i64> = sqlx::query_scalar("SELECT row_revision::bigint FROM cash_transactions WHERE workspace_id = $1 AND id = $2 AND deleted_at IS NULL")
            .bind(workspace).bind(*id)
            .fetch_optional(&mut **tx).await.map_err(storage)?;
        if let Some(revision) = row {
            found.insert(*id, revision);
        }
    }
    Ok(found)
}

fn only_fields(item: &Value, allowed: &[&str], label: &str) -> FtResult<()> {
    let object = item.as_object().ok_or_else(|| invalid(label))?;
    for key in object.keys() {
        if !allowed.contains(&key.as_str()) {
            return Err(reject("write_set_field_unsupported", json!({ "field": key })));
        }
    }
    Ok(())
}

fn validate_mappings(items: &[Value]) -> FtResult<()> {
    for item in items {
        only_fields(item, &["target", "source_type", "identity_kind", "source_account_key", "account_id"], "statement_account_mappings")?;
    }
    Ok(())
}

fn validate_empty_pages(items: &[Value]) -> FtResult<()> {
    for item in items {
        only_fields(item, &["workspace_id", "source_type", "parser_version", "document_key", "page_number", "coverage"], "source_empty_pages")?;
    }
    Ok(())
}

fn validate_deletions(items: &[Value]) -> FtResult<()> {
    for item in items {
        only_fields(item, &["target", "reason"], "deleted_transactions")?;
    }
    Ok(())
}

fn storage(error: sqlx::Error) -> FtError {
    crate::cash::storage(error)
}

fn receipt_error(error: sqlx::Error) -> FtError {
    if crate::cash::is_unique_violation(&error) {
        FtError::conflict("mutation_idempotency_conflict")
    } else {
        storage(error)
    }
}

#[allow(dead_code)]
fn _unused(_: Map<String, Value>) {}
