use super::{
    snapshot::{incomplete, rows, Snapshot},
    ApiResult, AppState, Json, JsonRejection, ReadWorkspace, State,
};
use crate::workspace_access::WorkspaceTx;
use ft_contracts::{cash_evidence::*, cash_ledger::CashMembersRequest};
use ft_core::{
    cash::{projection::Projection, Amount},
    FtError, FtResult,
};
use serde_json::{json, Value};
use std::collections::BTreeMap;

pub(crate) async fn cash_evidence(
    State(state): State<AppState>,
    ReadWorkspace(access): ReadWorkspace,
    request: Result<Json<CashMembersRequest>, JsonRejection>,
) -> ApiResult<Evidence> {
    let Json(request) = request.map_err(|_| FtError::bad_request("invalid_request"))?;
    let w = &access.workspace;
    let (mut tx, version) = access.begin_read(&state).await?;
    let snapshot = Snapshot::load(&mut tx, w).await?;
    let (data, mut projection, group) = crate::diagnostics::blocking(move || {
        let view = snapshot.evidence_view(&request.projection_id)?;
        let rendered = view.render(version);
        let group = view.projection;
        Ok::<_, FtError>((snapshot, rendered, group))
    })
    .await
    .map_err(|_| incomplete())??;
    let entry = projection.entry_id.as_deref().ok_or_else(incomplete)?;
    let records = records(&mut tx, w, &data, entry).await?;
    let (accepted_relations, inactive_relation_hints) =
        relations(&mut tx, w, entry, &group, &records).await?;
    let funding_relation = funding(&mut tx, w, group.funding).await?;
    tx.commit().await?;
    if !records.values().any(|r| r.record.category.is_some()) {
        projection.category = None;
    }
    let root_record = records.get(&group.root).ok_or_else(incomplete)?.clone();
    let mut members = Vec::new();
    let mut refund_timeline = Vec::new();
    for id in group.members {
        let mut record = records.get(&id).ok_or_else(incomplete)?.clone();
        let roles = group.roles.get(&id).ok_or_else(incomplete)?;
        if roles.contains("refund") {
            let r = &record.record;
            refund_timeline.push(Refund {
                record_id: data
                    .records
                    .get(&id)
                    .ok_or_else(incomplete)?
                    .record_id
                    .clone(),
                occurred_at: r.occurred_at.clone(),
                amount: r.amount.clone(),
                currency: r.currency.clone(),
                source_type: r.source_type.clone(),
            });
        }
        record.roles = Some(roles.iter().map(|r| r.to_string()).collect());
        members.push(record);
    }
    access.recheck_read(&state).await?;
    Ok(Json(Evidence {
        projection_version: version,
        projection,
        root_record,
        members,
        accepted_relations,
        inactive_relation_hints,
        refund_timeline,
        funding_relation,
    }))
}

type Records = BTreeMap<i64, Member>;

fn account(data: &Snapshot, id: Option<i64>) -> FtResult<Option<Account>> {
    id.map(|id| {
        let a = data.accounts.get(&id).ok_or_else(incomplete)?;
        Ok(Account {
            id,
            name: a.name.clone(),
            r#type: a.r#type.clone(),
            active: a.active,
        })
    })
    .transpose()
}

