//! 导入计划中的关联。来源行引用只在会话内使用，不向调用方暴露图的内部编号。
use super::{AppState, Entry, Outcome, PlannedRow, WorkspaceAccess};
use crate::relation::{self, Decision, Incoming, Proposal};
use ft_contracts::cash_ledger::{OnlineFoldedSource, OnlinePlanPeer, OnlinePlanRelation};
use ft_contracts::{ImportRelationAction as Action, ImportRelationChoice};
use ft_core::{json::canonical_digest, FtError, FtResult, LedgerTime};
use serde_json::{json, Value};
use std::{collections::BTreeMap, sync::Arc};

#[derive(Default, serde::Serialize, serde::Deserialize)]
pub(super) struct Suggestions {
    pub pairs: Vec<Proposal>,
    pub decisions: BTreeMap<usize, Decision>,
    conflicts: BTreeMap<usize, Vec<String>>,
    by_row: BTreeMap<usize, (usize, Option<usize>)>,
}

impl Suggestions {
    fn action(&self, position: usize) -> Action {
        self.decisions
            .get(&position)
            .copied()
            .map(Decision::action)
            .unwrap_or(Action::Defer)
    }

    pub(super) fn pending(&self, index: usize) -> bool {
        self.by_row
            .get(&index)
            .is_some_and(|&(position, _)| self.action(position) == Action::Defer)
    }

    pub(super) fn offset(&self, index: usize) -> Option<&Proposal> {
        let &(position, _) = self.by_row.get(&index)?;
        let pair = &self.pairs[position];
        (self.action(position) == Action::Accept && pair.kind == "refund_offset").then_some(pair)
    }

    // 只折叠同批两条新增流水。账单更新有独立的操作，跨批到达的退款也要可见。
    pub(super) fn folded(&self, index: usize) -> bool {
        self.offset(index).is_some_and(|pair| {
            pair.primary.transaction < 0
                && pair.secondary.transaction == relation::planned_id(index)
        })
    }
}

