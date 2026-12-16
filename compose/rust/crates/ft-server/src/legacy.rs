//! 旧形状入口的读路径：账户、流水、分类、选项、快照、组合、收据子路径与计划读取。
//!
//! 这套入口只在 Compose 迁移完成前保留（D12），语义与分页读一致，不引入第二套事实来源。
//! SQL 以 SQLite 结构书写，PostgreSQL 侧只把 `?` 换成 `$n`，两端共享同一份语句。

use ft_core::error::{FtError, FtResult};
use ft_core::money::Money;
use ft_store::{Db, Row};
use sqlx::Column;
use serde_json::{json, Map, Value};

use crate::state::AppState;

/// 绑定值：读取路径只用到整数、文本与可空文本。
pub enum Bind {
    Int(i64),
    Text(String),
    OptText(Option<String>),
}

/// 占位符：`?{ts}` / `?{json}` / `?{num}` 表示该参数在 PostgreSQL 需要显式 cast，
/// SQLite 侧只是普通 `?`。
fn rewrite_postgres(sql: &str) -> String {
    let mut out = String::with_capacity(sql.len() + 16);
    let chars: Vec<char> = sql.chars().collect();
    let mut index = 0usize;
    let mut cursor = 0usize;
    while cursor < chars.len() {
        if chars[cursor] == '?' {
            index += 1;
            let mut consumed = 1;
            let mut cast = "";
            if chars.get(cursor + 1) == Some(&'{') {
                let mut end = cursor + 2;
                while end < chars.len() && chars[end] != '}' {
                    end += 1;
                }
                cast = match chars[cursor + 2..end].iter().collect::<String>().as_str() {
                    "ts" => "::timestamptz",
                    "json" => "::json",
                    "num" => "::numeric",
                    _ => "",
                };
                consumed = end - cursor + 1;
            }
            out.push_str(&format!("${index}{cast}"));
            cursor += consumed;
            continue;
        }
        out.push(chars[cursor]);
        cursor += 1;
    }
    out
}

fn rewrite_sqlite(sql: &str) -> String {
    let mut out = String::with_capacity(sql.len());
    let chars: Vec<char> = sql.chars().collect();
    let mut cursor = 0usize;
    while cursor < chars.len() {
        if chars[cursor] == '?' && chars.get(cursor + 1) == Some(&'{') {
            let mut end = cursor + 2;
            while end < chars.len() && chars[end] != '}' {
                end += 1;
            }
            out.push('?');
            cursor = end + 1;
            continue;
        }
        out.push(chars[cursor]);
        cursor += 1;
    }
    out
}

fn cell<T: Row>(row: &T, name: &str) -> Value
where
    for<'a> String: sqlx::Decode<'a, T::Database> + sqlx::Type<T::Database>,
    for<'a> i64: sqlx::Decode<'a, T::Database> + sqlx::Type<T::Database>,
    for<'a> i32: sqlx::Decode<'a, T::Database> + sqlx::Type<T::Database>,
    for<'a> f64: sqlx::Decode<'a, T::Database> + sqlx::Type<T::Database>,
    for<'a> bool: sqlx::Decode<'a, T::Database> + sqlx::Type<T::Database>,
    for<'a> &'a str: sqlx::ColumnIndex<T>,
{
    if let Ok(value) = row.try_get::<Option<String>, _>(name) {
        return value.map(Value::from).unwrap_or(Value::Null);
    }
    if let Ok(value) = row.try_get::<Option<i64>, _>(name) {
        return value.map(Value::from).unwrap_or(Value::Null);
    }
    if let Ok(value) = row.try_get::<Option<i32>, _>(name) {
        return value.map(|item| Value::from(i64::from(item))).unwrap_or(Value::Null);
    }
    if let Ok(value) = row.try_get::<Option<f64>, _>(name) {
        return value.map(Value::from).unwrap_or(Value::Null);
    }
    if let Ok(value) = row.try_get::<Option<bool>, _>(name) {
        return value.map(Value::from).unwrap_or(Value::Null);
    }
    Value::Null
}

fn row_to_json<T: Row>(row: &T) -> Value
where
    for<'a> String: sqlx::Decode<'a, T::Database> + sqlx::Type<T::Database>,
    for<'a> i64: sqlx::Decode<'a, T::Database> + sqlx::Type<T::Database>,
    for<'a> i32: sqlx::Decode<'a, T::Database> + sqlx::Type<T::Database>,
    for<'a> f64: sqlx::Decode<'a, T::Database> + sqlx::Type<T::Database>,
    for<'a> bool: sqlx::Decode<'a, T::Database> + sqlx::Type<T::Database>,
    for<'a> &'a str: sqlx::ColumnIndex<T>,
{
    let mut object = Map::new();
    for column in row.columns() {
        let name = Column::name(column);
        object.insert(name.to_string(), cell(row, name));
    }
    Value::Object(object)
}

