//! 导入批次：批次行落库、解析结果按配置暂存（D11 语义：默认 1800s，上限 1800s）。

use std::collections::HashMap;
use std::sync::Arc;
use std::time::Instant;

use ft_core::error::{FtError, FtResult};
use ft_core::time::LedgerTime;
use ft_store::Db;
use serde_json::{json, Value};

use crate::state::AppState;
use crate::workspace_access::{WorkspaceAccess, WorkspaceTx};

use ft_contracts::{ImportPage, ImportPreparation, ImportPreview, ImportSource};
use ft_core::cash::Amount;
use ft_core::money::Money;
use ft_import::funding::{Group, Line, Scan};
use std::collections::{BTreeMap, BTreeSet};

mod allocation;
mod bank;
pub(crate) mod confirmation;
pub(crate) mod context;
pub(crate) mod diagnostic;
mod edits;
pub(crate) mod files;
pub(crate) mod jobs;
pub(crate) mod online;
pub(crate) mod pages;
mod pairing;
pub(crate) mod parse;
pub(crate) mod results;
mod staging;
mod updates;

struct Prepared {
    _staging_read: Option<tokio::sync::OwnedSemaphorePermit>,
    files: Vec<Arc<files::File>>,
    selections: HashMap<String, Option<i64>>,
    scan: Scan,
}

#[derive(Clone)]
struct Entry {
    data: Arc<Prepared>,
    plan: Arc<Plan>,
    accounts: Vec<Option<i64>>,
    online: Option<Arc<pages::Index>>,
    expires_at: Instant,
    expires_micros: i64,
}

impl Entry {
    fn row(&self, line: &Line) -> (&'static str, &ft_import::ParsedRow) {
        let file = &self.data.files[line.file].document;
        (
            file.source_type
                .expect("validated by funding scan")
                .as_str(),
            &file.rows[line.row],
        )
    }

    fn source_line(&self, line: &Line) -> usize {
        let document = &self.data.files[line.file].document;
        document.rows[line.row].source_line(document.position)
    }

    fn source_position(&self, line: &Line) -> Option<(&'static str, usize)> {
        let kind = match self.data.files[line.file].document.position? {
            ft_import::SourcePosition::CsvRecord(_) => "csv_record",
            ft_import::SourcePosition::WorksheetRow(_) => "worksheet_row",
        };
        Some((kind, self.source_line(line)))
    }

    fn single(&self) -> Option<i64> {
        match self.accounts.as_slice() {
            [id] => *id,
            _ => None,
        }
    }

    fn mappings(&self) -> BTreeMap<String, i64> {
        if self.single().is_some() {
            return BTreeMap::new();
        }
        self.accounts
            .iter()
            .enumerate()
            .filter_map(|(i, id)| id.map(|id| (source_ref(i), id)))
            .collect()
    }

    fn check_preview(&self) -> FtResult<()> {
        if self.online.is_some()
            || self.plan.outcomes.is_empty()
            || self.plan.outcomes.len() != self.data.scan.lines.len()
            || self.accounts.len() != self.data.scan.groups.len()
        {
            return Err(FtError::conflict("plan_changed"));
        }
        Ok(())
    }
}

pub use staging::Staging;
pub(crate) use staging::R2;

fn staged_key(batch_id: &str) -> String {
    format!("cash-import/parsed/{batch_id}/{}", uuid::Uuid::new_v4())
}

