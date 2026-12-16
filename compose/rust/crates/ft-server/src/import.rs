//! 导入批次：批次行落库、原文解析后进 memory 暂存（D11 语义：默认 1800s，上限 1800s）。

use std::collections::HashMap;
use std::sync::{Arc, Mutex};
use std::time::{Duration, Instant};

use ft_core::error::{FtError, FtResult};
use ft_core::time::LedgerTime;
use ft_store::Db;
use serde_json::{json, Value};

use crate::state::AppState;

use ft_contracts::{ImportPage, ImportPreparation, ImportPreview, ImportSource};
use ft_core::money::Money;
use ft_import::funding::{Group, Line, Scan};
use std::collections::{BTreeMap, BTreeSet};

struct Prepared {
    file_digests: Vec<String>,
    files: Vec<ft_import::ParsedDocument>,
    scan: Scan,
}

#[derive(Clone)]
struct Entry {
    data: Arc<Prepared>,
    plan: Arc<Plan>,
    accounts: Vec<i64>,
    expires_at: Instant,
}

impl Entry {
    fn row(&self, line: &Line) -> (&'static str, &ft_import::ParsedRow) {
        let file = &self.data.files[line.file];
        (
            file.source_type
                .expect("validated by funding scan")
                .as_str(),
            &file.rows[line.row],
        )
    }

    fn single(&self) -> Option<i64> {
        match self.accounts.as_slice() {
            [id] => Some(*id),
            _ => None,
        }
    }

    fn check_preview(&self) -> FtResult<()> {
        if self.accounts.is_empty() || self.accounts.len() != self.data.scan.groups.len() {
            return Err(FtError::conflict("plan_changed"));
        }
        Ok(())
    }
}

#[derive(Clone, Default)]
pub struct Staging {
    inner: Arc<Mutex<HashMap<String, Entry>>>,
}

impl Staging {
    fn put(&self, key: &str, entry: Entry) {
        self.inner
            .lock()
            .expect("staging mutex")
            .insert(key.to_owned(), entry);
    }

    fn get(&self, key: &str) -> FtResult<Entry> {
        self.inner
            .lock()
            .expect("staging mutex")
            .get(key)
            .filter(|entry| entry.expires_at > Instant::now())
            .cloned()
            .ok_or_else(|| FtError::new(410, "import_batch_expired"))
    }

    pub fn rows(&self, key: &str) -> Option<Vec<ft_import::ParsedRow>> {
        let entry = self.get(key).ok()?;
        Some(
            entry
                .data
                .files
                .iter()
                .flat_map(|file| file.rows.iter().cloned())
                .collect(),
        )
    }

    pub fn row_count(&self, key: &str) -> Option<usize> {
        self.get(key).ok().map(|entry| entry.data.scan.lines.len())
    }

