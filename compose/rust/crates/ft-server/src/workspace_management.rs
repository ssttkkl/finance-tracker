use crate::{
    workspace_access::{AdminWorkspace, WorkspaceTx},
    ApiResult, AppState,
};
use axum::{extract::State, Json};
use ft_contracts::auth::{DeletedWorkspace, RenamedWorkspace, SessionState, WorkspaceName};
use ft_core::{FtError, FtResult};
use serde_json::{json, value::RawValue};

fn storage(_: sqlx::Error) -> FtError {
    FtError::internal("storage_unavailable")
}

// 只允许具名字段。直接反序列化结构体也会接受按字段顺序排列的数组。
fn requested_name(raw: &RawValue) -> FtResult<String> {
    let invalid = || FtError::bad_request("payload_invalid").with_details(json!({"field":"name"}));
    if !raw.get().trim_start().starts_with('{') {
        return Err(invalid());
    }
    let input: WorkspaceName = serde_json::from_str(raw.get()).map_err(|_| invalid())?;
    Ok(input.name)
}

pub(crate) async fn rename_workspace(
    State(state): State<AppState>,
    admin: AdminWorkspace,
    Json(body): Json<Box<RawValue>>,
) -> ApiResult<RenamedWorkspace> {
    let input = requested_name(&body)?;
    let name = crate::auth::workspace_name(&input)?;
    let (mut tx, _) = admin.begin(&state).await?;
    tx.execute(
        "UPDATE workspaces SET name = $1 WHERE id = $2",
        &[name, &admin.workspace],
    )
    .await?;
    let SessionState {
        user,
        workspaces,
        active_workspace_id,
    } = tx.session(&admin, false).await?;
    tx.commit().await?;
    Ok(Json(RenamedWorkspace {
        user,
        workspaces,
        active_workspace_id,
        id: admin.workspace,
        name: name.to_owned(),
    }))
}

pub(crate) async fn delete_workspace(
    State(state): State<AppState>,
    admin: AdminWorkspace,
    Json(body): Json<Box<RawValue>>,
) -> ApiResult<DeletedWorkspace> {
    let confirmation = requested_name(&body)?;
    let (mut tx, name) = admin.begin(&state).await?;
    if name != confirmation {
        return Err(FtError::conflict("workspace_name_mismatch").into());
    }
    let workspace = &admin.workspace;
    tx.execute(
        "UPDATE user_sessions SET active_workspace_id = NULL WHERE active_workspace_id = $1",
        &[workspace],
    )
    .await?;
    purge_workspace(&mut tx, workspace).await?;
    tx.execute("DELETE FROM workspaces WHERE id = $1", &[workspace])
        .await?;
    let SessionState {
        user,
        workspaces,
        active_workspace_id,
    } = tx.session(&admin, true).await?;
    tx.commit().await?;
    Ok(Json(DeletedWorkspace {
        user,
        workspaces,
        active_workspace_id,
        deleted: admin.workspace,
    }))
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

async fn purge_workspace(tx: &mut WorkspaceTx, workspace: &str) -> FtResult<()> {
    match tx {
        WorkspaceTx::Sqlite(tx) => {
            for table in WORKSPACE_PURGE_ORDER {
                sqlx::query(sqlx::AssertSqlSafe(format!(
                    "DELETE FROM {table} WHERE workspace_id = ?1"
                )))
                .bind(workspace)
                .execute(&mut **tx)
                .await
                .map_err(storage)?;
            }
            for _ in 0..32 {
                let affected = sqlx::query(CATEGORY_LEAVES)
                    .bind(workspace)
                    .bind(workspace)
                    .execute(&mut **tx)
                    .await
                    .map_err(storage)?
                    .rows_affected();
                if affected == 0 {
                    break;
                }
            }
        }
        WorkspaceTx::Postgres(tx) => {
            for table in WORKSPACE_PURGE_ORDER {
                sqlx::query(sqlx::AssertSqlSafe(format!(
                    "DELETE FROM {table} WHERE workspace_id = $1"
                )))
                .bind(workspace)
                .execute(&mut **tx)
                .await
                .map_err(storage)?;
            }
            for _ in 0..32 {
                let affected = sqlx::query(CATEGORY_LEAVES_PG)
                    .bind(workspace)
                    .bind(workspace)
                    .execute(&mut **tx)
                    .await
                    .map_err(storage)?
                    .rows_affected();
                if affected == 0 {
                    break;
                }
            }
        }
    }
    Ok(())
}
