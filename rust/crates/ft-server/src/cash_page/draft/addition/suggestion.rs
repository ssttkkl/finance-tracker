//! 流水详情中的关联建议。拒绝不合并收支，接受复用主动添加的完整组试算。
use super::*;
mod alternatives;
mod joint;
use alternatives::Alternative;

#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
pub(in crate::cash_page::draft) struct Decision {
    pub(in crate::cash_page::draft) suggestion_id: String,
    pub(in crate::cash_page::draft) inherit_common_fields: Option<bool>,
    action: String,
    candidate_id: Option<String>,
    common_fields: Option<Map<String, Value>>,
}

impl Decision {
    pub(in crate::cash_page::draft) fn removes(&self) -> bool {
        self.action == "remove"
    }

    pub(in crate::cash_page::draft) fn ignores(&self) -> bool {
        self.action == "ignore"
    }

    pub(in crate::cash_page::draft) fn validate(&self) -> FtResult<()> {
        if !self.suggestion_id.starts_with("sg_")
            || self.suggestion_id.len() != 43
            || self.candidate_id.as_ref().is_some_and(|id| {
                self.action != "accept" || !id.starts_with("candidate_") || id.len() != 50
            })
            || self.inherit_common_fields.is_some() && !self.removes()
            || !(self.action == "accept"
                || (self.ignores() || self.removes()) && self.common_fields.is_none())
        {
            return Err(invalid());
        }
        Ok(())
    }
}

pub(super) struct Suggestion {
    pub(super) relation: i64,
    key: String,
    kind: String,
    primary: i64,
    targets: Vec<Alternative>,
    bound_choices: bool,
    secondary: Option<i64>,
    endpoints: Option<(i64, i64)>,
    revisions: (i64, Option<i64>),
    target_revision: Option<i64>,
    roles: (Option<String>, Option<String>),
    amount: String,
}