    pub fn sweep(&self) {
        let now = Instant::now();
        self.inner
            .lock()
            .expect("staging mutex")
            .retain(|_, entry| entry.expires_at > now);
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
    let expires =
        LedgerTime::from_micros(now.micros() + state.config.staging_ttl_seconds * 1_000_000)?;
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
    Ok(
        json!({ "batch_id": id, "status": "created", "row_count": 0, "expires_at": expires.wire_text() }),
    )
}

pub async fn upload(
    state: &AppState,
    workspace: &str,
    user_id: &str,
    batch_id: &str,
    filename: &str,
    password: Option<&str>,
    bytes: &[u8],
    append: bool,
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
    let warnings = document.warnings.clone();
    use sha2::{Digest, Sha256};
    let (mut files, mut file_digests) = if append {
        let (_, old) = staged(state, &batch)?;
        (old.data.files.clone(), old.data.file_digests.clone())
    } else {
        (Vec::new(), Vec::new())
    };
    file_digests.push(format!("{:x}", Sha256::digest(bytes)));
    if files.len() >= 20 {
        return Err(FtError::new(422, "import_files_too_many"));
    }
    files.push(document);
    let row_count: usize = files.iter().map(|file| file.row_count()).sum();
    if row_count > state.config.max_rows {
        return Err(FtError::new(422, "import_rows_too_large"));
    }
    let source_type = if files.len() > 1 {
        "mixed".to_string()
    } else {
        source_type
    };
    let scan = ft_import::funding::scan(&files)?;
    let data = Arc::new(Prepared {
        files,
        scan,
        file_digests,
    });
    let upload_id = if status != "created" {
        uuid::Uuid::new_v4().to_string()
    } else {
        batch_id.to_owned()
    };
    let key = staged_key(&upload_id);
    let ttl = Duration::from_secs(state.config.staging_ttl_seconds as u64);

    let expires = LedgerTime::parse_stored_text(
        batch
            .get("expires_at")
            .and_then(Value::as_str)
            .unwrap_or(""),
    )
    .map(|time| time.wire_text())
    .unwrap_or_default();
    let previous = match &state.db {
        Db::Sqlite(pool) => {
            let mut tx = pool.begin_with("BEGIN IMMEDIATE").await.map_err(storage)?;
            let previous: Option<String> = sqlx::query_scalar(
                "SELECT staged_key FROM cash_import_batches WHERE id = ?1 AND workspace_id = ?2",
            )
            .bind(batch_id)
            .bind(workspace)
            .fetch_optional(&mut *tx)
            .await
            .map_err(storage)?
            .ok_or_else(|| FtError::conflict("plan_changed"))?;
            if previous.as_deref() != batch["staged_key"].as_str() {
                return Err(FtError::conflict("plan_changed"));
            }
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
            state.staging.put(
                &key,
                Entry {
                    data,
                    accounts: Vec::new(),
                    plan: Arc::default(),
                    expires_at: Instant::now() + ttl,
                },
            );
            tx.commit().await.map_err(storage)?;
            previous
        }
        Db::Postgres(pool) => {
            let mut tx = pool.begin().await.map_err(storage)?;
            let previous: Option<String> = sqlx::query_scalar(
                "SELECT staged_key FROM cash_import_batches WHERE id = $1 AND workspace_id = $2 FOR UPDATE",
            ).bind(batch_id).bind(workspace).fetch_optional(&mut *tx).await.map_err(storage)?
                .ok_or_else(|| FtError::conflict("plan_changed"))?;
            if previous.as_deref() != batch["staged_key"].as_str() {
                return Err(FtError::conflict("plan_changed"));
            }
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
            state.staging.put(
                &key,
                Entry {
                    data,
                    accounts: Vec::new(),
                    plan: Arc::default(),
                    expires_at: Instant::now() + ttl,
                },
            );
            tx.commit().await.map_err(storage)?;
            previous
        }
    };
    if let Some(previous) = previous {
        state
            .staging
            .inner
            .lock()
            .expect("staging mutex")
            .remove(&previous);
    }
    Ok(json!({
        "batch_id": upload_id,
        "status": "uploaded",
        "source_type": source_type,
        "row_count": row_count,
        "staged_key": key,
        "expires_at": expires,
        "warnings": warnings,
    }))
}

async fn batch_for_write(
    state: &AppState,
    workspace: &str,
    user_id: &str,
    batch_id: &str,
) -> FtResult<Value> {
    fetch_batch(state, workspace, user_id, batch_id)
        .await
        .map_err(|err| {
            if err.code == "import_batch_not_found" {
                FtError::conflict("plan_changed")
            } else {
                err
            }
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
        Db::Sqlite(pool) => sqlx::query(SQL)
            .bind(batch_id)
            .bind(workspace)
            .bind(user_id)
            .fetch_optional(pool)
            .await
            .map_err(storage)?
            .map(decode_batch)
            .transpose()?,
        Db::Postgres(pool) => sqlx::query(SQL_PG)
            .bind(batch_id)
            .bind(workspace)
            .bind(user_id)
            .fetch_optional(pool)
            .await
            .map_err(storage)?
            .map(decode_batch)
            .transpose()?,
    };
    let Some((id, source_type, row_count, status, staged_key, expires_at, account_id, ledger_seq)) =
        found
    else {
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

fn decode_batch<R>(
    row: R,
) -> FtResult<(
    String,
    Option<String>,
    i64,
    String,
    Option<String>,
    String,
    Option<i64>,
    Option<i64>,
)>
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
pub async fn mapping(
    state: &AppState,
    workspace: &str,
    user_id: &str,
    batch_id: &str,
) -> FtResult<Value> {
    let batch = fetch_batch(state, workspace, user_id, batch_id).await?;
    let (_, entry) = staged(state, &batch)?;
    let source_type = &batch["source_type"];
    let account = entry.single();
    let mut items = Vec::new();
    let mut pending_category = 0;
    for (index, line) in entry.data.scan.lines.iter().enumerate() {
        let (_, row) = entry.row(line);
        let identity = identity(&entry, line);
        let account = if entry.accounts.is_empty() {
            None
        } else {
            allocation(&entry, line)?.account()
        };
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
        "row_count": items.len(),
        "account_id": account,
        "pending": { "rows": 0, "category": pending_category },
        "items": items,
    }))
}

fn source_ref(index: usize) -> String {
    format!("s{}", index + 1)
}

fn staged<'a>(state: &AppState, batch: &'a Value) -> FtResult<(&'a str, Entry)> {
    if batch["status"] == "expired" {
        return Err(FtError::new(410, "import_batch_expired"));
    }
    let key = batch["staged_key"]
        .as_str()
        .ok_or_else(|| FtError::conflict("import_batch_not_uploaded"))?;
    Ok((key, state.staging.get(key)?))
}

async fn suggestion(state: &AppState, workspace: &str, group: &Group) -> FtResult<Option<i64>> {
    if !group.reusable {
        return Ok(None);
    }
    let history = match &state.db {
        Db::Sqlite(pool) => sqlx::query_scalar::<_, i64>(
            "SELECT account_id FROM statement_account_mappings WHERE workspace_id=?1 AND source_type=?2 AND identity_kind='funding_group_v1' AND source_account_key=?3"
        ).bind(workspace).bind(group.source.as_str()).bind(&group.key).fetch_optional(pool).await.map_err(storage)?,
        Db::Postgres(pool) => sqlx::query_scalar::<_, i64>(
            "SELECT account_id::bigint FROM statement_account_mappings WHERE workspace_id=$1 AND source_type=$2 AND identity_kind='funding_group_v1' AND source_account_key=$3"
        ).bind(workspace).bind(group.source.as_str()).bind(&group.key).fetch_optional(pool).await.map_err(storage)?,
    };
    if let Some(id) = history {
        if let Some(active) = active_account(state, workspace, id).await? {
            return Ok(Some(active));
        }
    }
    let Some(number) = group.identifier.as_deref() else {
        return Ok(None);
    };
    let Some(tail) = number.get(number.len().saturating_sub(4)..) else {
        return Ok(None);
    };
    let ids = match &state.db {
        Db::Sqlite(pool) => sqlx::query_scalar::<_, i64>(
            "SELECT DISTINCT a.id FROM account_aliases x JOIN accounts a ON a.id=x.account_id AND a.workspace_id=x.workspace_id WHERE x.workspace_id=?1 AND a.active=1 AND a.type IN ('cash','loan','lend') AND ((alias_type='account_identifier' AND alias_value=?2) OR (alias_type='card_tail' AND alias_value=?3)) LIMIT 2"
        ).bind(workspace).bind(number).bind(tail).fetch_all(pool).await.map_err(storage)?,
        Db::Postgres(pool) => sqlx::query_scalar::<_, i64>(
            "SELECT DISTINCT a.id::bigint FROM account_aliases x JOIN accounts a ON a.id=x.account_id AND a.workspace_id=x.workspace_id WHERE x.workspace_id=$1 AND a.active AND a.type IN ('cash','loan','lend') AND ((alias_type='account_identifier' AND alias_value=$2) OR (alias_type='card_tail' AND alias_value=$3)) LIMIT 2"
        ).bind(workspace).bind(number).bind(tail).fetch_all(pool).await.map_err(storage)?,
    };
    Ok(match ids.as_slice() {
        [id] => Some(*id),
        _ => None,
    })
}

async fn sources(state: &AppState, workspace: &str, entry: &Entry) -> FtResult<Vec<ImportSource>> {
    let mut result = Vec::new();
    for (index, group) in entry.data.scan.groups.iter().enumerate() {
        result.push(ImportSource {
            r#ref: source_ref(index),
            name: group.name.clone(),
            count: group.count,
            suggested_account_id: suggestion(state, workspace, group).await?,
        });
    }
    Ok(result)
}

pub async fn preparation(
    state: &AppState,
    workspace: &str,
    user_id: &str,
    batch_id: &str,
) -> FtResult<ImportPreparation> {
    let batch = fetch_batch(state, workspace, user_id, batch_id).await?;
    let (_, entry) = staged(state, &batch)?;
    if batch["status"] != "uploaded" {
        return Err(FtError::conflict("plan_changed"));
    }
    Ok(ImportPreparation {
        preparation_id: batch_id.to_owned(),
        sources: sources(state, workspace, &entry).await?,
    })
}

async fn resolve(
    state: &AppState,
    workspace: &str,
    batch_id: &str,
    entry: &Entry,
    input: ImportPreview,
) -> FtResult<Vec<i64>> {
    let mut choices = BTreeMap::new();
    if let Some(account) = input.account_id {
        if entry.data.scan.groups.len() != 1 || !input.mappings.is_empty() {
            return Err(FtError::bad_request("import_single_source_required"));
        }
        choices.insert(source_ref(0), account);
    }
    for (key, id) in input.mappings {
        if choices.insert(key, id).is_some() {
            return Err(FtError::bad_request("import_mapping_duplicate"));
        }
    }
    let mut missing = Vec::new();
    let mut accounts = Vec::new();
    for (index, source) in sources(state, workspace, entry)
        .await?
        .into_iter()
        .enumerate()
    {
        match choices
            .remove(&source.r#ref)
            .or_else(|| entry.accounts.get(index).copied())
            .or(source.suggested_account_id)
        {
            Some(id) => accounts.push(id),
            None => missing.push(source),
        }
    }
    if !choices.is_empty() {
        return Err(FtError::bad_request("import_mapping_unknown"));
    }
    let unresolved: Vec<_> = entry
        .data
        .scan
        .lines
        .iter()
        .filter(|l| l.issue.is_some())
        .map(|l| json!({"file":l.file + 1,"line":entry.row(l).1.line,"code":l.issue}))
        .collect();
    if !missing.is_empty() || !unresolved.is_empty() || accounts.is_empty() {
        return Err(
            FtError::new(422, "import_account_required").with_details(json!({
                "preparation_id":batch_id, "missing_sources":missing, "unresolved_rows": unresolved
            })),
        );
    }
    for id in accounts.iter().copied().collect::<BTreeSet<_>>() {
        active_account(state, workspace, id)
            .await?
            .ok_or_else(|| FtError::new(422, "import_account_unavailable"))?;
    }
    Ok(accounts)
}

struct Component {
    group: usize,
    account: i64,
    amount: Option<Money>,
}

struct Allocation {
    parts: Vec<Component>,
    draft: bool,
}

impl Allocation {
    fn matches_components(&self, encoded: &str) -> FtResult<bool> {
        type StoredPart = (Option<i64>, Option<String>, Option<String>);
        let parts: Vec<StoredPart> = serde_json::from_str(encoded)
            .map_err(|_| FtError::internal("storage_decode_failed"))?;
        if parts.len() != self.parts.len() {
            return Ok(false);
        }
        for ((account, amount, currency), part) in parts.into_iter().zip(&self.parts) {
            let value = amount.as_deref().map(Money::from_stored_text).transpose()?;
            if account != Some(part.account)
                || currency.as_deref() != Some("CNY")
                || value.map(|m| m.decimal()) != part.amount.map(|m| m.decimal())
            {
                return Ok(false);
            }
        }
        Ok(true)
    }

    fn account(&self) -> Option<i64> {
        match self.parts.as_slice() {
            [one] => Some(one.account),
            _ => None,
        }
    }
    fn state(&self) -> &'static str {
        if self.draft {
            "draft"
        } else {
            "posted"
        }
    }
    fn granularity(&self) -> &'static str {
        if self.parts.len() == 1 {
            "atomic"
        } else {
            "aggregate"
        }
    }
}