pub(super) async fn prepare(
    state: &AppState,
    access: &WorkspaceAccess,
    seq: i64,
    entry: &mut Entry,
    edits: &BTreeMap<usize, super::edits::Edit>,
) -> FtResult<()> {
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
        let fields = edits.get(&index).map(|edit| &edit.fields);
        let incoming = Incoming {
            index,
            identity: &planned.identity,
            account,
            row,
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
    let (mut tx, version) = access.begin_read(state).await?;
    if version != seq {
        return Err(FtError::conflict("plan_changed"));
    }
    let pairs = relation::preview(&mut tx, &access.workspace, &rows, &updates).await?;
    let manual = edits
        .iter()
        .filter(|(_, edit)| !edit.manual.is_empty())
        .map(|(index, edit)| {
            (
                relation::planned_id(*index),
                (edit.manual.clone(), json!(edit.fields)),
            )
        })
        .collect();
    let conflicts =
        relation::merge::import_conflicts(&mut tx, &access.workspace, &pairs, manual).await?;
    tx.commit().await?;
    let mut by_row = BTreeMap::new();
    let mut decisions = BTreeMap::new();
    for (position, pair) in pairs.iter().enumerate() {
        if pair.order_verified && !conflicts.contains_key(&position) {
            decisions.insert(position, Decision::Automatic);
        }
        for (endpoint, peer) in [
            (&pair.primary, &pair.secondary),
            (&pair.secondary, &pair.primary),
        ] {
            if let Some(index) = indices.get(&endpoint.transaction) {
                by_row.insert(*index, (position, indices.get(&peer.transaction).copied()));
            }
        }
    }
    Arc::get_mut(&mut entry.plan)
        .ok_or_else(|| FtError::internal("import_plan_failed"))?
        .relations = Suggestions {
        pairs,
        by_row,
        conflicts,
        decisions,
    };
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

pub(super) fn choose(
    entry: &mut Entry,
    session: &str,
    previous: &Suggestions,
    choices: Vec<ImportRelationChoice>,
) -> FtResult<()> {
    let invalid = || FtError::bad_request("plan_input_invalid");
    if entry.plan.relations.pairs != previous.pairs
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
    for (index, pair) in previous.pairs.iter().enumerate() {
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
    Arc::get_mut(&mut entry.plan)
        .ok_or_else(|| FtError::internal("import_plan_failed"))?
        .relations
        .decisions = decisions;
    Ok(())
}

pub(super) fn describe(
    entry: &Entry,
    session: &str,
    planned: &PlannedRow,
    item: &mut Value,
) -> FtResult<()> {
    let suggestions = &entry.plan.relations;
    let Some(&(position, _)) = suggestions.by_row.get(&planned.index) else {
        return Ok(());
    };
    let action = suggestions.action(position);
    let pair = &suggestions.pairs[position];
    let (id, members) = references(entry, session, pair);
    item["row_ref"] = json!(super::pages::refs(entry, session, planned.index).0);
    item["relation"] = json!({
        "suggestion_id":id, "kind":pair.kind, "action":action, "members":members
    });
    if let Some(fields) = suggestions.conflicts.get(&position) {
        item["relation"]["conflict_fields"] = json!(fields);
    }
    if action == Action::Accept {
        let group = pair.projection()?;
        item["relation"]["projection"] = json!({
            "economic_type":group.economic,
            "amount":group.amount.as_ref().map(ToString::to_string),
            "currency":pair.primary.currency,
        });
    }
    Ok(())
}

pub(super) async fn detail(
    state: &AppState,
    access: &WorkspaceAccess,
    entry: &Entry,
    session: &str,
    planned: &PlannedRow,
) -> FtResult<Option<OnlinePlanRelation>> {
    let suggestions = &entry.plan.relations;
    let Some(&(position, peer_index)) = suggestions.by_row.get(&planned.index) else {
        return Ok(None);
    };
    let changed = || FtError::conflict("plan_changed");
    let pair = suggestions.pairs.get(position).ok_or_else(changed)?;
    let transaction = planned.update.as_ref().map_or_else(
        || relation::planned_id(planned.index),
        |update| update.transaction,
    );
    let is_primary = pair.primary.transaction == transaction;
    let peer = if is_primary {
        &pair.secondary
    } else {
        &pair.primary
    };
    let mut folded_source = None;
    let (row_ref, transaction_id, counterparty, note) = if let Some(index) = peer_index {
        let position = entry
            .plan
            .rows
            .binary_search_by_key(&index, |p| p.index)
            .map_err(|_| changed())?;
        let other = &entry.plan.rows[position];
        let (_, raw) = entry.row(&entry.data.scan.lines[index]);
        let fields = super::pages::display_fields(entry, other);
        let row = super::pages::refs(entry, session, index).0;
        if suggestions.folded(index) {
            folded_source = Some(OnlineFoldedSource {
                edit_ref: super::edits::reference(session, &row, other),
                source_note: raw.note.clone(),
                source_counterparty: raw.counterparty.clone(),
                source_payload: serde_json::from_str(raw.original.json()?)
                    .map_err(|_| changed())?,
            });
        }
        (
            Some(row),
            None,
            fields
                .map_or(&raw.counterparty, |e| &e.counterparty)
                .clone(),
            fields.map_or(&raw.note, |e| &e.note).clone(),
        )
    } else {
        // 已在账本里的对侧只在打开详情时按当前工作区和原修订读取。
        const SQL: &str = "SELECT e.counterparty, e.note FROM cash_transactions t
            JOIN cash_entry_members m ON m.workspace_id=t.workspace_id AND m.transaction_id=t.id
            JOIN cash_entries e ON e.workspace_id=m.workspace_id AND e.id=m.entry_id
            WHERE t.workspace_id=$1 AND t.id=$2 AND t.row_revision=$3 AND t.deleted_at IS NULL";
        let (mut tx, _) = access.begin_read(state).await?;
        macro_rules! read {
            ($db:expr) => {
                sqlx::query_as::<_, (String, String)>(SQL)
                    .bind(&access.workspace)
                    .bind(peer.transaction)
                    .bind(peer.revision)
                    .fetch_optional(&mut **$db)
                    .await
                    .map_err(super::storage)?
                    .ok_or_else(changed)?
            };
        }
        let (party, note) = match &mut tx {
            super::WorkspaceTx::Sqlite(db) => read!(db),
            super::WorkspaceTx::Postgres(db) => read!(db),
        };
        tx.commit().await?;
        (None, Some(peer.transaction.to_string()), party, note)
    };
    Ok(Some(OnlinePlanRelation {
        suggestion_id: references(entry, session, pair).0,
        kind: pair.kind.clone(),
        action: match suggestions.action(position) {
            Action::Accept => "accept",
            Action::Defer => "defer",
            Action::Ignore => return Ok(None),
        }
        .into(),
        is_primary,
        peer: OnlinePlanPeer {
            folded_source,
            row_ref,
            transaction_id,
            counterparty,
            note,
            account_id: peer.account.to_string(),
            currency: peer.currency.clone(),
            amount: peer.amount.clone(),
            occurred_at: super::pages::preview_time(LedgerTime::from_micros(peer.occurred)?),
        },
    }))
}