/// 执行一条查询，两端共用同一份 SQL 文本（PostgreSQL 侧只换占位符）。
pub async fn select(state: &AppState, sql: &str, binds: &[Bind]) -> FtResult<Vec<Value>> {
    match &state.db {
        Db::Sqlite(pool) => {
            let mut query = sqlx::query(sqlx::AssertSqlSafe(rewrite_sqlite(sql)));
            for bind in binds {
                query = match bind {
                    Bind::Int(value) => query.bind(*value),
                    Bind::Text(value) => query.bind(value.clone()),
                    Bind::OptText(value) => query.bind(value.clone()),
                };
            }
            let rows = query.fetch_all(pool).await.map_err(storage)?;
            Ok(rows.iter().map(row_to_json).collect())
        }
        Db::Postgres(pool) => {
            let text = rewrite_postgres(sql);
            let mut query = sqlx::query(sqlx::AssertSqlSafe(text));
            for bind in binds {
                query = match bind {
                    Bind::Int(value) => query.bind(*value),
                    Bind::Text(value) => query.bind(value.clone()),
                    Bind::OptText(value) => query.bind(value.clone()),
                };
            }
            let rows = query.fetch_all(pool).await.map_err(storage)?;
            Ok(rows.iter().map(row_to_json).collect())
        }
    }
}

pub async fn exec(state: &AppState, sql: &str, binds: &[Bind]) -> FtResult<u64> {
    match &state.db {
        Db::Sqlite(pool) => {
            let mut query = sqlx::query(sqlx::AssertSqlSafe(rewrite_sqlite(sql)));
            for bind in binds {
                query = match bind {
                    Bind::Int(value) => query.bind(*value),
                    Bind::Text(value) => query.bind(value.clone()),
                    Bind::OptText(value) => query.bind(value.clone()),
                };
            }
            Ok(query.execute(pool).await.map_err(storage)?.rows_affected())
        }
        Db::Postgres(pool) => {
            let text = rewrite_postgres(sql);
            let mut query = sqlx::query(sqlx::AssertSqlSafe(text));
            for bind in binds {
                query = match bind {
                    Bind::Int(value) => query.bind(*value),
                    Bind::Text(value) => query.bind(value.clone()),
                    Bind::OptText(value) => query.bind(value.clone()),
                };
            }
            Ok(query.execute(pool).await.map_err(storage)?.rows_affected())
        }
    }
}

pub async fn scalar_i64(state: &AppState, sql: &str, binds: &[Bind]) -> FtResult<Option<i64>> {
    let rows = select(state, sql, binds).await?;
    let Some(row) = rows.first() else { return Ok(None) };
    Ok(match row.get("value") {
        Some(Value::Number(number)) => number.as_i64(),
        Some(Value::String(text)) => text.parse().ok(),
        _ => None,
    })
}

/// 金额列统一走 Money 规范化，避免两端文本形态不一致。
fn money(value: &Value) -> Value {
    match value.as_str().map(Money::from_stored_text) {
        Some(Ok(parsed)) => Value::from(parsed.canonical_text()),
        Some(Err(_)) => Value::Null,
        None => value.clone(),
    }
}

fn text_field(row: &Value, name: &str) -> Value {
    row.get(name).cloned().unwrap_or(Value::Null)
}

fn money_field(row: &Value, name: &str) -> Value {
    money(&text_field(row, name))
}

fn json_field(row: &Value, name: &str, fallback: Value) -> Value {
    match row.get(name).and_then(Value::as_str) {
        Some(text) => serde_json::from_str(text).unwrap_or(fallback),
        None => row.get(name).cloned().unwrap_or(fallback),
    }
}

fn bool_field(row: &Value, name: &str) -> Value {
    match row.get(name) {
        Some(Value::Bool(value)) => Value::from(*value),
        Some(Value::Number(number)) => Value::from(number.as_i64().unwrap_or(0) != 0),
        Some(Value::String(text)) => Value::from(text == "1" || text.eq_ignore_ascii_case("true")),
        _ => Value::from(false),
    }
}

fn account_row(row: &Value) -> Value {
    json!({
        "id": row.get("id").cloned().unwrap_or(Value::Null),
        "name": text_field(row, "name"),
        "type": text_field(row, "type"),
        "active": bool_field(row, "active"),
        "currencies": json_field(row, "currencies", json!([])),
        "revision": row.get("revision").cloned().unwrap_or(Value::from(1)),
        "created_at": text_field(row, "created_at"),
        "updated_at": text_field(row, "updated_at"),
    })
}

const ACCOUNT_COLUMNS: &str = "id, name, type, active, revision, cast(created_at AS TEXT) AS created_at, cast(updated_at AS TEXT) AS updated_at, cast(currencies AS TEXT) AS currencies";

