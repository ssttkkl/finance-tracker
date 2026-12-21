use super::*;
use crate::cash_page::snapshot::Snapshot;

pub(in crate::cash_page::draft) struct Group {
    pub members: Value,
    pub accounts: Vec<String>,
    pub display: Map<String, Value>,
}

// 展示来源、退款净额及统计资格沿用账本投影。不能用发起编辑的流水代替整笔收支。
pub(super) async fn prepare(
    tx: &mut WorkspaceTx,
    w: &str,
    entry: &str,
    root: i64,
    identity: i64,
    target: i64,
    edited: bool,
) -> FtResult<Group> {
    let data = Snapshot::load_entry(tx, w, entry).await?;
    let rows = data.source_rows(tx, w, entry).await?;
    crate::diagnostics::blocking(move || {
        if rows.len() != data.members.len()
            || data.edges.values().any(|edge| {
                !rows.contains_key(&edge.primary) || !rows.contains_key(&edge.secondary)
            })
        {
            return Err(changed());
        }
        let mut projections = data.projections()?;
        if projections.len() != 1 {
            return Err(changed());
        }
        let projected = projections.pop().ok_or_else(changed)?;
        if projected.root != root
            || !projected.eligible
            || projected.state != "posted"
            || !projected.members.contains(&target)
            || !projected.members.contains(&identity)
            || projected.members.len() != rows.len()
        {
            return Err(changed());
        }
        render(&data, rows, &projected, target, edited)
    })
    .await
    .map_err(|_| incomplete())?
}

pub(in crate::cash_page::draft) fn render(
    data: &Snapshot,
    mut rows: BTreeMap<i64, ft_contracts::cash_ledger::OnlineSourceMember>,
    projected: &ft_core::cash::projection::Projection,
    target: i64,
    edited: bool,
) -> FtResult<Group> {
    let root = projected.root;
    let mut accounts = Vec::new();
    let mut members = Vec::new();
    let mut display = Map::new();
    for &tid in &projected.members {
        let row = rows.remove(&tid).ok_or_else(changed)?;
        if data.records[&tid].fact.draft {
            return Err(changed());
        }
        let mut fields = Map::new();
        for key in [
            "amount",
            "account_id",
            "currency",
            "occurred_at",
            "record_type",
            "record_subtype",
            "cash_granularity",
            "components",
        ] {
            let value = row.fields.get(key).ok_or_else(incomplete)?;
            fields.insert(key.to_owned(), decoded::<Value>(value.get())?);
        }
        for part in row.components {
            if !part.account_name.is_empty() && !accounts.contains(&part.account_name) {
                accounts.push(part.account_name);
            }
        }
        if tid == root {
            for k in ["currency", "record_type", "record_subtype"] {
                display.insert(k.into(), fields[k].clone());
            }
            display.insert(
                "amount".into(),
                json!(projected.amount.as_ref().map(ToString::to_string)),
            );
            display.insert(
                "occurred_at".into(),
                json!(projected
                    .occurred
                    .map(|v| format!("{}+00:00", v.sqlite_text()))),
            );
        }
        let action = if tid == target && edited {
            "update_posted"
        } else {
            "duplicate"
        };
        members.push(
            json!({"transaction_id":row.id,"row_revision":row.row_revision,"planned_action":action,
            "fields":fields,"editable_fields":[],"allowed_actions":[]}),
        );
    }
    Ok(Group {
        members: Value::Array(members),
        accounts,
        display,
    })
}
