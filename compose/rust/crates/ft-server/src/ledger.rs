//! 账本读取：版本锚点与分页行（D15 的唯一读模型）。

use ft_contracts::ledger::LedgerVersion;
use ft_contracts::page::{Page, PageCursor, Section};
use ft_core::error::{FtError, FtResult};
use ft_store::Row;
use serde_json::{json, Map, Value};

use crate::sections::{self, Kind, SectionSpec};
use crate::state::AppState;
use crate::workspace_access::{WorkspaceAccess, WorkspaceTx};

pub const RULES_VERSION: i32 = 1;

pub async fn version(state: &AppState, access: &WorkspaceAccess) -> FtResult<LedgerVersion> {
    let (tx, ledger_seq) = access.begin_read(state).await?;
    tx.commit().await?;
    Ok(LedgerVersion {
        ledger_seq,
        rules_version: RULES_VERSION,
    })
}

pub async fn page(
    state: &AppState,
    access: &WorkspaceAccess,
    section: Section,
    cursor: Option<PageCursor>,
    ledger_seq: Option<i64>,
    limit: usize,
) -> FtResult<Page<Value>> {
    let workspace = &access.workspace;
    let (mut tx, current) = access.begin_read(state).await?;
    if let Some(expected) = ledger_seq {
        if expected != current {
            return Err(FtError::conflict("ledger_version_mismatch"));
        }
    }
    if let Some(cursor) = &cursor {
        if cursor.workspace_id != *workspace
            || cursor.ledger_seq != current
            || cursor.section != section.as_str()
        {
            return Err(FtError::conflict("ledger_cursor_invalid"));
        }
    }
    // 数字 id 分区把游标解析成 i64；文本 id 分区（如 `cash_entries`）直接按字符串比较。
    let after_raw = cursor
        .as_ref()
        .map(|cursor| cursor.after_id.clone())
        .unwrap_or_default();
    let limit = limit.clamp(1, 1_000);

    let (rows, cursor_field) = match section {
        Section::Accounts => (
            fetch_accounts(&mut tx, workspace, numeric_cursor(&after_raw)?, limit).await?,
            "id".to_string(),
        ),
        Section::CashTransactions => (
            fetch_cash_transactions(&mut tx, workspace, numeric_cursor(&after_raw)?, limit).await?,
            "id".to_string(),
        ),
        other => {
            let spec = sections::spec(other).ok_or_else(|| {
                FtError::new(501, "section_not_migrated")
                    .with_details(serde_json::json!({ "section": other.as_str() }))
            })?;
            let rows = fetch_section(&mut tx, workspace, &spec, &after_raw, limit).await?;
            (rows, spec.cursor.to_string())
        }
    };

    tx.commit().await?;
    let last_id = rows
        .last()
        .and_then(|row| row.get(&cursor_field))
        .map(cursor_value)
        .filter(|value| !value.is_empty());
    let next = match (rows.len() == limit, last_id) {
        (true, Some(id)) => Some(
            PageCursor {
                workspace_id: workspace.clone(),
                ledger_seq: current,
                section: section.as_str().to_string(),
                after_id: id,
            }
            .encode(),
        ),
        _ => None,
    };
    let page = Page {
        section: section.as_str().to_string(),
        ledger_seq: current,
        items: rows,
        next,
    };
    let payload = serde_json::to_vec(&page)
        .map_err(|_| FtError::internal("ledger_page_invalid"))?
        .len();
    if payload > state.config.page_max_bytes {
        return Err(FtError::new(413, "page_too_large").with_details(json!({
            "bytes": payload,
            "limit": state.config.page_max_bytes,
            "hint": "降低 limit，或按 section 分开读取"
        })));
    }
    access.recheck_read(state).await?;
    Ok(page)
}

fn push(map: &mut Map<String, Value>, key: &str, value: Value) {
    map.insert(key.to_string(), value);
}

pub async fn create_investment_account(
    state: &AppState,
    access: &WorkspaceAccess,
    input: ft_contracts::investment::CreateInvestmentAccount,
) -> FtResult<Value> {
    if !ft_contracts::investment::ACCOUNT_TYPES.contains(&input.account_type.as_str()) {
        return Err(crate::account::invalid());
    }
    let mut tx = access.begin_write(state).await?;
    let id = insert_account(
        &mut tx,
        &access.workspace,
        &input.name,
        &input.account_type,
        &input.currencies,
    )
    .await?;
    tx.publish(&access.workspace).await?;
    Ok(json!({"id":id, "name":input.name.trim(), "type":input.account_type, "active":true}))
}

