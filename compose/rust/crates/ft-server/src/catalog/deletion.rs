use super::{publish_categories, storage, AppState, WorkspaceAccess, WorkspaceTx};
use axum::body::{to_bytes, Body};
use ft_core::{FtError, FtResult};
use serde::Deserialize;
use serde_json::{json, Value};

#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
struct Confirmation {
    confirmed: bool,
    expected_revision: i64,
    expected_category_revision: i64,
    expected_usage_count: i64,
}

async fn confirmation(body: Body) -> FtResult<Option<Confirmation>> {
    let invalid = || FtError::bad_request("payload_invalid");
    let bytes = to_bytes(body, 4096).await.map_err(|_| invalid())?;
    if bytes.is_empty() {
        return Ok(None);
    }
    // 旧入口只允许空对象。缺字段或明确取消不能降级成直接删除。
    if !bytes
        .iter()
        .find(|b| !b.is_ascii_whitespace())
        .is_some_and(|b| *b == b'{')
    {
        return Err(invalid());
    }
    if let Ok(c) = serde_json::from_slice::<Confirmation>(&bytes) {
        return c.confirmed.then_some(Some(c)).ok_or_else(invalid);
    }
    match serde_json::from_slice(&bytes) {
        Ok(Value::Object(fields)) if fields.is_empty() => Ok(None),
        _ => Err(invalid()),
    }
}

struct Impact {
    revision: i64,
    category_revision: i64,
    children: i64,
    used: i64,
    referenced: bool,
}

impl Impact {
    fn view(&self, id: &str) -> Value {
        json!({"category_id":id, "revision":self.revision,"category_revision":self.category_revision,
               "child_count":self.children, "direct_usage_count":self.used,
               "children":self.children, "transactions":self.used,
               "deletable": self.children == 0 && !self.referenced})
    }
}

