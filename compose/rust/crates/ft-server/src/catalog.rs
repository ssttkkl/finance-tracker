//! 账户与分类的写路径：CLI 与后续 Compose 建账户、维护分类树都用这里。

use ft_core::error::{FtError, FtResult};
use ft_core::time::LedgerTime;
use crate::workspace_access::{WorkspaceAccess, WorkspaceTx};
use serde_json::{json, Value};

use crate::state::AppState;

struct AccountView {
    name: FtResult<String>,
    kind: FtResult<String>,
    active: FtResult<bool>,
    revision: FtResult<i64>,
}

pub async fn update_account(
    state: &AppState,
    access: &WorkspaceAccess,
    account_id: i64,
    name: Option<&str>,
    active: Option<bool>,
) -> FtResult<Value> {
    let workspace = access.workspace.as_str();
    if name.is_none() && active.is_none() {
        return Err(FtError::bad_request("account_patch_empty"));
    }
    let trimmed = name.map(str::trim);
    if let Some(name) = trimmed {
        if name.is_empty() || name.chars().count() > 255 {
            return Err(FtError::bad_request("account_name_invalid"));
        }
    }
    let now = LedgerTime::now();
    let mut map = serde_json::Map::new();
    map.insert("id".to_string(), json!(account_id));
    let mut tx = access.begin_write(state).await?;
    match &mut tx {
        WorkspaceTx::Sqlite(pool) => {
            if let Some(name) = trimmed {
                sqlx::query("UPDATE accounts SET name = ?1, updated_at = ?2, revision = revision + 1 WHERE workspace_id = ?3 AND id = ?4")
                    .bind(name)
                    .bind(now.sqlite_text())
                    .bind(workspace)
                    .bind(account_id)
                    .execute(&mut **pool)
                    .await
                    .map_err(storage)?;
            }
            if let Some(active) = active {
                sqlx::query("UPDATE accounts SET active = ?1, updated_at = ?2, revision = revision + 1 WHERE workspace_id = ?3 AND id = ?4")
                    .bind(active)
                    .bind(now.sqlite_text())
                    .bind(workspace)
                    .bind(account_id)
                    .execute(&mut **pool)
                    .await
                    .map_err(storage)?;
            }
        }
        WorkspaceTx::Postgres(pool) => {
            if let Some(name) = trimmed {
                sqlx::query("UPDATE accounts SET name = $1, updated_at = $2::timestamptz, revision = revision + 1 WHERE workspace_id = $3 AND id = $4")
                    .bind(name)
                    .bind(now.sqlite_text())
                    .bind(workspace)
                    .bind(account_id)
                    .execute(&mut **pool)
                    .await
                    .map_err(storage)?;
            }
            if let Some(active) = active {
                sqlx::query("UPDATE accounts SET active = $1, updated_at = $2::timestamptz, revision = revision + 1 WHERE workspace_id = $3 AND id = $4")
                    .bind(active)
                    .bind(now.sqlite_text())
                    .bind(workspace)
                    .bind(account_id)
                    .execute(&mut **pool)
                    .await
                    .map_err(storage)?;
            }
        }
    }
    let view = match &mut tx {
        WorkspaceTx::Sqlite(pool) => {
            let row = sqlx::query("SELECT name, type, active, revision FROM accounts WHERE workspace_id = ?1 AND id = ?2")
                .bind(workspace)
                .bind(account_id)
                .fetch_optional(&mut **pool)
                .await
                .map_err(storage)?;
            row.map(|row| AccountView {
                name: ft_store::rows::get_str(&row, "name"),
                kind: ft_store::rows::get_str(&row, "type"),
                active: ft_store::rows::get_bool(&row, "active"),
                revision: ft_store::rows::get_i64(&row, "revision"),
            })
        }
        WorkspaceTx::Postgres(pool) => {
            let row = sqlx::query("SELECT name, type, active, revision::bigint AS revision FROM accounts WHERE workspace_id = $1 AND id = $2")
                .bind(workspace)
                .bind(account_id)
                .fetch_optional(&mut **pool)
                .await
                .map_err(storage)?;
            row.map(|row| AccountView {
                name: ft_store::rows::get_str(&row, "name"),
                kind: ft_store::rows::get_str(&row, "type"),
                active: ft_store::rows::get_bool(&row, "active"),
                revision: ft_store::rows::get_i64(&row, "revision"),
            })
        }
    };
    let Some(view) = view else {
        return Err(FtError::not_found("account_not_found"));
    };
    map.insert("name".to_string(), json!(view.name?));
    map.insert("type".to_string(), json!(view.kind?));
    map.insert("active".to_string(), json!(view.active?));
    map.insert("revision".to_string(), json!(view.revision?));
    tx.publish(workspace).await?;
    Ok(Value::Object(map))
}

