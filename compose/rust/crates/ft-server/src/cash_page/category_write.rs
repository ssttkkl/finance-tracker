use super::{snapshot::Snapshot, AppState};
use crate::{
    catalog::publish_categories,
    workspace_access::{WorkspaceAccess, WorkspaceTx},
};
use axum::{extract::rejection::JsonRejection, Json};
use ft_contracts::cash_ledger::CashCategory;
use ft_core::{FtError, FtResult};
use serde::{Deserialize, Deserializer};
use serde_json::{json, Value};

pub(crate) type EditInput = Result<Json<Edit>, JsonRejection>;
pub(crate) type OrderInput = Result<Json<Order>, JsonRejection>;

// PATCH 省略上级时保留原值，显式 null 表示移到一级。
fn present<'de, D: Deserializer<'de>, T: Deserialize<'de>>(d: D) -> Result<Option<T>, D::Error> {
    T::deserialize(d).map(Some)
}

#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
pub(crate) struct Edit {
    expected_revision: i64,
    #[serde(default, deserialize_with = "present")]
    name: Option<String>,
    #[serde(default, deserialize_with = "present")]
    parent_id: Option<Option<String>>,
    #[serde(default, deserialize_with = "present")]
    description: Option<String>,
    #[serde(default, deserialize_with = "present")]
    sort_order: Option<i32>,
}

#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
pub(crate) struct Order {
    expected_revision: i64,
    direction: Option<String>,
    target_id: Option<String>,
    sort_order: Option<i32>,
}

fn invalid(_: JsonRejection) -> FtError {
    FtError::bad_request("payload_invalid")
}

async fn begin(
    state: &AppState,
    access: &WorkspaceAccess,
    revision: i64,
) -> FtResult<(WorkspaceTx, Snapshot)> {
    let mut tx = access.begin_write(state).await?;
    if revision < 0 || Snapshot::category_revision(&mut tx, &access.workspace).await? != revision {
        return Err(FtError::conflict("category.revision_conflict"));
    }
    let mut data = Snapshot::default();
    data.load_categories(&mut tx, &access.workspace).await?;
    Ok((tx, data))
}

fn category<'a>(tree: &'a Snapshot, id: &str) -> FtResult<&'a CashCategory> {
    tree.categories
        .get(id)
        .ok_or_else(|| FtError::not_found("category.not_found"))
}

fn id_path(item: &CashCategory) -> String {
    let ids = item.path.iter().map(|p| p.id.as_str()).collect::<Vec<_>>();
    format!("/{}/", ids.join("/"))
}

fn view(item: &CashCategory, revision: i64) -> Value {
    let path: Vec<_> = item.path.iter().map(|p| &p.name).collect();
    json!({
        "id":item.id, "parent_id":item.parent_id, "name":item.name, "description":item.description,
        "category_path": id_path(item), "path":path, "depth":item.depth,
        "sort_order":item.sort_order, "revision":revision
    })
}

pub(crate) async fn directory(state: &AppState, access: &WorkspaceAccess) -> FtResult<Value> {
    let (mut tx, _) = access.begin_read(state).await?;
    let revision = Snapshot::category_revision(&mut tx, &access.workspace).await?;
    let mut tree = Snapshot::default();
    tree.load_categories(&mut tx, &access.workspace).await?;
    tx.commit().await?;
    let items: Vec<_> = tree
        .catalog
        .iter()
        .map(|id| view(&tree.categories[id], revision))
        .collect();
    access.recheck_read(state).await?;
    Ok(json!({"items":items, "count":items.len(), "revision":revision}))
}

async fn finish(mut tx: WorkspaceTx, workspace: &str, id: &str, revision: i64) -> FtResult<Value> {
    let mut tree = Snapshot::default();
    tree.load_categories(&mut tx, workspace).await?;
    let item = category(&tree, id)?;
    let revision = revision
        .checked_add(1)
        .ok_or_else(super::snapshot::incomplete)?;
    let result = view(item, revision);
    publish_categories(tx, workspace).await?;
    Ok(result)
}

