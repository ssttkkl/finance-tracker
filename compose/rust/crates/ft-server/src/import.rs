//! 导入批次：批次行落库、原文解析后进 memory 暂存（D11 语义：默认 1800s，上限 1800s）。

use std::collections::HashMap;
use std::sync::{Arc, Mutex};
use std::time::{Duration, Instant};

use ft_core::error::{FtError, FtResult};
use ft_core::time::LedgerTime;
use ft_store::Db;
use serde_json::{json, Value};

use crate::state::AppState;

#[derive(Clone, Debug)]
struct Entry {
    rows_json: String,
    row_count: usize,
    expires_at: Instant,
}

#[derive(Clone, Default)]
pub struct Staging {
    inner: Arc<Mutex<HashMap<String, Entry>>>,
}

impl Staging {
    fn put(&self, key: &str, rows_json: String, row_count: usize, ttl: Duration) {
        let mut guard = self.inner.lock().expect("staging mutex");
        guard.insert(
            key.to_string(),
            Entry {
                rows_json,
                row_count,
                expires_at: Instant::now() + ttl,
            },
        );
    }

    pub fn rows(&self, key: &str) -> Option<Vec<ft_import::ParsedRow>> {
        let guard = self.inner.lock().ok()?;
        let entry = guard.get(key)?;
        if entry.expires_at <= Instant::now() {
            return None;
        }
        serde_json::from_str(&entry.rows_json).ok()
    }

    pub fn row_count(&self, key: &str) -> Option<usize> {
        let mut guard = self.inner.lock().expect("staging mutex");
        match guard.get(key) {
            Some(entry) if entry.expires_at > Instant::now() => Some(entry.row_count),
            Some(_) => {
                guard.remove(key);
                None
            }
            None => None,
        }
    }

    pub fn sweep(&self) {
        let now = Instant::now();
        let mut guard = self.inner.lock().expect("staging mutex");
        guard.retain(|_, entry| entry.expires_at > now);
    }
}

fn staged_key(batch_id: &str) -> String {
    format!("cash-import/parsed/{batch_id}/{}", uuid::Uuid::new_v4())
}

pub async fn create_batch(state: &AppState, workspace: &str, user_id: &str) -> FtResult<Value> {
    // 过期条目平时靠读取时惰性剔除；批次创建是低频入口，顺手清一遍，避免废弃批次长期占内存。
    state.staging.sweep();
    let id = uuid::Uuid::new_v4().to_string();
    let now = LedgerTime::now();
    let expires = LedgerTime::from_micros(now.micros() + state.config.staging_ttl_seconds * 1_000_000)?;
    match &state.db {
        Db::Sqlite(pool) => {
            sqlx::query("INSERT INTO cash_import_batches (id, workspace_id, user_id, row_count, status, created_at, expires_at) VALUES (?1, ?2, ?3, 0, 'created', ?4, ?5)")
                .bind(&id)
                .bind(workspace)
                .bind(user_id)
                .bind(now.sqlite_text())
                .bind(expires.sqlite_text())
                .execute(pool)
                .await
                .map_err(storage)?;
        }
        Db::Postgres(pool) => {
            sqlx::query("INSERT INTO cash_import_batches (id, workspace_id, user_id, row_count, status, created_at, expires_at) VALUES ($1, $2, $3, 0, 'created', $4::timestamptz, $5::timestamptz)")
                .bind(&id)
                .bind(workspace)
                .bind(user_id)
                .bind(now.sqlite_text())
                .bind(expires.sqlite_text())
                .execute(pool)
                .await
                .map_err(storage)?;
        }
    }
    Ok(json!({ "batch_id": id, "status": "created", "row_count": 0, "expires_at": expires.wire_text() }))
}