pub async fn create_batch(state: &AppState, workspace: &str, user_id: &str) -> FtResult<Value> {
    let id = uuid::Uuid::new_v4().to_string();
    let now = LedgerTime::now();
    let expires =
        LedgerTime::from_micros(now.micros() + state.config.staging_ttl_seconds * 1_000_000)?;
    match &state.db {
        Db::Sqlite(pool) => {
            sqlx::query("INSERT INTO cash_import_batches (id, session_id, workspace_id, user_id, row_count, status, created_at, expires_at) VALUES (?1, ?1, ?2, ?3, 0, 'created', ?4, ?5)")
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
            sqlx::query("INSERT INTO cash_import_batches (id, session_id, workspace_id, user_id, row_count, status, created_at, expires_at) VALUES ($1, $1, $2, $3, 0, 'created', $4::timestamptz, $5::timestamptz)")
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

async fn batch_for_write(
    state: &AppState,
    workspace: &str,
    user_id: &str,
    batch_id: &str,
) -> FtResult<Value> {
    batch_metadata(state, workspace, user_id, batch_id)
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
    let mut batch = batch_metadata(state, workspace, user_id, batch_id).await?;
    let rows = if batch["status"] == "expired" {
        None
    } else {
        state
            .staging
            .row_count(batch["staged_key"].as_str())
            .await?
    };
    if let Some(fields) = batch.as_object_mut() {
        fields.remove("session_id");
        fields.remove("staged_key");
    }
    batch["staged_rows"] = json!(rows);
    Ok(batch)
}

async fn batch_metadata(
    state: &AppState,
    workspace: &str,
    user_id: &str,
    batch_id: &str,
) -> FtResult<Value> {
    const SQL: &str = "SELECT id, session_id, source_type, row_count, status, staged_key, preview_account_id, preview_ledger_seq, expires_at FROM cash_import_batches WHERE id = ?1 AND workspace_id = ?2 AND user_id = ?3";
    const SQL_PG: &str = "SELECT id, session_id, source_type, row_count, status, staged_key, preview_account_id, preview_ledger_seq, expires_at::text AS expires_at FROM cash_import_batches WHERE id = $1 AND workspace_id = $2 AND user_id = $3";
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
    found.ok_or_else(|| FtError::not_found("import_batch_not_found"))
}

fn decode_batch<R>(row: R) -> FtResult<Value>
where
    R: sqlx::Row,
    for<'a> String: sqlx::Decode<'a, R::Database> + sqlx::Type<R::Database>,
    for<'a> Option<String>: sqlx::Decode<'a, R::Database> + sqlx::Type<R::Database>,
    for<'a> Option<i64>: sqlx::Decode<'a, R::Database> + sqlx::Type<R::Database>,
    for<'a> i64: sqlx::Decode<'a, R::Database> + sqlx::Type<R::Database>,
    for<'a> i32: sqlx::Decode<'a, R::Database> + sqlx::Type<R::Database>,
    for<'a> &'a str: sqlx::ColumnIndex<R>,
{
    let id = ft_store::rows::get_str(&row, "id")?;
    let session = ft_store::rows::get_str(&row, "session_id")?;
    let source_type = ft_store::rows::get_opt_str(&row, "source_type")?;
    let row_count = ft_store::rows::get_i64(&row, "row_count")?;
    let status = ft_store::rows::get_str(&row, "status")?;
    let staged_key = ft_store::rows::get_opt_str(&row, "staged_key")?;
    let expires_at = ft_store::rows::get_str(&row, "expires_at")?;
    let account_id: Option<i64> = row.try_get("preview_account_id").map_err(storage)?;
    let ledger_seq: Option<i64> = row.try_get("preview_ledger_seq").map_err(storage)?;
    let expired = LedgerTime::parse_stored_text(&expires_at)? <= LedgerTime::now();
    Ok(json!({
        "batch_id": id,
        "session_id": session,
        "account_id": account_id,
        "preview_ledger_seq": ledger_seq,
        "status": if expired { "expired".to_string() } else { status },
        "source_type": source_type,
        "row_count": row_count,
        "staged_key": staged_key,
        "expires_at": expires_at,
    }))
}

/// 显示当前批次已选账户。只有渠道、没有来源账户身份时不能据此推断账户。
pub async fn mapping(
    state: &AppState,
    workspace: &str,
    user_id: &str,
    batch_id: &str,
    summary_only: bool,
) -> FtResult<Value> {
    let batch = batch_metadata(state, workspace, user_id, batch_id).await?;
    let (_, entry) = staged(state, &batch).await?;
    let lines = &entry.data.scan.lines;
    let pending_category = lines
        .iter()
        .filter(|line| {
            let row = entry.row(line).1;
            row.issue.is_none() && row.category.trim().is_empty()
        })
        .count();
    let pending_rows = entry
        .plan
        .rows
        .iter()
        .filter(|row| {
            row.assigned.parts.is_empty() || row.assigned.parts.iter().any(|p| p.account.is_none())
        })
        .count();
    let mut result = json!({
        "batch_id": batch_id,
        "source_type": batch["source_type"],
        "row_count": lines.len(),
        "account_id": entry.single(),
        "mappings": entry.mappings(),
        "preview_input_id": entry.plan.preview_input_id,
        "pending": { "rows": pending_rows, "category": pending_category },
    });
    if summary_only {
        return Ok(result);
    }
    let mut items = Vec::with_capacity(lines.len());
    for (index, (line, identity)) in entry.identified().enumerate() {
        let (source, row) = entry.row(line);
        let account = if row.issue.is_some() || entry.accounts.is_empty() {
            None
        } else {
            allocation(&entry, line)?.account()
        };
        items.push(json!({
            "index": index,
            "identity": identity,
            "account_id": account,
            "category": (!row.category.trim().is_empty()).then_some(&row.category),
            "counterparty": ft_import::tabular::cli_counterparty(source, &row.counterparty, &row.original)?,
            "amount": row.amount,
            "occurred_at": row.occurred_at,
        }));
    }
    result["items"] = Value::Array(items);
    Ok(result)
}

fn source_ref(index: usize) -> String {
    format!("s{}", index + 1)
}

async fn staged<'a>(state: &AppState, batch: &'a Value) -> FtResult<(&'a str, Entry)> {
    if batch["status"] == "expired" {
        return Err(FtError::new(410, "import_batch_expired"));
    }
    let key = batch["staged_key"]
        .as_str()
        .ok_or_else(|| FtError::conflict("import_batch_not_uploaded"))?;
    let entry = state.staging.get(key).await?;
    if entry.online.is_some() {
        return Err(FtError::conflict("plan_changed"));
    }
    Ok((key, entry))
}

async fn sources(state: &AppState, workspace: &str, entry: &Entry) -> FtResult<Vec<ImportSource>> {
    let mut tx = match &state.db {
        Db::Sqlite(db) => WorkspaceTx::Sqlite(db.begin().await.map_err(storage)?),
        Db::Postgres(db) => WorkspaceTx::Postgres(db.begin().await.map_err(storage)?),
    };
    let mut result = Vec::new();
    for (index, group) in entry.data.scan.groups.iter().enumerate() {
        result.push(ImportSource {
            r#ref: source_ref(index),
            name: group.name.clone(),
            count: group.count,
            suggested_account_id: context::suggestion(&mut tx, workspace, group)
                .await?
                .map(|s| s.id),
        });
    }
    tx.commit().await?;
    Ok(result)
}

pub async fn preparation(
    state: &AppState,
    workspace: &str,
    user_id: &str,
    batch_id: &str,
) -> FtResult<ImportPreparation> {
    let batch = batch_metadata(state, workspace, user_id, batch_id).await?;
    let (_, entry) = staged(state, &batch).await?;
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
    entry: &Entry,
    input: ImportPreview,
) -> FtResult<Vec<Option<i64>>> {
    if entry.data.scan.lines.is_empty() {
        return Err(FtError::new(422, "import_no_rows"));
    }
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
    let mut accounts = if input.reselect {
        entry.check_preview()?;
        entry.accounts.clone()
    } else {
        sources(state, workspace, entry)
            .await?
            .into_iter()
            .map(|source| source.suggested_account_id)
            .collect()
    };
    for (index, account) in accounts.iter_mut().enumerate() {
        if let Some(id) = choices.remove(&source_ref(index)) {
            *account = Some(id);
        }
    }
    if !choices.is_empty() {
        return Err(FtError::bad_request("import_mapping_unknown"));
    }
    // 发布预览时统一校验所有已选账户及其币种，未选组保留原位置。
    Ok(accounts)
}

#[derive(serde::Serialize, serde::Deserialize)]
struct Component {
    group: Option<usize>,
    account: Option<i64>,
    #[serde(
        serialize_with = "staging::amount",
        deserialize_with = "staging::read_amount"
    )]
    amount: Option<Money>,
}

impl Component {
    fn source<'a>(&self, entry: &'a Entry) -> Option<&'a Group> {
        self.group.map(|i| &entry.data.scan.groups[i])
    }

    fn source_fields<'a>(&self, entry: &'a Entry) -> (&'a str, &'a str) {
        self.source(entry)
            .map_or(("", ""), |group| (&group.name, &group.key))
    }
}

#[derive(serde::Serialize, serde::Deserialize)]
struct Allocation {
    parts: Vec<Component>,
    draft: bool,
    amount_mismatch: bool,
}

impl Allocation {
    fn matches_components(&self, encoded: &str, required: &str) -> FtResult<bool> {
        type StoredPart = (Option<i64>, Option<String>, Option<String>);
        let parts: Vec<StoredPart> = serde_json::from_str(encoded)
            .map_err(|_| FtError::internal("storage_decode_failed"))?;
        if parts.len() != self.parts.len() {
            return Ok(false);
        }
        for ((account, amount, currency), part) in parts.into_iter().zip(&self.parts) {
            let value = amount.as_deref().map(Money::from_stored_text).transpose()?;
            if account != part.account
                || currency.as_deref() != Some(required)
                || value.map(|m| m.decimal()) != part.amount.map(|m| m.decimal())
            {
                return Ok(false);
            }
        }
        Ok(true)
    }

    fn account(&self) -> Option<i64> {
        match self.parts.as_slice() {
            [one] => one.account,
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
        if self.parts.len() <= 1 {
            "atomic"
        } else {
            "aggregate"
        }
    }
}

fn classification(row: &ft_import::ParsedRow) -> (Option<&str>, Option<&str>) {
    if row.record_type.is_empty() {
        (None, None)
    } else {
        (Some(&row.record_type), Some(&row.record_subtype))
    }
}

fn allocation(entry: &Entry, line: &Line) -> FtResult<Allocation> {
    let (source, row) = entry.row(line);
    let parent = Money::parse(&row.amount)?;
    let nonzero = !parent.is_zero()
        && source == "alipay"
        && ft_import::record_type::neutral_credit_repayment(&row.category, &row.direction);
    if let [one] = line.parts.as_slice() {
        let group = one
            .group
            .ok_or_else(|| FtError::internal("import_source_invalid"))?;
        return Ok(Allocation {
            parts: vec![Component {
                group: Some(group),
                account: entry.accounts[group],
                amount: Some(parent),
            }],
            draft: row.record_type.is_empty() || entry.accounts[group].is_none(),
            amount_mismatch: false,
        });
    }
    let mut total = Amount::default();
    let mut draft = row.record_type.is_empty() || line.parts.is_empty();
    let mut parts = Vec::new();
    for item in &line.parts {
        let account = item.group.and_then(|i| entry.accounts[i]);
        draft |= account.is_none();
        let amount = match &item.amount {
            None => {
                draft = true;
                None
            }
            Some(text) => {
                let magnitude = Money::parse(text)?.decimal().abs();
                if nonzero && magnitude.is_zero() {
                    draft = true;
                    None
                } else {
                    let signed = if parent.is_negative() {
                        -magnitude
                    } else {
                        magnitude
                    };
                    let amount = Money::from_decimal(signed)?;
                    total += &Amount::from_fact(&amount.canonical_text())?;
                    Some(amount)
                }
            }
        };
        parts.push(Component {
            group: item.group,
            account,
            amount,
        });
    }
    let amount_mismatch = !parts.is_empty()
        && parts.iter().all(|part| part.amount.is_some())
        && total != Amount::from_fact(&row.amount)?;
    Ok(Allocation {
        parts,
        draft: draft || amount_mismatch,
        amount_mismatch,
    })
}

impl Entry {
    fn version_order(&self, index: usize) -> (Option<u64>, u64, usize) {
        let file = self.data.scan.lines[index].file;
        let order = self.data.files[file].order;
        (
            order.modified_at_ms,
            order.selection_order.map(u64::from).unwrap_or(file as u64),
            file,
        )
    }