pub(crate) async fn save(
    state: &AppState,
    access: &WorkspaceAccess,
    id: Option<&str>,
    body: EditInput,
) -> FtResult<Value> {
    let Json(edit) = body.map_err(invalid)?;
    let workspace = &access.workspace;
    let (mut tx, tree) = begin(state, access, edit.expected_revision).await?;
    let old = id.map(|id| category(&tree, id)).transpose()?;
    if old.is_some()
        && edit.name.is_none()
        && edit.description.is_none()
        && edit.parent_id.is_none()
        && edit.sort_order.is_none()
    {
        return Err(FtError::bad_request("category_patch_empty"));
    }
    let name = edit
        .name
        .as_deref()
        .map(str::trim)
        .or_else(|| old.map(|c| c.name.as_str()))
        .unwrap_or_default();
    let normalized = name.to_lowercase();
    if name.is_empty()
        || name.chars().count() > 40
        || normalized.chars().count() > 40
        || name.contains('\0')
    {
        return Err(FtError::bad_request("category.invalid_name"));
    }
    let description = edit
        .description
        .as_deref()
        .map(str::trim)
        .or_else(|| old.and_then(|c| c.description.as_deref()))
        .filter(|value| !value.is_empty());
    if description.is_some_and(|s| s.chars().count() > 500 || s.contains('\0')) {
        return Err(FtError::bad_request("category.invalid_description"));
    }
    let parent_id = edit
        .parent_id
        .as_ref()
        .map(|p| p.as_deref())
        .unwrap_or_else(|| old.and_then(|c| c.parent_id.as_deref()));
    let parent = parent_id.map(|id| category(&tree, id)).transpose()?;
    if parent.is_some_and(|p| p.path.iter().any(|a| Some(a.id.as_str()) == id)) {
        return Err(FtError::bad_request("category.invalid_parent"));
    }
    let height = match id {
        None => 1,
        Some(id) => tree
            .categories
            .values()
            .filter_map(|c| {
                c.path
                    .iter()
                    .position(|p| p.id == id)
                    .map(|i| c.path.len() - i)
            })
            .max()
            .unwrap_or(1),
    };
    let parent_depth = parent.map_or(0, |c| c.path.len());
    if parent_depth + height > 5 {
        return Err(FtError::bad_request("category.depth_limit"));
    }
    let depth = (parent_depth + 1) as i32;
    let order = match edit.sort_order.or_else(|| {
        old.filter(|c| c.parent_id.as_deref() == parent_id)
            .map(|c| c.sort_order)
    }) {
        Some(value) => value,
        None => match tree
            .categories
            .values()
            .filter(|c| c.parent_id.as_deref() == parent_id)
            .map(|c| c.sort_order)
            .max()
        {
            Some(max) => max
                .checked_add(1)
                .ok_or_else(|| FtError::bad_request("category.invalid_order"))?,
            None => 0,
        },
    };
    let key = id
        .map(str::to_owned)
        .unwrap_or_else(|| uuid::Uuid::new_v4().to_string());
    let path = format!(
        "{}{key}/",
        parent.map(id_path).unwrap_or_else(|| "/".to_string())
    );
    let sql = if old.is_some() {
        "UPDATE cash_categories SET parent_id=$3, parent_scope_key=$4, name=$5, normalized_name=$6,
         description=$7, category_path=$8, depth=$9, sort_order=$10, revision=revision+1, updated_at=CURRENT_TIMESTAMP
         WHERE workspace_id=$1 AND id=$2"
    } else {
        "INSERT INTO cash_categories (workspace_id,id,parent_id,parent_scope_key,name,normalized_name,
         description,category_path,depth,sort_order,revision,created_at,updated_at)
         VALUES ($1,$2,$3,$4,$5,$6,$7,$8,$9,$10,1,CURRENT_TIMESTAMP,CURRENT_TIMESTAMP)"
    };
    macro_rules! save {
        ($db:expr) => {
            sqlx::query(sql)
                .bind(workspace)
                .bind(&key)
                .bind(parent_id)
                .bind(parent_id.unwrap_or(""))
                .bind(name)
                .bind(&normalized)
                .bind(description)
                .bind(&path)
                .bind(depth)
                .bind(order)
                .execute(&mut **$db)
                .await
                .map(|r| r.rows_affected())
        };
    }
    let changed = match &mut tx {
        WorkspaceTx::Sqlite(db) => save!(db),
        WorkspaceTx::Postgres(db) => save!(db),
    }
    .map_err(|e| {
        if e.as_database_error()
            .is_some_and(|db| db.is_unique_violation())
        {
            FtError::conflict("category.duplicate_name")
        } else {
            crate::cash::storage(e)
        }
    })?;
    if changed != 1 {
        return Err(super::snapshot::incomplete());
    }
    if old.is_some() || parent.is_some() {
        repair_paths(&mut tx, workspace).await?;
    }
    finish(tx, workspace, &key, edit.expected_revision).await
}

