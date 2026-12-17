//! 固定成员的联合建议只对最终关系图作一次试算。
use super::*;
use std::collections::{BTreeMap, BTreeSet};

pub(super) struct Group {
    pub(super) key: String,
    name: String,
    links: Vec<Suggestion>,
    members: BTreeMap<i64, i64>,
}

pub(super) async fn groups(tx: &mut WorkspaceTx, w: &str, anchor: i64) -> FtResult<Vec<Group>> {
    // 先数完整的组，避免状态变化或成员缺失后把剩余部分误当作一条新建议。
    let mut groups = vec![];
    for (name, count) in rows!(
        tx,
        w,
        (String, i64),
        "SELECT decision_group_id,count(*) FROM transaction_relations WHERE workspace_id=$1
         AND decision_group_id IN (SELECT decision_group_id FROM transaction_relations
           WHERE workspace_id=$1 AND active AND state='draft' AND decision_group_id IS NOT NULL
           AND (primary_transaction_id=$2 OR secondary_transaction_id=$2))
         GROUP BY decision_group_id HAVING count(*)>1 AND max(row_revision)<9223372036854775807 ORDER BY decision_group_id",
        anchor
    ) {
        let links = list(tx, w, anchor, Some(&name)).await?;
        if name.trim().is_empty()
            || links.len() as i64 != count
            || links.iter().any(|s| s.endpoints.is_none())
        {
            continue;
        }
        let mut members = BTreeMap::new();
        for link in &links {
            members.insert(link.primary, link.revisions.0);
            members.insert(
                link.secondary.ok_or_else(changed)?,
                link.revisions.1.ok_or_else(changed)?,
            );
        }
        let keys: Vec<_> = links.iter().map(|s| &s.key).collect();
        let hash = canonical_digest(&json!([w, name, keys]));
        groups.push(Group {
            key: format!("sg_{}", &hash[..40]),
            name,
            links,
            members,
        });
    }
    Ok(groups)
}

impl Group {
    fn choice(&self, action: &str, valid: bool) -> Value {
        let refs: Vec<_> = self
            .members
            .keys()
            .map(|id| json!({"transaction_id":id.to_string()}))
            .collect();
        let ids: Vec<_> = self.links.iter().map(|s| s.relation.to_string()).collect();
        let links: Vec<_> = self
            .links
            .iter()
            .map(|s| s.option(action, valid)["relations"][0].take())
            .collect();
        json!({"suggestion_id":self.key,"kind":self.links[0].kind,"action":action,"candidates":[],
            "allowed_actions":if valid{vec!["accept","ignore"]}else{vec!["ignore"]},
            "member_refs":refs,"relation_ids":ids,"relations":links})
    }

    pub(super) async fn option(
        &self,
        tx: &mut WorkspaceTx,
        access: &WorkspaceAccess,
        command: &Change,
    ) -> FtResult<Option<Value>> {
        match self.project(tx, access, command, None).await {
            Ok(_) => Ok(Some(self.choice("defer", true))),
            Err(e) if matches!(e.status, 409 | 422) => Ok(None),
            Err(e) => Err(e),
        }
    }

    fn simulate(&self, mut data: Snapshot) -> FtResult<(Snapshot, Projection)> {
        for link in &self.links {
            let (a, b) = link.endpoints.ok_or_else(changed)?;
            let right = link.secondary.ok_or_else(changed)?;
            if [link.primary, right].iter().any(|p| {
                data.records
                    .get(p)
                    .is_none_or(|row| row.components.len() != 1)
            }) {
                return Err(changed());
            }
            let (mut edge, amount) = propose(
                &data,
                [(link.primary, a), (right, b)],
                link.kind.parse()?,
                true,
            )?;
            link.validate_edge(&edge, &amount)?;
            edge.id = i128::from(link.relation);
            if data.edges.insert(edge.id, edge).is_some() {
                return Err(changed());
            }
            clear_pending(&mut data, link.relation);
        }
        let mut groups = data.projections().map_err(|e| FtError::new(422, e.code))?;
        let group = groups.pop().ok_or_else(changed)?;
        if !groups.is_empty()
            || group.members.len() != data.members.len()
            || group.state != "posted"
            || self
                .links
                .iter()
                .any(|s| !group.relations.contains(&i128::from(s.relation)))
        {
            return Err(changed());
        }
        Ok((data, group))
    }

