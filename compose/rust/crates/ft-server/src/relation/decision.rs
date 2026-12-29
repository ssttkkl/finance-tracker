//! 在锁定的工作区内改变关联和条目，成功后只发布一个新版本。
use super::storage;
use crate::{
    state::AppState,
    workspace_access::{WorkspaceAccess, WorkspaceTx},
};
use ft_core::{FtError, FtResult, LedgerTime};
use serde_json::{json, Value};

pub(crate) mod merge;

fn stale() -> FtError {
    FtError::conflict("relation_candidate_stale")
}

pub async fn decide(
    state: &AppState,
    access: &WorkspaceAccess,
    relation: i64,
    decision: &str,
) -> FtResult<Value> {
    let target = match decision {
        "adopt" => "confirmed",
        "reject" => "ignored",
        _ => {
            return Err(FtError::bad_request("relation_decision_invalid")
                .with_details(json!({"decision":decision})))
        }
    };
    let mut tx = access.begin_write(state).await?;
    let w = &access.workspace;
    const LOOKUP:&str="SELECT r.state,r.decided_by,(r.active AND r.decision_group_id IS NULL),
        (SELECT count(*) FROM cash_relation_candidates c WHERE c.workspace_id=r.workspace_id AND c.relation_id=r.id),
        (SELECT count(*) FROM cash_relation_candidates c JOIN cash_transactions t
        ON t.workspace_id=c.workspace_id AND t.id=c.candidate_transaction_id
        WHERE c.workspace_id=r.workspace_id AND c.relation_id=r.id AND c.validity='valid'
        AND t.record_origin NOT IN ('manual','manual_transfer') AND t.deleted_at IS NULL AND t.state='posted' AND t.row_revision=c.expected_row_revision
        AND ((t.id=r.primary_transaction_id AND c.candidate_component_id=r.primary_component_id)
          OR (t.id=r.secondary_transaction_id AND c.candidate_component_id=r.secondary_component_id)))
        FROM transaction_relations r WHERE r.workspace_id=$1 AND r.id=$2";
    macro_rules! lookup {
        ($db:expr) => {
            sqlx::query_as::<_, (String, String, bool, i64, i64)>(LOOKUP)
                .bind(w)
                .bind(relation)
                .fetch_optional(&mut **$db)
                .await
                .map_err(storage)?
        };
    }
    let (current, actor, active, total, valid) = match &mut tx {
        WorkspaceTx::Sqlite(db) => lookup!(db),
        WorkspaceTx::Postgres(db) => lookup!(db),
    }
    .ok_or_else(|| FtError::not_found("relation_not_found"))?;
    if !active {
        return Err(stale());
    }
    if current == target {
        tx.commit().await?;
        return Ok(json!({"id":relation,"state":current,"decided_by":actor}));
    }
    if current != "draft" || valid != 2 || (target == "confirmed" && total != 2) {
        return Err(stale());
    }
    apply(&mut tx, access, &[(relation, target, &access.user_id)]).await?;
    tx.publish(w).await?;
    Ok(json!({"id":relation,"state":target,"decided_by":access.user_id}))
}

pub(super) async fn apply(
    tx: &mut WorkspaceTx,
    access: &WorkspaceAccess,
    decisions: &[(i64, &str, &str)],
) -> FtResult<()> {
    let w = &access.workspace;
    let mut confirmed = std::collections::BTreeSet::new();
    for &(relation, target, actor) in decisions {
        set_state(tx, w, relation, target, actor).await?;
        if target == "confirmed" {
            confirmed.insert(i128::from(relation));
        }
        let changed = tx.execute(
            "UPDATE cash_relation_candidates SET validity='stale'
             WHERE workspace_id=$1 AND relation_id=CAST(CAST($2 AS TEXT) AS BIGINT) AND validity='valid'",
            &[w, &relation.to_string()],
        ).await?;
        // 确认只允许已选中的两端。拒绝会结束整组建议，包括其他有效备选。
        if changed < 2 || (target == "confirmed" && changed != 2) {
            return Err(stale());
        }
    }
    if !confirmed.is_empty() {
        for group in crate::cash_page::confirmed_groups(tx, w, confirmed).await? {
            merge::apply(tx, w, &group).await?;
        }
    }
    Ok(())
}

pub(crate) async fn set_state(
    tx: &mut WorkspaceTx,
    w: &str,
    relation: i64,
    target: &str,
    actor: &str,
) -> FtResult<()> {
    let id = relation.to_string();
    let now = LedgerTime::now();
    let update=match &*tx {
        WorkspaceTx::Sqlite(_)=>"UPDATE transaction_relations SET state=$1,
            applied_amount=CASE WHEN kind='transfer_pair' AND $1='confirmed' THEN '0' ELSE applied_amount END,
            decided_by=$2,decided_at=$3,decision_reason=$1,
            row_revision=row_revision+1 WHERE workspace_id=$4 AND id=$5 AND state='draft' AND active AND decision_group_id IS NULL AND row_revision<9223372036854775807",
        WorkspaceTx::Postgres(_)=>"UPDATE transaction_relations SET state=$1,
            applied_amount=CASE WHEN kind='transfer_pair' AND $1='confirmed' THEN '0' ELSE applied_amount END,
            decided_by=$2,decided_at=$3::text::timestamptz,decision_reason=$1,
            row_revision=row_revision+1 WHERE workspace_id=$4 AND id=$5::text::bigint AND state='draft' AND active AND decision_group_id IS NULL AND row_revision<9223372036854775807",
    };
    if tx
        .execute(update, &[target, actor, &now.sqlite_text(), w, &id])
        .await?
        != 1
    {
        return Err(stale());
    }

    Ok(())
}