pub async fn upload(
    state: &AppState,
    workspace: &str,
    user_id: &str,
    batch_id: &str,
    filename: &str,
    password: Option<&str>,
    bytes: &[u8],
) -> FtResult<Value> {
    let batch = batch_for_write(state, workspace, user_id, batch_id).await?;
    let status = batch.get("status").and_then(Value::as_str).unwrap_or("");
    if status == "expired" {
        return Err(FtError::new(410, "import_batch_expired"));
    }
    if status == "committed" {
        return Err(FtError::conflict("import_batch_already_committed"));
    }
    if bytes.len() as u64 > state.config.max_upload_bytes {
        return Err(FtError::new(413, "import_file_too_large"));
    }
    let lower = filename.to_lowercase();
    let document = if lower.ends_with(".csv") {
        // 真实导出常见 GB18030；按字节入口解码后再解析，回退编码会带 warning。
        ft_import::csv_source::parse_bytes(bytes)?
    } else if lower.ends_with(".pdf") {
        // 工行信用卡/借记 PDF：加密账单需要打开密码（查询参数或文件名里的「密码NNN」）。
        ft_import::pdf_source::parse_pdf(bytes, password)?
    } else if lower.ends_with(".xlsx") {
        // xlsx 是 zip 容器：先按中央目录声明的体积判炸弹，再解压。
        ft_import::xlsx_source::guard_archive(bytes)?;
        ft_import::xlsx_source::parse(0, bytes)?
    } else if lower.ends_with(".xls") {
        ft_import::xlsx_source::parse(1, bytes)?
    } else {
        return Err(FtError::bad_request("import_file_type_unsupported"));
    };

    let source_type = document
        .source_type
        .map(|value| value.as_str().to_string())
        .ok_or_else(|| FtError::bad_request("import_source_unknown"))?;
    if document.row_count() > state.config.max_rows {
        return Err(FtError::new(422, "import_rows_too_large"));
    }
    let row_count = document.row_count();
    let rows_json = serde_json::to_string(&document.rows)
        .map_err(|_| FtError::new(500, "import_staging_failed"))?;
    let upload_id = if status == "reviewed" {
        uuid::Uuid::new_v4().to_string()
    } else {
        batch_id.to_owned()
    };
    let key = staged_key(&upload_id);
    let ttl = Duration::from_secs(state.config.staging_ttl_seconds as u64);

    let expires = LedgerTime::parse_stored_text(
        batch.get("expires_at").and_then(Value::as_str).unwrap_or(""),
    )
    .map(|time| time.wire_text())
    .unwrap_or_default();
    let previous = match &state.db {
        Db::Sqlite(pool) => {
            let mut tx = pool.begin_with("BEGIN IMMEDIATE").await.map_err(storage)?;
            let previous: Option<String> = sqlx::query_scalar(
                "SELECT staged_key FROM cash_import_batches WHERE id = ?1 AND workspace_id = ?2",
            ).bind(batch_id).bind(workspace).fetch_optional(&mut *tx).await.map_err(storage)?
                .ok_or_else(|| FtError::conflict("plan_changed"))?;
            let updated = sqlx::query("UPDATE cash_import_batches SET source_type = ?1, row_count = ?2, status = 'uploaded', staged_key = ?3, id = ?6, preview_account_id = NULL, preview_ledger_seq = NULL WHERE id = ?4 AND workspace_id = ?5 AND status IN ('created', 'uploaded', 'mapped', 'reviewed')")
                .bind(&source_type)
                .bind(row_count as i64)
                .bind(&key)
                .bind(batch_id)
                .bind(workspace)
                .bind(&upload_id)
                .execute(&mut *tx)
                .await
                .map_err(storage)?;
            if updated.rows_affected() != 1 {
                return Err(FtError::conflict("import_batch_already_committed"));
            }
            state.staging.put(&key, rows_json, row_count, ttl);
            tx.commit().await.map_err(storage)?;
            previous
        }
        Db::Postgres(pool) => {
            let mut tx = pool.begin().await.map_err(storage)?;
            let previous: Option<String> = sqlx::query_scalar(
                "SELECT staged_key FROM cash_import_batches WHERE id = $1 AND workspace_id = $2 FOR UPDATE",
            ).bind(batch_id).bind(workspace).fetch_optional(&mut *tx).await.map_err(storage)?
                .ok_or_else(|| FtError::conflict("plan_changed"))?;
            let updated = sqlx::query("UPDATE cash_import_batches SET source_type = $1, row_count = $2, status = 'uploaded', staged_key = $3, id = $6, preview_account_id = NULL, preview_ledger_seq = NULL WHERE id = $4 AND workspace_id = $5 AND status IN ('created', 'uploaded', 'mapped', 'reviewed')")
                .bind(&source_type)
                .bind(row_count as i64)
                .bind(&key)
                .bind(batch_id)
                .bind(workspace)
                .bind(&upload_id)
                .execute(&mut *tx)
                .await
                .map_err(storage)?;
            if updated.rows_affected() != 1 {
                return Err(FtError::conflict("import_batch_already_committed"));
            }
            state.staging.put(&key, rows_json, row_count, ttl);
            tx.commit().await.map_err(storage)?;
            previous
        }
    };
    if let Some(previous) = previous {
        state.staging.inner.lock().expect("staging mutex").remove(&previous);
    }
    Ok(json!({
        "batch_id": upload_id,
        "status": "uploaded",
        "source_type": source_type,
        "row_count": row_count,
        "staged_key": key,
        "expires_at": expires,
        "warnings": document.warnings,
    }))
}