pub(crate) fn account_error(error: sqlx::Error) -> FtError {
    if crate::cash::is_unique_violation(&error) {
        FtError::conflict("account_name_conflict")
            .with_details(json!({"commit_state":"not_committed"}))
    } else {
        storage(error)
    }
}

pub(crate) fn validate_currencies(currencies: &[String]) -> FtResult<()> {
    let mut unique = std::collections::HashSet::new();
    if currencies.iter().any(|code| {
        code.len() != 3 || !code.bytes().all(|b| b.is_ascii_uppercase()) || !unique.insert(code)
    }) {
        return Err(FtError::bad_request("invalid_currency"));
    }
    Ok(())
}

pub(crate) async fn insert_account(
    tx: &mut WorkspaceTx,
    workspace: &str,
    name: &str,
    account_type: &str,
    currencies: &[String],
) -> FtResult<i64> {
    let name = name.trim();
    if name.is_empty() || name.contains('\0') || name.chars().count() > 255 {
        return Err(FtError::bad_request("account_name_invalid"));
    }
    let account_type = account_type.trim();
    if account_type.is_empty() || account_type.chars().count() > 32 {
        return Err(FtError::bad_request("account_type_invalid"));
    }
    validate_currencies(currencies)?;
    let currencies = serde_json::json!(currencies).to_string();
    let now = ft_core::time::LedgerTime::now();
    let id = match tx {
        WorkspaceTx::Sqlite(pool) => sqlx::query_scalar::<_, i64>(
            "INSERT INTO accounts (workspace_id, name, type, active, metadata_json, created_at, updated_at, currencies, revision) VALUES (?1, ?2, ?3, 1, '{}', ?4, ?4, ?5, 1) RETURNING id",
        )
        .bind(workspace)
        .bind(name)
        .bind(account_type)
        .bind(now.sqlite_text())
        .bind(&currencies)
        .fetch_one(&mut **pool)
        .await
        .map_err(account_error)?,
        WorkspaceTx::Postgres(pool) => sqlx::query_scalar::<_, i64>(
            "INSERT INTO accounts (workspace_id, name, type, active, metadata_json, created_at, updated_at, currencies, revision) VALUES ($1, $2, $3, true, '{}'::json, $4::timestamptz, $4::timestamptz, $5::json, 1) RETURNING id::bigint",
        )
        .bind(workspace)
        .bind(name)
        .bind(account_type)
        .bind(now.sqlite_text())
        .bind(&currencies)
        .fetch_one(&mut **pool)
        .await
        .map_err(account_error)?,
    };
    Ok(id)
}

async fn fetch_accounts(
    tx: &mut WorkspaceTx,
    workspace: &str,
    after_id: i64,
    limit: usize,
) -> FtResult<Vec<Value>> {
    const SQL: &str = "SELECT id, name, type, active, currencies, revision FROM accounts WHERE workspace_id = ?1 AND id > ?2 ORDER BY id LIMIT ?3";
    const SQL_PG: &str = "SELECT id, name, type, active, currencies::text AS currencies, revision FROM accounts WHERE workspace_id = $1 AND id > $2 ORDER BY id LIMIT $3";
    let rows = match tx {
        WorkspaceTx::Sqlite(pool) => {
            let rows = sqlx::query(SQL)
                .bind(workspace)
                .bind(after_id)
                .bind(limit as i64)
                .fetch_all(&mut **pool)
                .await
                .map_err(storage)?;
            rows.iter()
                .map(map_account)
                .collect::<FtResult<Vec<Value>>>()?
        }
        WorkspaceTx::Postgres(pool) => {
            let rows = sqlx::query(SQL_PG)
                .bind(workspace)
                .bind(after_id)
                .bind(limit as i64)
                .fetch_all(&mut **pool)
                .await
                .map_err(storage)?;
            rows.iter()
                .map(map_account)
                .collect::<FtResult<Vec<Value>>>()?
        }
    };
    Ok(rows)
}

