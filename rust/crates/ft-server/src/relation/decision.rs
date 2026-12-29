//! 在锁定的工作区内改变关联和条目，成功后只发布一个新版本。
use super::storage;
use crate::workspace_access::{WorkspaceAccess, WorkspaceTx};
use ft_core::{FtError, FtResult, LedgerTime};

pub(crate) mod merge;

fn stale() -> FtError {
    FtError::conflict("relation_candidate_stale")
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