// 按真实父子关系同步移动后的子树，并修正旧目录残留的名称路径。
async fn repair_paths(tx: &mut WorkspaceTx, workspace: &str) -> FtResult<()> {
    tx.execute(
        "WITH RECURSIVE tree(id, path, depth) AS (
            SELECT id, '/' || id || '/', 1 FROM cash_categories
            WHERE workspace_id=$1 AND parent_id IS NULL
            UNION ALL
            SELECT c.id, t.path || c.id || '/', t.depth+1
            FROM cash_categories c JOIN tree t ON c.parent_id=t.id
            WHERE c.workspace_id=$1 AND t.depth<5
        )
        UPDATE cash_categories SET category_path=tree.path, depth=tree.depth,
            revision=cash_categories.revision+1, updated_at=CURRENT_TIMESTAMP
        FROM tree WHERE cash_categories.workspace_id=$1 AND cash_categories.id=tree.id
            AND (cash_categories.category_path<>tree.path OR cash_categories.depth<>tree.depth)",
        &[workspace],
    )
    .await?;
    Ok(())
}

pub(crate) async fn reorder(
    state: &AppState,
    access: &WorkspaceAccess,
    id: &str,
    body: OrderInput,
) -> FtResult<Value> {
    let Json(order) = body.map_err(invalid)?;
    let (mut tx, tree) = begin(state, access, order.expected_revision).await?;
    let item = category(&tree, id)?;
    let workspace = &access.workspace;
    let invalid_order = || FtError::bad_request("category.invalid_order");
    if let (Some(value), None, None) = (order.sort_order, &order.direction, &order.target_id) {
        set_order(&mut tx, workspace, id, value).await?;
    } else {
        let mut siblings: Vec<_> = tree
            .catalog
            .iter()
            .filter(|key| tree.categories[*key].parent_id == item.parent_id)
            .collect();
        let current = siblings
            .iter()
            .position(|key| *key == id)
            .ok_or_else(invalid_order)?;
        siblings.remove(current);
        let dest = match (
            order.direction.as_deref(),
            order.target_id.as_ref(),
            order.sort_order,
        ) {
            (Some("before_target"), Some(target), None) => siblings
                .iter()
                .position(|k| *k == target)
                .ok_or_else(invalid_order)?,
            (Some("before"), None, None) if current > 0 => current - 1,
            (Some("after"), None, None) if current < siblings.len() => current + 1,
            (Some("last"), None, None) => siblings.len(),
            _ => return Err(invalid_order()),
        };
        siblings.insert(dest, &item.id);
        for (index, key) in siblings.into_iter().enumerate() {
            let value = i32::try_from(index).map_err(|_| invalid_order())?;
            if tree.categories[key].sort_order != value {
                set_order(&mut tx, workspace, key, value).await?;
            }
        }
    }
    finish(tx, workspace, id, order.expected_revision).await
}

async fn set_order(tx: &mut WorkspaceTx, w: &str, id: &str, value: i32) -> FtResult<()> {
    if tx.execute("UPDATE cash_categories SET sort_order=CAST($3 AS INTEGER),revision=revision+1,updated_at=CURRENT_TIMESTAMP
           WHERE workspace_id=$1 AND id=$2", &[w,id,&value.to_string()]).await?!=1 {
        return Err(super::snapshot::incomplete());
    }
    Ok(())
}