    // 各文件独立计数。预览、分页和行选择都从第一行起读取，不能用页内序号标识流水。
    fn identified(&self) -> impl Iterator<Item = (&Line, String)> {
        let mut counts = HashMap::new();
        let mut current_file = None;
        self.data.scan.lines.iter().map(move |line| {
            if current_file != Some(line.file) {
                counts.clear();
                current_file = Some(line.file);
            }
            let (source, row) = self.row(line);
            let file = &self.data.files[line.file];
            if !file
                .document
                .source_type
                .is_some_and(ft_import::SourceType::is_bank)
            {
                return (line, ft_import::identity::derive(source, row));
            }
            let numbered = ft_import::identity::valid_provider_id(&row.provider_id).is_some();
            let scope = match line.parts.first().and_then(|part| part.group) {
                Some(index) => &self.data.scan.groups[index].key,
                None if numbered => &file.digest,
                None => {
                    return (
                        line,
                        ft_import::identity::file_occurrence(source, &file.digest, row.line),
                    );
                }
            };
            let key = ft_import::identity::derive(&format!("{source}:{scope}"), row);
            if numbered {
                return (line, key);
            }
            let count = counts.entry(key.clone()).or_insert(0);
            let id = ft_import::identity::occurrence(key, *count);
            *count += 1;
            (line, id)
        })
    }
}

#[derive(Default, serde::Serialize, serde::Deserialize)]
struct Plan {
    preview_input_id: Option<String>,
    relations: pairing::Suggestions,
    rows: Vec<PlannedRow>,
    outcomes: Vec<Outcome>,
}

#[derive(Clone, Copy, serde::Serialize, serde::Deserialize)]
enum Outcome {
    Posted,
    Deferred,
    Ambiguous,
    Draft,
    Unrecognized,
    MissingType,
    MissingAccount,
    Updated,
    Later,
    Existing,
    Repeated,
    Conflict,
    ExistingConflict,
    Skipped(ft_import::RowIssue),
}

impl Outcome {
    fn describe(self) -> (&'static str, Option<&'static str>) {
        match self {
            Self::Posted => ("posted", None),
            Self::Deferred => ("draft", Some("posting_incomplete")),
            Self::Unrecognized => ("draft", Some("funding_unrecognized")),
            Self::MissingType => ("draft", Some("incomplete_record")),
            Self::MissingAccount => ("draft", Some("import_account_required")),
            Self::Ambiguous => ("draft", Some("source_identity_ambiguous")),
            Self::Draft => ("draft", Some("import_composite_payment_unresolved")),
            Self::Updated => ("updated", None),
            Self::Later => ("deferred", Some("source_update_pending")),
            Self::Existing => ("duplicate", Some("already_imported")),
            Self::Repeated => ("batch_duplicate", Some("same_batch")),
            Self::Skipped(issue) => ("skipped", Some(issue.code())),
            Self::Conflict => ("skipped", Some("batch_identity_conflict")),
            Self::ExistingConflict => ("skipped", Some("existing_identity_conflict")),
        }
    }
}

#[derive(serde::Serialize, serde::Deserialize)]
struct PlannedRow {
    update: Option<Box<updates::Update>>,
    coverage: Option<ft_import::Coverage>,
    metadata: Option<Box<serde_json::value::RawValue>>,
    manual_parts: bool,
    index: usize,
    identity: String,
    occurred_at_utc: String,
    assigned: Allocation,
}

impl PlannedRow {
    fn metadata(&self) -> FtResult<&str> {
        self.metadata
            .as_deref()
            .map(|m| m.get())
            .ok_or_else(|| FtError::internal("import_source_invalid"))
    }

