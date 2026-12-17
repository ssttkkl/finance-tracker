//! 对固定一端的活动建议，按候选证明试算单条关联。
use super::*;
use write::one;

pub(super) struct Alternative {
    pub anchor: i64,
    pub target: i64,
    pub part: i64,
    pub revision: i64,
}

impl Suggestion {
    pub(super) async fn alternatives(
        &self,
        tx: &mut WorkspaceTx,
        access: &WorkspaceAccess,
        command: &Change,
    ) -> FtResult<Vec<(Value, Addition)>> {
        let mut options = Vec::new();
        for target in &self.targets {
            let addition = Addition {
                kind: self.kind.clone(),
                target_transaction_id: target.target.to_string(),
                target_component_id: target.part.to_string(),
                anchor_component_id: target.anchor.to_string(),
                expected_target_revision: target.revision,
                common_fields: None,
            };
            let ready = match addition
                .simulate_choice(tx, access, command, Some(self.relation))
                .await
            {
                Ok(result) if result.dependencies.prior.is_none() => result,
                Ok(result) if self.validate_original(&result).is_ok() => result,
                Ok(_) => continue,
                Err(e) if matches!(e.status, 409 | 422) => continue,
                Err(e) => return Err(e),
            };
            let key = canonical_digest(&json!([self.key, target.part, ready.preview.signature]));
            let refs = json!([{"transaction_id":command.transaction_id},{"transaction_id":target.target.to_string()}]);
            options.push((
                json!({"candidate_id":format!("candidate_{}",&key[..40]),"member_refs":refs,
                "relations":[{"kind":self.kind,"member_refs":refs}]}),
                addition,
            ));
            if options.len() == 20 {
                break;
            }
        }
        Ok(options)
    }

    pub(super) async fn select(
        &self,
        tx: &mut WorkspaceTx,
        access: &WorkspaceAccess,
        command: &Change,
        decision: &Decision,
        option: &mut Value,
    ) -> FtResult<super::super::Prepared> {
        let Some(id) = &decision.candidate_id else {
            return self
                .project(tx, access, command, decision.common_fields.clone())
                .await;
        };
        let (selected, mut addition) = self
            .alternatives(tx, access, command)
            .await?
            .into_iter()
            .find(|(choice, _)| choice["candidate_id"] == *id)
            .ok_or_else(changed)?;
        option["candidate_id"] = json!(id);
        option["member_refs"] = selected["member_refs"].clone();
        option["relations"] = selected["relations"].clone();
        option["candidates"] = json!([selected]);
        addition.common_fields = decision.common_fields.clone();
        addition
            .simulate_choice(tx, access, command, Some(self.relation))
            .await
    }
}

pub(super) async fn bind(
    tx: &mut WorkspaceTx,
    w: &str,
    relation: i64,
    edge: Edge,
    amount: String,
) -> FtResult<()> {
    // 先补齐角色和两端，再沿用统一决定写入。两步与收支重建在同一事务中。
    one!(tx,
        "UPDATE transaction_relations SET primary_transaction_id=?1,secondary_transaction_id=?2,primary_component_id=?3,
        secondary_component_id=?4,primary_role=?5,secondary_role=?6,applied_amount=?7
        WHERE workspace_id=?8 AND id=?9 AND active AND state='draft' AND decision_group_id IS NULL",
        "UPDATE transaction_relations SET primary_transaction_id=$1,secondary_transaction_id=$2,primary_component_id=$3,
        secondary_component_id=$4,primary_role=$5,secondary_role=$6,applied_amount=$7::text::numeric
        WHERE workspace_id=$8 AND id=$9 AND active AND state='draft' AND decision_group_id IS NULL",
        edge.primary,edge.secondary,edge.from,edge.to,&edge.roles.0,&edge.roles.1,&amount,w,relation);
    Ok(())
}