fn map_account<R: Row>(row: &R) -> FtResult<Value>
where
    for<'a> String: sqlx::Decode<'a, R::Database> + sqlx::Type<R::Database>,
    for<'a> i64: sqlx::Decode<'a, R::Database> + sqlx::Type<R::Database>,
    for<'a> i32: sqlx::Decode<'a, R::Database> + sqlx::Type<R::Database>,
    for<'a> bool: sqlx::Decode<'a, R::Database> + sqlx::Type<R::Database>,
    for<'a> &'a str: sqlx::ColumnIndex<R>,
{
    {
        {
            let mut map = Map::new();
            push(
                &mut map,
                "id",
                Value::from(ft_store::rows::get_i64(row, "id")?),
            );
            push(
                &mut map,
                "name",
                Value::from(ft_store::rows::get_str(row, "name")?),
            );
            push(
                &mut map,
                "type",
                Value::from(ft_store::rows::get_str(row, "type")?),
            );
            push(
                &mut map,
                "active",
                Value::from(ft_store::rows::get_bool(row, "active")?),
            );
            push(
                &mut map,
                "revision",
                Value::from(ft_store::rows::get_i64(row, "revision")?),
            );
            Ok(Value::Object(map))
        }
    }
}

async fn fetch_cash_transactions(
    tx: &mut WorkspaceTx,
    workspace: &str,
    after_id: i64,
    limit: usize,
) -> FtResult<Vec<Value>> {
    const SQL: &str = "SELECT id, account_id, occurred_at, amount, currency, counterparty, note, record_type, record_subtype, category_id, state, row_revision FROM cash_transactions WHERE deleted_at IS NULL AND workspace_id = ?1 AND id > ?2 ORDER BY id LIMIT ?3";
    const SQL_PG: &str = "SELECT id, account_id, occurred_at::text AS occurred_at, amount::text AS amount, currency, counterparty, note, record_type, record_subtype, category_id, state, row_revision FROM cash_transactions WHERE deleted_at IS NULL AND workspace_id = $1 AND id > $2 ORDER BY id LIMIT $3";
    let rows = match tx {
        WorkspaceTx::Sqlite(pool) => {
            let rows = sqlx::query(SQL)
                .bind(workspace)
                .bind(after_id)
                .bind(limit as i64)
                .fetch_all(&mut **pool)
                .await
                .map_err(storage)?;
            rows.iter()
                .map(map_transaction)
                .collect::<FtResult<Vec<Value>>>()?
        }
        WorkspaceTx::Postgres(pool) => {
            let rows = sqlx::query(SQL_PG)
                .bind(workspace)
                .bind(after_id)
                .bind(limit as i64)
                .fetch_all(&mut **pool)
                .await
                .map_err(storage)?;
            rows.iter()
                .map(map_transaction)
                .collect::<FtResult<Vec<Value>>>()?
        }
    };
    Ok(rows)
}

fn map_transaction<R: Row>(row: &R) -> FtResult<Value>
where
    for<'a> String: sqlx::Decode<'a, R::Database> + sqlx::Type<R::Database>,
    for<'a> Option<String>: sqlx::Decode<'a, R::Database> + sqlx::Type<R::Database>,
    for<'a> Option<i64>: sqlx::Decode<'a, R::Database> + sqlx::Type<R::Database>,
    for<'a> Option<i32>: sqlx::Decode<'a, R::Database> + sqlx::Type<R::Database>,
    for<'a> i64: sqlx::Decode<'a, R::Database> + sqlx::Type<R::Database>,
    for<'a> i32: sqlx::Decode<'a, R::Database> + sqlx::Type<R::Database>,
    for<'a> &'a str: sqlx::ColumnIndex<R>,
{
    {
        {
            let mut map = Map::new();
            push(
                &mut map,
                "id",
                Value::from(ft_store::rows::get_i64(row, "id")?),
            );
            push(&mut map, "account_id", opt_i64(row, "account_id")?);
            push(&mut map, "occurred_at", opt_str(row, "occurred_at")?);
            push(&mut map, "amount", opt_str(row, "amount")?);
            push(&mut map, "currency", opt_str(row, "currency")?);
            push(
                &mut map,
                "counterparty",
                Value::from(ft_store::rows::get_str(row, "counterparty")?),
            );
            push(
                &mut map,
                "note",
                Value::from(ft_store::rows::get_str(row, "note")?),
            );
            push(&mut map, "record_type", opt_str(row, "record_type")?);
            push(&mut map, "record_subtype", opt_str(row, "record_subtype")?);
            push(&mut map, "category_id", opt_str(row, "category_id")?);
            push(
                &mut map,
                "state",
                Value::from(ft_store::rows::get_str(row, "state")?),
            );
            push(
                &mut map,
                "row_revision",
                Value::from(ft_store::rows::get_i64(row, "row_revision")?),
            );
            Ok(Value::Object(map))
        }
    }
}

