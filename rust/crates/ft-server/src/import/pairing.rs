//! 导入计划中的关联。来源行引用只在会话内使用，不向调用方暴露图的内部编号。
use super::{AppState, Entry, Outcome, PlannedRow, WorkspaceAccess};
use crate::relation::{self, Decision, Endpoint, Incoming, Proposal};
use ft_contracts::cash_ledger::{
    OnlineFoldedSource, OnlineMergedRefund, OnlinePlanPeer, OnlinePlanRelation,
};
use ft_contracts::{ImportRelationAction as Action, ImportRelationChoice};
use ft_core::{json::canonical_digest, FtError, FtResult, LedgerTime};
use serde_json::{json, Value};
use std::{collections::BTreeMap, sync::Arc};

#[derive(Default, serde::Serialize, serde::Deserialize)]
pub(super) struct Suggestions {
    #[serde(default)]
    pub disabled: bool,
    pub discovery: relation::Discovery,
    available_joints: std::collections::BTreeSet<usize>,
    joint_by_pair: BTreeMap<usize, (usize, usize)>,
    first_pair: BTreeMap<usize, usize>,
    pub decisions: BTreeMap<usize, Decision>,
    conflicts: BTreeMap<usize, Vec<String>>,
    by_row: BTreeMap<usize, Vec<(usize, Option<usize>)>>,
    // 联合建议可在各端核对，不作为可以单独接受的决定。
    #[serde(default)]
    review_by_row: BTreeMap<usize, (usize, Option<usize>)>,
    refund_nets: BTreeMap<i64, String>,
}

impl Suggestions {
    fn select_joints(&mut self) {
        self.joint_by_pair.clear();
        for &index in &self.available_joints {
            let joint = &self.discovery.joints[index];
            if joint.action(|p| self.action(p)) == Action::Accept {
                for (offset, refund) in joint.refunds.iter().enumerate() {
                    for &position in &refund.requires {
                        self.joint_by_pair.insert(position, (index, offset));
                    }
                }
            }
        }
        // 预览按来源行分页。共同生效的历史关联随本组首项返回，不按金额排序。
        self.first_pair.clear();
        for &(position, _) in self.by_row.values().flatten() {
            if let Some(&(index, _)) = self.joint_by_pair.get(&position) {
                self.first_pair.entry(index).or_insert(position);
            }
        }
    }

    pub(super) fn active_joints(&self) -> std::collections::BTreeSet<usize> {
        self.first_pair.keys().copied().collect()
    }

    fn action(&self, position: usize) -> Action {
        self.decisions
            .get(&position)
            .copied()
            .map(Decision::action)
            .unwrap_or(Action::Defer)
    }

    fn review(&self, index: usize) -> Option<(usize, Option<usize>)> {
        let &(id, peer) = self.review_by_row.get(&index)?;
        (self.discovery.joints[id].action(|p| self.action(p)) == Action::Defer)
            .then_some((id, peer))
    }

    pub(super) fn pending(&self, index: usize) -> bool {
        self.review(index).is_some()
            || self.by_row.get(&index).is_some_and(|refs| {
                refs.iter()
                    .any(|&(position, _)| self.action(position) == Action::Defer)
            })
    }

    fn accepted_link(&self, index: usize) -> Option<(&Proposal, Option<usize>)> {
        self.by_row
            .get(&index)?
            .iter()
            .find_map(|&(position, peer)| {
                let pair = &self.discovery.pairs[position];
                (self.action(position) == Action::Accept
                    && matches!(pair.kind.as_str(), "refund_offset" | "payment_mirror"))
                .then_some((pair, peer))
            })
    }

    pub(super) fn accepted(&self, index: usize) -> Option<&Proposal> {
        self.accepted_link(index).map(|(pair, _)| pair)
    }

    // 只折叠同批新增流水。仍有建议的消费留在列表，建议继续引用真实端点。
    pub(super) fn folded(&self, index: usize) -> bool {
        let Some((pair, Some(peer))) = self.accepted_link(index) else {
            return false;
        };
        if pair.primary.transaction >= 0 || pair.secondary.transaction >= 0 {
            return false;
        }
        if pair.kind == "payment_mirror" && self.pending(index) != self.pending(peer) {
            return self.pending(peer);
        }
        pair.secondary.transaction == relation::planned_id(index)
    }
}