/// 规范化名：MV 用 trim + 小写做兄弟唯一性判断（完整 python 语义在 `ft-core` 里，这里够用）。
fn normalized(name: &str) -> String {
    name.trim().to_lowercase()
}

fn checked_order(value: i64) -> FtResult<i32> {
    i32::try_from(value).map_err(|_| {
        FtError::bad_request("payload_invalid").with_details(json!({"field":"sort_order"}))
    })
}

pub async fn create_category(
    state: &AppState,
    access: &WorkspaceAccess,
    name: &str,
    parent_id: Option<&str>,
    description: Option<&str>,
    sort_order: i64,
) -> FtResult<Value> {
    let workspace = access.workspace.as_str();
    let sort_order = checked_order(sort_order)?;
    let name = name.trim();
    if name.is_empty() || name.chars().count() > 40 {
        return Err(FtError::bad_request("category_name_invalid"));
    }
    let mut tx = access.begin_write(state).await?;
    let (parent_path, parent_scope, depth) = match parent_id {
        None => (String::new(), String::new(), 1i64),
        Some(parent) => {
            let found = match &mut tx {
                WorkspaceTx::Sqlite(pool) => {
                    let row = sqlx::query("SELECT category_path, depth FROM cash_categories WHERE workspace_id = ?1 AND id = ?2")
                        .bind(workspace)
                        .bind(parent)
                        .fetch_optional(&mut **pool)
                        .await
                        .map_err(storage)?;
                    match row {
                        Some(row) => Some((
                            ft_store::rows::get_str(&row, "category_path")?,
                            ft_store::rows::get_i64(&row, "depth")?,
                        )),
                        None => None,
                    }
                }
                WorkspaceTx::Postgres(pool) => {
                    let row = sqlx::query("SELECT category_path, depth::bigint AS depth FROM cash_categories WHERE workspace_id = $1 AND id = $2")
                        .bind(workspace)
                        .bind(parent)
                        .fetch_optional(&mut **pool)
                        .await
                        .map_err(storage)?;
                    match row {
                        Some(row) => Some((
                            ft_store::rows::get_str(&row, "category_path")?,
                            ft_store::rows::get_i64(&row, "depth")?,
                        )),
                        None => None,
                    }
                }
            };

            let Some((path, depth)) = found else {
                return Err(FtError::not_found("category_parent_not_found"));
            };
            if depth >= 5 {
                return Err(FtError::bad_request("category_depth_exceeded"));
            }
            (path, parent.to_string(), depth + 1)
        }
    };
    let id = uuid::Uuid::new_v4().to_string();
    let path = format!("{parent_path}/{}", normalized(name));
    let now = LedgerTime::now();
    let sqlite = "INSERT INTO cash_categories (id, workspace_id, parent_id, parent_scope_key, name, normalized_name, description, category_path, depth, sort_order, revision, created_at, updated_at) VALUES (?1, ?2, ?3, ?4, ?5, ?6, ?7, ?8, ?9, ?10, 1, ?11, ?11)";
    let postgres = "INSERT INTO cash_categories (id, workspace_id, parent_id, parent_scope_key, name, normalized_name, description, category_path, depth, sort_order, revision, created_at, updated_at) VALUES ($1, $2, $3, $4, $5, $6, $7, $8, $9, $10, 1, $11::timestamptz, $11::timestamptz)";
    match &mut tx {
        WorkspaceTx::Sqlite(pool) => {
            sqlx::query(sqlite)
                .bind(&id)
                .bind(workspace)
                .bind(parent_id)
                .bind(&parent_scope)
                .bind(name)
                .bind(normalized(name))
                .bind(description)
                .bind(&path)
                .bind(depth)
                .bind(sort_order)
                .bind(now.sqlite_text())
                .execute(&mut **pool)
                .await
                .map_err(storage)?;
        }
        WorkspaceTx::Postgres(pool) => {
            sqlx::query(postgres)
                .bind(&id)
                .bind(workspace)
                .bind(parent_id)
                .bind(&parent_scope)
                .bind(name)
                .bind(normalized(name))
                .bind(description)
                .bind(&path)
                .bind(depth)
                .bind(sort_order)
                .bind(now.sqlite_text())
                .execute(&mut **pool)
                .await
                .map_err(storage)?;
        }
    }
    publish_categories(tx, workspace).await?;
    Ok(json!({
        "id": id,
        "name": name,
        "parent_id": parent_id,
        "category_path": path,
        "depth": depth,
        "sort_order": sort_order,
    }))
}

