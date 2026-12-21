//! 导入计划中的关联。来源行引用只在会话内使用，不向调用方暴露图的内部编号。
use super::{AppState, Entry, Outcome, PlannedRow, WorkspaceAccess};
use crate::relation::{self, Incoming, Proposal};
use ft_core::{json::canonical_digest, FtError, FtResult};
use serde_json::{json, Value};
use std::{collections::BTreeMap, sync::Arc};

#[derive(Default, serde::Serialize, serde::Deserialize)]
pub(super) struct Suggestions {
    pub pairs: Vec<Proposal>,
    by_row: BTreeMap<usize, usize>,
}

pub(super) async fn prepare(
    state: &AppState,
    access: &WorkspaceAccess,
    seq: i64,
    entry: &mut Entry,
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
        let fields = entry.edit(index).map(|edit| &edit.fields);
        let incoming = Incoming {
            index,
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
    tx.commit().await?;
    let mut by_row = BTreeMap::new();
    for (position, pair) in pairs.iter().enumerate() {
        for endpoint in [&pair.primary, &pair.secondary] {
            if let Some(index) = indices.get(&endpoint.transaction) {
                by_row.insert(*index, position);
            }
        }
    }
    Arc::get_mut(&mut entry.plan)
        .ok_or_else(|| FtError::internal("import_plan_failed"))?
        .relations = Suggestions { pairs, by_row };
    Ok(())
}

pub(super) fn describe(entry: &Entry, session: &str, planned: &PlannedRow, item: &mut Value) {
    let suggestions = &entry.plan.relations;
    let Some(&position) = suggestions.by_row.get(&planned.index) else {
        return;
    };
    let pair = &suggestions.pairs[position];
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
    item["row_ref"] = json!(reference(planned.index));
    item["relation"] = json!({
        "suggestion_id":canonical_digest(&json!([members,pair])),
        "kind":pair.kind, "action":"defer", "members":members
    });
}