pub async fn list_accounts(state: &AppState, workspace: &str, active_only: bool) -> FtResult<Value> {
    // 布尔列在两端写法不同（SQLite 存 1/0，PostgreSQL 是 boolean），过滤放在应用层。
    let sql = format!("SELECT {ACCOUNT_COLUMNS} FROM accounts WHERE workspace_id = ? ORDER BY id LIMIT 1000");
    let rows = select(state, &sql, &[Bind::Text(workspace.to_string())]).await?;
    let items: Vec<Value> = rows
        .iter()
        .map(account_row)
        .filter(|account| !active_only || account.get("active") == Some(&Value::Bool(true)))
        .collect();
    Ok(json!({ "items": items, "count": items.len() }))
}

pub async fn get_account(state: &AppState, workspace: &str, account_id: i64) -> FtResult<Value> {
    let sql = format!("SELECT {ACCOUNT_COLUMNS} FROM accounts WHERE workspace_id = ? AND id = ?");
    let rows = select(state, &sql, &[Bind::Text(workspace.to_string()), Bind::Int(account_id)]).await?;
    rows.first().map(account_row).ok_or_else(|| FtError::not_found("account_not_found"))
}

const TRANSACTION_COLUMNS: &str = "id, account_id, cast(occurred_at AS TEXT) AS occurred_at, cast(amount AS TEXT) AS amount, currency, counterparty, note, record_type, record_subtype, category_id, state, row_revision, record_origin, source_type, record_id, coalesce(cast(manual_overrides AS TEXT), '') AS manual_overrides";

fn transaction_row(row: &Value) -> Value {
    json!({
        "id": row.get("id").cloned().unwrap_or(Value::Null),
        "account_id": row.get("account_id").cloned().unwrap_or(Value::Null),
        "occurred_at": text_field(row, "occurred_at"),
        "amount": money_field(row, "amount"),
        "currency": text_field(row, "currency"),
        "counterparty": text_field(row, "counterparty"),
        "note": text_field(row, "note"),
        "record_type": text_field(row, "record_type"),
        "record_subtype": text_field(row, "record_subtype"),
        "category_id": text_field(row, "category_id"),
        "state": text_field(row, "state"),
        "revision": row.get("row_revision").cloned().unwrap_or(Value::from(1)),
        "record_origin": text_field(row, "record_origin"),
        "source_type": text_field(row, "source_type"),
        "record_id": text_field(row, "record_id"),
    })
}

pub async fn list_cash_records(
    state: &AppState,
    workspace: &str,
    account_id: Option<i64>,
    after_id: i64,
    limit: usize,
) -> FtResult<Value> {
    let sql = format!(
        "SELECT {TRANSACTION_COLUMNS} FROM cash_transactions WHERE workspace_id = ? AND deleted_at IS NULL AND id > ? AND (? = 0 OR account_id = ? OR EXISTS (SELECT 1 FROM cash_transaction_components c WHERE c.workspace_id = cash_transactions.workspace_id AND c.cash_transaction_id = cash_transactions.id AND c.account_id = ?)) ORDER BY id LIMIT ?"
    );
    let rows = select(
        state,
        &sql,
        &[
            Bind::Text(workspace.to_string()),
            Bind::Int(after_id),
            Bind::Int(account_id.unwrap_or(0)),
            Bind::Int(account_id.unwrap_or(0)),
            Bind::Int(account_id.unwrap_or(0)),
            Bind::Int(limit as i64),
        ],
    )
    .await?;
    let items: Vec<Value> = rows.iter().map(transaction_row).collect();
    let next = rows.last().and_then(|row| row.get("id")).cloned();
    Ok(json!({ "items": items, "next": next, "count": items.len() }))
}

