//! 查看删除影响与确认删除按相同的收支成员和关系计算。确认时在写锁内重新读取。
use super::selection::{conflict, entry_ids, select, Groups};
use super::{storage, AppState, WorkspaceAccess, WorkspaceTx};
use axum::body::{to_bytes, Body};
use ft_core::{FtError, FtResult};
use serde::Deserialize;
use serde_json::{json, Value};
use std::collections::{BTreeMap, BTreeSet};

// 两库绑定同一个标识数组，避免逐条往返或超出 SQL 参数上限。
macro_rules! by_ids {
    (@cast number) => { "::bigint" };
    (@cast text) => { "" };
    ($tx:expr,$w:expr,$ids:expr,$sql:literal,$ty:ident $(,$tail:literal)?) => {{
        let sql=match $tx {
            WorkspaceTx::Sqlite(_)=>concat!($sql,"(SELECT value FROM json_each($2))" $(,$tail)?),
            WorkspaceTx::Postgres(_)=>concat!($sql,"(SELECT jsonb_array_elements_text($2::jsonb)",by_ids!(@cast $ty),")" $(,$tail)?),
        };
        $tx.execute(sql,&[$w,$ids]).await?
    }};
}

#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
struct Request {
    projection_ids: Vec<String>,
    projection_version: i64,
    #[serde(default)]
    confirmed: bool,
}

pub(crate) async fn apply(
    state: &AppState,
    access: &WorkspaceAccess,
    body: Body,
    deleting: bool,
) -> FtResult<Value> {
    let raw = to_bytes(body, 1024 * 1024)
        .await
        .map_err(|_| FtError::bad_request("invalid_projection_delete"))?;
    if !raw.trim_ascii_start().starts_with(b"{") {
        return Err(FtError::bad_request("invalid_projection_delete"));
    }
    let req: Request = serde_json::from_slice(&raw).map_err(|_| conflict())?;
    if deleting && !req.confirmed {
        return Err(FtError::bad_request("projection.confirmation_required"));
    }
    let ids = entry_ids(&req.projection_ids)?;
    if ids.is_empty() {
        return Err(FtError::bad_request("projection.delete_required"));
    }
    let w = &access.workspace;
    let (mut tx, version) = if deleting {
        let mut tx = access.begin_write(state).await?;
        const BASE: &str = "SELECT CAST(ledger_seq AS BIGINT) FROM workspaces WHERE id=$1";
        let version: i64 = match &mut tx {
            WorkspaceTx::Sqlite(db) => sqlx::query_scalar(BASE).bind(w).fetch_one(&mut **db).await,
            WorkspaceTx::Postgres(db) => {
                sqlx::query_scalar(BASE).bind(w).fetch_one(&mut **db).await
            }
        }
        .map_err(storage)?;
        (tx, version)
    } else {
        access.begin_read(state).await?
    };
    if version != req.projection_version || version < 0 {
        return Err(conflict());
    }
    let groups = select(&mut tx, w, &ids).await?;
    let targets = Targets::read(&mut tx, w, &groups).await?;
    let mut result = json!({"projection_count":ids.len(), "transaction_count":targets.count,
        "relation_group_count":targets.related});
    if !deleting {
        tx.commit().await?;
        access.recheck_read(state).await?;
        return Ok(result);
    }
    let next = version.checked_add(1).ok_or_else(conflict)?;
    if groups.values().any(|rows| rows[0].3 == i64::MAX) {
        return Err(conflict());
    }
    targets.clear(&mut tx, w, &access.user_id).await?;
    if by_ids!(
        &mut tx,
        w,
        &json!(ids).to_string(),
        "DELETE FROM cash_entries WHERE workspace_id=$1 AND id IN ",
        text
    ) != ids.len() as u64
    {
        return Err(conflict());
    }
    tx.publish(w).await?;
    result["deleted"] = json!(true);
    result["projection_version"] = json!(next);
    Ok(result)
}

struct Targets {
    transactions: String,
    count: usize,
    relations: String,
    related: usize,
}

type Edge = (i64, i64, Option<i64>, i64, String, bool);

