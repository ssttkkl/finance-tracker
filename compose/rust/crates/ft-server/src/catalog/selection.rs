use super::{storage, WorkspaceTx};
use ft_core::{FtError, FtResult};
use std::collections::{BTreeMap, BTreeSet};

pub(super) fn conflict() -> FtError {
    FtError::conflict("projection.version_conflict")
}

pub(super) fn entry_ids(targets: &[String]) -> FtResult<BTreeSet<&str>> {
    targets
        .iter()
        .map(|id| {
            id.strip_prefix("cash-entry:")
                .filter(|key| !key.is_empty() && !key.contains('\0') && key.chars().count() <= 64)
                .ok_or_else(conflict)
        })
        .collect::<FtResult<BTreeSet<_>>>()
}

// 两库共用成员完整性检查，SQL 只负责集合读写。
pub(super) type Row = (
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
        EXISTS (SELECT 1 FROM cash_transactions t
                WHERE t.workspace_id=m.workspace_id AND t.id=m.transaction_id AND t.deleted_at IS NULL)
        FROM cash_entries e JOIN cash_entry_members m ON m.workspace_id=e.workspace_id AND m.entry_id=e.id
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

pub(super) type Groups = BTreeMap<String, Vec<Row>>;

pub(super) async fn select(
    tx: &mut WorkspaceTx,
    w: &str,
    ids: &BTreeSet<&str>,
) -> FtResult<Groups> {
    let rows = selection(tx, w, &serde_json::json!(ids).to_string()).await?;
    let mut groups = BTreeMap::<String, Vec<Row>>::new();
    for row in rows {
        if !row.9 {
            return Err(conflict());
        }
        groups.entry(row.0.clone()).or_default().push(row);
    }
    if groups.len() != ids.len() {
        return Err(conflict());
    }
    for group in groups.values() {
        let (_, root, identity, _, _, _, _, _, _, _) = &group[0];
        if ![root, identity]
            .iter()
            .all(|&&key| group.iter().any(|row| row.6 == key))
        {
            return Err(conflict());
        }
    }
    Ok(groups)
}