fn allocation(entry: &Entry, line: &Line) -> FtResult<Allocation> {
    let parent = Money::parse(&entry.row(line).1.amount)?;
    let groups: BTreeSet<_> = line.parts.iter().map(|p| p.group).collect();
    if let Some(&group) = groups.first().filter(|_| groups.len() == 1) {
        return Ok(Allocation {
            parts: vec![Component {
                group,
                account: entry.accounts[group],
                amount: Some(parent),
            }],
            draft: false,
        });
    }
    let mut total = Money::zero().decimal();
    let mut draft = false;
    let mut parts = Vec::new();
    for item in &line.parts {
        let amount = match &item.amount {
            None => {
                draft = true;
                None
            }
            Some(text) => {
                let magnitude = Money::parse(text)?.decimal().abs();
                let signed = if parent.is_negative() {
                    -magnitude
                } else {
                    magnitude
                };
                total = total
                    .checked_add(signed)
                    .ok_or_else(|| FtError::bad_request("cash_amount_invalid"))?;
                Some(Money::from_decimal(signed)?)
            }
        };
        parts.push(Component {
            group: item.group,
            account: entry.accounts[item.group],
            amount,
        });
    }
    Ok(Allocation {
        parts,
        draft: draft || total != parent.decimal(),
    })
}