pub async fn update_category(
    state: &AppState,
    access: &WorkspaceAccess,
    category_id: &str,
    name: Option<&str>,
    description: Option<&str>,
    sort_order: Option<i64>,
) -> FtResult<Value> {
    let workspace = access.workspace.as_str();
    let sort_order = sort_order.map(checked_order).transpose()?;
    let mut tx = access.begin_write(state).await?;
    if name.is_none() && description.is_none() && sort_order.is_none() {
        return Err(FtError::bad_request("category_patch_empty"));
    }
    let trimmed = name.map(str::trim);
    if let Some(name) = trimmed {
        if name.is_empty() || name.chars().count() > 40 {
            return Err(FtError::bad_request("category_name_invalid"));
        }
        let children = match &mut tx {
            WorkspaceTx::Sqlite(pool) => sqlx::query_scalar::<_, i64>(
                "SELECT count(*) FROM cash_categories WHERE workspace_id = ?1 AND parent_id = ?2",
            )
            .bind(workspace)
            .bind(category_id)
            .fetch_one(&mut **pool)
            .await
            .map_err(storage)?,
            WorkspaceTx::Postgres(pool) => sqlx::query_scalar::<_, i64>(
                "SELECT count(*) FROM cash_categories WHERE workspace_id = $1 AND parent_id = $2",
            )
            .bind(workspace)
            .bind(category_id)
            .fetch_one(&mut **pool)
            .await
            .map_err(storage)?,
        };
        if children > 0 {
            return Err(FtError::conflict("category_has_children"));
        }
    }
    let now = LedgerTime::now();
    let new_path = match trimmed {
        Some(name) => {
            let parent_scope = match &mut tx {
                WorkspaceTx::Sqlite(pool) => sqlx::query_scalar::<_, Option<String>>(
                    "SELECT (SELECT parent.category_path FROM cash_categories parent WHERE parent.workspace_id = cash_categories.workspace_id AND parent.id = cash_categories.parent_id) FROM cash_categories WHERE workspace_id = ?1 AND id = ?2",
                )
                .bind(workspace)
                .bind(category_id)
                .fetch_optional(&mut **pool)
                .await
                .map_err(storage)?
                .flatten(),
                WorkspaceTx::Postgres(pool) => sqlx::query_scalar::<_, Option<String>>(
                    "SELECT (SELECT parent.category_path FROM cash_categories parent WHERE parent.workspace_id = cash_categories.workspace_id AND parent.id = cash_categories.parent_id) FROM cash_categories WHERE workspace_id = $1 AND id = $2",
                )
                .bind(workspace)
                .bind(category_id)
                .fetch_optional(&mut **pool)
                .await
                .map_err(storage)?
                .flatten(),
            };
            format!("{}/{}", parent_scope.unwrap_or_default(), normalized(name))
        }
        None => String::new(),
    };
    match &mut tx {
        WorkspaceTx::Sqlite(pool) => {
            if let Some(name) = trimmed {
                sqlx::query("UPDATE cash_categories SET name = ?1, normalized_name = ?2, category_path = ?3, updated_at = ?4, revision = revision + 1 WHERE workspace_id = ?5 AND id = ?6")
                    .bind(name)
                    .bind(normalized(name))
                    .bind(&new_path)
                    .bind(now.sqlite_text())
                    .bind(workspace)
                    .bind(category_id)
                    .execute(&mut **pool)
                    .await
                    .map_err(storage)?;
            }
            if let Some(description) = description {
                sqlx::query("UPDATE cash_categories SET description = ?1, updated_at = ?2, revision = revision + 1 WHERE workspace_id = ?3 AND id = ?4")
                    .bind(description)
                    .bind(now.sqlite_text())
                    .bind(workspace)
                    .bind(category_id)
                    .execute(&mut **pool)
                    .await
                    .map_err(storage)?;
            }
            if let Some(sort_order) = sort_order {
                sqlx::query("UPDATE cash_categories SET sort_order = ?1, updated_at = ?2, revision = revision + 1 WHERE workspace_id = ?3 AND id = ?4")
                    .bind(sort_order)
                    .bind(now.sqlite_text())
                    .bind(workspace)
                    .bind(category_id)
                    .execute(&mut **pool)
                    .await
                    .map_err(storage)?;
            }
        }
        WorkspaceTx::Postgres(pool) => {
            if let Some(name) = trimmed {
                sqlx::query("UPDATE cash_categories SET name = $1, normalized_name = $2, category_path = $3, updated_at = $4::timestamptz, revision = revision + 1 WHERE workspace_id = $5 AND id = $6")
                    .bind(name)
                    .bind(normalized(name))
                    .bind(&new_path)
                    .bind(now.sqlite_text())
                    .bind(workspace)
                    .bind(category_id)
                    .execute(&mut **pool)
                    .await
                    .map_err(storage)?;
            }
            if let Some(description) = description {
                sqlx::query("UPDATE cash_categories SET description = $1, updated_at = $2::timestamptz, revision = revision + 1 WHERE workspace_id = $3 AND id = $4")
                    .bind(description)
                    .bind(now.sqlite_text())
                    .bind(workspace)
                    .bind(category_id)
                    .execute(&mut **pool)
                    .await
                    .map_err(storage)?;
            }
            if let Some(sort_order) = sort_order {
                sqlx::query("UPDATE cash_categories SET sort_order = $1, updated_at = $2::timestamptz, revision = revision + 1 WHERE workspace_id = $3 AND id = $4")
                    .bind(sort_order)
                    .bind(now.sqlite_text())
                    .bind(workspace)
                    .bind(category_id)
                    .execute(&mut **pool)
                    .await
                    .map_err(storage)?;
            }
        }
    }
    let view = match &mut tx {
        WorkspaceTx::Sqlite(pool) => {
            let row = sqlx::query("SELECT id, parent_id, name, category_path, depth, sort_order, revision, description FROM cash_categories WHERE workspace_id = ?1 AND id = ?2")
                .bind(workspace)
                .bind(category_id)
                .fetch_optional(&mut **pool)
                .await
                .map_err(storage)?;
            decode_category(row)?
        }
        WorkspaceTx::Postgres(pool) => {
            let row = sqlx::query("SELECT id, parent_id, name, category_path, depth::bigint AS depth, sort_order::bigint AS sort_order, revision::bigint AS revision, description FROM cash_categories WHERE workspace_id = $1 AND id = $2")
                .bind(workspace)
                .bind(category_id)
                .fetch_optional(&mut **pool)
                .await
                .map_err(storage)?;
            decode_category(row)?
        }
    };
    let Some(view) = view else {
        return Err(FtError::not_found("category_not_found"));
    };
    publish_categories(tx, workspace).await?;
    Ok(view)
}