async fn batch_for_write(
    state: &AppState, workspace: &str, user_id: &str, batch_id: &str,
) -> FtResult<Value> {
    fetch_batch(state, workspace, user_id, batch_id).await.map_err(|err| {
        if err.code == "import_batch_not_found" { FtError::conflict("plan_changed") } else { err }
    })
}

pub async fn fetch_batch(
    state: &AppState,
    workspace: &str,
    user_id: &str,
    batch_id: &str,
) -> FtResult<Value> {
    const SQL: &str = "SELECT id, source_type, row_count, status, staged_key, preview_account_id, preview_ledger_seq, expires_at FROM cash_import_batches WHERE id = ?1 AND workspace_id = ?2 AND user_id = ?3";
    const SQL_PG: &str = "SELECT id, source_type, row_count, status, staged_key, preview_account_id, preview_ledger_seq, expires_at::text AS expires_at FROM cash_import_batches WHERE id = $1 AND workspace_id = $2 AND user_id = $3";
    let found = match &state.db {
        Db::Sqlite(pool) => sqlx::query(SQL).bind(batch_id).bind(workspace).bind(user_id).fetch_optional(pool).await.map_err(storage)?.map(decode_batch).transpose()?,
        Db::Postgres(pool) => sqlx::query(SQL_PG).bind(batch_id).bind(workspace).bind(user_id).fetch_optional(pool).await.map_err(storage)?.map(decode_batch).transpose()?,
    };
    let Some((id, source_type, row_count, status, staged_key, expires_at, account_id, ledger_seq)) = found else {
        return Err(FtError::not_found("import_batch_not_found"));
    };
    let expired = LedgerTime::parse_stored_text(&expires_at)
        .map(|time| time.micros() <= LedgerTime::now().micros())
        .unwrap_or(false);
    Ok(json!({
        "batch_id": id,
        "account_id": account_id,
        "preview_ledger_seq": ledger_seq,
        "status": if expired { "expired".to_string() } else { status },
        "source_type": source_type,
        "row_count": row_count,
        "staged_key": staged_key,
        "expires_at": expires_at,
        "staged_rows": staged_key.clone().and_then(|key| state.staging.row_count(&key)),
    }))
}

fn decode_batch<R>(row: R) -> FtResult<(String, Option<String>, i64, String, Option<String>, String, Option<i64>, Option<i64>)>
where
    R: sqlx::Row,
    for<'a> String: sqlx::Decode<'a, R::Database> + sqlx::Type<R::Database>,
    for<'a> Option<String>: sqlx::Decode<'a, R::Database> + sqlx::Type<R::Database>,
    for<'a> Option<i64>: sqlx::Decode<'a, R::Database> + sqlx::Type<R::Database>,
    for<'a> i64: sqlx::Decode<'a, R::Database> + sqlx::Type<R::Database>,
    for<'a> i32: sqlx::Decode<'a, R::Database> + sqlx::Type<R::Database>,
    for<'a> &'a str: sqlx::ColumnIndex<R>,
{
    Ok((
        ft_store::rows::get_str(&row, "id")?,
        ft_store::rows::get_opt_str(&row, "source_type")?,
        ft_store::rows::get_i64(&row, "row_count")?,
        ft_store::rows::get_str(&row, "status")?,
        ft_store::rows::get_opt_str(&row, "staged_key")?,
        ft_store::rows::get_str(&row, "expires_at")?,
        row.try_get("preview_account_id").map_err(storage)?,
        row.try_get("preview_ledger_seq").map_err(storage)?,
    ))
}

/// 显示当前批次已选账户。只有渠道、没有来源账户身份时不能据此推断账户。
pub async fn mapping(state: &AppState, workspace: &str, user_id: &str, batch_id: &str) -> FtResult<Value> {
    let batch = fetch_batch(state, workspace, user_id, batch_id).await?;
    let key = batch.get("staged_key").and_then(Value::as_str).ok_or_else(|| FtError::new(409, "import_batch_not_uploaded"))?.to_string();
    let rows = state.staging.rows(&key).ok_or_else(|| FtError::new(410, "import_batch_expired"))?;
    let source_type = batch.get("source_type").and_then(Value::as_str).unwrap_or("wechat").to_string();
    let account = batch["account_id"].as_i64();

    let mut items = Vec::with_capacity(rows.len());
    let mut pending_category = 0;
    for (index, row) in rows.iter().enumerate() {
        let identity = ft_import::identity::derive(&source_type, row);
        let category = if row.category.trim().is_empty() {
            pending_category += 1;
            Value::Null
        } else {
            Value::from(row.category.clone())
        };
        items.push(json!({
            "index": index,
            "identity": identity,
            "account_id": account,
            "category": category,
            "counterparty": row.counterparty,
            "amount": row.amount,
            "occurred_at": row.occurred_at,
        }));
    }
    Ok(json!({
        "batch_id": batch_id,
        "source_type": source_type,
        "row_count": rows.len(),
        "account_id": account,
        "pending": { "rows": 0, "category": pending_category },
        "items": items,
    }))
}