fn identity(entry: &Entry, line: &Line) -> String {
    let (source, row) = entry.row(line);
    if let Some(group) = line
        .parts
        .first()
        .map(|part| &entry.data.scan.groups[part.group])
    {
        if !matches!(
            group.source,
            ft_import::SourceType::Alipay | ft_import::SourceType::Wechat
        ) {
            let scope = if group.identifier.is_some() {
                &group.key
            } else {
                &entry.data.file_digests[line.file]
            };
            return ft_import::identity::derive(&format!("{source}:{scope}"), row);
        }
    }
    ft_import::identity::derive(source, row)
}

async fn active_account(state: &AppState, workspace: &str, selected: i64) -> FtResult<Option<i64>> {
    const SQL: &str = "SELECT id FROM accounts WHERE workspace_id = ?1 AND active = 1 AND type IN ('cash','loan','lend') AND id = ?2";
    const SQL_PG: &str = "SELECT id::bigint FROM accounts WHERE workspace_id = $1 AND active = true AND type IN ('cash','loan','lend') AND id = $2::bigint";
    let id = match &state.db {
        Db::Sqlite(pool) => sqlx::query_scalar::<_, i64>(SQL)
            .bind(workspace)
            .bind(selected)
            .fetch_optional(pool)
            .await
            .map_err(storage)?,
        Db::Postgres(pool) => sqlx::query_scalar::<_, i64>(SQL_PG)
            .bind(workspace)
            .bind(selected)
            .fetch_optional(pool)
            .await
            .map_err(storage)?,
    };
    Ok(id)
}

#[derive(Default)]
struct Plan {
    rows: Vec<PlannedRow>,
    outcomes: Vec<Outcome>,
}

#[derive(Clone, Copy)]
enum Outcome {
    Posted,
    Draft,
    Existing,
    Repeated,
    Conflict,
    ExistingConflict,
}

impl Outcome {
    fn describe(self) -> (&'static str, Option<&'static str>) {
        match self {
            Self::Posted => ("posted", None),
            Self::Draft => ("draft", Some("import_composite_payment_unresolved")),
            Self::Existing => ("duplicate", Some("already_imported")),
            Self::Repeated => ("batch_duplicate", Some("same_batch")),
            Self::Conflict => ("skipped", Some("batch_identity_conflict")),
            Self::ExistingConflict => ("skipped", Some("existing_identity_conflict")),
        }
    }
}

struct PlannedRow {
    index: usize,
    identity: String,
    occurred_at_utc: String,
    assigned: Allocation,
}

impl PlannedRow {
    fn matches(&self, other: &Self, entry: &Entry) -> bool {
        let row = entry.row(&entry.data.scan.lines[self.index]).1;
        let next = entry.row(&entry.data.scan.lines[other.index]).1;
        let funding = |part: &Component| (part.account, part.amount.map(|m| m.decimal()));
        self.occurred_at_utc == other.occurred_at_utc
            && row.amount == next.amount
            && row.record_type == next.record_type
            && row.record_subtype == next.record_subtype
            && self
                .assigned
                .parts
                .iter()
                .map(funding)
                .eq(other.assigned.parts.iter().map(funding))
    }
}

// 先校验整批再分页。确认只遍历这份计划，账本变化由版本条件更新拒绝。
async fn build_plan(state: &AppState, workspace: &str, entry: &Entry) -> FtResult<Arc<Plan>> {
    let mut plan: Vec<PlannedRow> = Vec::new();
    let mut first: HashMap<String, usize> = HashMap::new();
    let mut excluded = HashMap::new();
    let mut outcomes = Vec::with_capacity(entry.data.scan.lines.len());
    let mut by_source: HashMap<&str, Vec<String>> = HashMap::new();
    for (index, line) in entry.data.scan.lines.iter().enumerate() {
        let (source, row) = entry.row(line);
        let candidate = PlannedRow {
            index,
            identity: identity(entry, line),
            occurred_at_utc: LedgerTime::local_wall_clock_to_utc(&row.occurred_at).ok_or_else(
                || {
                    FtError::new(422, "import_row_time_invalid").with_details(json!({
                        "line": row.line, "occurred_at":row.occurred_at
                    }))
                },
            )?,
            assigned: allocation(entry, line)?,
        };
        if let Some(&previous) = first.get(&candidate.identity) {
            if !candidate.matches(&plan[previous], entry) {
                excluded.insert(candidate.identity, Outcome::Conflict);
            }
            outcomes.push(Outcome::Repeated);
            continue;
        }
        outcomes.push(if candidate.assigned.draft {
            Outcome::Draft
        } else {
            Outcome::Posted
        });
        first.insert(candidate.identity.clone(), plan.len());
        by_source
            .entry(source)
            .or_default()
            .push(candidate.identity.clone());
        plan.push(candidate);
    }
    for (source, ids) in by_source {
        type Existing = (
            String,
            Option<String>,
            Option<String>,
            Option<i64>,
            Option<String>,
            Option<String>,
            Option<String>,
            String,
        );
        let existing: Vec<Existing> = match &state.db {
            Db::Sqlite(pool) => sqlx::query_as(
                "SELECT record_id, amount, occurred_at, account_id, record_type, record_subtype, currency,
                    (SELECT json_group_array(json_array(account_id,amount,currency)) FROM
                     (SELECT c.account_id,c.amount,c.currency FROM cash_transaction_components c
                      WHERE c.workspace_id=t.workspace_id AND c.cash_transaction_id=t.id ORDER BY c.ordinal))
                 FROM cash_transactions t WHERE workspace_id=?1 AND source_type=?2 AND deleted_at IS NULL AND record_id IN (SELECT value FROM json_each(?3))"
            ).bind(workspace).bind(source).bind(json!(ids).to_string()).fetch_all(pool).await.map_err(storage)?,
            Db::Postgres(pool) => sqlx::query_as(
                "SELECT record_id, amount::text, occurred_at::text, account_id::bigint, record_type, record_subtype, currency,
                    (SELECT COALESCE(json_agg(json_build_array(c.account_id,c.amount,c.currency) ORDER BY c.ordinal)::text,'[]')
                     FROM cash_transaction_components c WHERE c.workspace_id=t.workspace_id AND c.cash_transaction_id=t.id)
                 FROM cash_transactions t WHERE workspace_id=$1 AND source_type=$2 AND deleted_at IS NULL AND record_id = ANY($3)"
            ).bind(workspace).bind(source).bind(ids).fetch_all(pool).await.map_err(storage)?,
        };
        for (id, amount, time, account, kind, subtype, currency, parts) in existing {
            let candidate = &plan[first[&id]];
            let row = entry.row(&entry.data.scan.lines[candidate.index]).1;
            let same = amount
                .as_deref()
                .map(Money::from_stored_text)
                .transpose()?
                .map(|v| v.decimal())
                == Some(Money::parse(&row.amount)?.decimal())
                && time
                    .as_deref()
                    .map(LedgerTime::parse_stored_text)
                    .transpose()?
                    == Some(LedgerTime::parse_stored_text(&candidate.occurred_at_utc)?)
                && account == candidate.assigned.account()
                && kind.as_deref() == Some(row.record_type.as_str())
                && subtype.as_deref() == Some(row.record_subtype.as_str())
                && currency.as_deref() == Some("CNY")
                && candidate.assigned.matches_components(&parts)?;
            excluded.entry(id).or_insert(if same {
                Outcome::Existing
            } else {
                Outcome::ExistingConflict
            });
        }
    }
    if !excluded.is_empty() {
        for (index, line) in entry.data.scan.lines.iter().enumerate() {
            if let Some(result) = excluded.get(&identity(entry, line)) {
                outcomes[index] = *result;
            }
        }
        plan.retain(|row| !excluded.contains_key(&row.identity));
    }
    Ok(Arc::new(Plan {
        rows: plan,
        outcomes,
    }))
}