pub(super) async fn prepare(
    state: &AppState,
    access: &WorkspaceAccess,
    seq: i64,
    entry: &mut Entry,
    edits: &BTreeMap<usize, super::edits::Edit>,
    previous: Option<&Suggestions>,
) -> FtResult<()> {
    let (mut tx, version) = access.begin_read(state).await?;
    if version != seq {
        return Err(FtError::conflict("plan_changed"));
    }
    let disabled = match previous {
        Some(saved) => saved.disabled,
        None => !access.import_pairing(&mut tx).await?.enabled,
    };
    if disabled {
        Arc::get_mut(&mut entry.plan)
            .ok_or_else(|| FtError::internal("import_plan_failed"))?
            .relations = Suggestions {
            disabled,
            ..Default::default()
        };
        return tx.commit().await;
    }
    let mut rows = Vec::new();
    let mut updates = BTreeMap::new();
    let mut indices = BTreeMap::new();
    for planned in &entry.plan.rows {
        let Some(account) = planned.assigned.account() else {
            continue;
        };
        let index = planned.index;
        if planned.assigned.draft || matches!(entry.plan.outcomes[index], Outcome::Later) {
            continue;
        }
        let (source, row) = entry.row(&entry.data.scan.lines[index]);
        let fields = edits
            .get(&index)
            .map(|edit| &edit.fields)
            .or_else(|| planned.update.as_ref().map(|update| &update.effective));
        let incoming = Incoming {
            index,
            identity: &planned.identity,
            account,
            row,
            party_supplied: planned
                .update
                .as_ref()
                .is_none_or(|update| update.party_supplied),
            source,
            occurred: &planned.occurred_at_utc,
            metadata: planned.metadata()?,
            account_number: fields.map_or(&row.counterparty_account, |f| &f.counterparty_account),
            attrs: fields.map_or(&row.counterparty_account_attrs, |f| {
                &f.counterparty_account_attrs
            }),
        };
        if let Some(change) = &planned.update {
            indices.insert(change.transaction, index);
            updates.insert(change.transaction, incoming);
        } else {
            indices.insert(relation::planned_id(index), index);
            rows.push(incoming);
        }
    }
    let discovery = relation::preview(&mut tx, &access.workspace, &rows, &updates).await?;
    let mut manual = edits
        .iter()
        .filter(|(_, edit)| !edit.manual.is_empty())
        .map(|(index, edit)| {
            (
                relation::planned_id(*index),
                (edit.manual.clone(), json!(edit.fields)),
            )
        })
        .collect();
    let members = |pair: &Proposal| [pair.primary.transaction, pair.secondary.transaction];
    let pairs = &discovery.pairs;
    let conflicts = relation::merge::import_conflicts(
        &mut tx,
        &access.workspace,
        pairs.iter().map(|pair| members(pair).to_vec()),
        &mut manual,
    )
    .await?;
    let groups = discovery.joints.iter().map(|joint| {
        joint
            .payment
            .iter()
            .chain(joint.refunds.iter().map(|r| &r.pair))
            .chain(&joint.previous)
            .flat_map(members)
            .collect()
    });
    let blocked =
        relation::merge::import_conflicts(&mut tx, &access.workspace, groups, &mut manual).await?;
    let available_joints = (0..discovery.joints.len())
        .filter(|index| !blocked.contains_key(index))
        .collect();
    tx.commit().await?;
    let mut by_row = BTreeMap::new();
    let mut decisions = BTreeMap::new();
    let endpoints = |pair: &Proposal| {
        let a = indices.get(&pair.primary.transaction).copied();
        let b = indices.get(&pair.secondary.transaction).copied();
        [(a, b), (b, a)]
            .into_iter()
            .filter_map(|(row, peer)| Some((row?, peer)))
    };
    for (position, pair) in pairs.iter().enumerate() {
        if pair.verified() && !conflicts.contains_key(&position) {
            decisions.insert(position, Decision::Automatic);
        }
        for (row, peer) in endpoints(pair) {
            by_row
                .entry(row)
                .or_insert_with(Vec::new)
                .push((position, peer));
        }
    }
    let mut review_by_row = BTreeMap::new();
    for (position, joint) in discovery.joints.iter().enumerate() {
        for pair in joint.full_mirrors().into_iter().flatten() {
            for (row, peer) in endpoints(pair) {
                review_by_row.insert(row, (position, peer));
            }
        }
    }
    let mut suggestions = Suggestions {
        disabled,
        discovery,
        available_joints,
        joint_by_pair: BTreeMap::new(),
        first_pair: BTreeMap::new(),
        by_row,
        review_by_row,
        refund_nets: BTreeMap::new(),
        conflicts,
        decisions,
    };
    suggestions.select_joints();
    Arc::get_mut(&mut entry.plan)
        .ok_or_else(|| FtError::internal("import_plan_failed"))?
        .relations = suggestions;
    Ok(())
}

