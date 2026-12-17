//! 双方只作为候选，关联端点和决定组本身不移动。
use super::*;
mod evidence;

pub(super) struct Candidates {
    pub signature: String,
    drop_ids: Vec<i64>,
    // 候选 ID、保留的支付项、是否来自源草稿。
    keep: Vec<(i64, Option<i64>, bool)>,
}

// 同一组的其他关联或候选发生变化也需要重新预览。
macro_rules! scoped {
    ($sql:literal)=>{concat!("WITH affected AS (
        SELECT r.id,r.decision_group_id FROM cash_relation_candidates c
        JOIN transaction_relations r ON r.workspace_id=c.workspace_id AND r.id=c.relation_id
        WHERE c.workspace_id=$1 AND c.candidate_transaction_id IN ($2,$3)
    ), related AS (
        SELECT * FROM transaction_relations WHERE workspace_id=$1
        AND (id IN (SELECT id FROM affected) OR decision_group_id IN (SELECT decision_group_id FROM affected))
    ) ",$sql)};
}

pub(super) async fn prepare(
    tx: &mut WorkspaceTx,
    w: &str,
    s: i64,
    t: i64,
    mapping: &BTreeMap<i64, i64>,
) -> FtResult<Candidates> {
    type Parent = Option<i64>;
    let groups=rows!(tx,w,(i64,Text,i64,String,bool,String,i64,Parent,i64,Parent,Parent,Parent,String,String,Text,Text),
        scoped!("SELECT CAST(id AS BIGINT),decision_group_id,row_revision,state,active,kind,
           CAST(primary_transaction_id AS BIGINT),CAST(secondary_transaction_id AS BIGINT),CAST(anchor_transaction_id AS BIGINT),
           CAST(primary_component_id AS BIGINT),CAST(secondary_component_id AS BIGINT),CAST(anchor_component_id AS BIGINT),
           applied_amount,CAST(evidence AS TEXT),primary_role,secondary_role FROM related ORDER BY id"),s,t);
    let candidates = if groups.is_empty() {
        vec![]
    } else {
        rows!(tx,w,(i64,i64,i64,Parent,i64,String,String),
        scoped!("SELECT CAST(id AS BIGINT),CAST(relation_id AS BIGINT),CAST(candidate_transaction_id AS BIGINT),
           CAST(candidate_component_id AS BIGINT),expected_row_revision,CAST(evidence AS TEXT),validity
           FROM cash_relation_candidates WHERE workspace_id=$1 AND relation_id IN (SELECT id FROM related)
           ORDER BY id"),s,t)
    };
    let signature = canonical_digest(&json!([groups, candidates]));
    let mut drop_ids = Vec::new();
    let mut winners = BTreeMap::<_, (i64, bool, String)>::new();
    for (id, relation, parent, component, _, evidence, _) in candidates {
        if parent != s && parent != t {
            continue;
        }
        let moved = parent == s;
        let component = if moved {
            component.and_then(|id| mapping.get(&id).copied())
        } else {
            component
        };
        let key = (relation, component);
        // 保留原证据文本，避免浮点转换把不同的来源证明当成同一份。
        match winners.get(&key) {
            Some((_, _, original)) if !evidence::equivalent(original, &evidence)? => {
                return Err(reject())
            }
            Some(_) if moved => drop_ids.push(id),
            _ => {
                if let Some((previous, _, _)) = winners.insert(key, (id, moved, evidence)) {
                    drop_ids.push(previous);
                }
            }
        }
    }
    let keep = winners
        .into_iter()
        .map(|((_, component), (id, moved, _))| (id, component, moved))
        .collect();
    Ok(Candidates {
        signature,
        drop_ids,
        keep,
    })
}

impl Candidates {
    pub(super) async fn save(
        self,
        tx: &mut WorkspaceTx,
        w: &str,
        t: i64,
        rev: i64,
    ) -> FtResult<()> {
        for id in self.drop_ids {
            one!(
                tx,
                "DELETE FROM cash_relation_candidates WHERE workspace_id=?1 AND id=?2",
                "DELETE FROM cash_relation_candidates WHERE workspace_id=$1 AND id=$2",
                w,
                id
            );
        }
        for (id, component, moved) in self.keep {
            if moved {
                one!(tx,"UPDATE cash_relation_candidates SET candidate_transaction_id=?1,candidate_component_id=?2,
                        expected_row_revision=?3,validity='stale' WHERE workspace_id=?4 AND id=?5",
                    "UPDATE cash_relation_candidates SET candidate_transaction_id=$1,candidate_component_id=$2,
                        expected_row_revision=$3,validity='stale' WHERE workspace_id=$4 AND id=$5",t,component,rev,w,id);
            } else {
                one!(tx,"UPDATE cash_relation_candidates SET validity='stale' WHERE workspace_id=?1 AND id=?2",
                "UPDATE cash_relation_candidates SET validity='stale' WHERE workspace_id=$1 AND id=$2",w,id);
            }
        }
        Ok(())
    }
}