pub async fn get_cash_record(state: &AppState, workspace: &str, transaction_id: i64) -> FtResult<Value> {
    let sql = format!(
        "SELECT {TRANSACTION_COLUMNS} FROM cash_transactions WHERE workspace_id = ? AND id = ? AND deleted_at IS NULL"
    );
    let rows = select(state, &sql, &[Bind::Text(workspace.to_string()), Bind::Int(transaction_id)]).await?;
    let Some(row) = rows.first() else {
        return Err(FtError::not_found("cash_record_not_found"));
    };
    let mut record = transaction_row(row);
    let entries = select(
        state,
        "SELECT id, revision, category_id, note, counterparty FROM cash_entries WHERE workspace_id = ? AND root_transaction_id = ? ORDER BY id",
        &[Bind::Text(workspace.to_string()), Bind::Int(transaction_id)],
    )
    .await?;
    let components = select(
        state,
        "SELECT id, ordinal, account_id, cast(amount AS TEXT) AS amount, currency, label FROM cash_transaction_components WHERE workspace_id = ? AND cash_transaction_id = ? ORDER BY ordinal",
        &[Bind::Text(workspace.to_string()), Bind::Int(transaction_id)],
    )
    .await?;
    let object = record.as_object_mut().expect("object");
    object.insert(
        "entries".to_string(),
        Value::Array(
            entries
                .iter()
                .map(|entry| {
                    json!({
                        "id": text_field(entry, "id"),
                        "revision": entry.get("revision").cloned().unwrap_or(Value::from(1)),
                        "category_id": text_field(entry, "category_id"),
                        "note": text_field(entry, "note"),
                        "counterparty": text_field(entry, "counterparty"),
                    })
                })
                .collect(),
        ),
    );
    object.insert(
        "components".to_string(),
        Value::Array(
            components
                .iter()
                .map(|component| {
                    json!({
                        "id": component.get("id").cloned().unwrap_or(Value::Null),
                        "ordinal": component.get("ordinal").cloned().unwrap_or(Value::Null),
                        "account_id": text_field(component, "account_id"),
                        "amount": money_field(component, "amount"),
                        "currency": text_field(component, "currency"),
                        "label": text_field(component, "label"),
                    })
                })
                .collect(),
        ),
    );
    Ok(record)
}

/// 关联候选：同工作区里方向相反、金额绝对值相同的其他流水。
pub async fn association_targets(state: &AppState, workspace: &str, transaction_id: i64) -> FtResult<Value> {
    let record = get_cash_record(state, workspace, transaction_id).await?;
    let amount = record.get("amount").and_then(Value::as_str).unwrap_or("0").to_string();
    let (sign, magnitude) = match amount.strip_prefix('-') {
        Some(rest) => ("-", rest.to_string()),
        None => ("", amount.clone()),
    };
    let opposite = if sign == "-" { magnitude.clone() } else { format!("-{magnitude}") };
    let sql = format!(
        "SELECT {TRANSACTION_COLUMNS} FROM cash_transactions WHERE workspace_id = ? AND id <> ? AND deleted_at IS NULL AND cast(amount AS TEXT) = ? ORDER BY id LIMIT 50"
    );
    let rows = select(
        state,
        &sql,
        &[Bind::Text(workspace.to_string()), Bind::Int(transaction_id), Bind::Text(opposite)],
    )
    .await?;
    let items: Vec<Value> = rows.iter().map(transaction_row).collect();
    Ok(json!({ "transaction_id": transaction_id, "items": items, "count": items.len() }))
}

pub async fn list_categories(state: &AppState, workspace: &str) -> FtResult<Value> {
    let rows = select(
        state,
        "SELECT id, name, parent_id, depth, sort_order, cast(category_path AS TEXT) AS category_path, revision FROM cash_categories WHERE workspace_id = ? ORDER BY parent_id, sort_order, id LIMIT 2000",
        &[Bind::Text(workspace.to_string())],
    )
    .await?;
    let items: Vec<Value> = rows
        .iter()
        .map(|row| {
            json!({
                "id": text_field(row, "id"),
                "name": text_field(row, "name"),
                "parent_id": text_field(row, "parent_id"),
                "depth": row.get("depth").cloned().unwrap_or(Value::from(1)),
                "sort_order": row.get("sort_order").cloned().unwrap_or(Value::from(0)),
                "category_path": text_field(row, "category_path"),
                "revision": row.get("revision").cloned().unwrap_or(Value::from(1)),
            })
        })
        .collect();
    Ok(json!({ "items": items, "count": items.len() }))
}

pub async fn category_deletion_impact(state: &AppState, workspace: &str, category_id: &str) -> FtResult<Value> {
    let children = scalar_i64(
        state,
        "SELECT cast(count(*) AS BIGINT) AS value FROM cash_categories WHERE workspace_id = ? AND parent_id = ?",
        &[Bind::Text(workspace.to_string()), Bind::Text(category_id.to_string())],
    )
    .await?
    .unwrap_or(0);
    let transactions = scalar_i64(
        state,
        "SELECT cast(count(*) AS BIGINT) AS value FROM cash_transactions WHERE workspace_id = ? AND category_id = ? AND deleted_at IS NULL",
        &[Bind::Text(workspace.to_string()), Bind::Text(category_id.to_string())],
    )
    .await?
    .unwrap_or(0);
    let exists = scalar_i64(
        state,
        "SELECT cast(count(*) AS BIGINT) AS value FROM cash_categories WHERE workspace_id = ? AND id = ?",
        &[Bind::Text(workspace.to_string()), Bind::Text(category_id.to_string())],
    )
    .await?
    .unwrap_or(0);
    if exists == 0 {
        return Err(FtError::not_found("category_not_found"));
    }
    Ok(json!({
        "category_id": category_id,
        "children": children,
        "transactions": transactions,
        "deletable": children == 0 && transactions == 0,
    }))
}