    async fn project(
        &self,
        tx: &mut WorkspaceTx,
        access: &WorkspaceAccess,
        command: &Change,
        fields: Option<&Map<String, Value>>,
    ) -> FtResult<(Preview, merge::Merge, usize)> {
        let w = &access.workspace;
        let anchor = id(&command.transaction_id)?;
        let first = endpoint(tx, w, anchor, command.expected_revision).await?;
        let mut data = Snapshot::load_entry(tx, w, &first).await?;
        let mut entries = BTreeSet::from([first]);
        for (&member, &rev) in &self.members {
            let entry = endpoint(tx, w, member, rev).await?;
            if entries.insert(entry.clone()) {
                append_entry(&mut data, tx, w, &entry).await?;
            }
        }
        load_accounts(&mut data, tx, w).await?;
        let mut deps = Vec::new();
        for entry in &entries {
            deps.push(Dependencies::for_entries(tx, w, [entry, entry], None).await?);
        }
        let (data, group) = self.simulate(data)?;
        let merge = merge::prepare(tx, w, &group, fields).await?;
        let preview = merged_preview(
            tx,
            w,
            &data,
            &group,
            anchor,
            &merge,
            json!([self.key, deps]),
        )
        .await?;
        Ok((
            preview,
            merge,
            usize::from(
                data.records
                    .get(&anchor)
                    .ok_or_else(changed)?
                    .fact
                    .attention,
            ),
        ))
    }

    pub(super) async fn prepare(
        self,
        tx: &mut WorkspaceTx,
        access: &WorkspaceAccess,
        command: &Change,
        decision: &Decision,
    ) -> FtResult<Prepared> {
        if decision.candidate_id.is_some() {
            return Err(changed());
        }
        let relations: Vec<_> = self.links.iter().map(|s| s.relation).collect();
        let mut option = self.choice(&decision.action, !decision.ignores());
        let (mut preview, merge, attention) = if decision.ignores() {
            if self.option(tx, access, command).await?.is_none() {
                return Err(changed());
            }
            let anchor = id(&command.transaction_id)?;
            let (mut preview, attention) =
                inspect(tx, access, anchor, command.expected_revision, &relations).await?;
            for (&member, &rev) in &self.members {
                if preview.items.iter().any(|i| {
                    i["member_refs"].as_array().is_some_and(|refs| {
                        refs.iter()
                            .any(|r| r["transaction_id"] == member.to_string())
                    })
                }) {
                    continue;
                }
                let (other, _) = inspect(tx, access, member, rev, &relations).await?;
                preview.signature = canonical_digest(&json!([preview.signature, other.signature]));
                preview.items.extend(other.items);
                preview.detail.extend(other.detail);
            }
            preview.summary = json!({"relations_ignored":relations.len()});
            preview.can_commit = true;
            (preview, None, attention)
        } else {
            let (mut preview, merge, attention) = self
                .project(tx, access, command, decision.common_fields.as_ref())
                .await?;
            option["common_field_conflicts"] = json!(merge.conflicts);
            option["common_fields"] = json!(decision.common_fields);
            preview.summary =
                json!({"relations_confirmed":if preview.can_commit{relations.len()}else{0}});
            (preview, Some(merge), attention)
        };
        preview.detail.first_mut().ok_or_else(incomplete)?["relation_choices"] = json!([option]);
        preview.signature =
            canonical_digest(&json!([preview.signature, self.key, decision.action]));
        Ok(Prepared {
            preview,
            relations,
            group: Some(self.name),
            binding: None,
            merge,
            attention,
        })
    }
}

pub(super) async fn decide_group(
    tx: &mut WorkspaceTx,
    access: &WorkspaceAccess,
    name: &str,
    relations: &[i64],
    state: &str,
) -> FtResult<()> {
    let w = &access.workspace;
    let mut updated=rows!(tx,w,(i64,),
        "UPDATE transaction_relations SET state=$3,decided_by=$4,decided_at=CURRENT_TIMESTAMP,decision_reason=$3,
            applied_amount=CASE WHEN kind='transfer_pair' AND $3='confirmed' THEN '0' ELSE applied_amount END,
            row_revision=row_revision+1 WHERE workspace_id=$1 AND decision_group_id=$2 AND state='draft'
            AND active AND row_revision<9223372036854775807 RETURNING CAST(id AS BIGINT)",name,state,&access.user_id);
    updated.sort_unstable();
    if !updated
        .into_iter()
        .map(|(id,)| id)
        .eq(relations.iter().copied())
    {
        return Err(changed());
    }
    tx.execute("UPDATE cash_relation_candidates SET validity='stale' WHERE workspace_id=$1 AND validity='valid'
        AND relation_id IN (SELECT id FROM transaction_relations WHERE workspace_id=$1 AND decision_group_id=$2)",&[w,name]).await?;
    Ok(())
}