async fn active_account(state: &AppState, workspace: &str, selected: i64) -> FtResult<Option<i64>> {
    const SQL: &str = "SELECT id FROM accounts WHERE workspace_id = ?1 AND active = 1 AND id = ?2";
    const SQL_PG: &str = "SELECT id::bigint FROM accounts WHERE workspace_id = $1 AND active = true AND id = $2::bigint";
    let id = match &state.db {
        Db::Sqlite(pool) => sqlx::query_scalar::<_, i64>(SQL).bind(workspace).bind(selected).fetch_optional(pool).await.map_err(storage)?,
        Db::Postgres(pool) => sqlx::query_scalar::<_, i64>(SQL_PG).bind(workspace).bind(selected).fetch_optional(pool).await.map_err(storage)?,
    };
    Ok(id)
}

/// 发布预览时更换 ID。只有同一份暂存文件仍然有效时才能发布。
pub async fn preview(
    state: &AppState, workspace: &str, user_id: &str, batch_id: &str,
    selected: Option<i64>, limit: usize,
) -> FtResult<ft_contracts::ImportPage> {
    let batch = batch_for_write(state, workspace, user_id, batch_id).await?;
    match batch["status"].as_str() {
        Some("expired") => return Err(FtError::new(410, "import_batch_expired")),
        Some("committed") => return Err(FtError::conflict("import_batch_already_committed")),
        _ => {}
    }
    let key = batch["staged_key"].as_str().ok_or_else(|| FtError::conflict("import_batch_not_uploaded"))?;
    let seq = crate::ledger::version(state, workspace).await?.ledger_seq;
    let selected = selected.ok_or_else(|| FtError::new(422, "import_account_required"))?;
    let account = active_account(state, workspace, selected).await?
        .ok_or_else(|| FtError::new(422, "import_account_unavailable"))?;
    let id = uuid::Uuid::new_v4().to_string();
    let page = page(state, &batch, &id, account, 0, limit)?;
    let updated = match &state.db {
        Db::Sqlite(pool) => sqlx::query(
            "UPDATE cash_import_batches SET id = ?1, preview_account_id = ?2, preview_ledger_seq = ?3, status = 'reviewed'
             WHERE id = ?4 AND workspace_id = ?5 AND user_id = ?6 AND staged_key = ?7 AND status IN ('uploaded','reviewed')"
        ).bind(&id).bind(account).bind(seq).bind(batch_id).bind(workspace).bind(user_id).bind(key)
            .execute(pool).await.map_err(storage)?.rows_affected(),
        Db::Postgres(pool) => sqlx::query(
            "UPDATE cash_import_batches SET id = $1, preview_account_id = $2, preview_ledger_seq = $3, status = 'reviewed'
             WHERE id = $4 AND workspace_id = $5 AND user_id = $6 AND staged_key = $7 AND status IN ('uploaded','reviewed')"
        ).bind(&id).bind(account).bind(seq).bind(batch_id).bind(workspace).bind(user_id).bind(key)
            .execute(pool).await.map_err(storage)?.rows_affected(),
    };
    if updated != 1 {
        return Err(FtError::conflict("plan_changed"));
    }
    Ok(page)
}

pub async fn review(
    state: &AppState, workspace: &str, user_id: &str, batch_id: &str,
    after_index: usize, limit: usize,
) -> FtResult<ft_contracts::ImportPage> {
    let batch = fetch_batch(state, workspace, user_id, batch_id).await?;
    let status = batch.get("status").and_then(Value::as_str).unwrap_or("");
    if status == "expired" {
        return Err(FtError::new(410, "import_batch_expired"));
    }
    let account = batch["account_id"].as_i64().ok_or_else(|| FtError::conflict("plan_changed"))?;
    page(state, &batch, batch_id, account, after_index, limit)
}

