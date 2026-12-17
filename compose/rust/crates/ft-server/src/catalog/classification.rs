use super::{storage, AppState, WorkspaceAccess, WorkspaceTx};
use axum::body::{to_bytes, Body};
use ft_core::{FtError, FtResult};
use serde::Deserialize;
use serde_json::{json, Value};
use std::collections::{BTreeMap, BTreeSet};

#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
struct Request {
    #[serde(default, deserialize_with = "required_ids")]
    projection_ids: Option<Vec<String>>,
    projection_version: i64,
    // 省略分类不能解释为清除。
    #[serde(deserialize_with = "Deserialize::deserialize")]
    category_id: Option<String>,
}

fn required_ids<'de, D: serde::Deserializer<'de>>(d: D) -> Result<Option<Vec<String>>, D::Error> {
    Vec::deserialize(d).map(Some)
}

fn conflict() -> FtError {
    FtError::conflict("projection.version_conflict")
}
fn invalid() -> FtError {
    FtError::bad_request("payload_invalid")
}
fn corrupt() -> FtError {
    FtError::internal("projection.incomplete")
}

pub(crate) async fn apply(
    state: &AppState,
    access: &WorkspaceAccess,
    path: Option<String>,
    body: Body,
) -> FtResult<Value> {
    let bytes = to_bytes(body, 1024 * 1024).await.map_err(|_| invalid())?;
    if !bytes.trim_ascii_start().starts_with(b"{") {
        return Err(invalid());
    }
    let input: Request = serde_json::from_slice(&bytes).map_err(|_| invalid())?;
    let targets = match (path, input.projection_ids) {
        (Some(id), None) => vec![id],
        (None, Some(ids)) => ids,
        _ => return Err(invalid()),
    };
    let ids = targets
        .iter()
        .map(|id| {
            id.strip_prefix("cash-entry:")
                .filter(|key| !key.is_empty() && !key.contains('\0') && key.chars().count() <= 64)
                .ok_or_else(conflict)
        })
        .collect::<FtResult<BTreeSet<_>>>()?;
    if ids.is_empty() {
        return Err(FtError::bad_request("category.projections_required"));
    }
    if input
        .category_id
        .as_ref()
        .is_some_and(|c| c.is_empty() || c.contains('\0') || c.chars().count() > 64)
    {
        return Err(invalid());
    }
    let w = &access.workspace;
    let mut tx = access.begin_write(state).await?;
    let category = input.category_id.as_deref();
    let version = input.projection_version;
    check_base(&mut tx, w, version, category).await?;
    let rows = selection(&mut tx, w, &json!(ids).to_string()).await?;
    let patches = changes(rows, ids.len(), category)?;
    let result_version = if patches.entries.is_empty() {
        tx.commit().await?;
        version
    } else {
        let next = version.checked_add(1).ok_or_else(conflict)?;
        patches.save(&mut tx, w).await?;
        tx.publish(w).await?;
        next
    };
    Ok(
        json!({"projection_version":result_version,"projection_count":ids.len(),
         "updated_transaction_count":patches.count,"category_id":category}),
    )
}

async fn check_base(
    tx: &mut WorkspaceTx,
    w: &str,
    version: i64,
    category: Option<&str>,
) -> FtResult<()> {
    const SQL: &str = "SELECT CAST(ledger_seq AS BIGINT),EXISTS(SELECT 1 FROM cash_categories
        WHERE workspace_id=$1 AND id=$2) FROM workspaces WHERE id=$1";
    let (seq, exists): (i64, bool) = match tx {
        WorkspaceTx::Sqlite(db) => {
            sqlx::query_as(SQL)
                .bind(w)
                .bind(category)
                .fetch_one(&mut **db)
                .await
        }
        WorkspaceTx::Postgres(db) => {
            sqlx::query_as(SQL)
                .bind(w)
                .bind(category)
                .fetch_one(&mut **db)
                .await
        }
    }
    .map_err(storage)?;
    if seq != version || version < 0 {
        return Err(conflict());
    }
    if category.is_some() && !exists {
        return Err(FtError::not_found("category.not_found"));
    }
    Ok(())
}

// 两库共用成员完整性和人工分类规则，SQL 只负责集合读写。
type Row = (
    String,
    i64,
    i64,
    i64,
    Option<String>,
    String,
    i64,
    String,
    String,
    bool,
);