/// 账本选项：账户、分类与已出现的币种，供旧客户端渲染筛选器。
pub async fn ledger_options(state: &AppState, workspace: &str) -> FtResult<Value> {
    let accounts = list_accounts(state, workspace, false).await?;
    let categories = list_categories(state, workspace).await?;
    let currency_rows = select(
        state,
        "SELECT DISTINCT currency FROM cash_transactions WHERE workspace_id = ? AND deleted_at IS NULL AND currency IS NOT NULL ORDER BY currency",
        &[Bind::Text(workspace.to_string())],
    )
    .await?;
    let currencies: Vec<Value> = currency_rows.iter().map(|row| text_field(row, "currency")).collect();
    Ok(json!({
        "accounts": accounts.get("items").cloned().unwrap_or(json!([])),
        "categories": categories.get("items").cloned().unwrap_or(json!([])),
        "currencies": currencies,
    }))
}

pub async fn list_investment_events(state: &AppState, workspace: &str, after_id: i64, limit: usize) -> FtResult<Value> {
    let rows = select(
        state,
        "SELECT id, account_id, record_type, record_subtype, cast(occurred_at AS TEXT) AS occurred_at, cast(from_amount AS TEXT) AS from_amount, cast(to_amount AS TEXT) AS to_amount, cast(commission AS TEXT) AS commission, currency, from_ticker, to_ticker, note FROM investment_events WHERE workspace_id = ? AND id > ? ORDER BY id LIMIT ?",
        &[Bind::Text(workspace.to_string()), Bind::Int(after_id), Bind::Int(limit as i64)],
    )
    .await?;
    let items: Vec<Value> = rows
        .iter()
        .map(|row| {
            json!({
                "id": row.get("id").cloned().unwrap_or(Value::Null),
                "account_id": row.get("account_id").cloned().unwrap_or(Value::Null),
                "record_type": text_field(row, "record_type"),
                "record_subtype": text_field(row, "record_subtype"),
                "occurred_at": text_field(row, "occurred_at"),
                "from_amount": money_field(row, "from_amount"),
                "to_amount": money_field(row, "to_amount"),
                "commission": money_field(row, "commission"),
                "currency": text_field(row, "currency"),
                "from_ticker": text_field(row, "from_ticker"),
                "to_ticker": text_field(row, "to_ticker"),
                "note": text_field(row, "note"),
            })
        })
        .collect();
    let next = rows.last().and_then(|row| row.get("id")).cloned();
    Ok(json!({ "items": items, "next": next, "count": items.len() }))
}

/// 组合视图：按账户、币种与事件类型聚合投资事件（金额在应用层相加，SQL 不做定点运算）。
pub async fn investment_portfolio(state: &AppState, workspace: &str) -> FtResult<Value> {
    let rows = select(
        state,
        "SELECT account_id, currency, record_type, cast(from_amount AS TEXT) AS from_amount, cast(to_amount AS TEXT) AS to_amount, cast(commission AS TEXT) AS commission FROM investment_events WHERE workspace_id = ?",
        &[Bind::Text(workspace.to_string())],
    )
    .await?;
    let mut buckets: std::collections::BTreeMap<(i64, String, String), (i64, Money)> = std::collections::BTreeMap::new();
    for row in &rows {
        let account = row.get("account_id").and_then(Value::as_i64).unwrap_or(0);
        let currency = row.get("currency").and_then(Value::as_str).unwrap_or("").to_string();
        let record_type = row.get("record_type").and_then(Value::as_str).unwrap_or("").to_string();
        let mut total = Money::parse("0").expect("zero");
        for field in ["from_amount", "to_amount", "commission"] {
            if let Some(text) = row.get(field).and_then(Value::as_str) {
                if let Ok(value) = Money::parse(text) {
                    total = add(total, value);
                }
            }
        }
        let entry = buckets.entry((account, currency, record_type)).or_insert((0, Money::parse("0").expect("zero")));
        entry.0 += 1;
        entry.1 = add(entry.1.clone(), total);
    }
    let items: Vec<Value> = buckets
        .into_iter()
        .map(|((account, currency, record_type), (count, total))| {
            json!({
                "account_id": account,
                "currency": currency,
                "record_type": record_type,
                "rows": count,
                "total": total.canonical_text(),
            })
        })
        .collect();
    Ok(json!({ "items": items, "count": items.len() }))
}

fn add(left: Money, right: Money) -> Money {
    let sum = left.decimal() + right.decimal();
    Money::parse(&sum.to_string()).unwrap_or(left)
}