fn references(entry: &Entry, session: &str, pair: &Proposal) -> (String, [Value; 2]) {
    let reference = |index| super::pages::refs(entry, session, index).0;
    let member = |id: i64| {
        if id < 0 {
            json!({"row_ref": reference((id - i64::MIN) as usize)})
        } else {
            json!({"transaction_id":id.to_string()})
        }
    };
    let members = [
        member(pair.primary.transaction),
        member(pair.secondary.transaction),
    ];
    (canonical_digest(&json!([session, members, pair])), members)
}

pub(super) async fn choose(
    state: &AppState,
    access: &WorkspaceAccess,
    entry: &mut Entry,
    session: &str,
    previous: &Suggestions,
    choices: Vec<ImportRelationChoice>,
) -> FtResult<()> {
    let invalid = || FtError::bad_request("plan_input_invalid");
    if entry.plan.relations.discovery != previous.discovery
        || entry.plan.relations.available_joints != previous.available_joints
        || entry.plan.relations.conflicts != previous.conflicts
    {
        return Err(FtError::conflict("plan_changed"));
    }
    let mut requested = BTreeMap::new();
    for choice in choices {
        if requested
            .insert(choice.suggestion_id, choice.action)
            .is_some()
        {
            return Err(invalid());
        }
    }
    let mut decisions = previous.decisions.clone();
    for (index, pair) in previous.discovery.pairs.iter().enumerate() {
        if requested.is_empty() {
            break;
        }
        if let Some(action) = requested.remove(&references(entry, session, pair).0) {
            if action == Action::Accept {
                if entry.plan.relations.conflicts.contains_key(&index) {
                    return Err(FtError::conflict("common_field_conflict"));
                }
                pair.projection()?;
            }
            decisions.insert(index, Decision::Explicit(action));
        }
    }
    if !requested.is_empty() {
        return Err(invalid());
    }
    let suggestions = &mut Arc::get_mut(&mut entry.plan)
        .ok_or_else(|| FtError::internal("import_plan_failed"))?
        .relations;
    suggestions.decisions = decisions;
    suggestions.select_joints();
    // 同笔支付先入组。两端的抵扣都使用合并后的消费额度。
    let mut groups = BTreeMap::new();
    let mut payments = BTreeMap::new();
    let accepted: Vec<_> = suggestions
        .discovery
        .pairs
        .iter()
        .enumerate()
        .filter_map(|(pos, pair)| (suggestions.action(pos) == Action::Accept).then_some(pair))
        .collect();
    for &pair in &accepted {
        if pair.kind == "payment_mirror" {
            payments.insert(pair.secondary.transaction, pair.event);
            groups.entry(pair.event).or_insert_with(Vec::new).push(pair);
        }
    }
    for pair in accepted {
        if pair.kind == "refund_offset" {
            let event = payments.get(&pair.event).copied().unwrap_or(pair.event);
            groups.entry(event).or_default().push(pair);
        }
    }
    groups.retain(|_, links| links.len() > 1);
    if !groups.is_empty() {
        let members = groups.values().map(|links| {
            links
                .iter()
                .flat_map(|p| [p.primary.transaction, p.secondary.transaction])
                .collect::<std::collections::BTreeSet<_>>()
                .into_iter()
                .collect()
        });
        let (mut tx, _) = access.begin_read(state).await?;
        if !relation::merge::import_conflicts(
            &mut tx,
            &access.workspace,
            members,
            &mut BTreeMap::new(),
        )
        .await?
        .is_empty()
        {
            return Err(FtError::conflict("common_field_conflict"));
        }
        tx.commit().await?;
        for links in groups.into_values() {
            let group = Proposal::project_group(&links)?;
            let net = group
                .amount
                .ok_or_else(|| FtError::conflict("plan_changed"))?;
            for pair in links {
                suggestions.refund_nets.insert(pair.event, net.to_string());
            }
        }
    }
    Ok(())
}