async fn selection(tx: &mut WorkspaceTx, w: &str, ids: &str) -> FtResult<Vec<Row>> {
    macro_rules! select { ($keys:literal) => {concat!("SELECT e.id,CAST(e.root_transaction_id AS BIGINT),CAST(e.identity_transaction_id AS BIGINT),
        CAST(e.revision AS BIGINT),e.category_id,CAST(e.manual_fields AS TEXT),
        CAST(m.transaction_id AS BIGINT),CAST(m.standalone_values AS TEXT),CAST(m.standalone_manual_fields AS TEXT),
        (t.id IS NOT NULL AND t.deleted_at IS NULL)
        FROM cash_entries e JOIN cash_entry_members m ON m.workspace_id=e.workspace_id AND m.entry_id=e.id
        LEFT JOIN cash_transactions t ON t.workspace_id=m.workspace_id AND t.id=m.transaction_id
        WHERE e.workspace_id=$1 AND e.id IN ", $keys)}; }
    match tx {
        WorkspaceTx::Sqlite(db) => {
            sqlx::query_as(select!("(SELECT value FROM json_each($2))"))
                .bind(w)
                .bind(ids)
                .fetch_all(&mut **db)
                .await
        }
        WorkspaceTx::Postgres(db) => {
            sqlx::query_as(select!("(SELECT jsonb_array_elements_text($2::jsonb))"))
            .bind(w)
            .bind(ids)
            .fetch_all(&mut **db)
            .await
        }
    }
    .map_err(storage)
}

#[derive(Default)]
struct Changes {
    count: usize,
    entries: Vec<Value>,
    singles: Vec<Value>,
}

fn fields(raw: &str) -> FtResult<BTreeSet<String>> {
    serde_json::from_str(raw).map_err(|_| corrupt())
}

fn changes(rows: Vec<Row>, expected: usize, category: Option<&str>) -> FtResult<Changes> {
    let mut changes = Changes {
        count: rows.len(),
        ..Default::default()
    };
    let mut groups = BTreeMap::<String, Vec<Row>>::new();
    for row in rows {
        if !row.9 {
            return Err(conflict());
        }
        groups.entry(row.0.clone()).or_default().push(row);
    }
    if groups.len() != expected {
        return Err(conflict());
    }
    for (id, group) in groups {
        let (_, root, identity, revision, old, manual, _, _, _, _) = &group[0];
        if ![root, identity]
            .iter()
            .all(|&&key| group.iter().any(|row| row.6 == key))
        {
            return Err(conflict());
        }
        let mut marked = fields(manual)?;
        let newly_protected = marked.insert("category_id".to_owned());
        if !newly_protected && old.as_deref() == category {
            continue;
        }
        let next = revision.checked_add(1).ok_or_else(conflict)?;
        changes
            .entries
            .push(json!({"id":id,"revision":next,"category_id":category,"fields":marked}));
        // 合并前各成员的独立值留给未来拆分。
        if let [(_, _, _, _, _, _, member, values, manual, _)] = group.as_slice() {
            let mut standalone: serde_json::Map<String, Value> =
                serde_json::from_str(values).map_err(|_| corrupt())?;
            standalone.insert("category_id".to_owned(), json!(category));
            let mut marked = fields(manual)?;
            marked.insert("category_id".to_owned());
            changes
                .singles
                .push(json!({"id":member,"standalone":standalone,"fields":marked}));
        }
    }
    Ok(changes)
}

impl Changes {
    async fn save(&self, tx: &mut WorkspaceTx, w: &str) -> FtResult<()> {
        let (entries,members)=match tx {
            WorkspaceTx::Sqlite(_)=>(
                "WITH patch AS MATERIALIZED (SELECT value, json_extract(value,'$.id') AS target FROM json_each($2))
                 UPDATE cash_entries SET revision=json_extract(p.value,'$.revision'),
                 category_id=json_extract(p.value,'$.category_id'),manual_fields=json_extract(p.value,'$.fields')
                 FROM patch p WHERE workspace_id=$1 AND cash_entries.id=p.target",
                "WITH patch AS MATERIALIZED (SELECT value, json_extract(value,'$.id') AS target FROM json_each($2))
                 UPDATE cash_entry_members SET standalone_values=json_extract(p.value,'$.standalone'),
                 standalone_manual_fields=json_extract(p.value,'$.fields')
                 FROM patch p WHERE workspace_id=$1 AND transaction_id=p.target"),
            WorkspaceTx::Postgres(_)=>(
                "UPDATE cash_entries AS e SET revision=p.revision,category_id=p.category_id,manual_fields=p.fields
                 FROM json_to_recordset($2::json) AS p(id text,revision bigint,category_id text,fields json)
                 WHERE e.workspace_id=$1 AND e.id=p.id",
                "UPDATE cash_entry_members AS m SET standalone_values=p.standalone,standalone_manual_fields=p.fields
                 FROM json_to_recordset($2::json) AS p(id bigint,standalone json,fields json)
                 WHERE m.workspace_id=$1 AND m.transaction_id=p.id")
        };
        for (sql, values) in [(entries, &self.entries), (members, &self.singles)] {
            if !values.is_empty()
                && tx.execute(sql, &[w, &json!(values).to_string()]).await? != values.len() as u64
            {
                return Err(conflict());
            }
        }
        Ok(())
    }
}