fn decode_category<R>(row: Option<R>) -> FtResult<Option<Value>>
where
    R: ft_store::Row,
    for<'a> String: sqlx::Decode<'a, R::Database> + sqlx::Type<R::Database>,
    for<'a> Option<String>: sqlx::Decode<'a, R::Database> + sqlx::Type<R::Database>,
    for<'a> i64: sqlx::Decode<'a, R::Database> + sqlx::Type<R::Database>,
    for<'a> i32: sqlx::Decode<'a, R::Database> + sqlx::Type<R::Database>,
    for<'a> &'a str: sqlx::ColumnIndex<R>,
{
    let Some(row) = row else { return Ok(None) };
    Ok(Some(json!({
        "id": ft_store::rows::get_str(&row, "id")?,
        "parent_id": ft_store::rows::get_opt_str(&row, "parent_id")?,
        "name": ft_store::rows::get_str(&row, "name")?,
        "category_path": ft_store::rows::get_str(&row, "category_path")?,
        "depth": ft_store::rows::get_i64(&row, "depth")?,
        "sort_order": ft_store::rows::get_i64(&row, "sort_order")?,
        "revision": ft_store::rows::get_i64(&row, "revision")?,
        "description": ft_store::rows::get_opt_str(&row, "description")?,
    })))
}