// 只计算一次成员和关联对侧的编号，避免 SQLite 为每笔无关流水重复查找关联。
async fn records(tx: &mut WorkspaceTx, w: &str, data: &Snapshot, entry: &str) -> FtResult<Records> {
    type Text = Option<String>;
    type Row = (
        i64,
        String,
        String,
        String,
        Text,
        Text,
        Text,
        Option<i64>,
        Option<i64>,
        Text,
    );
    let mut records = Records::new();
    let rows=rows!(tx,w,Row,
        "WITH members AS (SELECT transaction_id FROM cash_entry_members WHERE workspace_id=$1 AND entry_id=$2),
         related AS (SELECT CASE WHEN primary_component_id IS NOT NULL THEN primary_transaction_id END AS primary_transaction_id,
                            CASE WHEN secondary_component_id IS NOT NULL THEN secondary_transaction_id END AS secondary_transaction_id
                            FROM transaction_relations
          WHERE workspace_id=$1 AND (primary_transaction_id IN (SELECT transaction_id FROM members)
                            OR secondary_transaction_id IN (SELECT transaction_id FROM members))),
         targets AS MATERIALIZED (SELECT transaction_id FROM members UNION SELECT primary_transaction_id FROM related UNION SELECT secondary_transaction_id FROM related)
         SELECT CAST(t.id AS BIGINT),t.counterparty,t.counterparty_account,t.note,t.category_id,t.record_type,t.record_subtype,
         CAST(c.id AS BIGINT),CAST(c.ordinal AS BIGINT),c.label
         FROM targets JOIN cash_transactions t ON t.id=targets.transaction_id
         LEFT JOIN cash_transaction_components c ON c.workspace_id=t.workspace_id AND c.cash_transaction_id=t.id
         WHERE t.workspace_id=$1 AND t.deleted_at IS NULL ORDER BY t.id,c.ordinal,c.id",entry);
    for (id, party, other, note, category, kind, subtype, component, ordinal, label) in rows {
        let row = data.records.get(&id).ok_or_else(incomplete)?;
        let f = &row.fact;
        if let std::collections::btree_map::Entry::Vacant(slot) = records.entry(id) {
            let acc = account(data, f.account)?;
            let category = category
                .map(|id| {
                    let c = data.categories.get(&id).ok_or_else(incomplete)?;
                    Ok::<_, FtError>(Category {
                        id,
                        name: c.name.clone(),
                        path: c.path.clone(),
                    })
                })
                .transpose()?;
            let record = Record {
                id: id.to_string(),
                occurred_at: f.occurred.map(|t| format!("{}+00:00", t.sqlite_text())),
                account_name: acc.as_ref().map(|a| a.name.clone()).unwrap_or_default(),
                account_type: Some(
                    acc.as_ref()
                        .map(|a| a.r#type.clone())
                        .unwrap_or_else(|| "cash".into()),
                ),
                account: acc,
                account_id: f.account,
                counterparty: party,
                counterparty_account: other,
                note,
                category,
                record_type: kind,
                record_subtype: subtype,
                amount: f.amount.as_ref().map(ToString::to_string),
                currency: f.currency.clone(),
                source_type: row.source.clone(),
                state: if f.draft { "draft" } else { "posted" }.into(),
                row_revision: row.revision,
            };
            slot.insert(Member {
                record,
                components: vec![],
                roles: None,
                cash_granularity: if f.aggregate { "aggregate" } else { "atomic" }.into(),
            });
        }
        if let Some(component) = component {
            let c = data.components.get(&component).ok_or_else(incomplete)?;
            let acc = account(data, c.account)?;
            let part = Part {
                id: component.to_string(),
                amount: c.amount.as_ref().map(ToString::to_string),
                currency: c.currency.clone(),
                account_id: c.account,
                ordinal: ordinal.ok_or_else(incomplete)?,
                label: label.ok_or_else(incomplete)?,
            };
            records
                .get_mut(&id)
                .ok_or_else(incomplete)?
                .components
                .push(Component {
                    part,
                    cash_transaction_id: id.to_string(),
                    account_name: acc.as_ref().map(|a| a.name.clone()).unwrap_or_default(),
                    account_type: acc.as_ref().map(|a| a.r#type.clone()),
                    account: acc,
                });
        }
    }
    Ok(records)
}

fn endpoint(records: &Records, parent: Option<i64>, id: Option<i64>) -> FtResult<Option<Endpoint>> {
    let Some(member) = parent.and_then(|p| records.get(&p)) else {
        return Ok(None);
    };
    let Some(component_id) = id.map(|id| id.to_string()) else {
        return Ok(None);
    };
    let c = member
        .components
        .iter()
        .find(|c| c.part.id == component_id)
        .ok_or_else(incomplete)?;
    let record = Record {
        amount: c.part.amount.clone(),
        currency: c.part.currency.clone(),
        account: c.account.clone(),
        account_id: c.part.account_id,
        account_name: c.account_name.clone(),
        account_type: c.account_type.clone(),
        ..member.record.clone()
    };
    Ok(Some(Endpoint {
        record,
        component_id,
        component: c.part.clone(),
    }))
}

async fn relations(
    tx: &mut WorkspaceTx,
    w: &str,
    entry: &str,
    group: &Projection,
    records: &Records,
) -> FtResult<(Vec<Relation>, Vec<Relation>)> {
    type Id = Option<i64>;
    type Row = (i64, String, String, bool, String, i64, Id, Id, Id, String);
    let mut accepted = BTreeMap::new();
    let mut inactive = Vec::new();
    let rows=rows!(tx,w,Row,
        "WITH members AS (SELECT transaction_id FROM cash_entry_members WHERE workspace_id=$1 AND entry_id=$2)
         SELECT CAST(id AS BIGINT),kind,state,active,rule_id,CAST(primary_transaction_id AS BIGINT),
         CAST(secondary_transaction_id AS BIGINT),CAST(primary_component_id AS BIGINT),CAST(secondary_component_id AS BIGINT),CAST(applied_amount AS TEXT)
         FROM transaction_relations WHERE workspace_id=$1 AND (primary_transaction_id IN (SELECT transaction_id FROM members)
            OR secondary_transaction_id IN (SELECT transaction_id FROM members)) ORDER BY id",entry);
    for (id, kind, state, active, rule, a, b, from, to, value) in rows {
        let status = match (active, state.as_str()) {
            (false, _) => Some("superseded"),
            (true, "confirmed") => None,
            (true, "ignored") => Some("rejected"),
            (true, "draft") => Some("pending_review"),
            _ => return Err(incomplete()),
        };
        let first = from.map(|v| v.to_string());
        let second = to.map(|v| v.to_string());
        let relation = Relation {
            id: id.to_string(),
            kind,
            rule_id: status.is_none().then_some(rule),
            status: status.map(String::from),
            primary_record: endpoint(records, Some(a), from)?,
            secondary_record: endpoint(records, b, to)?,
            primary_component_id: first.clone(),
            primary_fact_id: first,
            secondary_component_id: second.clone(),
            secondary_fact_id: second,
            applied_amount: Amount::from_fact(&value)?.to_string(),
        };
        if status.is_none() {
            accepted.insert(i128::from(id), relation);
        } else {
            inactive.push(relation);
        }
    }
    inactive.sort_by(|a, b| a.status.cmp(&b.status));
    let active = group
        .relations
        .iter()
        .map(|id| accepted.remove(id).ok_or_else(incomplete))
        .collect::<FtResult<_>>()?;
    Ok((active, inactive))
}

async fn funding(tx: &mut WorkspaceTx, w: &str, id: Option<i64>) -> FtResult<Option<Funding>> {
    let Some(id) = id else { return Ok(None) };
    let (event,direction,rule_id,raw)=rows!(tx,w,(i64,String,String,String),
        "SELECT CAST(investment_event_id AS BIGINT),direction,rule_id,CAST(evidence AS TEXT)
         FROM cash_investment_funding_relations WHERE workspace_id=$1 AND id=$2 AND status='accepted' AND active_slot='active'",id)
        .pop().ok_or_else(incomplete)?;
    let evidence = funding_evidence(&raw)?;
    Ok(Some(Funding {
        id: id.to_string(),
        investment_event_id: event.to_string(),
        direction,
        status: "accepted".into(),
        rule_id,
        evidence,
    }))
}

pub(crate) fn funding_evidence(raw: &str) -> FtResult<FundingEvidence> {
    let v: Value = serde_json::from_str(raw).map_err(|_| incomplete())?;
    let keys = &v["match_keys"];
    let allowed = keys == &json!(["amount", "currency", "direction", "business_day"])
        || keys == &json!(["institution_name", "direction", "business_day"]);
    let evidence = FundingEvidence {
        business_day_window: v["business_day_window"]
            .as_i64()
            .filter(|n| (0..=7).contains(n)),
        candidate_count: v["candidate_count"]
            .as_i64()
            .filter(|n| (1..=100000).contains(n)),
        cash_record_type: v["cash_record_type"]
            .as_str()
            .filter(|s| {
                matches!(
                    *s,
                    "investment_in" | "investment_out" | "transfer_in" | "transfer_out"
                )
            })
            .map(str::to_owned),
        match_keys: if allowed {
            Some(serde_json::from_value(keys.clone()).map_err(|_| incomplete())?)
        } else {
            None
        },
    };
    Ok(evidence)
}