// 同一流水可能同时保留来源分类和当前收支分类。独立恢复值只阻止直接删除。
// 先合并命中 ID，再排除已删除流水，避免新库缺统计信息时按工作区交叉连接收支和流水。
macro_rules! impact_query { ($entries:literal) => {concat!("SELECT
    CAST(COALESCE(s.revision,0) AS BIGINT), CAST(c.revision AS BIGINT),
    (SELECT count(*) FROM cash_categories WHERE workspace_id=$1 AND parent_id=$2),
    (SELECT count(*) FROM (
        SELECT id FROM cash_transactions WHERE workspace_id=$1 AND category_id=$2
        UNION
        SELECT transaction_id FROM cash_entry_members WHERE workspace_id=$1 AND entry_id ",$entries,"
        EXCEPT
        SELECT id FROM cash_transactions WHERE workspace_id=$1 AND deleted_at IS NOT NULL
    ) AS affected),
    (EXISTS (SELECT 1 FROM cash_transactions WHERE workspace_id=$1 AND category_id=$2) OR
     EXISTS (SELECT 1 FROM cash_entries WHERE workspace_id=$1 AND category_id=$2) OR
     EXISTS (SELECT 1 FROM cash_entry_members WHERE workspace_id=$1 AND standalone_values ->> 'category_id'=$2) OR
     EXISTS (SELECT 1 FROM cash_transactions WHERE workspace_id=$1 AND manual_overrides ->> 'category_id'=$2))
    FROM cash_categories c LEFT JOIN cash_category_states s ON s.workspace_id=c.workspace_id
    WHERE c.workspace_id=$1 AND c.id=$2")}; }

const IMPACT: &str = impact_query!("IN (SELECT id FROM cash_entries WHERE workspace_id=$1 AND category_id=$2)");
const PG_IMPACT: &str = impact_query!("= ANY(ARRAY(SELECT id FROM cash_entries WHERE workspace_id=$1 AND category_id=$2))");

async fn read(tx: &mut WorkspaceTx, workspace: &str, id: &str) -> FtResult<Impact> {
    let (revision, category_revision, children, used, referenced): (i64, i64, i64, i64, bool) =
        match tx {
            WorkspaceTx::Sqlite(db) => {
                sqlx::query_as(IMPACT)
                    .bind(workspace)
                    .bind(id)
                    .fetch_optional(&mut **db)
                    .await
            }
            WorkspaceTx::Postgres(db) => {
                sqlx::query_as(PG_IMPACT)
                    .bind(workspace)
                    .bind(id)
                    .fetch_optional(&mut **db)
                    .await
            }
        }
        .map_err(storage)?
        .ok_or_else(|| FtError::not_found("category_not_found"))?;
    Ok(Impact {
        revision,
        category_revision,
        children,
        used,
        referenced,
    })
}

pub(crate) async fn impact(
    state: &AppState,
    access: &WorkspaceAccess,
    id: &str,
) -> FtResult<Value> {
    let (mut tx, _) = access.begin_read(state).await?;
    let result = read(&mut tx, &access.workspace, id).await?;
    tx.commit().await?;
    Ok(result.view(id))
}

const SQLITE_CLEAR: [&str;3] = [
    "UPDATE cash_transactions SET row_revision=row_revision+1,
     manual_overrides=json_set(COALESCE(NULLIF(manual_overrides,'null'),'{}'),'$.category_id',NULL),
     category_id=NULLIF(category_id,$2)
     WHERE workspace_id=$1 AND (category_id=$2 OR manual_overrides ->> 'category_id'=$2)",
    "UPDATE cash_entries SET category_id=NULL, revision=revision+1,
     manual_fields=CASE WHEN EXISTS(SELECT 1 FROM json_each(manual_fields) WHERE value='category_id')
         THEN manual_fields ELSE json_insert(manual_fields,'$[#]','category_id') END
     WHERE workspace_id=$1 AND category_id=$2",
    "UPDATE cash_entry_members SET standalone_values=json_set(standalone_values,'$.category_id',NULL),
     standalone_manual_fields=CASE WHEN EXISTS(SELECT 1 FROM json_each(standalone_manual_fields) WHERE value='category_id')
         THEN standalone_manual_fields ELSE json_insert(standalone_manual_fields,'$[#]','category_id') END
     WHERE workspace_id=$1 AND standalone_values ->> 'category_id'=$2",
];

const PG_CLEAR: [&str;3] = [
    "UPDATE cash_transactions SET row_revision=row_revision+1,
     manual_overrides=(COALESCE(NULLIF(manual_overrides::jsonb,'null'::jsonb),'{}'::jsonb)
         || jsonb_build_object('category_id',NULL))::json,
     category_id=NULLIF(category_id,$2)
     WHERE workspace_id=$1 AND (category_id=$2 OR manual_overrides ->> 'category_id'=$2)",
    "UPDATE cash_entries SET category_id=NULL, revision=revision+1,
     manual_fields=CASE WHEN manual_fields::jsonb ? 'category_id' THEN manual_fields
         ELSE (manual_fields::jsonb || jsonb_build_array('category_id'))::json END
     WHERE workspace_id=$1 AND category_id=$2",
    "UPDATE cash_entry_members SET standalone_values=jsonb_set(standalone_values::jsonb,'{category_id}','null'::jsonb)::json,
     standalone_manual_fields=CASE WHEN standalone_manual_fields::jsonb ? 'category_id' THEN standalone_manual_fields
         ELSE (standalone_manual_fields::jsonb || jsonb_build_array('category_id'))::json END
     WHERE workspace_id=$1 AND standalone_values ->> 'category_id'=$2",
];

pub(crate) async fn remove(
    state: &AppState,
    access: &WorkspaceAccess,
    id: &str,
    body: Body,
) -> FtResult<Value> {
    let confirmation = confirmation(body).await?;
    let workspace = access.workspace.as_str();
    let mut tx = access.begin_write(state).await?;
    let impact = read(&mut tx, workspace, id).await?;
    if let Some(c) = &confirmation {
        if c.expected_revision != impact.revision
            || c.expected_category_revision != impact.category_revision
            || c.expected_usage_count != impact.used
        {
            return Err(
                FtError::conflict("category.revision_conflict").with_details(impact.view(id))
            );
        }
    }
    if impact.children > 0 {
        let code = if confirmation.is_some() {
            "category.has_children"
        } else {
            "category_has_children"
        };
        return Err(FtError::conflict(code).with_details(impact.view(id)));
    }
    if impact.referenced {
        if confirmation.is_none() {
            return Err(FtError::conflict("category_in_use").with_details(impact.view(id)));
        }
        let statements = match &tx {
            WorkspaceTx::Sqlite(_) => SQLITE_CLEAR,
            WorkspaceTx::Postgres(_) => PG_CLEAR,
        };
        for sql in statements {
            tx.execute(sql, &[workspace, id]).await?;
        }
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
    let revision = impact
        .revision
        .checked_add(1)
        .ok_or_else(|| FtError::conflict("category.revision_conflict"))?;
    publish_categories(tx, workspace).await?;
    Ok(
        json!({"deleted":id,"category_id":id,"revision":revision,"cleared_transaction_count":impact.used}),
    )
}