fn page(state: &AppState, batch: &Value, batch_id: &str, account_id: i64,
        after_index: usize, limit: usize) -> FtResult<ft_contracts::ImportPage> {
    let key = batch.get("staged_key").and_then(Value::as_str).ok_or_else(|| FtError::new(409, "import_batch_not_uploaded"))?.to_string();
    let rows = state.staging.rows(&key).ok_or_else(|| FtError::new(410, "import_batch_expired"))?;
    let source_type = batch.get("source_type").and_then(Value::as_str).unwrap_or("wechat").to_string();
    let limit = limit.clamp(1, 500);
    let end = after_index.saturating_add(limit).min(rows.len());
    let items: Vec<Value> = rows[after_index.min(rows.len())..end]
        .iter()
        .enumerate()
        .map(|(offset, row)| {
            json!({
                "index": after_index + offset,
                "line": row.line,
                "identity": ft_import::identity::derive(&source_type, row),
                "occurred_at": row.occurred_at,
                "amount": row.amount,
                "counterparty": row.counterparty,
                "note": row.note,
            })
        })
        .collect();
    Ok(ft_contracts::ImportPage {
        batch_id: batch_id.to_owned(), account_id, total: rows.len(), items,
        next: (end < rows.len()).then_some(end),
    })
}

fn confirm_digest(batch_id: &str, account_id: i64, ledger_seq: i64, rows: &[ft_import::ParsedRow]) -> String {
    let mut hasher = sha2::Sha256::new();
    use sha2::Digest;
    hasher.update(batch_id.as_bytes());
    hasher.update(account_id.to_be_bytes());
    hasher.update(ledger_seq.to_be_bytes());
    for row in rows {
        hasher.update(row.occurred_at.as_bytes());
        hasher.update(row.amount.as_bytes());
        hasher.update(row.note.as_bytes());
    }
    format!("{:x}", hasher.finalize())
}