pub async fn pending_funding_relations(state: &AppState, workspace: &str) -> FtResult<Value> {
    let rows = select(
        state,
        "SELECT id, cash_transaction_component_id, investment_event_id, direction, status, rule_id, created_by FROM cash_investment_funding_relations WHERE workspace_id = ? AND status = 'pending_review' ORDER BY id LIMIT 500",
        &[Bind::Text(workspace.to_string())],
    )
    .await?;
    let items: Vec<Value> = rows
        .iter()
        .map(|row| {
            json!({
                "id": row.get("id").cloned().unwrap_or(Value::Null),
                "cash_transaction_component_id": row.get("cash_transaction_component_id").cloned().unwrap_or(Value::Null),
                "investment_event_id": row.get("investment_event_id").cloned().unwrap_or(Value::Null),
                "direction": text_field(row, "direction"),
                "status": text_field(row, "status"),
                "rule_id": text_field(row, "rule_id"),
                "created_by": text_field(row, "created_by"),
            })
        })
        .collect();
    Ok(json!({ "items": items, "count": items.len() }))
}

/// 旧整份快照：按分页读的同一批事实组装，避免另一条读取路径。
pub async fn ledger_snapshot(state: &AppState, workspace: &str) -> FtResult<Value> {
    let version = crate::ledger::version(state, workspace).await?;
    let accounts = list_accounts(state, workspace, false).await?;
    let categories = list_categories(state, workspace).await?;
    let transactions = list_cash_records(state, workspace, None, 0, 500).await?;
    Ok(json!({
        "ledger_seq": version.ledger_seq,
        "rules_version": version.rules_version,
        "accounts": accounts.get("items").cloned().unwrap_or(json!([])),
        "cash_categories": categories.get("items").cloned().unwrap_or(json!([])),
        "cash_transactions": transactions.get("items").cloned().unwrap_or(json!([])),
    }))
}

fn plan_row(row: &Value) -> Value {
    let plan = json_field(row, "plan", json!({}));
    json!({
        "id": text_field(row, "id"),
        "kind": text_field(row, "kind"),
        "status": text_field(row, "status"),
        "base_ledger_seq": row.get("base_ledger_seq").cloned().unwrap_or(Value::from(0)),
        "plan": plan,
        "created_at": text_field(row, "created_at"),
        "updated_at": text_field(row, "updated_at"),
    })
}

const PLAN_COLUMNS: &str = "id, kind, status, base_ledger_seq, cast(plan AS TEXT) AS plan, cast(created_at AS TEXT) AS created_at, cast(updated_at AS TEXT) AS updated_at";

pub async fn get_plan(state: &AppState, workspace: &str, user_id: &str, plan_id: &str) -> FtResult<Value> {
    let sql = format!("SELECT {PLAN_COLUMNS} FROM cash_mutation_plans WHERE workspace_id = ? AND user_id = ? AND id = ?");
    let rows = select(
        state,
        &sql,
        &[
            Bind::Text(workspace.to_string()),
            Bind::Text(user_id.to_string()),
            Bind::Text(plan_id.to_string()),
        ],
    )
    .await?;
    rows.first().map(plan_row).ok_or_else(|| FtError::not_found("mutation_plan_not_found"))
}

pub async fn plan_items(state: &AppState, workspace: &str, user_id: &str, plan_id: &str) -> FtResult<Value> {
    let plan = get_plan(state, workspace, user_id, plan_id).await?;
    let items = plan
        .get("plan")
        .and_then(|value| value.get("items"))
        .cloned()
        .unwrap_or(json!([]));
    Ok(json!({ "plan_id": plan_id, "items": items, "count": items.as_array().map(Vec::len).unwrap_or(0) }))
}

pub async fn plan_item(
    state: &AppState,
    workspace: &str,
    user_id: &str,
    plan_id: &str,
    item_id: &str,
) -> FtResult<Value> {
    let items = plan_items(state, workspace, user_id, plan_id).await?;
    let found = items
        .get("items")
        .and_then(Value::as_array)
        .and_then(|list| {
            list.iter()
                .find(|item| item.get("id").and_then(Value::as_str) == Some(item_id))
                .cloned()
        })
        .ok_or_else(|| FtError::not_found("mutation_plan_item_not_found"))?;
    Ok(found)
}

/// 编辑上下文计划：由目标流水生成一份待确认的编辑计划（不落库）。
pub async fn edit_context_plan(state: &AppState, workspace: &str, transaction_id: i64) -> FtResult<Value> {
    let record = get_cash_record(state, workspace, transaction_id).await?;
    let version = crate::ledger::version(state, workspace).await?;
    Ok(json!({
        "kind": "edit",
        "base_ledger_seq": version.ledger_seq,
        "target": record,
        "items": [{
            "id": format!("edit-{transaction_id}"),
            "action": "update",
            "transaction_id": transaction_id,
            "revision": record.get("revision").cloned().unwrap_or(Value::from(1)),
        }],
    }))
}