pub async fn processing(
    state: &AppState,
    workspace: &str,
    user_id: &str,
    batch_id: &str,
    after: usize,
    limit: usize,
) -> FtResult<Value> {
    let batch = fetch_batch(state, workspace, user_id, batch_id).await?;
    let (_, entry) = staged(state, &batch)?;
    entry.check_preview()?;
    let total = entry.plan.outcomes.len();
    let end = after.saturating_add(limit.clamp(1, 500)).min(total);
    let mut items = Vec::new();
    for index in after..end {
        let line = &entry.data.scan.lines[index];
        let (source, row) = entry.row(line);
        let (state, issue) = entry.plan.outcomes[index].describe();
        let assigned = allocation(&entry, line)?;
        let mut item = json!({"index":index, "file":line.file+1, "line":row.line, "source_type":source,
            "occurred_at":row.occurred_at, "amount":row.amount, "counterparty":row.counterparty, "state":state, "issue":issue});
        add_accounts(&mut item, &assigned);
        items.push(item);
    }
    Ok(
        json!({"batch_id":batch_id, "total":total, "items":items, "next":(end<total).then_some(end)}),
    )
}

/// 发布预览时更换 ID。只有同一份暂存文件仍然有效时才能发布。
pub async fn preview(
    state: &AppState,
    workspace: &str,
    user_id: &str,
    batch_id: &str,
    input: ImportPreview,
    limit: usize,
) -> FtResult<ft_contracts::ImportPage> {
    let batch = batch_for_write(state, workspace, user_id, batch_id).await?;
    match batch["status"].as_str() {
        Some("expired") => return Err(FtError::new(410, "import_batch_expired")),
        Some("committed") => return Err(FtError::conflict("import_batch_already_committed")),
        Some("uploaded") if !input.reselect => {}
        Some("reviewed")
            if input.reselect && (input.account_id.is_some() || !input.mappings.is_empty()) => {}
        _ => return Err(FtError::conflict("plan_changed")),
    }
    let (key, mut entry) = staged(state, &batch)?;
    let seq = crate::ledger::version(state, workspace).await?.ledger_seq;
    entry.accounts = resolve(state, workspace, batch_id, &entry, input).await?;
    entry.plan = build_plan(state, workspace, &entry).await?;
    if crate::ledger::version(state, workspace).await?.ledger_seq != seq {
        return Err(FtError::conflict("ledger_version_mismatch"));
    }
    let account = entry.single();
    let id = uuid::Uuid::new_v4().to_string();
    let page = page(&entry, &id, 0, limit)?;
    let frozen = staged_key(&id);
    state.staging.put(&frozen, entry);
    let updated = match &state.db {
        Db::Sqlite(pool) => sqlx::query(
            "UPDATE cash_import_batches SET id = ?1, preview_account_id = ?2, preview_ledger_seq = ?3, status = 'reviewed', staged_key = ?8
             WHERE id = ?4 AND workspace_id = ?5 AND user_id = ?6 AND staged_key = ?7 AND status IN ('uploaded','reviewed')"
        ).bind(&id).bind(account).bind(seq).bind(batch_id).bind(workspace).bind(user_id).bind(key).bind(&frozen)
            .execute(pool).await.map(|r| r.rows_affected()),
        Db::Postgres(pool) => sqlx::query(
            "UPDATE cash_import_batches SET id = $1, preview_account_id = $2, preview_ledger_seq = $3, status = 'reviewed', staged_key = $8
             WHERE id = $4 AND workspace_id = $5 AND user_id = $6 AND staged_key = $7 AND status IN ('uploaded','reviewed')"
        ).bind(&id).bind(account).bind(seq).bind(batch_id).bind(workspace).bind(user_id).bind(key).bind(&frozen)
            .execute(pool).await.map(|r| r.rows_affected()),
    };
    if !matches!(updated, Ok(1)) {
        state
            .staging
            .inner
            .lock()
            .expect("staging mutex")
            .remove(&frozen);
        updated.map_err(storage)?;
        return Err(FtError::conflict("plan_changed"));
    }
    state
        .staging
        .inner
        .lock()
        .expect("staging mutex")
        .remove(key);
    Ok(page)
}