fn storage(error: sqlx::Error) -> FtError {
    crate::cash::storage(error)
}

pub(crate) async fn require_account(
    tx: &mut WorkspaceTx,
    workspace: &str,
    id: i64,
) -> FtResult<bool> {
    const QUERY: &str = "SELECT active FROM accounts WHERE workspace_id=$1 AND id=$2";
    match tx {
        WorkspaceTx::Sqlite(db) => {
            sqlx::query_scalar(QUERY)
                .bind(workspace)
                .bind(id)
                .fetch_optional(&mut **db)
                .await
        }
        WorkspaceTx::Postgres(db) => {
            sqlx::query_scalar(QUERY)
                .bind(workspace)
                .bind(id)
                .fetch_optional(&mut **db)
                .await
        }
    }
    .map_err(storage)?
    .ok_or_else(|| FtError::not_found("account_not_found"))
}

pub async fn delete_account(
    state: &AppState,
    access: &WorkspaceAccess,
    id: i64,
) -> FtResult<Value> {
    let mut tx = access.begin_write(state).await?;
    let workspace = &access.workspace;
    let active = require_account(&mut tx, workspace, id).await?;
    const USAGE:&str="SELECT
        (SELECT count(*) FROM cash_transactions t WHERE t.workspace_id=$1 AND (t.account_id=$2 OR EXISTS
          (SELECT 1 FROM cash_transaction_components c WHERE c.workspace_id=t.workspace_id AND c.cash_transaction_id=t.id AND c.account_id=$2))) +
        (SELECT count(*) FROM investment_events WHERE workspace_id=$1 AND account_id=$2)";
    let used: i64 = match &mut tx {
        WorkspaceTx::Sqlite(db) => {
            sqlx::query_scalar(USAGE)
                .bind(workspace)
                .bind(id)
                .fetch_one(&mut **db)
                .await
        }
        WorkspaceTx::Postgres(db) => {
            sqlx::query_scalar(USAGE)
                .bind(workspace)
                .bind(id)
                .fetch_one(&mut **db)
                .await
        }
    }
    .map_err(storage)?;
    if used > 0 {
        return Err(FtError::conflict("account_in_use").with_details(json!({"transactions":used})));
    }
    if active {
        return Err(FtError::conflict("account_active"));
    }
    if tx.execute("DELETE FROM accounts WHERE workspace_id=$1 AND id=CAST(CAST($2 AS TEXT) AS BIGINT) AND NOT active",
        &[workspace,&id.to_string()]).await?!=1{return Err(FtError::conflict("account_changed"))}
    tx.publish(workspace).await?;
    Ok(json!({"deleted":id}))
}