impl Targets {
    async fn read(tx: &mut WorkspaceTx, w: &str, groups: &Groups) -> FtResult<Self> {
        let mut owners = BTreeMap::new();
        for (entry, rows) in groups {
            for row in rows {
                owners.insert(row.6, entry);
            }
        }
        let transactions = json!(owners.keys().collect::<Vec<_>>()).to_string();
        macro_rules! edges { ($keys:literal) => {concat!(
            "SELECT CAST(id AS BIGINT),CAST(primary_transaction_id AS BIGINT),CAST(secondary_transaction_id AS BIGINT),
            CAST(anchor_transaction_id AS BIGINT),state,active FROM transaction_relations
            WHERE workspace_id=$1 AND (primary_transaction_id IN ",$keys," OR secondary_transaction_id IN ",$keys,
            " OR anchor_transaction_id IN ",$keys,")")
        }; }
        let rows: Vec<Edge> = match tx {
            WorkspaceTx::Sqlite(db) => {
                sqlx::query_as(edges!("(SELECT value FROM json_each($2))"))
                    .bind(w)
                    .bind(&transactions)
                    .fetch_all(&mut **db)
                    .await
            }
            WorkspaceTx::Postgres(db) => {
                sqlx::query_as(edges!(
                    "(SELECT jsonb_array_elements_text($2::jsonb)::bigint)"
                ))
                .bind(w)
                .bind(&transactions)
                .fetch_all(&mut **db)
                .await
            }
        }
        .map_err(storage)?;
        let mut relations = Vec::new();
        let mut related = BTreeSet::new();
        for (id, a, b, anchor, state, active) in rows {
            relations.push(id);
            if !active || !matches!(state.as_str(), "confirmed" | "draft") {
                continue;
            }
            for member in [Some(a), b, Some(anchor)].into_iter().flatten() {
                if let Some(owner) = owners.get(&member) {
                    related.insert(*owner);
                } else if state == "confirmed" {
                    return Err(conflict());
                }
            }
        }
        Ok(Self {
            transactions,
            count: owners.len(),
            relations: json!(relations).to_string(),
            related: related.len(),
        })
    }
    async fn clear(&self, tx: &mut WorkspaceTx, w: &str, actor: &str) -> FtResult<()> {
        let ids = &self.transactions;
        // 先删除直接关系所在组内尚未确认的决定。其余已确认边保留。
        if self.relations != "[]" {
            by_ids!(tx,w,&self.relations,"DELETE FROM transaction_relations WHERE workspace_id=$1
                AND state<>'confirmed' AND decision_group_id IN (SELECT decision_group_id FROM transaction_relations
                WHERE workspace_id=$1 AND id IN ",number,")");
            by_ids!(
                tx,
                w,
                &self.relations,
                "DELETE FROM transaction_relations WHERE workspace_id=$1 AND id IN ",
                number
            );
        }
        by_ids!(
            tx,
            w,
            ids,
            "DELETE FROM cash_transaction_issues WHERE workspace_id=$1 AND transaction_id IN ",
            number
        );
        // 父对象删除时外键级联清理其候选。仅移除反向候选时，所属对象只推进一次修订。
        by_ids!(tx,w,ids,"UPDATE transaction_relations SET row_revision=NULLIF(row_revision,9223372036854775807)+1
            WHERE workspace_id=$1 AND id IN (SELECT relation_id FROM cash_relation_candidates
            WHERE workspace_id=$1 AND candidate_transaction_id IN ",number,")");
        by_ids!(
            tx,
            w,
            ids,
            "UPDATE cash_transaction_issues SET revision=NULLIF(revision,9223372036854775807)+1
            WHERE workspace_id=$1 AND id IN (SELECT issue_id FROM cash_issue_candidates
            WHERE workspace_id=$1 AND candidate_transaction_id IN ",
            number,
            ")"
        );
        by_ids!(tx,w,ids,"DELETE FROM cash_relation_candidates WHERE workspace_id=$1 AND candidate_transaction_id IN ",number);
        by_ids!(tx,w,ids,"DELETE FROM cash_issue_candidates WHERE workspace_id=$1 AND candidate_transaction_id IN ",number);
        by_ids!(
            tx,
            w,
            ids,
            "DELETE FROM cash_source_bindings WHERE workspace_id=$1 AND transaction_id IN ",
            number
        );
        by_ids!(tx,w,ids,"DELETE FROM cash_investment_funding_relations WHERE workspace_id=$1 AND cash_transaction_component_id IN
            (SELECT id FROM cash_transaction_components WHERE workspace_id=$1 AND cash_transaction_id IN ",number,")");
        macro_rules! retire { ($keys:literal) => {concat!("UPDATE cash_transactions SET deleted_at=CURRENT_TIMESTAMP,
                deleted_by=$1,delete_reason='delete_all' WHERE workspace_id=$2 AND deleted_at IS NULL AND id IN ", $keys)}; }
        let sql = match tx {
            WorkspaceTx::Sqlite(_) => retire!("(SELECT value FROM json_each($3))"),
            WorkspaceTx::Postgres(_) => {
                retire!("(SELECT jsonb_array_elements_text($3::jsonb)::bigint)")
            }
        };
        let updated = tx.execute(sql, &[actor, w, ids]).await?;
        if updated != self.count as u64 {
            return Err(conflict());
        }
        Ok(())
    }
}