    fn matches(&self, other: &Self, entry: &Entry) -> bool {
        let row = entry.row(&entry.data.scan.lines[self.index]).1;
        let next = entry.row(&entry.data.scan.lines[other.index]).1;
        let funding = |part: &Component| (part.account, part.amount.map(|m| m.decimal()));
        self.occurred_at_utc == other.occurred_at_utc
            && row.currency == next.currency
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

struct BatchRows {
    plan: Vec<PlannedRow>,
    outcomes: Vec<Outcome>,
    first: HashMap<String, usize>,
    excluded: HashMap<String, Outcome>,
    by_source: HashMap<&'static str, Vec<String>>,
}

// 原文相同只展示一次。只要缺一个时间或时间重复，就按整组的选择顺序决定。
fn preferred_version(entry: &Entry, indices: &[usize]) -> FtResult<Option<usize>> {
    let first = indices[0];
    let original = |i: usize| &entry.row(&entry.data.scan.lines[i]).1.original;
    let fields = |i| {
        serde_json::from_str::<BTreeMap<String, serde::de::IgnoredAny>>(original(i).json()?)
            .map_err(|_| FtError::internal("import_source_invalid"))
    };
    let mut baseline = None;
    let mut files = BTreeMap::new();
    for &index in indices {
        let file = entry.data.scan.lines[index].file;
        files.entry(file).or_insert(index);
        if original(index) != original(first) {
            // 同组只需解析一次基准行，缺列不能解释为清空已有值。
            let keys = match &baseline {
                Some(keys) => keys,
                None => baseline.insert(fields(first)?),
            };
            if !keys.keys().eq(fields(index)?.keys()) {
                return Ok(None);
            }
        }
    }
    if baseline.is_none() {
        return Ok(Some(first));
    }
    let times: BTreeSet<_> = files
        .values()
        .filter_map(|&i| entry.version_order(i).0)
        .collect();
    let use_time = times.len() == files.len();
    Ok(files.into_values().max_by_key(|&index| {
        let (time, selection, file) = entry.version_order(index);
        (time.filter(|_| use_time), selection, file)
    }))
}

fn select_versions(entry: &Entry) -> FtResult<BatchRows> {
    let mut plan: Vec<PlannedRow> = Vec::new();
    let mut first: HashMap<String, usize> = HashMap::new();
    let mut versions: HashMap<usize, Vec<usize>> = HashMap::new();
    let mut excluded = HashMap::new();
    let mut outcomes = Vec::with_capacity(entry.data.scan.lines.len());
    let mut by_source: HashMap<&str, Vec<String>> = HashMap::new();
    for (index, (line, identity)) in entry.identified().enumerate() {
        let (source, row) = entry.row(line);
        if let Some(issue) = row.issue {
            outcomes.push(Outcome::Skipped(issue));
            continue;
        }
        let candidate = PlannedRow {
            update: None,
            coverage: None,
            metadata: None,
            manual_parts: false,
            index,
            identity,
            occurred_at_utc: LedgerTime::local_wall_clock_to_utc(&row.occurred_at).ok_or_else(
                || {
                    FtError::new(422, "import_row_time_invalid").with_details(json!({
                        "line": entry.source_line(line), "occurred_at":row.occurred_at
                    }))
                },
            )?,
            assigned: allocation(entry, line)?,
        };
        let outcome = if line.issue == Some("funding_unrecognized") {
            Outcome::Unrecognized
        } else if candidate.assigned.parts.iter().any(|p| p.account.is_none()) {
            Outcome::MissingAccount
        } else if row.record_type.is_empty() {
            Outcome::MissingType
        } else if candidate.assigned.draft {
            Outcome::Draft
        } else {
            Outcome::Posted
        };
        outcomes.push(outcome);
        if let Some(&previous) = first.get(&candidate.identity) {
            let selected = &plan[previous];
            if !candidate.matches(selected, entry) {
                excluded.insert(candidate.identity, Outcome::Conflict);
            } else if ft_import::identity::valid_provider_id(&row.provider_id).is_some() {
                versions
                    .entry(previous)
                    .or_insert_with(|| vec![selected.index])
                    .push(index);
            } else {
                outcomes[index] = Outcome::Repeated;
            }
            continue;
        }
        first.insert(candidate.identity.clone(), plan.len());
        by_source
            .entry(source)
            .or_default()
            .push(candidate.identity.clone());
        plan.push(candidate);
    }
    for (position, indices) in versions {
        let selected = &mut plan[position];
        if excluded.contains_key(&selected.identity) {
            continue;
        }
        match preferred_version(entry, &indices)? {
            Some(index) => {
                for other in indices {
                    if other != index {
                        outcomes[other] = Outcome::Repeated;
                    }
                }
                if index != selected.index {
                    selected.index = index;
                    selected.assigned = allocation(entry, &entry.data.scan.lines[index])?;
                }
            }
            None => {
                excluded.insert(selected.identity.clone(), Outcome::Conflict);
            }
        }
    }
    Ok(BatchRows {
        plan,
        outcomes,
        first,
        excluded,
        by_source,
    })
}

// 先校验整批再分页。确认只遍历这份计划，账本变化由版本条件更新拒绝。
async fn build_plan(state: &AppState, workspace: &str, entry: &Entry) -> FtResult<Plan> {
    let input = entry.clone();
    let BatchRows {
        mut plan,
        mut outcomes,
        first,
        mut excluded,
        by_source,
    } = crate::diagnostics::blocking(move || select_versions(&input))
        .await
        .map_err(|_| FtError::internal("import_source_failed"))??;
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
            i64,
            i64,
            Option<String>,
        );
        let existing: Vec<Existing> = match &state.db {
            Db::Sqlite(pool) => sqlx::query_as(
                "WITH hits AS (
                    SELECT id,record_id FROM cash_transactions WHERE workspace_id=?1 AND source_type=?2 AND deleted_at IS NULL AND record_id IN (SELECT value FROM json_each(?3))
                    UNION ALL
                    SELECT transaction_id,'provider-v1:'||identity_key FROM cash_source_bindings
                    WHERE workspace_id=?1 AND source_type=?2 AND source_scope_kind='file_local' AND source_scope_key='import-record-v1'
                      AND strategy_version='import-record-v1' AND identity_kind='file_occurrence' AND identity_key IN (SELECT substr(value,13) FROM json_each(?3))
                 )
                 SELECT hits.record_id, amount, occurred_at, account_id, record_type, record_subtype, currency,
                    (SELECT json_group_array(json_array(account_id,amount,currency)) FROM
                     (SELECT c.account_id,c.amount,c.currency FROM cash_transaction_components c
                      WHERE c.workspace_id=t.workspace_id AND c.cash_transaction_id=t.id ORDER BY c.ordinal)),
                    t.id,t.row_revision,CASE WHEN t.state='posted' AND t.record_id=hits.record_id THEN CAST(t.source_payload AS TEXT) END
                 FROM hits JOIN cash_transactions t ON t.id=hits.id WHERE t.workspace_id=?1 AND t.source_type=?2 AND t.deleted_at IS NULL"
            ).bind(workspace).bind(source).bind(json!(ids).to_string()).fetch_all(pool).await.map_err(storage)?,
            Db::Postgres(pool) => sqlx::query_as(
                "WITH requested AS MATERIALIZED (
                    SELECT v AS record_id, substr(v,13) AS identity_key FROM unnest($3::text[]) AS ids(v)
                 ), hits AS MATERIALIZED (
                    SELECT t.id, r.record_id FROM requested r
                    JOIN cash_transactions t ON t.record_id=r.record_id
                    WHERE t.workspace_id=$1 AND t.source_type=$2 AND t.deleted_at IS NULL
                    UNION ALL
                    SELECT b.transaction_id, r.record_id FROM requested r
                    JOIN cash_source_bindings b ON b.identity_key=r.identity_key
                    WHERE b.workspace_id=$1 AND b.source_type=$2 AND b.source_scope_kind='file_local'
                      AND b.source_scope_key='import-record-v1' AND b.strategy_version='import-record-v1'
                      AND b.identity_kind='file_occurrence'
                 )
                 SELECT hits.record_id, amount::text, occurred_at::text, account_id::bigint, record_type, record_subtype, currency,
                    (SELECT COALESCE(json_agg(json_build_array(c.account_id,c.amount,c.currency) ORDER BY c.ordinal)::text,'[]')
                     FROM cash_transaction_components c WHERE c.workspace_id=t.workspace_id AND c.cash_transaction_id=t.id),
                    t.id::bigint,t.row_revision,CASE WHEN t.state='posted' AND t.record_id=hits.record_id THEN t.source_payload::text END
                 FROM hits JOIN cash_transactions t ON t.id=hits.id WHERE t.workspace_id=$1 AND t.source_type=$2 AND t.deleted_at IS NULL"
            ).bind(workspace).bind(source).bind(ids).fetch_all(pool).await.map_err(storage)?,
        };
        for (id, amount, time, account, kind, subtype, currency, parts, tid, revision, original) in
            existing
        {
            if excluded.contains_key(&id) {
                continue;
            }
            let candidate = &mut plan[first[&id]];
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
                && (kind.as_deref(), subtype.as_deref()) == classification(row)
                && currency.as_deref() == Some(row.currency.as_str())
                && candidate
                    .assigned
                    .matches_components(&parts, &row.currency)?;
            if !same {
                excluded.insert(id, Outcome::ExistingConflict);
                continue;
            }
            if let Some(previous) = original.filter(|_| {
                !candidate.assigned.draft
                    && ft_import::identity::valid_provider_id(&row.provider_id).is_some()
            }) {
                let existing = updates::StoredStatement {
                    id: tid,
                    revision,
                    original: &previous,
                };
                let outcome =
                    updates::prepare(state, workspace, existing, source, row, candidate).await?;
                if matches!(outcome, Outcome::Updated) {
                    outcomes[candidate.index] = outcome;
                    continue;
                }
                excluded.insert(id, outcome);
            } else {
                excluded.insert(id, Outcome::Existing);
            }
        }
    }
    if !excluded.is_empty() {
        for (index, (_, identity)) in entry.identified().enumerate() {
            if matches!(outcomes[index], Outcome::Skipped(_)) {
                continue;
            }
            if let Some(result) = excluded.get(&identity) {
                outcomes[index] = *result;
            }
        }
        plan.retain(|row| !excluded.contains_key(&row.identity));
    }
    // 更换版本后，分页和行编辑仍按选中行的原始顺序定位。
    plan.sort_unstable_by_key(|row| row.index);
    bank::review(state, workspace, entry, &mut plan, &mut outcomes).await?;
    // 只为最终保存的流水提取来源信息。大账单的原文解析不能阻塞异步请求。
    let data = Arc::clone(&entry.data);
    let plan = crate::diagnostics::blocking(move || {
        for planned in &mut plan {
            if planned.update.is_some() {
                continue;
            }
            let line = &data.scan.lines[planned.index];
            let document = &data.files[line.file].document;
            let provider = document
                .source_type
                .ok_or_else(|| FtError::internal("import_source_invalid"))?;
            let owner = if provider.is_bank() {
                line.parts
                    .first()
                    .and_then(|part| part.group)
                    .and_then(|i| data.scan.groups[i].identifier.as_deref())
            } else {
                document.owner.as_deref()
            };
            planned.metadata = Some(ft_import::effects::initial(
                provider,
                &document.rows[line.row],
                owner,
            )?);
        }
        Ok::<_, FtError>(plan)
    })
    .await
    .map_err(|_| FtError::internal("import_source_failed"))??;

    Ok(Plan {
        preview_input_id: None,
        relations: Default::default(),
        rows: plan,
        outcomes,
    })
}