pub async fn delete_category(
    state: &AppState,
    access: &WorkspaceAccess,
    id: &str,
) -> FtResult<Value> {
    let mut tx = access.begin_write(state).await?;
    let workspace = &access.workspace;
    const USAGE: &str = "SELECT
        (SELECT count(*) FROM cash_categories WHERE workspace_id=$1 AND parent_id=$2),
        (SELECT count(*) FROM cash_transactions t WHERE t.workspace_id=$1 AND t.deleted_at IS NULL AND
         (t.category_id=$2 OR EXISTS (SELECT 1 FROM cash_entry_members m
          JOIN cash_entries e ON e.workspace_id=m.workspace_id AND e.id=m.entry_id
          WHERE m.workspace_id=t.workspace_id AND m.transaction_id=t.id AND e.category_id=$2))),
        (EXISTS (SELECT 1 FROM cash_transactions WHERE workspace_id=$1 AND category_id=$2) OR
         EXISTS (SELECT 1 FROM cash_entries WHERE workspace_id=$1 AND category_id=$2) OR
         EXISTS (SELECT 1 FROM cash_entry_members WHERE workspace_id=$1 AND standalone_values ->> 'category_id'=$2))";
    let (children, used, referenced): (i64, i64, bool) = match &mut tx {
        WorkspaceTx::Sqlite(db) => {
            sqlx::query_as(USAGE)
                .bind(workspace)
                .bind(id)
                .fetch_one(&mut **db)
                .await
        }
        WorkspaceTx::Postgres(db) => {
            sqlx::query_as(USAGE)
                .bind(workspace)
                .bind(id)
                .fetch_one(&mut **db)
                .await
        }
    }
    .map_err(storage)?;
    if children > 0 {
        return Err(
            FtError::conflict("category_has_children").with_details(json!({"children":children}))
        );
    }
    if referenced {
        return Err(FtError::conflict("category_in_use").with_details(json!({"transactions":used})));
    }
    if tx
        .execute(
            "DELETE FROM cash_categories WHERE workspace_id=$1 AND id=$2",
            &[workspace, id],
        )
        .await?
        != 1
    {
        return Err(FtError::not_found("category_not_found"));
    }
    publish_categories(tx, workspace).await?;
    Ok(json!({"deleted":id}))
}

pub async fn reorder_category(
    state: &AppState,
    access: &WorkspaceAccess,
    id: &str,
    body: &Value,
) -> FtResult<Value> {
    let order = body
        .get("sort_order")
        .and_then(Value::as_i64)
        .ok_or_else(|| {
            FtError::bad_request("payload_invalid").with_details(json!({"field":"sort_order"}))
        })?;
    update_category(state, access, id, None, None, Some(order)).await?;
    Ok(json!({"id":id,"sort_order":order}))
}

async fn publish_categories(mut tx: WorkspaceTx, workspace: &str) -> FtResult<()> {
    tx.execute(
        "INSERT INTO cash_category_states (workspace_id, revision, updated_at)
         VALUES ($1, 1, CURRENT_TIMESTAMP)
         ON CONFLICT (workspace_id) DO UPDATE SET
         revision=cash_category_states.revision+1, updated_at=CURRENT_TIMESTAMP",
        &[workspace],
    ).await?;
    tx.publish(workspace).await
}