pub async fn review(
    state: &AppState,
    workspace: &str,
    user_id: &str,
    batch_id: &str,
    after_index: usize,
    limit: usize,
) -> FtResult<ImportPage> {
    let batch = fetch_batch(state, workspace, user_id, batch_id).await?;
    let (_, entry) = staged(state, &batch)?;
    page(&entry, batch_id, after_index, limit)
}

fn add_accounts(item: &mut Value, assigned: &Allocation) {
    if let [part] = assigned.parts.as_slice() {
        item["source_ref"] = json!(source_ref(part.group));
        item["account_id"] = json!(part.account);
    } else {
        item["components"] = Value::Array(assigned.parts.iter().map(|part| json!({
                "source_ref":source_ref(part.group),"account_id":part.account,"amount":part.amount.map(|m|m.canonical_text())
            })).collect());
    }
}

fn page(entry: &Entry, batch_id: &str, after_index: usize, limit: usize) -> FtResult<ImportPage> {
    entry.check_preview()?;
    let lines = &entry.plan.rows;
    let end = after_index
        .saturating_add(limit.clamp(1, 500))
        .min(lines.len());
    let mut items = Vec::new();
    for (index, planned) in lines.iter().enumerate().take(end).skip(after_index) {
        let line = &entry.data.scan.lines[planned.index];
        let (source, row) = entry.row(line);
        let assigned = &planned.assigned;
        let mut item = json!({
            "index":index, "line":row.line, "source_type":source, "identity":planned.identity,
            "occurred_at":row.occurred_at,"amount":row.amount,"counterparty":row.counterparty,"note":row.note,
            "state":assigned.state(),
        });
        add_accounts(&mut item, assigned);
        if assigned.draft {
            item["issue"] = json!("import_composite_payment_unresolved");
        }
        items.push(item);
    }
    let mappings = if entry.single().is_none() {
        entry
            .accounts
            .iter()
            .enumerate()
            .map(|(i, id)| (source_ref(i), *id))
            .collect()
    } else {
        BTreeMap::new()
    };
    Ok(ImportPage {
        batch_id: batch_id.into(),
        account_id: entry.single(),
        mappings,
        total: lines.len(),
        items,
        next: (end < lines.len()).then_some(end),
    })
}