// 限定当前流水，联合方案不拆开。带备选的建议只能从固定端发起改选。
async fn list(
    tx: &mut WorkspaceTx,
    w: &str,
    anchor: i64,
    group: Option<&str>,
) -> FtResult<Vec<Suggestion>> {
    type Row = (
        i64,
        i64,
        String,
        i64,
        Option<i64>,
        Option<i64>,
        Option<i64>,
        Option<String>,
        Option<String>,
        String,
        String,
        i64,
        Option<i64>,
        i64,
        Option<i64>,
        Option<i64>,
    );
    let rows=rows!(tx,w,Row,"SELECT CAST(r.id AS BIGINT),r.row_revision,r.kind,
        CAST(a.id AS BIGINT),CAST(b.id AS BIGINT),CAST(r.primary_component_id AS BIGINT),CAST(r.secondary_component_id AS BIGINT),
        r.primary_role,r.secondary_role,CAST(r.applied_amount AS TEXT),CAST(r.evidence AS TEXT),
        a.row_revision,b.row_revision,x.revision,y.revision,CASE WHEN (r.anchor_transaction_id=a.id AND r.anchor_component_id=r.primary_component_id)
           OR (r.anchor_transaction_id=b.id AND r.anchor_component_id=r.secondary_component_id)
           THEN CAST(r.anchor_component_id AS BIGINT) END
        FROM transaction_relations r
        JOIN cash_transactions a ON a.workspace_id=r.workspace_id AND a.id=r.primary_transaction_id
        LEFT JOIN cash_transactions b ON b.workspace_id=r.workspace_id AND b.id=r.secondary_transaction_id
        JOIN cash_entry_members m ON m.workspace_id=r.workspace_id AND m.transaction_id=a.id
        LEFT JOIN cash_entry_members n ON n.workspace_id=r.workspace_id AND n.transaction_id=b.id
        JOIN cash_entries x ON x.workspace_id=m.workspace_id AND x.id=m.entry_id
        LEFT JOIN cash_entries y ON y.workspace_id=n.workspace_id AND y.id=n.entry_id
        WHERE r.workspace_id=$1 AND r.state='draft' AND r.active
        AND ((CAST($3 AS TEXT) IS NULL AND r.decision_group_id IS NULL
              AND (r.primary_transaction_id=$2 OR r.secondary_transaction_id=$2))
          OR r.decision_group_id=$3) AND a.deleted_at IS NULL
        AND a.record_origin='import' AND a.state='posted'
        AND (r.secondary_transaction_id IS NULL OR (a.id<>b.id AND b.deleted_at IS NULL
            AND b.record_origin='import' AND b.state='posted' AND y.id IS NOT NULL))
        ORDER BY r.id",anchor,group);
    let mut choices = vec![];
    for (
        relation,
        rev,
        kind,
        a,
        b,
        ca,
        cb,
        left,
        right,
        amount,
        evidence,
        ra,
        rb,
        x,
        y,
        component,
    ) in rows
    {
        let proof = rows!(tx,w,(i64,Option<i64>,i64,String,String,i64),
           "SELECT CAST(candidate_transaction_id AS BIGINT),CAST(candidate_component_id AS BIGINT),
             expected_row_revision,validity,CAST(evidence AS TEXT),CAST(id AS BIGINT) FROM cash_relation_candidates
             WHERE workspace_id=$1 AND relation_id=$2 ORDER BY id",relation);
        let extra = proof.iter().any(|(parent, part, ..)| {
            (*parent, *part) != (a, ca) && (Some(*parent), *part) != (b, cb)
        });
        let bound_choices = b.is_some() && extra;
        let (local, revision) = if a == anchor {
            (ca, Some(ra))
        } else {
            (cb, rb)
        };
        if extra && (group.is_some() || component.is_none() || component != local) {
            continue;
        }
        let mut targets = Vec::new();
        if let Some(fixed) = component.filter(|_| b.is_none() || bound_choices) {
            let stale = proof.iter().any(|(parent, part, rev, validity, ..)| {
                *parent == anchor
                    && (*part != Some(fixed) || Some(*rev) != revision || validity != "valid")
            });
            if !stale {
                for (parent, part, revision, validity, ..) in &proof {
                    if let Some(part) = part {
                        if *parent != anchor && validity == "valid" {
                            targets.push(Alternative {
                                anchor: fixed,
                                target: *parent,
                                part: *part,
                                revision: *revision,
                            });
                        }
                    }
                }
            }
        }
        if bound_choices {
            let original = if anchor == a { cb } else { ca };
            targets.sort_by_key(|target| Some(target.part) != original);
        }
        let valid = |parent, component, revision| {
            proof.iter().any(|(p, c, r, v, ..)| {
                *p == parent && *c == component && *r == revision && v == "valid"
            })
        };
        let endpoints = ca.zip(cb).filter(|_| {
            component.is_some()
                && valid(a, ca, ra)
                && b.zip(rb).is_some_and(|(id, rev)| valid(id, cb, rev))
        });
        let hash = canonical_digest(&json!([
            w, relation, rev, kind, a, b, ca, cb, left, right, amount, evidence, ra, rb, x, y,
            component, proof
        ]));
        choices.push(Suggestion {
            relation,
            key: format!("sg_{}", &hash[..40]),
            kind,
            primary: a,
            targets,
            bound_choices,
            secondary: b,
            endpoints,
            revisions: (ra, rb),
            target_revision: if a == anchor { rb } else { Some(ra) },
            roles: (left, right),
            amount,
        });
    }
    Ok(choices)
}

#[derive(serde::Serialize)]
pub(in crate::cash_page::draft) struct TransferReview {
    pub relation: i64,
    pub peer: i64,
    proof: String,
    pub remove: bool,
}

/// 详情只重验原来的两端。复用接受建议时绑定的候选实例、凭证和双方修订。
pub(in crate::cash_page::draft) async fn review_transfer(
    tx: &mut WorkspaceTx,
    w: &str,
    tid: i64,
    entry: &facts::Common,
    update: Option<&facts::SourceUpdate>,
) -> FtResult<Option<TransferReview>> {
    let matches = rows!(tx, w, (i64,),
        "SELECT CAST(r.id AS BIGINT) FROM transaction_relations r
         WHERE r.workspace_id=$1 AND (r.primary_transaction_id=$2 OR r.secondary_transaction_id=$2)
            AND r.kind='transfer_pair' AND r.active AND r.state='draft' AND r.decision_group_id IS NULL
            AND r.decision_source='rule' AND r.created_by='matcher'
            AND r.primary_role='outgoing' AND r.secondary_role='incoming'
            AND 2=(SELECT count(*) FROM cash_relation_candidates c WHERE c.workspace_id=r.workspace_id AND c.relation_id=r.id)",tid);
    let &[(relation,)] = matches.as_slice() else {
        return Ok(None);
    };
    let Some(suggestion) = list(tx, w, tid, None)
        .await?
        .into_iter()
        .find(|s| s.relation == relation && s.endpoints.is_some() && !s.bound_choices)
    else {
        return Ok(None);
    };
    let outgoing = suggestion.primary;
    let incoming = suggestion.secondary.ok_or_else(incomplete)?;
    let metadata = update.map(|u| match u {
        facts::SourceUpdate::Replace { metadata, .. } | facts::SourceUpdate::Metadata(metadata) => {
            metadata.as_str()
        }
    });
    let remove = !crate::relation::transfer_still_matches(
        tx,
        w,
        outgoing,
        incoming,
        (tid == outgoing).then_some((entry.account.as_str(), entry.attrs.as_str(), metadata)),
    )
    .await?;
    Ok(Some(TransferReview {
        relation,
        proof: suggestion.key,
        remove,
        peer: if tid == outgoing { incoming } else { outgoing },
    }))
}

pub(super) async fn replacement(
    tx: &mut WorkspaceTx,
    access: &WorkspaceAccess,
    command: &Change,
    anchor: i64,
) -> FtResult<Option<Suggestion>> {
    let ([addition], [decision]) = (
        command.relation_additions.as_slice(),
        command.relation_choices.as_slice(),
    ) else {
        return Ok(None);
    };
    let original = list(tx, &access.workspace, anchor, None)
        .await?
        .into_iter()
        .find(|s| s.key == decision.suggestion_id)
        .ok_or_else(changed)?;
    if original.kind != addition.kind || !decision.ignores() {
        return Err(invalid());
    }
    Ok(Some(original))
}

impl Suggestion {
    async fn append_opposite(
        &self,
        tx: &mut WorkspaceTx,
        access: &WorkspaceAccess,
        anchor: i64,
        preview: &mut Preview,
    ) -> FtResult<()> {
        let relation = Some(self.relation);
        let Some(secondary) = self.secondary else {
            return Ok(());
        };
        let target = if self.primary == anchor {
            secondary
        } else {
            self.primary
        };
        let target_id = target.to_string();
        if !preview.items[0]["member_refs"]
            .as_array()
            .ok_or_else(incomplete)?
            .iter()
            .any(|m| m["transaction_id"] == target_id)
        {
            let (other, _) = inspect(
                tx,
                access,
                target,
                self.target_revision.ok_or_else(changed)?,
                relation.as_slice(),
            )
            .await?;
            preview.signature = canonical_digest(&json!([preview.signature, other.signature]));
            preview.items.extend(other.items);
            preview.detail.extend(other.detail);
        }

        Ok(())
    }

    pub(super) async fn include_rejection(
        &self,
        tx: &mut WorkspaceTx,
        access: &WorkspaceAccess,
        anchor: i64,
        preview: &mut Preview,
    ) -> FtResult<()> {
        self.append_opposite(tx, access, anchor, preview).await?;
        preview.signature = canonical_digest(&json!([preview.signature, self.key, "ignore"]));
        preview.summary["relations_ignored"] = json!(1);
        preview.detail.first_mut().ok_or_else(incomplete)?["relation_choices"]
            .as_array_mut()
            .ok_or_else(incomplete)?
            .push(self.option("ignore", false));
        Ok(())
    }

    fn option(&self, action: &str, valid: bool) -> Value {
        let pair: Vec<_> = std::iter::once(self.primary)
            .chain(self.secondary)
            .map(|id| json!({"transaction_id":id.to_string()}))
            .collect();
        json!({"suggestion_id":self.key,"kind":self.kind,"action":action,"candidates":[],
            "allowed_actions":if valid{vec!["accept","ignore"]}else{vec!["ignore"]},
            "member_refs":pair,"relation_ids":[self.relation.to_string()],
            "relations":[{"kind":self.kind,"member_refs":pair}]})
    }

    async fn project(
        &self,
        tx: &mut WorkspaceTx,
        access: &WorkspaceAccess,
        command: &Change,
        fields: Option<Map<String, Value>>,
    ) -> FtResult<super::Prepared> {
        if self.bound_choices {
            return Err(changed());
        }
        let (a, b) = self.endpoints.ok_or_else(changed)?;
        let (anchor, target, other) = if id(&command.transaction_id)? == self.primary {
            (a, b, self.secondary.ok_or_else(changed)?)
        } else {
            (b, a, self.primary)
        };
        let added = Addition {
            target_transaction_id: other.to_string(),
            expected_target_revision: self.target_revision.ok_or_else(changed)?,
            anchor_component_id: anchor.to_string(),
            target_component_id: target.to_string(),
            kind: self.kind.clone(),
            common_fields: fields,
        };
        let prepared = added.prepare(tx, access, command).await?;
        self.validate_original(&prepared)?;
        Ok(prepared)
    }

    fn validate_original(&self, prepared: &super::Prepared) -> FtResult<()> {
        if prepared.dependencies.prior.map(|(id, _)| id) != Some(self.relation) {
            return Err(changed());
        }
        self.validate_edge(&prepared.edge, &prepared.amount)
    }

    fn validate_edge(&self, edge: &Edge, amount: &str) -> FtResult<()> {
        let (a, b) = self.endpoints.ok_or_else(changed)?;
        if (edge.from, edge.to) != (a, b)
            || self.roles.0.as_ref() != Some(&edge.roles.0)
            || self.roles.1.as_ref() != Some(&edge.roles.1)
            || (edge.kind != Kind::TransferPair
                && ft_core::cash::Amount::from_fact(&self.amount)?.to_string() != amount)
        {
            return Err(changed());
        }
        Ok(())
    }
}

pub(in crate::cash_page::draft) struct Prepared {
    pub(in crate::cash_page::draft) preview: Preview,
    relations: Vec<i64>,
    group: Option<String>,
    binding: Option<(Edge, String)>,
    merge: Option<merge::Merge>,
    attention: usize,
}

// 详情会查询可处理的关联。仅作为其他流水候选的草稿没有可提交的关联决定。
async fn candidate_draft(
    tx: &mut WorkspaceTx,
    access: &WorkspaceAccess,
    command: &Change,
    anchor: i64,
) -> FtResult<Option<Prepared>> {
    let workspace = &access.workspace;
    let present = rows!(tx,workspace,(bool,),
        "SELECT EXISTS(SELECT 1 FROM cash_transactions t
           JOIN cash_relation_candidates c ON c.workspace_id=t.workspace_id AND c.candidate_transaction_id=t.id
           JOIN transaction_relations r ON r.workspace_id=c.workspace_id AND r.id=c.relation_id
           WHERE t.workspace_id=$1 AND t.id=$2 AND t.deleted_at IS NULL AND t.state='draft'
             AND t.record_origin='import' AND r.active AND r.state='draft'
             AND c.validity='valid' AND c.expected_row_revision=t.row_revision
             AND NOT EXISTS(SELECT 1 FROM transaction_relations d WHERE d.workspace_id=t.workspace_id
                AND d.active AND t.id IN (d.primary_transaction_id,d.secondary_transaction_id,d.anchor_transaction_id)))",
         anchor).pop().ok_or_else(incomplete)?.0;
    if !present {
        return Ok(None);
    }
    let current = facts::inspect(tx, workspace, anchor, command.expected_revision).await?;
    let mut item = current.item(command);
    item["detail_available"] = json!(false);
    Ok(Some(Prepared::inspection(Preview {
        items: vec![item],
        detail: vec![],
        summary: json!({}),
        additional: vec![],
        signature: current.signature,
        can_commit: false,
    })))
}

pub(in crate::cash_page::draft) async fn prepare(
    tx: &mut WorkspaceTx,
    access: &WorkspaceAccess,
    command: &Change,
) -> FtResult<Prepared> {
    let anchor = id(&command.transaction_id)?;
    if command.relation_choices.is_empty() {
        if let Some(view) = candidate_draft(tx, access, command, anchor).await? {
            return Ok(view);
        }
    }
    let suggestions = list(tx, &access.workspace, anchor, None).await?;
    let joints = joint::groups(tx, &access.workspace, anchor).await?;
    let Some(decision) = command.relation_choices.first() else {
        let (mut preview, _) = inspect(tx, access, anchor, command.expected_revision, &[]).await?;
        let mut options = vec![];
        for suggestion in suggestions {
            let valid = match suggestion.project(tx, access, command, None).await {
                Ok(_) => true,
                Err(e) if matches!(e.status, 409 | 422) => false,
                Err(e) => return Err(e),
            };
            let alternatives = suggestion.alternatives(tx, access, command).await?;
            let mut option = suggestion.option("defer", valid || !alternatives.is_empty());
            option["candidates"] =
                Value::Array(alternatives.into_iter().map(|(value, _)| value).collect());
            options.push(option);
        }
        for joint in joints {
            options.push(joint.option(tx, access, command).await?);
        }
        options.extend(removal::options(tx, access, command).await?);
        preview.detail.first_mut().ok_or_else(incomplete)?["relation_choices"] = json!(options);
        return Ok(Prepared::inspection(preview));
    };
    if let Some(joint) = joints.into_iter().find(|j| j.key == decision.suggestion_id) {
        return joint.prepare(tx, access, command, decision).await;
    }
    let suggestion = suggestions
        .into_iter()
        .find(|s| s.key == decision.suggestion_id)
        .ok_or_else(changed)?;
    let relation = Some(suggestion.relation);
    let accepting = decision.action == "accept";
    let mut option = suggestion.option(&decision.action, accepting);
    let mut binding = None;
    let (mut preview, merge, attention) = if accepting {
        let mut ready = suggestion
            .select(tx, access, command, decision, &mut option)
            .await?;
        if decision.candidate_id.is_some() {
            if ready.dependencies.prior.is_none() {
                suggestion
                    .append_opposite(tx, access, anchor, &mut ready.preview)
                    .await?;
                binding = Some((ready.edge, ready.amount));
            } else {
                suggestion.validate_original(&ready)?;
            }
        }
        option["common_field_conflicts"] = json!(ready.merge.conflicts);
        option["common_fields"] = json!(decision.common_fields);
        (ready.preview, Some(ready.merge), ready.attention)
    } else {
        let (mut preview, attention) = inspect(
            tx,
            access,
            anchor,
            command.expected_revision,
            relation.as_slice(),
        )
        .await?;
        suggestion
            .append_opposite(tx, access, anchor, &mut preview)
            .await?;
        preview.can_commit = true;
        preview.summary = json!({"relations_ignored":1});

        (preview, None, attention)
    };
    preview.detail.first_mut().ok_or_else(incomplete)?["relation_choices"] = json!([option]);
    preview.signature =
        canonical_digest(&json!([preview.signature, suggestion.key, decision.action]));
    Ok(Prepared {
        preview,
        relations: vec![suggestion.relation],
        group: None,
        binding,
        merge,
        attention,
    })
}

impl Prepared {
    fn inspection(preview: Preview) -> Self {
        Self {
            preview,
            relations: vec![],
            group: None,
            binding: None,
            merge: None,
            attention: 0,
        }
    }

    pub(in crate::cash_page::draft) async fn save(
        self,
        tx: &mut WorkspaceTx,
        access: &WorkspaceAccess,
        plan: &Plan,
        key: &str,
    ) -> FtResult<Value> {
        let state = if self.merge.is_some() {
            "confirmed"
        } else {
            "ignored"
        };
        if let Some(group) = self.group {
            joint::decide_group(tx, access, &group, &self.relations, state).await?;
        } else {
            let [relation] = self.relations.as_slice() else {
                return Err(invalid());
            };
            if let Some((edge, amount)) = self.binding {
                alternatives::bind(tx, &access.workspace, *relation, edge, amount).await?;
            }
            decide(tx, access, *relation, state).await?;
        }
        if let Some(merge) = self.merge {
            merge::save(tx, &access.workspace, &merge).await?;
        }
        let mut summary = self.preview.summary;
        summary["duplicate"] = json!(1);
        write::record(
            tx,
            access,
            &plan.command,
            Some(plan),
            key,
            write::ResultRows {
                outcomes: vec![(plan.command.transaction_id.clone(), "duplicate")],
                summary,
                pending: self
                    .preview
                    .items
                    .iter()
                    .filter(|item| item["confirmation_status"] == "pending")
                    .count() as i64,
                no_changes: false,
                attention: self.attention,
                relations: self.relations.into_iter().map(|id| (id, state)).collect(),
            },
        )
        .await
    }
}

pub(super) async fn decide(
    tx: &mut WorkspaceTx,
    access: &WorkspaceAccess,
    relation: i64,
    state: &str,
) -> FtResult<()> {
    crate::relation::set_state(tx, &access.workspace, relation, state, &access.user_id).await?;
    tx.execute("UPDATE cash_relation_candidates SET validity='stale'
            WHERE workspace_id=$1 AND relation_id=CAST(CAST($2 AS TEXT) AS BIGINT) AND validity='valid'",&[&access.workspace,&relation.to_string()]).await?;
    Ok(())
}