/// 收据子路径：`row` / `relation` / `file` / `account` 分结果行与整体结果。
pub async fn receipt_path(
    state: &AppState,
    workspace: &str,
    user_id: &str,
    receipt_id: &str,
    path: &str,
) -> FtResult<Value> {
    crate::cash::receipt_by_id(state, workspace, user_id, receipt_id).await?;
    let mut segments = path.split('/').filter(|part| !part.is_empty());
    let kind = segments.next().unwrap_or("");
    let item = segments.next();
    match (kind, item) {
        ("", None) => crate::cash::receipt_by_id(state, workspace, user_id, receipt_id).await,
        ("", Some(_)) => Err(FtError::not_found("receipt_path_not_found")),
        (kind, item) => {
            let mut sql = String::from(
                "SELECT result_kind, item_ref, outcome, code, operation_ref, transaction_id, relation_id, account_id FROM cash_mutation_results WHERE workspace_id = ? AND receipt_id = ? AND result_kind = ?",
            );
            let mut binds = vec![
                Bind::Text(workspace.to_string()),
                Bind::Text(receipt_id.to_string()),
                Bind::Text(kind.to_string()),
            ];
            if let Some(item) = item {
                sql.push_str(" AND item_ref = ?");
                binds.push(Bind::Text(item.to_string()));
            }
            sql.push_str(" ORDER BY id LIMIT 500");
            let rows = select(state, &sql, &binds).await?;
            let items: Vec<Value> = rows
                .iter()
                .map(|row| {
                    json!({
                        "result_kind": text_field(row, "result_kind"),
                        "item_ref": text_field(row, "item_ref"),
                        "outcome": text_field(row, "outcome"),
                        "code": text_field(row, "code"),
                        "operation_ref": text_field(row, "operation_ref"),
                        "transaction_id": text_field(row, "transaction_id"),
                        "relation_id": text_field(row, "relation_id"),
                        "account_id": text_field(row, "account_id"),
                    })
                })
                .collect();
            Ok(json!({ "receipt_id": receipt_id, "kind": kind, "items": items, "count": items.len() }))
        }
    }
}

pub async fn receipt_by_key_path(state: &AppState, workspace: &str, user_id: &str, key: &str) -> FtResult<Value> {
    crate::cash::receipt_by_key(state, workspace, user_id, key)
        .await?
        .ok_or_else(|| FtError::not_found("receipt_not_found"))
}

fn storage(error: sqlx::Error) -> FtError {
    tracing::error!(error = %error, constraint = ?error.as_database_error().map(|db| db.constraint().map(str::to_string)), "storage error");
    FtError::internal("storage_unavailable")
}

/// 邀请预览：按 token 摘要读取未过期的邀请，用于加入前的确认页。
pub async fn invitation_preview(state: &AppState, token: &str) -> FtResult<Value> {
    let digest = ft_core::json::sha256_hex(token);
    let rows = select(
        state,
        "SELECT id, workspace_id, role, cast(expires_at AS TEXT) AS expires_at, accepted_at IS NOT NULL AS accepted FROM workspace_invitations WHERE token_digest = ?",
        &[Bind::Text(digest)],
    )
    .await?;
    let Some(row) = rows.first() else {
        return Err(FtError::not_found("invitation_not_found"));
    };
    Ok(json!({
        "id": text_field(row, "id"),
        "workspace_id": text_field(row, "workspace_id"),
        "role": text_field(row, "role"),
        "expires_at": text_field(row, "expires_at"),
        "accepted": bool_field(row, "accepted"),
    }))
}

/// 当前工作区：成员数、状态与版本，供旧客户端首屏。
pub async fn current_workspace(state: &AppState, workspace: &str) -> FtResult<Value> {
    let rows = select(
        state,
        "SELECT id, name, ledger_seq, cast(created_at AS TEXT) AS created_at FROM workspaces WHERE id = ?",
        &[Bind::Text(workspace.to_string())],
    )
    .await?;
    let Some(row) = rows.first() else {
        return Err(FtError::not_found("workspace_not_found"));
    };
    let members = scalar_i64(
        state,
        "SELECT cast(count(*) AS BIGINT) AS value FROM workspace_memberships WHERE workspace_id = ?",
        &[Bind::Text(workspace.to_string())],
    )
    .await?
    .unwrap_or(0);
    Ok(json!({
        "id": text_field(row, "id"),
        "name": text_field(row, "name"),
        "ledger_seq": row.get("ledger_seq").cloned().unwrap_or(Value::from(0)),
        "rules_version": crate::ledger::version(state, workspace).await?.rules_version,
        "created_at": text_field(row, "created_at"),
        "members": members,
    }))
}

// ---- 批次 3：解析、导入与同步 ----

