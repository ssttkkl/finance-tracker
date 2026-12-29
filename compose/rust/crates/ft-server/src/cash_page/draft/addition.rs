pub(super) mod removal;
pub(super) mod suggestion;
use super::*;
use crate::cash_page::{association, snapshot::Snapshot};
use crate::relation::merge;
use ft_core::cash::{
    graph::{self, Edge},
    projection::{Kind, Projection},
};

#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
pub(super) struct Addition {
    target_transaction_id: String,
    expected_target_revision: i64,
    anchor_component_id: String,
    target_component_id: String,
    kind: String,
    common_fields: Option<Map<String, Value>>,
}

pub(super) struct Prepared {
    pub preview: Preview,
    edge: Edge,
    amount: String,
    merge: merge::Merge,
    attention: usize,
    replaced: Option<i64>,
    dependencies: Dependencies,
}

fn incompatible() -> FtError {
    FtError::new(422, "relation_endpoint_incompatible")
}

async fn endpoint(tx: &mut WorkspaceTx, w: &str, id: i64, expected: i64) -> FtResult<String> {
    let (origin, state, rev, entry)=rows!(tx,w,(String,String,i64,Option<String>),
        "SELECT t.record_origin,t.state,CAST(t.row_revision AS BIGINT),m.entry_id
         FROM cash_transactions t LEFT JOIN cash_entry_members m ON m.workspace_id=t.workspace_id AND m.transaction_id=t.id
         WHERE t.workspace_id=$1 AND t.id=$2 AND t.deleted_at IS NULL",id)
        .pop().ok_or_else(||FtError::conflict("record_changed"))?;
    if rev != expected {
        return Err(FtError::conflict("record_changed"));
    }
    if origin != "import" || state != "posted" {
        return Err(incompatible());
    }
    entry.ok_or_else(changed)
}

// 只装载两个收支的完整成员，不接受拆走当前组中某一条流水的操作。
async fn load(tx: &mut WorkspaceTx, w: &str, first: &str, second: &str) -> FtResult<Snapshot> {
    if first == second {
        return Err(incompatible());
    }
    let mut data = Snapshot::load_entry(tx, w, first).await?;
    append_entry(&mut data, tx, w, second).await?;
    load_accounts(&mut data, tx, w).await?;
    Ok(data)
}

async fn append_entry(
    data: &mut Snapshot,
    tx: &mut WorkspaceTx,
    w: &str,
    second: &str,
) -> FtResult<()> {
    let mut other = Snapshot::load_entry(tx, w, second).await?;
    data.records.append(&mut other.records);
    data.components.append(&mut other.components);
    data.members.append(&mut other.members);
    data.edges.append(&mut other.edges);
    data.pending.append(&mut other.pending);
    data.grouped.append(&mut other.grouped);
    data.funding.append(&mut other.funding);
    data.entries.append(&mut other.entries);
    Ok(())
}

async fn load_accounts(data: &mut Snapshot, tx: &mut WorkspaceTx, w: &str) -> FtResult<()> {
    data.accounts = Snapshot::directory_rows(tx, w)
        .await?
        .1
        .into_iter()
        .map(|a| (a.id, a))
        .collect();
    Ok(())
}

fn propose(
    data: &Snapshot,
    ids: [(i64, i64); 2],
    kind: Kind,
    joint: bool,
) -> FtResult<(Edge, String)> {
    let part = |(parent, component)| {
        let row = data.records.get(&parent).ok_or_else(changed)?;
        association::eligible(data, row)?
            .into_iter()
            .find(|p| p.id == component)
            .ok_or_else(incompatible)
    };
    let a = part(ids[0])?;
    let b = part(ids[1])?;
    if !joint && data.requires_group(kind, a.id, b.id) {
        return Err(incompatible());
    }
    let policy = |e: FtError| FtError::new(422, e.code);
    let edge = graph::propose(kind, &a, &b).map_err(policy)?;
    let amount = if kind == Kind::TransferPair {
        "0".to_string()
    } else if edge.to == b.id {
        b.amount.magnitude().to_string()
    } else {
        a.amount.magnitude().to_string()
    };
    Ok((edge, amount))
}

fn simulate(
    mut data: Snapshot,
    ids: [(i64, i64); 2],
    kind: Kind,
) -> FtResult<(Snapshot, Projection, Edge, String)> {
    let (edge, amount) = propose(&data, ids, kind, false)?;
    data.edges.insert(edge.id, edge.clone());
    let mut projections = data.projections().map_err(|e| FtError::new(422, e.code))?;
    let group = projections.pop().ok_or_else(changed)?;
    if !projections.is_empty()
        || group.members.len() != data.members.len()
        || !group.relations.contains(&edge.id)
        || group.state != "posted"
    {
        return Err(changed());
    }
    Ok((data, group, edge, amount))
}

// 同一对现金部分可通过主动选择重新确认，保留此前的拒绝或单条建议作为历史。
#[derive(serde::Serialize)]
struct Dependencies {
    prior: Option<(i64, i64)>,
    relations: Vec<(i64, i64, String)>,
    issues: Vec<(i64, i64)>,
}

impl Dependencies {
    async fn for_entries(
        tx: &mut WorkspaceTx,
        w: &str,
        entries: [&str; 2],
        pair: Option<(&str, i64, i64)>,
    ) -> FtResult<Self> {
        let [first, second] = entries;
        let issues=rows!(tx,w,(i64,i64),"SELECT CAST(i.id AS BIGINT),i.revision FROM cash_transaction_issues i
            JOIN cash_entry_members m ON i.workspace_id=m.workspace_id AND m.transaction_id=i.transaction_id
            WHERE m.workspace_id=$1 AND m.entry_id IN ($2,$3) ORDER BY i.id",first,second);
        let mut relations = Vec::new();
        let mut prior = None;

        for (id,rev,state,existing_kind,a,b) in rows!(tx,w,(i64,i64,String,String,Option<i64>,Option<i64>),
            "WITH members AS (SELECT transaction_id FROM cash_entry_members WHERE workspace_id=$1 AND entry_id IN ($2,$3))
            SELECT CAST(r.id AS BIGINT),r.row_revision,r.state,r.kind,CAST(r.primary_component_id AS BIGINT),
            CAST(r.secondary_component_id AS BIGINT) FROM transaction_relations r
            WHERE r.workspace_id=$1 AND r.active AND (r.primary_transaction_id IN (SELECT transaction_id FROM members)
              OR r.secondary_transaction_id IN (SELECT transaction_id FROM members)
              OR r.id IN (SELECT relation_id FROM cash_relation_candidates WHERE workspace_id=$1
                 AND candidate_transaction_id IN (SELECT transaction_id FROM members))) ORDER BY r.id",first,second) {
            if pair.is_some_and(|(kind,from,to)|kind==existing_kind && a.zip(b).is_some_and(|p|p==(from,to)||p==(to,from))) {
                if state=="confirmed" || rev==i64::MAX || prior.is_some(){
                    return Err(incompatible());
                }
                prior=Some((id,rev));
            }
            relations.push((id,rev,state));
        }
        Ok(Self {
            prior,
            relations,
            issues,
        })
    }

    async fn retire(&self, tx: &mut WorkspaceTx, w: &str) -> FtResult<()> {
        if let Some((id, rev)) = self.prior {
            if rows!(tx,w,(i64,),"UPDATE transaction_relations SET active=false,row_revision=row_revision+1
                WHERE workspace_id=$1 AND id=$2 AND row_revision=$3 AND state IN ('ignored','draft') AND active
                RETURNING CAST(id AS BIGINT)",id,rev).len()!=1 {return Err(changed());}
            tx.execute(
                "UPDATE cash_relation_candidates SET validity='stale' WHERE workspace_id=$1
                AND relation_id=CAST(CAST($2 AS TEXT) AS BIGINT) AND validity='valid'",
                &[w, &id.to_string()],
            )
            .await?;
        }
        Ok(())
    }
}

fn clear_pending(data: &mut Snapshot, prior: i64) {
    if let Some((left, right)) = data.pending.remove(&prior) {
        for id in [Some(left), right].into_iter().flatten() {
            if data
                .pending
                .values()
                .any(|&(a, b)| a == id || b == Some(id))
            {
                continue;
            }
            let Some(row) = data.records.get_mut(&id) else {
                continue;
            };
            row.codes.remove("relation_pending");
            row.fact.attention = !row.codes.is_empty();
        }
    }
}

async fn merged_preview(
    tx: &mut WorkspaceTx,
    w: &str,
    data: &Snapshot,
    group: &Projection,
    anchor: i64,
    merge: &merge::Merge,
    fingerprint: Value,
) -> FtResult<Preview> {
    let rows = data.source_fields(tx, w, &group.members).await?;
    let rendered = facts::group::render(data, rows, group, anchor, false)?;
    let mut display = rendered.display;
    display.extend(merge.fields.as_object().ok_or_else(incomplete)?.clone());
    display.insert("accounts".into(), json!(rendered.accounts));

    let signature = canonical_digest(&json!([
        merge,
        rendered.members,
        display,
        fingerprint,
        group.root,
        group.attention,
        group.eligible
    ]));
    let can_commit = merge.conflicts.is_empty();
    let refs: Vec<_> = group
        .members
        .iter()
        .map(|m| json!({"transaction_id":m.to_string()}))
        .collect();
    let detail = json!({"preview_item_id":anchor.to_string(),"issues":[],"field_diffs":[],
            "relation_choices":[],"relation_effects":[],"members":rendered.members});
    let pending = !can_commit || group.attention > 0;
    let item = json!({"preview_item_id":anchor.to_string(),"confirmation_status":if pending{"pending"}else{"confirmed"},
            "anticipated_state":"posted","display":display,"statistics_eligible":group.eligible,
            "member_refs":refs,"attention_reasons":[],"detail_available":true});
    let preview = Preview {
        items: vec![item],
        detail: vec![detail],
        signature,
        can_commit,
        additional: vec![],
        summary: json!({"relations_confirmed":i64::from(can_commit)}),
    };
    Ok(preview)
}

impl Addition {
    pub(super) fn validate(&self) -> FtResult<()> {
        id(&self.target_transaction_id)?;
        id(&self.anchor_component_id)?;
        id(&self.target_component_id)?;
        if self.expected_target_revision < 1 || self.kind.parse::<Kind>().is_err() {
            return Err(invalid());
        }
        Ok(())
    }

    pub(super) async fn prepare(
        &self,
        tx: &mut WorkspaceTx,
        access: &WorkspaceAccess,
        command: &Change,
    ) -> FtResult<Prepared> {
        self.simulate_choice(tx, access, command, None).await
    }

    async fn simulate_choice(
        &self,
        tx: &mut WorkspaceTx,
        access: &WorkspaceAccess,
        command: &Change,
        binding: Option<i64>,
    ) -> FtResult<Prepared> {
        let w = &access.workspace;
        let anchor = id(&command.transaction_id)?;
        let target = id(&self.target_transaction_id)?;
        let replacement = suggestion::replacement(tx, access, command, anchor).await?;
        let first = endpoint(tx, w, anchor, command.expected_revision).await?;
        let second = endpoint(tx, w, target, self.expected_target_revision).await?;
        let mut data = load(tx, w, &first, &second).await?;
        let mut ids = [
            (anchor, id(&self.anchor_component_id)?),
            (target, id(&self.target_component_id)?),
        ];
        let dependencies = Dependencies::for_entries(
            tx,
            w,
            [&first, &second],
            Some((&self.kind, ids[0].1, ids[1].1)),
        )
        .await?;
        if let Some((prior, _)) = dependencies.prior {
            // 接受已有建议时按原关系的两端顺序试算。用户打开哪条流水只决定详情入口。
            if command.relation_additions.is_empty()
                && data.pending.get(&prior) == Some(&(target, Some(anchor)))
            {
                ids.swap(0, 1);
            }
            clear_pending(&mut data, prior);
        }
        if let Some(relation) = binding {
            // 既有备选卡片只能区分流水。多项付款通过搜索明确选择现金组成项。
            if [anchor, target]
                .iter()
                .any(|id| data.records.get(id).is_none_or(|r| r.components.len() != 1))
            {
                return Err(incompatible());
            }
            if dependencies.prior.map(|p| p.0) == Some(relation) {
                // 当前建议已通过全部备选的校验入口。其他待处理关系仍须通过原有检查。
                let x = ids[0].1;
                let y = ids[1].1;
                data.grouped
                    .remove(&(self.kind.parse()?, x.min(y), x.max(y)));
            }
            clear_pending(&mut data, relation);
        }
        if let Some(original) = &replacement {
            clear_pending(&mut data, original.relation);
        }
        let kind = self.kind.parse().map_err(|_| invalid())?;
        let (data, group, edge, amount) =
            crate::diagnostics::blocking(move || simulate(data, ids, kind))
                .await
                .map_err(|_| incomplete())??;
        let merge = merge::prepare(tx, w, &group, self.common_fields.as_ref()).await?;
        let links: Vec<_> = data
            .edges
            .values()
            .filter(|e| e.id != edge.id)
            .map(|e| {
                json!([
                    e.id,
                    e.kind,
                    e.primary,
                    e.secondary,
                    e.from,
                    e.to,
                    e.roles,
                    e.applied.as_ref().map(ToString::to_string)
                ])
            })
            .collect();

        let fingerprint = json!([
            dependencies,
            links,
            edge.kind,
            edge.from,
            edge.to,
            edge.roles,
            amount
        ]);
        let mut preview = merged_preview(tx, w, &data, &group, anchor, &merge, fingerprint).await?;
        let signature = &preview.signature;
        let pair = json!([{"transaction_id":command.transaction_id},{"transaction_id":self.target_transaction_id}]);
        let suggestion = format!("sg_{}", &signature[..40]);
        let choice = json!({"suggestion_id":suggestion,"kind":self.kind,"action":"accept","allowed_actions":["accept"],
            "member_refs":pair,"candidates":[],"common_field_conflicts":merge.conflicts,"common_fields":self.common_fields,
            "relations":[{"kind":self.kind,"member_refs":pair}]});

        preview.detail[0]["relation_choices"] = json!([choice]);
        if let Some(original) = &replacement {
            original
                .include_rejection(tx, access, anchor, &mut preview)
                .await?;
        }
        Ok(Prepared {
            edge,
            amount,
            merge,
            preview,
            attention: usize::from(data.records[&anchor].fact.attention),
            replaced: replacement.map(|s| s.relation),
            dependencies,
        })
    }
}

impl Prepared {
    pub(super) async fn save(
        self,
        tx: &mut WorkspaceTx,
        access: &WorkspaceAccess,
        plan: &Plan,
        key: &str,
    ) -> FtResult<Value> {
        let w = &access.workspace;
        let command = &plan.command;
        let addition = command.relation_additions.first().ok_or_else(invalid)?;
        let mut dependencies = self.dependencies;
        let mut relations = vec![];
        if let Some(original) = self.replaced {
            suggestion::decide(tx, access, original, "ignored").await?;
            relations.push((original, "ignored"));
            // 搜索选回相同现金部分时，先保留拒绝历史，再停用它以便写入人工选择。
            if let Some((old, rev)) = &mut dependencies.prior {
                if *old == original {
                    *rev = rev
                        .checked_add(1)
                        .filter(|n| *n < i64::MAX)
                        .ok_or_else(changed)?;
                }
            }
        }
        dependencies.retire(tx, w).await?;
        let e = &self.edge;
        let sql = match tx {
            WorkspaceTx::Sqlite(_) => INSERT_SQLITE,
            WorkspaceTx::Postgres(_) => INSERT_PG,
        };
        let (relation,) = rows!(
            tx,
            w,
            (i64,),
            sql,
            &addition.kind,
            e.primary,
            e.secondary,
            e.from,
            e.to,
            &e.roles.0,
            &e.roles.1,
            &self.amount,
            id(&command.transaction_id)?,
            id(&addition.anchor_component_id)?,
            &access.user_id
        )
        .pop()
        .ok_or_else(changed)?;
        merge::save(tx, w, &self.merge).await?;
        relations.push((relation, "confirmed"));
        let mut summary = self.preview.summary;
        summary["duplicate"] = json!(1);
        write::record(
            tx,
            access,
            command,
            Some(plan),
            key,
            write::ResultRows {
                outcomes: vec![(command.transaction_id.clone(), "duplicate")],
                summary,
                pending: self
                    .preview
                    .items
                    .iter()
                    .filter(|i| i["confirmation_status"] == "pending")
                    .count() as i64,
                no_changes: false,
                attention: self.attention,
                relations,
            },
        )
        .await
    }
}

macro_rules! insert_relation {
    ($amount:literal) => {
        concat!("INSERT INTO transaction_relations(workspace_id,kind,primary_transaction_id,secondary_transaction_id,
                 primary_component_id,secondary_component_id,primary_role,secondary_role,applied_amount,anchor_transaction_id,
                 anchor_component_id,created_by,decided_by,decided_at,decision_source,decision_reason,state)
                 VALUES($1,$2,$3,$4,$5,$6,$7,$8,", $amount, ",$10,$11,$12,$12,CURRENT_TIMESTAMP,'manual','accept','confirmed')
                 RETURNING CAST(id AS BIGINT)")
    };
}
const INSERT_SQLITE: &str = insert_relation!("$9");
const INSERT_PG: &str = insert_relation!("$9::text::numeric");

// 进入添加弹窗时仅查看当前成员。空选择不能作为一次确认提交。
async fn inspect(
    tx: &mut WorkspaceTx,
    access: &WorkspaceAccess,
    anchor: i64,
    revision: i64,
    ignored: &[i64],
) -> FtResult<(Preview, usize)> {
    let w = &access.workspace;
    let entry = endpoint(tx, w, anchor, revision).await?;
    let mut data = Snapshot::load_entry(tx, w, &entry).await?;
    let dependencies = if !ignored.is_empty() {
        for &id in ignored {
            clear_pending(&mut data, id);
        }
        Some(Dependencies::for_entries(tx, w, [&entry, &entry], None).await?)
    } else {
        None
    };
    let attention = usize::from(
        data.records
            .get(&anchor)
            .ok_or_else(changed)?
            .fact
            .attention,
    );
    let rows = data
        .source_fields(tx, w, &data.members.keys().copied().collect::<Vec<_>>())
        .await?;
    crate::diagnostics::blocking(move||{
        let mut groups=data.projections()?;
        let group=groups.pop().ok_or_else(changed)?;
        if !groups.is_empty() || !group.members.contains(&anchor) || group.members.len()!=data.members.len() { return Err(changed()); }
        let current=data.entries.get(&entry).ok_or_else(changed)?;
        let rendered=facts::group::render(&data,rows,&group,anchor,false)?;
        let mut display=rendered.display;
        display.insert("accounts".into(),json!(rendered.accounts));
        display.insert("category_id".into(),json!(current.category));
        display.insert("note".into(),json!(current.note));
        display.insert("counterparty".into(),json!(current.counterparty));
        let refs:Vec<_>=group.members.iter().map(|id|json!({"transaction_id":id.to_string()})).collect();
        let item=json!({"preview_item_id":anchor.to_string(),"confirmation_status":if group.attention>0 {"pending"}else{"confirmed"},
            "anticipated_state":"posted","display":display,"statistics_eligible":group.eligible,
            "member_refs":refs,"attention_reasons":[],"detail_available":true});
        let detail=json!({"preview_item_id":anchor.to_string(),"issues":[],"field_diffs":[],
            "relation_choices":[],"relation_effects":[],"members":rendered.members});
        Ok((Preview{items:vec![item],detail:vec![detail],summary:json!({}),additional:vec![],signature:canonical_digest(&json!([entry,dependencies,rendered.members,display,group.attention,group.relations])),can_commit:false},attention))
    }).await.map_err(|_|incomplete())?
}