fn confirm_digest(batch_id: &str, entry: &Entry, ledger_seq: i64) -> String {
    use sha2::Digest;
    let mut hasher = sha2::Sha256::new();
    hasher.update(batch_id.as_bytes());
    hasher.update(ledger_seq.to_be_bytes());
    for id in &entry.accounts {
        hasher.update(id.to_be_bytes());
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
    let (key, entry) = staged(state, &batch)?;
    entry.check_preview()?;
    let baseline = batch["preview_ledger_seq"]
        .as_i64()
        .ok_or_else(|| FtError::conflict("plan_changed"))?;
    let digest = confirm_digest(batch_id, &entry, baseline);
    // `context_digest` 必须是 64 位摘要（DDL CHECK）；批次本身放 `plan_id`。
    let context_digest = {
        use sha2::Digest;
        let mut hasher = sha2::Sha256::new();
        hasher.update(batch_id.as_bytes());
        format!("{:x}", hasher.finalize())
    };

    let replay = || {
        crate::cash::replay_by_context(
            state,
            workspace,
            user_id,
            "import_batch",
            idempotency_key,
            &digest,
        )
    };
    if let Some(existing) = replay().await? {
        return Ok(existing);
    }

    if batch["status"] == "committed" {
        return Err(FtError::conflict("import_batch_already_committed"));
    }
    let receipt_id = uuid::Uuid::new_v4().to_string();
    let now = LedgerTime::now();
    let (inserted, drafts, ledger_seq) = match &state.db {
        Db::Sqlite(pool) => {
            let mut tx = pool.begin().await.map_err(storage)?;
            let seq: Option<i64> = sqlx::query_scalar("UPDATE workspaces SET ledger_seq = ledger_seq + 1 WHERE id = ?1 AND ledger_seq = ?2 RETURNING ledger_seq")
                .bind(workspace).bind(baseline)
                .fetch_optional(&mut *tx).await.map_err(storage)?;
            let Some(seq) = seq else {
                // 等待工作区写锁时，同键请求可能已经提交。
                tx.rollback().await.map_err(storage)?;
                return replay()
                    .await?
                    .ok_or_else(|| FtError::conflict("ledger_version_mismatch"));
            };
            for id in entry.accounts.iter().copied().collect::<BTreeSet<_>>() {
                let eligible = sqlx::query("SELECT id FROM accounts WHERE workspace_id=?1 AND id=?2 AND active=1 AND type IN ('cash','loan','lend')")
                    .bind(workspace).bind(id).fetch_optional(&mut *tx).await.map_err(storage)?;
                if eligible.is_none() {
                    return Err(FtError::conflict("plan_changed"));
                }
            }
            let claimed = sqlx::query("UPDATE cash_import_batches SET status = 'committed' WHERE id = ?1 AND workspace_id = ?2 AND staged_key = ?3 AND status = 'reviewed'")
                .bind(batch_id).bind(workspace).bind(key).execute(&mut *tx).await.map_err(storage)?;
            if claimed.rows_affected() != 1 {
                return Err(FtError::conflict("plan_changed"));
            }
            let mut inserted = 0i64;
            let mut touched: Vec<i64> = Vec::new();
            let mut drafts = 0i64;
            let mut used = BTreeSet::new();
            for planned in entry.plan.rows.iter() {
                let (source_type, row) = entry.row(&entry.data.scan.lines[planned.index]);
                let assigned = &planned.assigned;
                let account_id = assigned.account();
                let money = ft_core::money::Money::parse(&row.amount)?;
                // 类型由解析期按来源判据给出（含 transfer/withdrawal/repayment 等），不再按符号二分类。
                let record_type = row.record_type.as_str();
                let record_subtype = row.record_subtype.as_str();
                let amount = money.stored_text(state.db.dialect());
                let transaction_id: i64 = sqlx::query_scalar("INSERT INTO cash_transactions (workspace_id, account_id, source_type, record_id, occurred_at, amount, currency, counterparty, note, created_at, record_type, record_subtype, cash_granularity, state, row_revision, record_origin) VALUES (?1, ?2, ?3, ?4, ?5, ?6, 'CNY', ?7, ?8, ?9, ?10, ?11, ?12, ?13, 1, 'import') RETURNING id")
                    .bind(workspace).bind(account_id).bind(source_type).bind(&planned.identity)
                    .bind(&planned.occurred_at_utc).bind(&amount).bind(&row.counterparty).bind(&row.note)
                    .bind(now.sqlite_text()).bind(record_type).bind(record_subtype).bind(assigned.granularity()).bind(assigned.state()).fetch_one(&mut *tx).await.map_err(storage)?;
                write_entry_sqlite(&mut tx, workspace, transaction_id, row, assigned, &entry)
                    .await?;
                for part in &assigned.parts {
                    used.insert(part.group);
                }
                if assigned.draft {
                    drafts += 1;
                } else {
                    touched.push(transaction_id);
                }
                inserted += 1;
            }
            for index in used {
                let group = &entry.data.scan.groups[index];
                if group.reusable {
                    upsert_mapping_sqlite(
                        &mut tx,
                        workspace,
                        group,
                        entry.accounts[index],
                        user_id,
                        now,
                    )
                    .await?;
                }
            }
            let summary = json!({ "batch_id": batch_id, "inserted": inserted, "drafts": drafts, "entries": inserted, "ledger_seq": seq }).to_string();
            sqlx::query("INSERT INTO cash_mutation_receipts (id, workspace_id, user_id, idempotency_key, request_digest, operation_kind, context_kind, context_digest, result_summary, created_at, plan_id) VALUES (?1, ?2, ?3, ?4, ?5, 'import_confirm', 'import_batch', ?6, ?7, ?8, ?9)")
                .bind(&receipt_id).bind(workspace).bind(user_id).bind(idempotency_key).bind(&digest).bind(&context_digest).bind(summary).bind(now.sqlite_text()).bind(batch_id)
                .execute(&mut *tx).await.map_err(receipt_error)?;
            tx.commit().await.map_err(storage)?;
            crate::relation::match_transactions(state, workspace, &touched).await?;
            (inserted, drafts, seq)
        }
        Db::Postgres(pool) => {
            let mut tx = pool.begin().await.map_err(storage)?;
            let seq: Option<i64> = sqlx::query_scalar("UPDATE workspaces SET ledger_seq = ledger_seq + 1 WHERE id = $1 AND ledger_seq = $2 RETURNING ledger_seq")
                .bind(workspace).bind(baseline)
                .fetch_optional(&mut *tx).await.map_err(storage)?;
            let Some(seq) = seq else {
                // 等待工作区写锁时，同键请求可能已经提交。
                tx.rollback().await.map_err(storage)?;
                return replay()
                    .await?
                    .ok_or_else(|| FtError::conflict("ledger_version_mismatch"));
            };
            for id in entry.accounts.iter().copied().collect::<BTreeSet<_>>() {
                let eligible = sqlx::query("SELECT id FROM accounts WHERE workspace_id=$1 AND id=$2 AND active=true AND type IN ('cash','loan','lend') FOR SHARE")
                    .bind(workspace).bind(id).fetch_optional(&mut *tx).await.map_err(storage)?;
                if eligible.is_none() {
                    return Err(FtError::conflict("plan_changed"));
                }
            }
            let claimed = sqlx::query("UPDATE cash_import_batches SET status = 'committed' WHERE id = $1 AND workspace_id = $2 AND staged_key = $3 AND status = 'reviewed'")
                .bind(batch_id).bind(workspace).bind(key).execute(&mut *tx).await.map_err(storage)?;
            if claimed.rows_affected() != 1 {
                return Err(FtError::conflict("plan_changed"));
            }
            let mut inserted = 0i64;
            let mut touched: Vec<i64> = Vec::new();
            let mut drafts = 0i64;
            let mut used = BTreeSet::new();
            for planned in entry.plan.rows.iter() {
                let (source_type, row) = entry.row(&entry.data.scan.lines[planned.index]);
                let assigned = &planned.assigned;
                let account_id = assigned.account();
                let money = ft_core::money::Money::parse(&row.amount)?;
                let record_type = row.record_type.as_str();
                let record_subtype = row.record_subtype.as_str();
                let amount = money.stored_text(state.db.dialect());
                let transaction_id: i64 = sqlx::query_scalar("INSERT INTO cash_transactions (workspace_id, account_id, source_type, record_id, occurred_at, amount, currency, counterparty, note, created_at, record_type, record_subtype, cash_granularity, state, row_revision, record_origin) VALUES ($1, $2, $3, $4, $5::timestamptz, $6::numeric, 'CNY', $7, $8, $9::timestamptz, $10, $11, $12, $13, 1, 'import') RETURNING id::bigint")
                    .bind(workspace).bind(account_id).bind(source_type).bind(&planned.identity)
                    .bind(&planned.occurred_at_utc).bind(&amount).bind(&row.counterparty).bind(&row.note)
                    .bind(now.sqlite_text()).bind(record_type).bind(record_subtype).bind(assigned.granularity()).bind(assigned.state()).fetch_one(&mut *tx).await.map_err(storage)?;
                write_entry_postgres(&mut tx, workspace, transaction_id, row, assigned, &entry)
                    .await?;
                for part in &assigned.parts {
                    used.insert(part.group);
                }
                if assigned.draft {
                    drafts += 1;
                } else {
                    touched.push(transaction_id);
                }
                inserted += 1;
            }
            for index in used {
                let group = &entry.data.scan.groups[index];
                if group.reusable {
                    upsert_mapping_postgres(
                        &mut tx,
                        workspace,
                        group,
                        entry.accounts[index],
                        user_id,
                        now,
                    )
                    .await?;
                }
            }
            let summary = json!({ "batch_id": batch_id, "inserted": inserted, "drafts": drafts, "entries": inserted, "ledger_seq": seq }).to_string();
            sqlx::query("INSERT INTO cash_mutation_receipts (id, workspace_id, user_id, idempotency_key, request_digest, operation_kind, context_kind, context_digest, result_summary, created_at, plan_id) VALUES ($1, $2, $3, $4, $5, 'import_confirm', 'import_batch', $6, $7::json, $8::timestamptz, $9)")
                .bind(&receipt_id).bind(workspace).bind(user_id).bind(idempotency_key).bind(&digest).bind(&context_digest).bind(summary).bind(now.sqlite_text()).bind(batch_id)
                .execute(&mut *tx).await.map_err(receipt_error)?;
            tx.commit().await.map_err(storage)?;
            crate::relation::match_transactions(state, workspace, &touched).await?;
            (inserted, drafts, seq)
        }
    };

    Ok(json!({
        "receipt_id": receipt_id,
        "batch_id": batch_id,
        "inserted": inserted,
        "drafts": drafts,
        "ledger_seq": ledger_seq,
    }))
}

/// 一条已入账的现金记录同时写成分录、组成项与成员：这是「分录即事实」的最小完整形态。
async fn write_entry_sqlite(
    tx: &mut sqlx::Transaction<'_, sqlx::Sqlite>,
    workspace: &str,
    transaction_id: i64,
    row: &ft_import::ParsedRow,
    assigned: &Allocation,
    entry: &Entry,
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
    for (ordinal, part) in assigned.parts.iter().enumerate() {
        let group = &entry.data.scan.groups[part.group];
        sqlx::query("INSERT INTO cash_transaction_components (workspace_id, cash_transaction_id, account_id, amount, currency, ordinal, label, source_key, metadata_json) VALUES (?1, ?2, ?3, ?4, 'CNY', ?5, ?6, ?7, '{}')")
            .bind(workspace).bind(transaction_id).bind(part.account)
            .bind(part.amount.map(|m| m.canonical_text())).bind(ordinal as i32)
            .bind(&group.name).bind(&group.key)
            .execute(&mut **tx).await.map_err(storage)?;
    }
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
    assigned: &Allocation,
    entry: &Entry,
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
    for (ordinal, part) in assigned.parts.iter().enumerate() {
        let group = &entry.data.scan.groups[part.group];
        sqlx::query("INSERT INTO cash_transaction_components (workspace_id, cash_transaction_id, account_id, amount, currency, ordinal, label, source_key, metadata_json) VALUES ($1, $2, $3, $4, 'CNY', $5, $6, $7, '{}')")
            .bind(workspace).bind(transaction_id).bind(part.account)
            .bind(part.amount.map(|m| m.canonical_text())).bind(ordinal as i32)
            .bind(&group.name).bind(&group.key)
            .execute(&mut **tx).await.map_err(storage)?;
    }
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
    group: &Group,
    account_id: i64,
    user_id: &str,
    now: LedgerTime,
) -> FtResult<()> {
    sqlx::query("INSERT INTO statement_account_mappings (workspace_id, source_type, identity_kind, source_account_key, account_id, confirmed_by, revision, created_at, updated_at) VALUES (?1, ?2, 'funding_group_v1', ?6, ?3, ?4, 1, ?5, ?5) ON CONFLICT (workspace_id, source_type, identity_kind, source_account_key) DO UPDATE SET account_id = excluded.account_id, confirmed_by = excluded.confirmed_by, revision = statement_account_mappings.revision + 1, updated_at = excluded.updated_at WHERE statement_account_mappings.account_id <> excluded.account_id")
        .bind(workspace)
        .bind(group.source.as_str())
        .bind(account_id)
        .bind(user_id)
        .bind(now.sqlite_text())
        .bind(&group.key)
        .execute(&mut **tx)
        .await
        .map_err(storage)?;
    Ok(())
}

async fn upsert_mapping_postgres(
    tx: &mut sqlx::Transaction<'_, sqlx::Postgres>,
    workspace: &str,
    group: &Group,
    account_id: i64,
    user_id: &str,
    now: LedgerTime,
) -> FtResult<()> {
    sqlx::query("INSERT INTO statement_account_mappings (workspace_id, source_type, identity_kind, source_account_key, account_id, confirmed_by, revision, created_at, updated_at) VALUES ($1, $2, 'funding_group_v1', $6, $3, $4, 1, $5::timestamptz, $5::timestamptz) ON CONFLICT (workspace_id, source_type, identity_kind, source_account_key) DO UPDATE SET account_id = excluded.account_id, confirmed_by = excluded.confirmed_by, revision = statement_account_mappings.revision + 1, updated_at = excluded.updated_at WHERE statement_account_mappings.account_id <> excluded.account_id")
        .bind(workspace)
        .bind(group.source.as_str())
        .bind(account_id)
        .bind(user_id)
        .bind(now.sqlite_text())
        .bind(&group.key)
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

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn compare_components_by_currency_and_decimal() {
        let assigned = Allocation {
            parts: vec![Component {
                group: 0,
                account: 1,
                amount: Some(Money::parse("-30").unwrap()),
            }],
            draft: false,
        };
        assert!(assigned
            .matches_components(r#"[[1,"-30.00","CNY"]]"#)
            .unwrap());
        assert!(!assigned.matches_components(r#"[[1,"-30","USD"]]"#).unwrap());
        assert!(!assigned.matches_components(r#"[[1,null,"CNY"]]"#).unwrap());
    }
}