fn transaction_of(planned: &PlannedRow) -> i64 {
    planned.update.as_ref().map_or_else(
        || relation::planned_id(planned.index),
        |update| update.transaction,
    )
}

pub(super) fn describe(
    entry: &Entry,
    session: &str,
    planned: &PlannedRow,
    item: &mut Value,
) -> FtResult<()> {
    let suggestions = &entry.plan.relations;
    let selected = suggestions.review_links(planned.index, transaction_of(planned))?;
    let mut relations = Vec::with_capacity(selected.len());
    if !selected.is_empty() {
        item["row_ref"] = json!(super::pages::refs(entry, session, planned.index).0);
    }
    for ReviewLink {
        position,
        action,
        pair,
        merged,
        ..
    } in selected
    {
        let (id, members) = references(entry, session, pair);
        let mut value = json!({
            "suggestion_id":id, "kind":pair.kind, "action":action, "members":members
        });
        if let Some(position) = position {
            if let Some(&(index, offset)) = suggestions.joint_by_pair.get(&position) {
                let joint = &suggestions.discovery.joints[index];
                let links = joint.payment.iter().chain([&joint.refunds[offset].pair]);
                let previous = if suggestions.first_pair.get(&index) == Some(&position) {
                    joint.previous.as_slice()
                } else {
                    &[]
                };
                value["payment_mirrors"] = json!(links
                    .chain(previous)
                    .map(|link| references(entry, session, link).1)
                    .collect::<Vec<_>>());
            }
            if let Some(fields) = suggestions.conflicts.get(&position) {
                value["conflict_fields"] = json!(fields);
            }
        } else {
            value["review_together"] = json!(true);
        }
        if let Some((relation, expense, refund)) = merged.filter(|_| pair.kind == "payment_mirror")
        {
            value["merged_refund"] = json!({
                "relation_id":relation.to_string(),
                "expense_transaction_id":expense.transaction.to_string(),
                "refund_transaction_id":refund.transaction.to_string(),
                "amount":refund.amount,
                "currency":refund.currency,
            });
        }
        if action == Action::Accept {
            let group = pair.projection()?;
            value["projection"] = json!({
                "economic_type":group.economic,
                "amount":suggestions.refund_nets.get(&pair.event).cloned().or_else(|| group.amount.as_ref().map(ToString::to_string)),
                "currency":pair.primary.currency,
            });
        }
        relations.push(value);
    }
    item["relations"] = Value::Array(relations);
    Ok(())
}

type SavedOffset<'a> = (i64, &'a Endpoint, &'a Endpoint);

struct ReviewLink<'a> {
    action: Action,
    // 只有可单独决定的关联才指向计划中的决定位置。
    position: Option<usize>,
    pair: &'a Proposal,
    peer_index: Option<usize>,
    merged: Option<SavedOffset<'a>>,
}