/// 确认：单事务写事实表 + `ledger_seq` 递增 + 收据（`operation_kind = import_confirm`）。
pub async fn confirm(
    state: &AppState,
    workspace: &str,
    user_id: &str,
    batch_id: &str,
    idempotency_key: &str,
) -> FtResult<Value> {
    let batch = batch_for_write(state, workspace, user_id, batch_id).await?;
    if batch.get("status").and_then(Value::as_str) == Some("expired") {
        return Err(FtError::new(410, "import_batch_expired"));
    }
    let key = batch.get("staged_key").and_then(Value::as_str).ok_or_else(|| FtError::new(409, "import_batch_not_uploaded"))?.to_string();
    let rows = state.staging.rows(&key).ok_or_else(|| FtError::new(410, "import_batch_expired"))?;
    let source_type = batch.get("source_type").and_then(Value::as_str).unwrap_or("wechat").to_string();
    let account_id = batch["account_id"].as_i64().ok_or_else(|| FtError::conflict("plan_changed"))?;
    let baseline = batch["preview_ledger_seq"].as_i64().ok_or_else(|| FtError::conflict("plan_changed"))?;
    let digest = confirm_digest(batch_id, account_id, baseline, &rows);
    // `context_digest` 必须是 64 位摘要（DDL CHECK）；批次本身放 `plan_id`。
    let context_digest = {
        use sha2::Digest;
        let mut hasher = sha2::Sha256::new();
        hasher.update(batch_id.as_bytes());
        format!("{:x}", hasher.finalize())
    };

    let replay = || crate::cash::replay_by_context(
        state, workspace, user_id, "import_batch", idempotency_key, &digest,
    );
    if let Some(existing) = replay().await? {
        return Ok(existing);
    }

    if batch["status"] == "committed" {
        return Err(FtError::conflict("import_batch_already_committed"));
    }
    let receipt_id = uuid::Uuid::new_v4().to_string();
    let now = LedgerTime::now();
    let (inserted, ledger_seq) = match &state.db {
        Db::Sqlite(pool) => {
            let mut tx = pool.begin().await.map_err(storage)?;
            let seq: Option<i64> = sqlx::query_scalar("UPDATE workspaces SET ledger_seq = ledger_seq + 1 WHERE id = ?1 AND ledger_seq = ?2 RETURNING ledger_seq")
                .bind(workspace).bind(baseline)
                .fetch_optional(&mut *tx).await.map_err(storage)?;
            let Some(seq) = seq else {
                // 等待工作区写锁时，同键请求可能已经提交。
                tx.rollback().await.map_err(storage)?;
                return replay().await?.ok_or_else(|| FtError::conflict("ledger_version_mismatch"));
            };
            let claimed = sqlx::query("UPDATE cash_import_batches SET status = 'committed' WHERE id = ?1 AND workspace_id = ?2 AND staged_key = ?3 AND status = 'reviewed' AND EXISTS (SELECT 1 FROM accounts WHERE id = ?4 AND workspace_id = ?2 AND active = 1)")
                .bind(batch_id).bind(workspace).bind(&key).bind(account_id).execute(&mut *tx).await.map_err(storage)?;
            if claimed.rows_affected() != 1 {
                return Err(FtError::conflict("plan_changed"));
            }
            let mut inserted = 0i64;
            let mut touched: Vec<i64> = Vec::new();
            for row in &rows {
                // 账单里是本地墙钟（Asia/Shanghai）；入库一律转 UTC，两端才会得到同一时刻。
                let occurred_at_utc = ft_core::time::LedgerTime::local_wall_clock_to_utc(&row.occurred_at)
                    .ok_or_else(|| FtError::new(422, "import_row_time_invalid").with_details(json!({
                        "line": row.line,
                        "occurred_at": row.occurred_at
                    })))?;
                let identity = ft_import::identity::derive(&source_type, row);
                let exists: i64 = sqlx::query_scalar("SELECT count(*) FROM cash_transactions WHERE workspace_id = ?1 AND source_type = ?2 AND record_id = ?3 AND deleted_at IS NULL")
                    .bind(workspace).bind(&source_type).bind(&identity).fetch_one(&mut *tx).await.map_err(storage)?;
                if exists > 0 {
                    continue;
                }
                let money = ft_core::money::Money::parse(&row.amount)?;
                // 类型由解析期按来源判据给出（含 transfer/withdrawal/repayment 等），不再按符号二分类。
                let record_type = row.record_type.as_str();
                let record_subtype = row.record_subtype.as_str();
                let amount = money.stored_text(state.db.dialect());
                let transaction_id: i64 = sqlx::query_scalar("INSERT INTO cash_transactions (workspace_id, account_id, source_type, record_id, occurred_at, amount, currency, counterparty, note, created_at, record_type, record_subtype, cash_granularity, state, row_revision, record_origin) VALUES (?1, ?2, ?3, ?4, ?5, ?6, 'CNY', ?7, ?8, ?9, ?10, ?11, 'atomic', 'posted', 1, 'import') RETURNING id")
                    .bind(workspace).bind(account_id).bind(&source_type).bind(&identity)
                    .bind(&occurred_at_utc).bind(&amount).bind(&row.counterparty).bind(&row.note)
                    .bind(now.sqlite_text()).bind(record_type).bind(record_subtype).fetch_one(&mut *tx).await.map_err(storage)?;
                write_entry_sqlite(&mut tx, workspace, transaction_id, row, &amount).await?;
                touched.push(transaction_id);
                inserted += 1;
            }
            upsert_mapping_sqlite(&mut tx, workspace, &source_type, account_id, user_id, now).await?;
            let summary = json!({ "batch_id": batch_id, "inserted": inserted, "entries": inserted, "ledger_seq": seq }).to_string();
            sqlx::query("INSERT INTO cash_mutation_receipts (id, workspace_id, user_id, idempotency_key, request_digest, operation_kind, context_kind, context_digest, result_summary, created_at, plan_id) VALUES (?1, ?2, ?3, ?4, ?5, 'import_confirm', 'import_batch', ?6, ?7, ?8, ?9)")
                .bind(&receipt_id).bind(workspace).bind(user_id).bind(idempotency_key).bind(&digest).bind(&context_digest).bind(summary).bind(now.sqlite_text()).bind(batch_id)
                .execute(&mut *tx).await.map_err(receipt_error)?;
            tx.commit().await.map_err(storage)?;
            crate::relation::match_transactions(state, workspace, &touched).await?;
            (inserted, seq)
        }
        Db::Postgres(pool) => {
            let mut tx = pool.begin().await.map_err(storage)?;
            let seq: Option<i64> = sqlx::query_scalar("UPDATE workspaces SET ledger_seq = ledger_seq + 1 WHERE id = $1 AND ledger_seq = $2 RETURNING ledger_seq")
                .bind(workspace).bind(baseline)
                .fetch_optional(&mut *tx).await.map_err(storage)?;
            let Some(seq) = seq else {
                // 等待工作区写锁时，同键请求可能已经提交。
                tx.rollback().await.map_err(storage)?;
                return replay().await?.ok_or_else(|| FtError::conflict("ledger_version_mismatch"));
            };
            let claimed = sqlx::query("UPDATE cash_import_batches SET status = 'committed' WHERE id = $1 AND workspace_id = $2 AND staged_key = $3 AND status = 'reviewed' AND EXISTS (SELECT 1 FROM accounts WHERE id = $4 AND workspace_id = $2 AND active = true FOR SHARE)")
                .bind(batch_id).bind(workspace).bind(&key).bind(account_id).execute(&mut *tx).await.map_err(storage)?;
            if claimed.rows_affected() != 1 {
                return Err(FtError::conflict("plan_changed"));
            }
            let mut inserted = 0i64;
            let mut touched: Vec<i64> = Vec::new();
            for row in &rows {
                // 账单里是本地墙钟（Asia/Shanghai）；入库一律转 UTC，两端才会得到同一时刻。
                let occurred_at_utc = ft_core::time::LedgerTime::local_wall_clock_to_utc(&row.occurred_at)
                    .ok_or_else(|| FtError::new(422, "import_row_time_invalid").with_details(json!({
                        "line": row.line,
                        "occurred_at": row.occurred_at
                    })))?;
                let identity = ft_import::identity::derive(&source_type, row);
                let exists: i64 = sqlx::query_scalar("SELECT count(*) FROM cash_transactions WHERE workspace_id = $1 AND source_type = $2 AND record_id = $3 AND deleted_at IS NULL")
                    .bind(workspace).bind(&source_type).bind(&identity).fetch_one(&mut *tx).await.map_err(storage)?;
                if exists > 0 {
                    continue;
                }
                let money = ft_core::money::Money::parse(&row.amount)?;
                let record_type = row.record_type.as_str();
                let record_subtype = row.record_subtype.as_str();
                let amount = money.stored_text(state.db.dialect());
                let transaction_id: i64 = sqlx::query_scalar("INSERT INTO cash_transactions (workspace_id, account_id, source_type, record_id, occurred_at, amount, currency, counterparty, note, created_at, record_type, record_subtype, cash_granularity, state, row_revision, record_origin) VALUES ($1, $2, $3, $4, $5::timestamptz, $6::numeric, 'CNY', $7, $8, $9::timestamptz, $10, $11, 'atomic', 'posted', 1, 'import') RETURNING id::bigint")
                    .bind(workspace).bind(account_id).bind(&source_type).bind(&identity)
                    .bind(&occurred_at_utc).bind(&amount).bind(&row.counterparty).bind(&row.note)
                    .bind(now.sqlite_text()).bind(record_type).bind(record_subtype).fetch_one(&mut *tx).await.map_err(storage)?;
                write_entry_postgres(&mut tx, workspace, transaction_id, row, &amount).await?;
                touched.push(transaction_id);
                inserted += 1;
            }
            upsert_mapping_postgres(&mut tx, workspace, &source_type, account_id, user_id, now).await?;
            let summary = json!({ "batch_id": batch_id, "inserted": inserted, "entries": inserted, "ledger_seq": seq }).to_string();
            sqlx::query("INSERT INTO cash_mutation_receipts (id, workspace_id, user_id, idempotency_key, request_digest, operation_kind, context_kind, context_digest, result_summary, created_at, plan_id) VALUES ($1, $2, $3, $4, $5, 'import_confirm', 'import_batch', $6, $7::json, $8::timestamptz, $9)")
                .bind(&receipt_id).bind(workspace).bind(user_id).bind(idempotency_key).bind(&digest).bind(&context_digest).bind(summary).bind(now.sqlite_text()).bind(batch_id)
                .execute(&mut *tx).await.map_err(receipt_error)?;
            tx.commit().await.map_err(storage)?;
            crate::relation::match_transactions(state, workspace, &touched).await?;
            (inserted, seq)
        }
    };

    Ok(json!({
        "receipt_id": receipt_id,
        "batch_id": batch_id,
        "inserted": inserted,
        "ledger_seq": ledger_seq,
    }))
}

