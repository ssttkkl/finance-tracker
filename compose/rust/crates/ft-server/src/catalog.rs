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

pub(crate) async fn change_account(
    tx: &mut WorkspaceTx, workspace: &str, id: i64, name: Option<&str>,
    active: Option<bool>, currencies: Option<&[String]>,
) -> FtResult<()> {
    let now = LedgerTime::now();
    let currencies = currencies.map(|values| json!(values).to_string());
    macro_rules! update {
        ($db:expr, $sql:literal, $time:expr) => {
            sqlx::query($sql).bind(name).bind(active).bind(currencies).bind($time)
                .bind(workspace).bind(id).execute(&mut **$db).await.map_err(crate::ledger::account_error)?.rows_affected()
        };
    }
    let changed = match tx {
        WorkspaceTx::Sqlite(db) => update!(db, "UPDATE accounts SET name=COALESCE(?1,name),
            active=COALESCE(?2,active), currencies=COALESCE(?3,currencies), updated_at=?4,
            revision=revision+1 WHERE workspace_id=?5 AND id=?6", now.sqlite_text()),
        WorkspaceTx::Postgres(db) => update!(db, "UPDATE accounts SET name=COALESCE($1,name),
            active=COALESCE($2,active), currencies=COALESCE($3::json,currencies), updated_at=$4::timestamptz,
            revision=revision+1 WHERE workspace_id=$5 AND id=$6", now.wire_text()),
    };
    if changed != 1 { return Err(FtError::not_found("account_not_found")); }
    Ok(())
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
    let mut map = serde_json::Map::new();
    map.insert("id".to_string(), json!(account_id));
    let mut tx = access.begin_write(state).await?;
    change_account(&mut tx, workspace, account_id, trimmed, active, None).await?;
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
    remove_account(&mut tx, workspace, id, active).await?;
    tx.publish(workspace).await?;
    Ok(json!({"deleted":id}))
}

pub(crate) async fn account_usage(tx: &mut WorkspaceTx, workspace: &str, id: i64) -> FtResult<(i64,bool)> {
    const USAGE:&str="SELECT
        (SELECT count(*) FROM cash_transactions t WHERE t.workspace_id=$1 AND (t.account_id=$2 OR EXISTS
          (SELECT 1 FROM cash_transaction_components c WHERE c.workspace_id=t.workspace_id AND c.cash_transaction_id=t.id AND c.account_id=$2))) +
        (SELECT count(*) FROM investment_events WHERE workspace_id=$1 AND account_id=$2),
        (EXISTS (SELECT 1 FROM statement_account_mappings WHERE workspace_id=$1 AND account_id=$2)
        OR EXISTS (SELECT 1 FROM account_aliases WHERE workspace_id=$1 AND account_id=$2)
        OR EXISTS (SELECT 1 FROM sync_cursors WHERE workspace_id=$1 AND account_id=$2))";
    let used = match tx {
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
    Ok(used)
}

pub(crate) async fn remove_account(tx: &mut WorkspaceTx, workspace: &str, id: i64, active: bool) -> FtResult<()> {
    let (used, linked) = account_usage(tx, workspace, id).await?;
    if used > 0 || linked {
        return Err(FtError::conflict("account_in_use").with_details(json!({"transactions":used})));
    }
    if active {
        return Err(FtError::conflict("account_active"));
    }
    if tx.execute("DELETE FROM accounts WHERE workspace_id=$1 AND id=CAST(CAST($2 AS TEXT) AS BIGINT) AND NOT active",
        &[workspace,&id.to_string()]).await?!=1{return Err(FtError::conflict("account_changed"))}
    Ok(())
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

pub(crate) async fn publish_categories(mut tx: WorkspaceTx, workspace: &str) -> FtResult<()> {
    tx.execute(
        "INSERT INTO cash_category_states (workspace_id, revision, updated_at)
         VALUES ($1, 1, CURRENT_TIMESTAMP)
         ON CONFLICT (workspace_id) DO UPDATE SET
         revision=cash_category_states.revision+1, updated_at=CURRENT_TIMESTAMP",
        &[workspace],
    ).await?;
    tx.publish(workspace).await
}