impl Suggestions {
    // 一侧已抵扣时，沿本次抵扣的另一侧读取旧消费和退款。预期合并与待核对使用同一依据。
    fn saved_offset(&self, index: usize, offset: usize) -> FtResult<Option<SavedOffset<'_>>> {
        let changed = || FtError::conflict("plan_changed");
        let joint = &self.discovery.joints[index];
        let refund = &joint.refunds[offset];
        let Some(id) = refund.saved_relation else {
            return Ok(None);
        };
        let [pos] = refund.requires.as_slice() else {
            return Err(changed());
        };
        let paid = joint.payment.as_ref().ok_or_else(changed)?;
        let incoming = &self.discovery.pairs[*pos].primary;
        if paid.primary.transaction == incoming.transaction {
            Ok(Some((id, &paid.secondary, &refund.pair.secondary)))
        } else if paid.secondary.transaction == incoming.transaction {
            Ok(Some((id, &paid.primary, &refund.pair.primary)))
        } else {
            Err(changed())
        }
    }

    fn review_links(&self, index: usize, transaction: i64) -> FtResult<Vec<ReviewLink<'_>>> {
        let changed = || FtError::conflict("plan_changed");
        let mut links = Vec::new();
        for &(pos, peer_index) in self.by_row.get(&index).into_iter().flatten() {
            let pair = self.discovery.pairs.get(pos).ok_or_else(changed)?;
            let merged = if let Some(&(joint, offset)) = self.joint_by_pair.get(&pos) {
                self.saved_offset(joint, offset)?
            } else if let Some(saved) = &pair.saved_refund {
                let expense = [&pair.primary, &pair.secondary]
                    .into_iter()
                    .find(|end| end.transaction == saved.expense)
                    .ok_or_else(changed)?;
                Some((saved.relation, expense, &saved.returned))
            } else {
                None
            };
            links.push(ReviewLink {
                action: self.action(pos),
                position: Some(pos),
                pair,
                peer_index,
                merged,
            });
        }
        if let Some((joint, peer_index)) = self.review(index) {
            let [paid, returned] = self.discovery.joints[joint]
                .full_mirrors()
                .ok_or_else(changed)?;
            let (pair, merged) = if paid.primary.transaction == transaction
                || paid.secondary.transaction == transaction
            {
                (paid, self.saved_offset(joint, 0)?)
            } else {
                (returned, None)
            };
            links.push(ReviewLink {
                action: Action::Defer,
                position: None,
                pair,
                peer_index,
                merged,
            });
        }
        Ok(links)
    }
}

pub(super) async fn detail(
    state: &AppState,
    access: &WorkspaceAccess,
    entry: &Entry,
    session: &str,
    planned: &PlannedRow,
) -> FtResult<Vec<OnlinePlanRelation>> {
    let suggestions = &entry.plan.relations;
    let mut links = Vec::new();
    let mut ids = std::collections::BTreeSet::new();
    let transaction = transaction_of(planned);
    let changed = || FtError::conflict("plan_changed");
    let selected = suggestions.review_links(planned.index, transaction)?;
    for link in &selected {
        if link.peer_index.is_none() {
            ids.insert(link.pair.opposite(transaction)?.transaction);
        }
        if let Some((_, expense, refund)) = link.merged {
            ids.extend([expense.transaction, refund.transaction]);
        }
    }
    let saved = saved_members(state, access, ids).await?;
    let member = |endpoint: &relation::Endpoint, include_row| {
        saved_member(&saved, endpoint, entry, session, include_row)
    };
    for ReviewLink {
        action,
        position,
        pair,
        peer_index,
        merged,
    } in selected
    {
        let is_primary = pair.primary.transaction == transaction;
        let peer = pair.opposite(transaction)?;
        let peer = if let Some(index) = peer_index {
            let mut folded_source = None;
            let row_position = entry
                .plan
                .rows
                .binary_search_by_key(&index, |p| p.index)
                .map_err(|_| changed())?;
            let other = &entry.plan.rows[row_position];
            let (_, raw) = entry.row(&entry.data.scan.lines[index]);
            let fields = super::pages::display_fields(entry, other);
            let row = super::pages::refs(entry, session, index).0;
            if action == Action::Accept && suggestions.folded(index) {
                folded_source = Some(OnlineFoldedSource {
                    edit_ref: super::edits::reference(session, &row, other),
                    source_note: raw.note.clone(),
                    source_counterparty: raw.counterparty.clone(),
                    source_payload: serde_json::from_str(raw.original.json()?)
                        .map_err(|_| changed())?,
                });
            }
            OnlinePlanPeer {
                folded_source,
                row_ref: Some(row),
                transaction_id: None,
                counterparty: fields
                    .map_or(&raw.counterparty, |e| &e.counterparty)
                    .clone(),
                note: fields.map_or(&raw.note, |e| &e.note).clone(),
                account_id: peer.account.to_string(),
                currency: peer.currency.clone(),
                amount: peer.amount.clone(),
                occurred_at: super::pages::preview_time(LedgerTime::from_micros(peer.occurred)?),
            }
        } else {
            member(peer, false)?
        };
        let merged_refund = if let Some((id, expense, refund)) = merged {
            Some(OnlineMergedRefund {
                relation_id: id.to_string(),
                expense: member(expense, action == Action::Defer)?,
                refund: member(refund, false)?,
            })
        } else {
            None
        };
        links.push(OnlinePlanRelation {
            suggestion_id: references(entry, session, pair).0,
            kind: pair.kind.clone(),
            review_together: position.is_none().then_some(true),
            action: match action {
                Action::Accept => "accept",
                Action::Defer => "defer",
                Action::Ignore => continue,
            }
            .into(),
            is_primary,
            merged_refund,
            peer,
        });
    }
    Ok(links)
}