/// 一条已入账的现金记录同时写成分录、组成项与成员：这是「分录即事实」的最小完整形态。
async fn write_entry_sqlite(
    tx: &mut sqlx::Transaction<'_, sqlx::Sqlite>,
    workspace: &str,
    transaction_id: i64,
    row: &ft_import::ParsedRow,
    amount: &str,
) -> FtResult<()> {
    let entry_id = uuid::Uuid::new_v4().to_string();
    sqlx::query("INSERT INTO cash_entries (id, workspace_id, root_transaction_id, revision, category_id, note, counterparty, counterparty_account, counterparty_account_attrs, manual_fields, split_inherit, identity_transaction_id) VALUES (?1, ?2, ?3, 1, NULL, ?4, ?5, '', '{}', '{}', 1, ?3)")
        .bind(&entry_id)
        .bind(workspace)
        .bind(transaction_id)
        .bind(&row.note)
        .bind(&row.counterparty)
        .execute(&mut **tx)
        .await
        .map_err(storage)?;
    sqlx::query("INSERT INTO cash_transaction_components (workspace_id, cash_transaction_id, account_id, amount, currency, ordinal, label, source_key, metadata_json) VALUES (?1, ?2, NULL, ?3, 'CNY', 0, '', '', '{}')")
        .bind(workspace)
        .bind(transaction_id)
        .bind(amount)
        .execute(&mut **tx)
        .await
        .map_err(storage)?;
    sqlx::query("INSERT INTO cash_entry_members (workspace_id, transaction_id, entry_id, standalone_values, standalone_manual_fields) VALUES (?1, ?2, ?3, '{}', '{}')")
        .bind(workspace)
        .bind(transaction_id)
        .bind(&entry_id)
        .execute(&mut **tx)
        .await
        .map_err(storage)?;
    Ok(())
}