pub async fn processing(
    state: &AppState,
    workspace: &str,
    user_id: &str,
    batch_id: &str,
    after: usize,
    limit: usize,
) -> FtResult<Value> {
    let batch = batch_metadata(state, workspace, user_id, batch_id).await?;
    let (_, entry) = staged(state, &batch).await?;
    entry.check_preview()?;
    let total = entry.plan.outcomes.len();
    let end = after.saturating_add(limit.clamp(1, 500)).min(total);
    let mut items = Vec::new();
    for index in after..end {
        let line = &entry.data.scan.lines[index];
        let (source, row) = entry.row(line);
        let (state, issue) = entry.plan.outcomes[index].describe();
        let mut item = json!({"index":index, "file":line.file+1, "line":entry.source_line(line), "source_type":source,
            "occurred_at":row.occurred_at, "amount":row.amount, "counterparty":ft_import::tabular::cli_counterparty(source, &row.counterparty, &row.original)?, "state":state, "issue":issue});
        if row.issue.is_none() {
            add_accounts(&mut item, &allocation(&entry, line)?);
        }
        items.push(item);
    }
    Ok(
        json!({"batch_id":batch_id, "total":total, "items":items, "next":(end<total).then_some(end)}),
    )
}

/// 发布预览时更换 ID。只有同一份暂存文件仍然有效时才能发布。
pub async fn preview(
    state: &AppState,
    access: &WorkspaceAccess,
    batch_id: &str,
    input: ImportPreview,
    limit: usize,
) -> FtResult<ft_contracts::ImportPage> {
    let workspace = access.workspace.as_str();
    let user_id = access.user_id.as_str();
    let batch = batch_for_write(state, workspace, user_id, batch_id).await?;
    let deciding = !input.relation_choices.is_empty();
    let mapping = input.account_id.is_some() || !input.mappings.is_empty();
    if deciding && (!input.reselect || mapping) {
        return Err(FtError::bad_request("plan_input_invalid"));
    }
    match batch["status"].as_str() {
        Some("expired") => return Err(FtError::new(410, "import_batch_expired")),
        Some("committed") => return Err(FtError::conflict("import_batch_already_committed")),
        Some("uploaded") if !input.reselect => {}
        Some("reviewed") if input.reselect && (mapping || deciding) => {}
        _ => return Err(FtError::conflict("plan_changed")),
    }
    let (key, mut entry) = staged(state, &batch).await?;
    if entry.data.files.iter().any(|file| file.issue.is_some()) {
        return Err(FtError::conflict("plan_changed"));
    }
    let seq = crate::ledger::version(state, access).await?.ledger_seq;
    let choices = if deciding {
        entry.check_preview()?;
        if batch["preview_ledger_seq"].as_i64() != Some(seq) {
            return Err(FtError::conflict("ledger_version_mismatch"));
        }
        Some((entry.plan.clone(), input.relation_choices))
    } else {
        entry.accounts = resolve(state, workspace, &entry, input).await?;
        None
    };
    let mut plan = build_plan(state, workspace, &entry).await?;
    plan.preview_input_id = Some(batch_id.to_owned());
    entry.plan = Arc::new(plan);
    pairing::prepare(
        state,
        access,
        seq,
        &mut entry,
        &BTreeMap::new(),
        choices.as_ref().map(|(plan, _)| &plan.relations),
    )
    .await?;
    if let Some((previous, choices)) = choices {
        pairing::choose(
            state,
            access,
            &mut entry,
            batch_session(&batch)?,
            &previous.relations,
            choices,
        )
        .await?;
    }
    let id = uuid::Uuid::new_v4().to_string();
    let page = page(&entry, batch_session(&batch)?, &id, 0, limit)?;
    publish_plan(state, access, batch_id, key, seq, &id, entry)
        .await
        .map_err(|mut error| {
            if error.code == "import_account_currency_required" {
                if let Some(details) = &mut error.details {
                    let field = if batch["status"] == "reviewed" {
                        "batch_id"
                    } else {
                        "preparation_id"
                    };
                    details[field] = json!(batch_id);
                }
            }
            error
        })?;
    Ok(page)
}

async fn publish_plan(
    state: &AppState,
    access: &WorkspaceAccess,
    batch_id: &str,
    key: &str,
    seq: i64,
    id: &str,
    mut entry: Entry,
) -> FtResult<()> {
    let workspace = &access.workspace;
    let user_id = &access.user_id;
    let account = entry.single();
    let mut tx = access.begin_write(state).await?;
    let names = online::check_accounts(&mut tx, workspace, &entry, true).await?;
    if entry.online.is_some() {
        entry
            .online
            .as_mut()
            .and_then(Arc::get_mut)
            .ok_or_else(|| FtError::internal("import_plan_failed"))?
            .names = names;
        edits::categories(&mut tx, workspace, &entry, false).await?;
    }
    let pending = state.staging.prepare(staged_key(id), entry).await?;
    const SQL: &str = "UPDATE cash_import_batches SET session_revision=session_revision+1, id=$1,
        preview_account_id=$2, preview_ledger_seq=$3, status='reviewed', staged_key=$8
        WHERE id=$4 AND workspace_id=$5 AND user_id=$6 AND staged_key=$7 AND status IN ('uploaded','reviewed')";
    macro_rules! update {
        ($db:expr) => {{
            let current: i64 = sqlx::query_scalar("SELECT ledger_seq FROM workspaces WHERE id=$1")
                .bind(workspace)
                .fetch_one(&mut **$db)
                .await
                .map_err(storage)?;
            if current != seq {
                return Err(FtError::conflict("ledger_version_mismatch"));
            }
            sqlx::query(SQL)
                .bind(&id)
                .bind(account)
                .bind(seq)
                .bind(batch_id)
                .bind(workspace)
                .bind(user_id)
                .bind(key)
                .bind(&pending.key)
                .execute(&mut **$db)
                .await
                .map_err(storage)?
                .rows_affected()
        }};
    }
    let updated = match &mut tx {
        WorkspaceTx::Sqlite(db) => update!(db),
        WorkspaceTx::Postgres(db) => update!(db),
    };
    if updated != 1 {
        return Err(FtError::conflict("plan_changed"));
    }
    state.staging.publish(tx, Some(pending), Some(key)).await
}