fn opt_str<R: Row>(row: &R, name: &str) -> FtResult<Value>
where
    for<'a> Option<String>: sqlx::Decode<'a, R::Database> + sqlx::Type<R::Database>,
    for<'a> &'a str: sqlx::ColumnIndex<R>,
{
    Ok(ft_store::rows::get_opt_str(row, name)?
        .map(Value::from)
        .unwrap_or(Value::Null))
}

fn opt_i64<R: Row>(row: &R, name: &str) -> FtResult<Value>
where
    for<'a> Option<i64>: sqlx::Decode<'a, R::Database> + sqlx::Type<R::Database>,
    for<'a> Option<i32>: sqlx::Decode<'a, R::Database> + sqlx::Type<R::Database>,
    for<'a> &'a str: sqlx::ColumnIndex<R>,
{
    Ok(ft_store::rows::get_opt_i64(row, name)?
        .map(Value::from)
        .unwrap_or(Value::Null))
}

fn numeric_cursor(after: &str) -> FtResult<i64> {
    if after.is_empty() {
        return Ok(0);
    }
    after
        .parse()
        .map_err(|_| FtError::bad_request("ledger_cursor_invalid"))
}

fn cursor_value(value: &Value) -> String {
    match value {
        Value::String(text) => text.clone(),
        Value::Number(number) => number.to_string(),
        other => other.to_string(),
    }
}

/// 通用分区读取：列全部 CAST 成文本，两个方言走同一套解码。
async fn fetch_section(
    tx: &mut WorkspaceTx,
    workspace: &str,
    spec: &SectionSpec,
    after: &str,
    limit: usize,
) -> FtResult<Vec<Value>> {
    let columns = spec
        .columns
        .iter()
        .map(|(name, _)| format!("CAST({name} AS TEXT) AS {name}"))
        .collect::<Vec<_>>()
        .join(", ");
    let cursor_cast = match spec.cursor_kind {
        Kind::Int => "BIGINT",
        _ => "TEXT",
    };
    let active = if spec.table == "cash_transaction_components" {
        "AND EXISTS (SELECT 1 FROM cash_transactions t WHERE t.workspace_id=cash_transaction_components.workspace_id
             AND t.id=cash_transaction_components.cash_transaction_id AND t.deleted_at IS NULL)"
    } else {
        ""
    };
    let build = |placeholder: &str| {
        format!(
            "SELECT {columns} FROM {table} WHERE workspace_id = {placeholder}1 {active}
             AND {table}.{cursor} > CAST({placeholder}2 AS {cursor_cast})
             ORDER BY {table}.{cursor} LIMIT {placeholder}3",
            table = spec.table,
            cursor = spec.cursor
        )
    };
    let after = if spec.cursor_kind == Kind::Int {
        numeric_cursor(after)?.to_string()
    } else {
        after.to_string()
    };
    match tx {
        WorkspaceTx::Sqlite(pool) => {
            let rows = sqlx::query(sqlx::AssertSqlSafe(build("?")))
                .bind(workspace)
                .bind(&after)
                .bind(limit as i64)
                .fetch_all(&mut **pool)
                .await
                .map_err(storage)?;
            rows.iter()
                .map(|row| decode_section_row(row, spec))
                .collect()
        }
        WorkspaceTx::Postgres(pool) => {
            let rows = sqlx::query(sqlx::AssertSqlSafe(build("$")))
                .bind(workspace)
                .bind(&after)
                .bind(limit as i64)
                .fetch_all(&mut **pool)
                .await
                .map_err(storage)?;
            rows.iter()
                .map(|row| decode_section_row(row, spec))
                .collect()
        }
    }
}

fn decode_section_row<R>(row: &R, spec: &SectionSpec) -> FtResult<Value>
where
    R: Row,
    for<'a> Option<String>: sqlx::Decode<'a, R::Database> + sqlx::Type<R::Database>,
    for<'a> &'a str: sqlx::ColumnIndex<R>,
{
    let mut map = Map::new();
    for (name, kind) in spec.columns {
        let raw = ft_store::rows::get_opt_str(row, name)?;
        let value = match (raw, kind) {
            (None, _) => Value::Null,
            (Some(text), Kind::Text) => Value::String(text),
            (Some(text), Kind::Int) => Value::from(
                text.parse::<i64>()
                    .map_err(|_| FtError::internal("storage_decode_failed"))?,
            ),
            (Some(text), Kind::Bool) => Value::from(matches!(text.as_str(), "true" | "t" | "1")),
        };
        push(&mut map, name, value);
    }
    Ok(Value::Object(map))
}

fn storage(_: sqlx::Error) -> FtError {
    FtError::new(503, "storage_unavailable")
}