async fn write_entry_postgres(
    tx: &mut sqlx::Transaction<'_, sqlx::Postgres>,
    workspace: &str,
    transaction_id: i64,
    row: &ft_import::ParsedRow,
    amount: &str,
) -> FtResult<()> {
    let entry_id = uuid::Uuid::new_v4().to_string();
    sqlx::query("INSERT INTO cash_entries (id, workspace_id, root_transaction_id, revision, category_id, note, counterparty, counterparty_account, counterparty_account_attrs, manual_fields, split_inherit, identity_transaction_id) VALUES ($1, $2, $3, 1, NULL, $4, $5, '', '{}'::json, '{}'::json, true, $3)")
        .bind(&entry_id)
        .bind(workspace)
        .bind(transaction_id)
        .bind(&row.note)
        .bind(&row.counterparty)
        .execute(&mut **tx)
        .await
        .map_err(storage)?;
    sqlx::query("INSERT INTO cash_transaction_components (workspace_id, cash_transaction_id, account_id, amount, currency, ordinal, label, source_key, metadata_json) VALUES ($1, $2, NULL, $3::numeric, 'CNY', 0, '', '', '{}'::json)")
        .bind(workspace)
        .bind(transaction_id)
        .bind(amount)
        .execute(&mut **tx)
        .await
        .map_err(storage)?;
    sqlx::query("INSERT INTO cash_entry_members (workspace_id, transaction_id, entry_id, standalone_values, standalone_manual_fields) VALUES ($1, $2, $3, '{}'::json, '{}'::json)")
        .bind(workspace)
        .bind(transaction_id)
        .bind(&entry_id)
        .execute(&mut **tx)
        .await
        .map_err(storage)?;
    Ok(())
}

/// 记录「该来源的账单归到哪个账户」，同来源再次确认时更新而不是堆行。
async fn upsert_mapping_sqlite(
    tx: &mut sqlx::Transaction<'_, sqlx::Sqlite>,
    workspace: &str,
    source_type: &str,
    account_id: i64,
    user_id: &str,
    now: LedgerTime,
) -> FtResult<()> {
    sqlx::query("INSERT INTO statement_account_mappings (workspace_id, source_type, identity_kind, source_account_key, account_id, confirmed_by, revision, created_at, updated_at) VALUES (?1, ?2, 'provider', ?2, ?3, ?4, 1, ?5, ?5) ON CONFLICT (workspace_id, source_type, identity_kind, source_account_key) DO UPDATE SET account_id = excluded.account_id, confirmed_by = excluded.confirmed_by, revision = statement_account_mappings.revision + 1, updated_at = excluded.updated_at")
        .bind(workspace)
        .bind(source_type)
        .bind(account_id)
        .bind(user_id)
        .bind(now.sqlite_text())
        .execute(&mut **tx)
        .await
        .map_err(storage)?;
    Ok(())
}

async fn upsert_mapping_postgres(
    tx: &mut sqlx::Transaction<'_, sqlx::Postgres>,
    workspace: &str,
    source_type: &str,
    account_id: i64,
    user_id: &str,
    now: LedgerTime,
) -> FtResult<()> {
    sqlx::query("INSERT INTO statement_account_mappings (workspace_id, source_type, identity_kind, source_account_key, account_id, confirmed_by, revision, created_at, updated_at) VALUES ($1, $2, 'provider', $2, $3, $4, 1, $5::timestamptz, $5::timestamptz) ON CONFLICT (workspace_id, source_type, identity_kind, source_account_key) DO UPDATE SET account_id = excluded.account_id, confirmed_by = excluded.confirmed_by, revision = statement_account_mappings.revision + 1, updated_at = excluded.updated_at")
        .bind(workspace)
        .bind(source_type)
        .bind(account_id)
        .bind(user_id)
        .bind(now.sqlite_text())
        .execute(&mut **tx)
        .await
        .map_err(storage)?;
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