pub async fn review(
    state: &AppState,
    workspace: &str,
    user_id: &str,
    batch_id: &str,
    after_index: usize,
    limit: usize,
) -> FtResult<ImportPage> {
    let batch = batch_metadata(state, workspace, user_id, batch_id).await?;
    let (_, entry) = staged(state, &batch).await?;
    page(&entry, batch_session(&batch)?, batch_id, after_index, limit)
}

fn add_accounts(item: &mut Value, assigned: &Allocation) {
    if let [part] = assigned.parts.as_slice() {
        item["source_ref"] = json!(part.group.map(source_ref));
        item["account_id"] = json!(part.account);
    } else {
        item["components"] = Value::Array(assigned.parts.iter().map(|part| json!({
                "source_ref":part.group.map(source_ref),"account_id":part.account,"amount":part.amount.map(|m|m.canonical_text())
            })).collect());
    }
}

fn batch_session(batch: &Value) -> FtResult<&str> {
    batch["session_id"]
        .as_str()
        .ok_or_else(|| FtError::internal("storage_decode_failed"))
}

fn page(
    entry: &Entry,
    session: &str,
    batch_id: &str,
    after_index: usize,
    limit: usize,
) -> FtResult<ImportPage> {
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
        let (party, note) = planned
            .update
            .as_ref()
            .map_or((&row.counterparty, &row.note), |u| {
                (&u.effective.counterparty, &u.effective.note)
            });
        let mut item = json!({
            "index":index, "line":entry.source_line(line), "source_type":source, "identity":planned.identity,
            "occurred_at":row.occurred_at,"amount":row.amount,"currency":row.currency,"counterparty":ft_import::tabular::cli_counterparty(source, party, &row.original)?,"note":note,
            "state":assigned.state(),
        });
        if let Some(update) = &planned.update {
            item["changes"] = update.cli_changes(source, &row.original)?;
            item["transaction_id"] = json!(update.transaction.to_string());
        }
        pairing::describe(entry, session, planned, &mut item)?;
        add_accounts(&mut item, assigned);
        if assigned.draft {
            item["issue"] = json!(entry.plan.outcomes[planned.index].describe().1);
        }
        items.push(item);
    }
    Ok(ImportPage {
        batch_id: batch_id.into(),
        account_id: entry.single(),
        mappings: entry.mappings(),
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
        match id {
            Some(id) => hasher.update(id.to_be_bytes()),
            None => hasher.update(b"unassigned"),
        };
    }
    format!("{:x}", hasher.finalize())
}

/// 确认：单事务写事实表 + `ledger_seq` 递增 + 收据（`operation_kind = import_confirm`）。
pub async fn confirm(
    state: &AppState,
    access: &WorkspaceAccess,
    batch_id: &str,
    idempotency_key: &str,
) -> FtResult<Value> {
    confirm_plan(state, access, batch_id, idempotency_key, None).await
}