type SavedMembers = BTreeMap<(i64, i64), (String, String)>;

async fn saved_members(
    state: &AppState,
    access: &WorkspaceAccess,
    ids: std::collections::BTreeSet<i64>,
) -> FtResult<SavedMembers> {
    if ids.is_empty() {
        return Ok(BTreeMap::new());
    }
    let (mut tx, _) = access.begin_read(state).await?;
    let filter = match &tx {
        super::WorkspaceTx::Sqlite(_) => "SELECT value FROM json_each($2)",
        super::WorkspaceTx::Postgres(_) => {
            "SELECT CAST(value AS BIGINT) FROM json_array_elements_text($2::json)"
        }
    };
    let sql = format!(
        "SELECT CAST(id AS BIGINT), row_revision, counterparty, note FROM cash_transactions
        WHERE workspace_id=$1 AND id IN ({filter}) AND deleted_at IS NULL"
    );
    macro_rules! read {
        ($db:expr) => {
            sqlx::query_as::<_, (i64, i64, String, String)>(sqlx::AssertSqlSafe(sql))
                .bind(&access.workspace)
                .bind(json!(ids).to_string())
                .fetch_all(&mut **$db)
                .await
                .map_err(super::storage)?
        };
    }
    let rows = match &mut tx {
        super::WorkspaceTx::Sqlite(db) => read!(db),
        super::WorkspaceTx::Postgres(db) => read!(db),
    };
    tx.commit().await?;
    Ok(rows
        .into_iter()
        .map(|(id, rev, party, note)| ((id, rev), (party, note)))
        .collect())
}

fn saved_member(
    saved: &SavedMembers,
    peer: &relation::Endpoint,
    entry: &Entry,
    session: &str,
    include_row: bool,
) -> FtResult<OnlinePlanPeer> {
    let mut row_ref = None;
    // 另一会话可能已写到相同的目标修订。先检查计划所依据的原修订。
    let changed = || FtError::conflict("plan_changed");
    let planned_update = entry.plan.rows.iter().find_map(|row| {
        let update = row.update.as_ref()?;
        (update.transaction == peer.transaction
            && matches!(entry.plan.outcomes[row.index], Outcome::Updated))
        .then_some((row, update))
    });
    let (party, note) = if let Some((row, update)) = planned_update {
        if update.revision.checked_add(1) != Some(peer.revision)
            || !saved.contains_key(&(peer.transaction, update.revision))
        {
            return Err(changed());
        }
        let (_, raw) = entry.row(&entry.data.scan.lines[row.index]);
        if include_row {
            row_ref = Some(super::pages::refs(entry, session, row.index).0);
            let fields = super::pages::display_fields(entry, row)
                .ok_or_else(|| FtError::conflict("plan_changed"))?;
            (fields.counterparty.clone(), fields.note.clone())
        } else {
            (raw.counterparty.clone(), raw.note.clone())
        }
    } else {
        saved
            .get(&(peer.transaction, peer.revision))
            .ok_or_else(changed)?
            .clone()
    };
    Ok(OnlinePlanPeer {
        transaction_id: row_ref.is_none().then(|| peer.transaction.to_string()),
        row_ref,
        folded_source: None,
        counterparty: party,
        note,
        account_id: peer.account.to_string(),
        currency: peer.currency.clone(),
        amount: peer.amount.clone(),
        occurred_at: super::pages::preview_time(LedgerTime::from_micros(peer.occurred)?),
    })
}