/// 旧 XLS/XLSX 解析入口：与批次上传共用同一套表头定位与列对位，返回规范化行。
pub async fn parse_workbook(bytes: &[u8], kind: u8) -> FtResult<Value> {
    if kind == 0 {
        ft_import::xlsx_source::guard_archive(bytes)?;
    }
    let document = ft_import::xlsx_source::parse(kind, bytes)?;
    let source_type = document
        .source_type
        .map(|value| value.as_str().to_string())
        .ok_or_else(|| FtError::bad_request("import_source_unknown"))?;
    let rows: Vec<Value> = document
        .rows
        .iter()
        .map(|row| {
            json!({
                "occurred_at": row.occurred_at,
                "amount": row.amount,
                "currency": row.currency,
                "counterparty": row.counterparty,
                "note": row.note,
                "record_type": row.record_type,
                "category": row.category,
            })
        })
        .collect();
    Ok(json!({
        "source_type": source_type,
        "row_count": rows.len(),
        "rows": rows,
        "warnings": document.warnings,
    }))
}

/// 账户币种需求：从批次暂存行统计每个来源账户需要的币种。
pub async fn currency_requirements(state: &AppState, workspace: &str, batch_id: &str) -> FtResult<Value> {
    let rows = select(
        state,
        "SELECT id, source_type, row_count, status, staged_key FROM cash_import_batches WHERE id = ? AND workspace_id = ?",
        &[Bind::Text(batch_id.to_string()), Bind::Text(workspace.to_string())],
    )
    .await?;
    let Some(batch) = rows.first() else {
        return Err(FtError::not_found("import_batch_not_found"));
    };
    let key = batch
        .get("staged_key")
        .and_then(Value::as_str)
        .ok_or_else(|| FtError::new(409, "import_batch_not_uploaded"))?;
    let staged = state.staging.rows(key).ok_or_else(|| FtError::new(410, "import_batch_expired"))?;
    let mut currencies: Vec<String> = staged.iter().map(|row| row.currency.clone()).collect();
    currencies.sort();
    currencies.dedup();
    let accounts = select(
        state,
        "SELECT id, cast(currencies AS TEXT) AS currencies FROM accounts WHERE workspace_id = ? AND active ORDER BY id",
        &[Bind::Text(workspace.to_string())],
    )
    .await
    .unwrap_or_default();
    let items: Vec<Value> = accounts
        .iter()
        .map(|account| {
            let owned: Vec<String> = account
                .get("currencies")
                .and_then(Value::as_str)
                .and_then(|text| serde_json::from_str::<Vec<String>>(text).ok())
                .unwrap_or_default();
            let missing: Vec<String> = currencies.iter().filter(|item| !owned.contains(item)).cloned().collect();
            json!({ "account_id": account.get("id").cloned().unwrap_or(Value::Null), "currencies": owned, "missing": missing })
        })
        .collect();
    Ok(json!({ "batch_id": batch_id, "required": currencies, "accounts": items }))
}

/// 投资事件证据：事件原文 + 已关联的融资关系。
pub async fn investment_evidence(state: &AppState, workspace: &str, event_id: i64) -> FtResult<Value> {
    let rows = select(
        state,
        "SELECT id, account_id, record_type, record_subtype, cast(occurred_at AS TEXT) AS occurred_at, cast(from_amount AS TEXT) AS from_amount, cast(to_amount AS TEXT) AS to_amount, cast(commission AS TEXT) AS commission, currency, from_ticker, to_ticker, note, source_type, record_id, cast(payload AS TEXT) AS payload FROM investment_events WHERE workspace_id = ? AND id = ?",
        &[Bind::Text(workspace.to_string()), Bind::Int(event_id)],
    )
    .await?;
    let Some(event) = rows.first() else {
        return Err(FtError::not_found("investment_event_not_found"));
    };
    let relations = select(
        state,
        "SELECT id, cash_transaction_component_id, direction, status, rule_id FROM cash_investment_funding_relations WHERE workspace_id = ? AND investment_event_id = ? ORDER BY id",
        &[Bind::Text(workspace.to_string()), Bind::Int(event_id)],
    )
    .await?;
    Ok(json!({
        "event": {
            "id": event.get("id").cloned().unwrap_or(Value::Null),
            "account_id": event.get("account_id").cloned().unwrap_or(Value::Null),
            "record_type": text_field(event, "record_type"),
            "record_subtype": text_field(event, "record_subtype"),
            "occurred_at": text_field(event, "occurred_at"),
            "from_amount": money_field(event, "from_amount"),
            "to_amount": money_field(event, "to_amount"),
            "commission": money_field(event, "commission"),
            "currency": text_field(event, "currency"),
            "from_ticker": text_field(event, "from_ticker"),
            "to_ticker": text_field(event, "to_ticker"),
            "note": text_field(event, "note"),
            "source_type": text_field(event, "source_type"),
            "record_id": text_field(event, "record_id"),
            "payload": json_field(event, "payload", json!({})),
        },
        "funding_relations": relations,
    }))
}