async fn confirm_plan(
    state: &AppState,
    access: &WorkspaceAccess,
    batch_id: &str,
    idempotency_key: &str,
    command: Option<&ft_contracts::cash_ledger::ConfirmOnlineImport>,
) -> FtResult<Value> {
    let workspace = access.workspace.as_str();
    let user_id = access.user_id.as_str();
    let mut locked = access
        .begin_write(state)
        .await
        .map_err(diagnostic::unresolved)?;
    let replay = match command {
        Some(input) => crate::cash::Replay::OnlineImport(confirmation::digest(input)),
        None => crate::cash::Replay::Import(batch_id),
    };
    if let Some(existing) =
        crate::cash::replay(&mut locked, workspace, user_id, idempotency_key, replay)
            .await
            .map_err(diagnostic::unresolved)?
    {
        locked.commit().await.map_err(diagnostic::unresolved)?;
        return Ok(existing);
    }

    type Batch = (String, String, Option<String>, Option<i64>, String, i64);
    let batch = match &mut locked {
        WorkspaceTx::Sqlite(tx) => sqlx::query_as::<_, Batch>(
            "SELECT status, expires_at, staged_key, preview_ledger_seq, session_id, session_revision FROM cash_import_batches
             WHERE id=?1 AND workspace_id=?2 AND user_id=?3")
            .bind(batch_id).bind(workspace).bind(user_id)
            .fetch_optional(&mut **tx).await.map_err(storage)?,
        WorkspaceTx::Postgres(tx) => sqlx::query_as::<_, Batch>(
            "SELECT status, expires_at::text, staged_key, preview_ledger_seq, session_id, session_revision FROM cash_import_batches
             WHERE id=$1 AND workspace_id=$2 AND user_id=$3 FOR UPDATE")
            .bind(batch_id).bind(workspace).bind(user_id)
            .fetch_optional(&mut **tx).await.map_err(storage)?,
    };
    let (status, expires, key, baseline, session, revision) =
        batch.ok_or_else(|| FtError::conflict("plan_changed"))?;
    let expires = LedgerTime::parse_stored_text(&expires)?;
    if status == "expired" || expires <= LedgerTime::now() {
        return Err(FtError::new(410, "import_batch_expired"));
    }
    if status == "committed" {
        return Err(FtError::conflict("import_batch_already_committed"));
    }
    let key = key
        .as_deref()
        .ok_or_else(|| FtError::conflict("import_batch_not_uploaded"))?;
    let entry = state.staging.get(key).await?;
    confirmation::lock_accounts(&mut locked, workspace, &entry).await?;
    if let Some(input) = command {
        if input.session_id != session
            || input.expected_session_revision != revision
            || status != "reviewed"
            || entry.online.is_none()
        {
            return Err(FtError::conflict("plan_changed"));
        }
        edits::categories(&mut locked, workspace, &entry, true).await?;
    } else {
        entry.check_preview()?;
    }
    online::check_accounts(&mut locked, workspace, &entry, false)
        .await
        .map_err(|err| {
            if err.status == 422 || err.code == "plan_input_invalid" {
                FtError::conflict("plan_changed")
            } else {
                err
            }
        })?;
    let baseline = baseline.ok_or_else(|| FtError::conflict("plan_changed"))?;
    // 获取账户锁时也可能等待，真正占用批次前再检查数据库和暂存期限。
    let ensure_live = || {
        if expires <= LedgerTime::now() || entry.expires_at <= Instant::now() {
            return Err(FtError::new(410, "import_batch_expired"));
        }
        Ok(())
    };
    let digest = command
        .map(confirmation::digest)
        .unwrap_or_else(|| confirm_digest(batch_id, &entry, baseline));
    let context_digest = ft_core::json::sha256_hex(if command.is_some() {
        &session
    } else {
        batch_id
    });
    let increment = i64::from(!entry.plan.rows.is_empty());
    let mut saved = Vec::new();
    let receipt_id = uuid::Uuid::new_v4().to_string();
    let now = LedgerTime::now();
    let (inserted, drafts, ledger_seq, mut touched) = match &mut locked {
        WorkspaceTx::Sqlite(tx) => {
            let seq: Option<i64> = sqlx::query_scalar("UPDATE workspaces SET ledger_seq = ledger_seq + ?3 WHERE id = ?1 AND ledger_seq = ?2 RETURNING ledger_seq")
                .bind(workspace).bind(baseline).bind(increment)
                .fetch_optional(&mut **tx).await.map_err(storage)?;
            let seq = seq.ok_or_else(|| FtError::conflict("ledger_version_mismatch"))?;
            ensure_live()?;
            let claimed = sqlx::query("UPDATE cash_import_batches SET status = 'committed' WHERE id = ?1 AND workspace_id = ?2 AND staged_key = ?3 AND status = 'reviewed'")
                .bind(batch_id).bind(workspace).bind(key).execute(&mut **tx).await.map_err(storage)?;
            if claimed.rows_affected() != 1 {
                return Err(FtError::conflict("plan_changed"));
            }
            let mut inserted = 0i64;
            let mut touched: Vec<i64> = Vec::new();
            let mut drafts = 0i64;
            let mut used = BTreeSet::new();
            for planned in entry.plan.rows.iter() {
                if let Some(update) = &planned.update {
                    saved.push((planned.index, update.transaction));
                    continue;
                }
                let failed = |e| diagnostic::row(e, &entry, &session, planned.index);
                let (source_type, row) = entry.row(&entry.data.scan.lines[planned.index]);
                let assigned = &planned.assigned;
                let account_id = assigned.account();
                let money = ft_core::money::Money::parse(&row.amount).map_err(failed)?;
                // 类型由解析期按来源判据给出（含 transfer/withdrawal/repayment 等），不再按符号二分类。
                let (record_type, record_subtype) = classification(row);
                let amount = money.stored_text(state.db.dialect());
                let (fields, manual) = entry.standalone(planned.index, row);
                let transaction_id: i64 = sqlx::query_scalar("INSERT INTO cash_transactions (workspace_id, account_id, source_type, record_id, occurred_at, amount, currency, counterparty, note, created_at, record_type, record_subtype, cash_granularity, state, row_revision, record_origin, source_payload, relation_metadata, counterparty_account, counterparty_account_attrs) VALUES (?1, ?2, ?3, ?4, ?5, ?6, ?15, ?7, ?8, ?9, ?10, ?11, ?12, ?13, 1, 'import', ?14, ?16, ?17, ?18) RETURNING id")
                    .bind(workspace).bind(account_id).bind(source_type).bind(&planned.identity)
                    .bind(&planned.occurred_at_utc).bind(&amount).bind(&row.counterparty).bind(&row.note)
                    .bind(now.sqlite_text()).bind(record_type).bind(record_subtype).bind(assigned.granularity()).bind(assigned.state()).bind(row.original.json().map_err(failed)?).bind(&row.currency).bind(planned.metadata()?)
                    .bind(&fields.counterparty_account).bind(json!(fields.counterparty_account_attrs).to_string()).fetch_one(&mut **tx).await.map_err(storage).map_err(failed)?;
                crate::cash::standalone_sqlite(tx, workspace, transaction_id, &fields, manual)
                    .await
                    .map_err(failed)?;
                write_entry_sqlite(tx, workspace, transaction_id, row, planned, &entry)
                    .await
                    .map_err(failed)?;
                if !planned.manual_parts {
                    used.extend(assigned.parts.iter().filter_map(|part| part.group));
                }
                if assigned.draft {
                    drafts += 1;
                } else {
                    touched.push(transaction_id);
                }
                saved.push((planned.index, transaction_id));
                inserted += 1;
            }
            for index in used {
                let group = &entry.data.scan.groups[index];
                if let (true, Some(account)) = (group.reusable, entry.accounts[index]) {
                    upsert_mapping_sqlite(tx, workspace, group, account, user_id, now)
                        .await
                        .map_err(|e| {
                            diagnostic::related(
                                e,
                                "account_mapping",
                                &entry,
                                &session,
                                entry
                                    .plan
                                    .rows
                                    .iter()
                                    .filter(|r| {
                                        r.assigned.parts.iter().any(|p| p.group == Some(index))
                                    })
                                    .map(|r| r.index),
                            )
                        })?;
                }
            }
            (inserted, drafts, seq, touched)
        }
        WorkspaceTx::Postgres(tx) => {
            let seq: Option<i64> = sqlx::query_scalar("UPDATE workspaces SET ledger_seq = ledger_seq + $3 WHERE id = $1 AND ledger_seq = $2 RETURNING ledger_seq")
                .bind(workspace).bind(baseline).bind(increment)
                .fetch_optional(&mut **tx).await.map_err(storage)?;
            let seq = seq.ok_or_else(|| FtError::conflict("ledger_version_mismatch"))?;
            ensure_live()?;
            let claimed = sqlx::query("UPDATE cash_import_batches SET status = 'committed' WHERE id = $1 AND workspace_id = $2 AND staged_key = $3 AND status = 'reviewed'")
                .bind(batch_id).bind(workspace).bind(key).execute(&mut **tx).await.map_err(storage)?;
            if claimed.rows_affected() != 1 {
                return Err(FtError::conflict("plan_changed"));
            }
            let mut inserted = 0i64;
            let mut touched: Vec<i64> = Vec::new();
            let mut drafts = 0i64;
            let mut used = BTreeSet::new();
            for planned in entry.plan.rows.iter() {
                if let Some(update) = &planned.update {
                    saved.push((planned.index, update.transaction));
                    continue;
                }
                let failed = |e| diagnostic::row(e, &entry, &session, planned.index);
                let (source_type, row) = entry.row(&entry.data.scan.lines[planned.index]);
                let assigned = &planned.assigned;
                let account_id = assigned.account();
                let money = ft_core::money::Money::parse(&row.amount).map_err(failed)?;
                let (record_type, record_subtype) = classification(row);
                let amount = money.stored_text(state.db.dialect());
                let (fields, manual) = entry.standalone(planned.index, row);
                let transaction_id: i64 = sqlx::query_scalar("INSERT INTO cash_transactions (workspace_id, account_id, source_type, record_id, occurred_at, amount, currency, counterparty, note, created_at, record_type, record_subtype, cash_granularity, state, row_revision, record_origin, source_payload, relation_metadata, counterparty_account, counterparty_account_attrs) VALUES ($1, $2, $3, $4, $5::timestamptz, $6::numeric, $15, $7, $8, $9::timestamptz, $10, $11, $12, $13, 1, 'import', $14::json, $16::json, $17, $18::json) RETURNING id::bigint")
                    .bind(workspace).bind(account_id).bind(source_type).bind(&planned.identity)
                    .bind(&planned.occurred_at_utc).bind(&amount).bind(&row.counterparty).bind(&row.note)
                    .bind(now.sqlite_text()).bind(record_type).bind(record_subtype).bind(assigned.granularity()).bind(assigned.state()).bind(row.original.json().map_err(failed)?).bind(&row.currency).bind(planned.metadata()?)
                    .bind(&fields.counterparty_account).bind(json!(fields.counterparty_account_attrs).to_string()).fetch_one(&mut **tx).await.map_err(storage).map_err(failed)?;
                crate::cash::standalone_postgres(tx, workspace, transaction_id, &fields, manual)
                    .await
                    .map_err(failed)?;
                write_entry_postgres(tx, workspace, transaction_id, row, planned, &entry)
                    .await
                    .map_err(failed)?;
                if !planned.manual_parts {
                    used.extend(assigned.parts.iter().filter_map(|part| part.group));
                }
                if assigned.draft {
                    drafts += 1;
                } else {
                    touched.push(transaction_id);
                }
                saved.push((planned.index, transaction_id));
                inserted += 1;
            }
            for index in used {
                let group = &entry.data.scan.groups[index];
                if let (true, Some(account)) = (group.reusable, entry.accounts[index]) {
                    upsert_mapping_postgres(tx, workspace, group, account, user_id, now)
                        .await
                        .map_err(|e| {
                            diagnostic::related(
                                e,
                                "account_mapping",
                                &entry,
                                &session,
                                entry
                                    .plan
                                    .rows
                                    .iter()
                                    .filter(|r| {
                                        r.assigned.parts.iter().any(|p| p.group == Some(index))
                                    })
                                    .map(|r| r.index),
                            )
                        })?;
                }
            }
            (inserted, drafts, seq, touched)
        }
    };

    let mut updated = 0i64;
    for row in &entry.plan.rows {
        let Some(change) = &row.update else { continue };
        change
            .save(&mut locked, workspace, &entry, row)
            .await
            .map_err(|e| diagnostic::row(e, &entry, &session, row.index))?;
        if matches!(entry.plan.outcomes[row.index], Outcome::Updated) {
            updated += 1;
            touched.push(change.transaction);
        }
    }
    let new_rows = entry
        .plan
        .rows
        .iter()
        .zip(&saved)
        .filter(|(p, _)| p.update.is_none())
        .map(|(_, &(index, id))| (id, index))
        .collect();
    let suggestions = &entry.plan.relations;
    let relations = if suggestions.disabled {
        Vec::new()
    } else {
        crate::relation::commit(
            &mut locked,
            access,
            &touched,
            &new_rows,
            &suggestions.discovery,
            &suggestions.active_joints(),
            &suggestions.decisions,
        )
        .await
        .map_err(|e| {
            diagnostic::related(
                e,
                "relation_save",
                &entry,
                &session,
                entry
                    .plan
                    .rows
                    .iter()
                    .filter(|r| !r.assigned.draft)
                    .map(|r| r.index),
            )
        })?
    };
    let result = if let Some(input) = command {
        json!(confirmation::receipt(
            input,
            &entry,
            &receipt_id,
            now,
            ledger_seq,
            inserted,
            drafts
        ))
    } else {
        json!({ "batch_id": batch_id, "inserted": inserted, "updated": updated, "drafts": drafts, "entries": inserted, "ledger_seq": ledger_seq })
    };
    let summary = result.to_string();
    let receipt = if command.is_some() {
        result
    } else {
        json!(confirmation::batch_receipt(&receipt_id, batch_id, result)?)
    };
    macro_rules! save_receipt {
        ($tx:expr, $sql:literal) => {{
            sqlx::query($sql)
                .bind(&receipt_id)
                .bind(workspace)
                .bind(user_id)
                .bind(idempotency_key)
                .bind(&digest)
                .bind(&context_digest)
                .bind(&summary)
                .bind(now.sqlite_text())
                .bind(batch_id)
                .execute(&mut **$tx)
                .await
                .map_err(receipt_error)
                .map_err(|e| {
                    diagnostic::related(
                        e,
                        "batch_write",
                        &entry,
                        &session,
                        0..entry.plan.outcomes.len(),
                    )
                })?;
        }};
    }
    match &mut locked {
        WorkspaceTx::Sqlite(tx) => save_receipt!(
            tx,
            "INSERT INTO cash_mutation_receipts (id,workspace_id,user_id,idempotency_key,request_digest,operation_kind,context_kind,context_digest,result_summary,created_at,plan_id) VALUES (?1,?2,?3,?4,?5,'import_confirm','import_batch',?6,?7,?8,?9)"
        ),
        WorkspaceTx::Postgres(tx) => save_receipt!(
            tx,
            "INSERT INTO cash_mutation_receipts (id,workspace_id,user_id,idempotency_key,request_digest,operation_kind,context_kind,context_digest,result_summary,created_at,plan_id) VALUES ($1,$2,$3,$4,$5,'import_confirm','import_batch',$6,$7::json,$8::timestamptz,$9)"
        ),
    };
    confirmation::save_relations(&mut locked, workspace, &receipt_id, &relations)
        .await
        .map_err(|error| diagnostic::stage(error, "relation_save"))?;
    confirmation::save_rows(
        &mut locked,
        workspace,
        &session,
        &receipt_id,
        &entry,
        &saved,
    )
    .await?;
    locked.commit().await.map_err(|error| {
        if command.is_some() {
            diagnostic::stage(error, "database_commit")
        } else {
            error
        }
    })?;
    if command.is_some() {
        state.staging.remove(key).await;
    }
    Ok(receipt)
}

/// 一条已入账的现金记录同时写成分录、组成项与成员：这是「分录即事实」的最小完整形态。
async fn write_entry_sqlite(
    tx: &mut sqlx::Transaction<'_, sqlx::Sqlite>,
    workspace: &str,
    transaction_id: i64,
    row: &ft_import::ParsedRow,
    planned: &PlannedRow,
    entry: &Entry,
) -> FtResult<()> {
    let assigned = &planned.assigned;
    for (ordinal, part) in assigned.parts.iter().enumerate() {
        let (label, source_key) = part.source_fields(entry);
        sqlx::query("INSERT INTO cash_transaction_components (workspace_id, cash_transaction_id, account_id, amount, currency, ordinal, label, source_key, metadata_json) VALUES (?1, ?2, ?3, ?4, ?8, ?5, ?6, ?7, '{}')")
            .bind(workspace).bind(transaction_id).bind(part.account)
            .bind(part.amount.map(|m| m.canonical_text())).bind(ordinal as i32)
            .bind(label).bind(source_key).bind(&row.currency)
            .execute(&mut **tx).await.map_err(storage)?;
    }
    Ok(())
}

async fn write_entry_postgres(
    tx: &mut sqlx::Transaction<'_, sqlx::Postgres>,
    workspace: &str,
    transaction_id: i64,
    row: &ft_import::ParsedRow,
    planned: &PlannedRow,
    entry: &Entry,
) -> FtResult<()> {
    let assigned = &planned.assigned;
    for (ordinal, part) in assigned.parts.iter().enumerate() {
        let (label, source_key) = part.source_fields(entry);
        sqlx::query("INSERT INTO cash_transaction_components (workspace_id, cash_transaction_id, account_id, amount, currency, ordinal, label, source_key, metadata_json) VALUES ($1, $2, $3, $4, $8, $5, $6, $7, '{}')")
            .bind(workspace).bind(transaction_id).bind(part.account)
            .bind(part.amount.map(|m| m.canonical_text())).bind(ordinal as i32)
            .bind(label).bind(source_key).bind(&row.currency)
            .execute(&mut **tx).await.map_err(storage)?;
    }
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
                group: Some(0),
                account: Some(1),
                amount: Some(Money::parse("-30").unwrap()),
            }],
            draft: false,
            amount_mismatch: false,
        };
        assert!(assigned
            .matches_components(r#"[[1,"-30.00","CNY"]]"#, "CNY")
            .unwrap());
        assert!(!assigned
            .matches_components(r#"[[1,"-30","USD"]]"#, "CNY")
            .unwrap());
        assert!(!assigned
            .matches_components(r#"[[1,null,"CNY"]]"#, "CNY")
            .unwrap());
        assert!(assigned
            .matches_components(r#"[[1,"-30","USD"]]"#, "USD")
            .unwrap());
    }
}
