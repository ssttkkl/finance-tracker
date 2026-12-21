use super::{
    snapshot::{incomplete, rows, Record, Snapshot},
    AppState,
};
use crate::workspace_access::{WorkspaceAccess, WorkspaceTx};
use ft_contracts::cash_ledger::{CashAssociationComponentChoice as Choice, CashCurrentRecord};
use ft_core::{
    cash::{
        graph::{self, Edge, Part},
        projection::{self, Fact},
    },
    FtError, FtResult,
};
use serde::Serialize;
use std::collections::BTreeMap as Map;

mod query;
pub(crate) use query::Search;
use query::{id, Criteria};

#[derive(Serialize)]
pub(crate) struct Page {
    items: Vec<CashCurrentRecord>,
    next_cursor: Option<String>,
}

// 按原始字段做字面匹配，避免把 % 和 _ 当成通配符。账单正文只读取当前页。
async fn origins(
    tx: &mut WorkspaceTx,
    w: &str,
    anchor: i64,
    criteria: &Criteria,
) -> FtResult<Map<i64, String>> {
    let text = &criteria.text;
    if text.is_empty() {
        return Ok(rows!(
            tx,
            w,
            (i64, String),
            "SELECT CAST(id AS BIGINT),record_origin FROM cash_transactions WHERE workspace_id=$1
             AND deleted_at IS NULL AND record_origin IN ('import','legacy') AND (id=$2 OR id>$3)",
            anchor,
            criteria.after
        )
        .into_iter()
        .collect());
    }
    let matches=rows!(tx,w,(i64,String,String,String,String,Option<String>),
        "SELECT CAST(id AS BIGINT),record_origin,counterparty,note,record_id,relation_metadata ->> 'txn_id'
         FROM cash_transactions WHERE workspace_id=$1 AND deleted_at IS NULL
         AND record_origin IN ('import','legacy') AND (id=$2 OR id>$3)",anchor,criteria.after);
    Ok(matches
        .into_iter()
        .filter_map(|(id, origin, party, note, record_id, order)| {
            (id == anchor
                || party.contains(text)
                || note.contains(text)
                || record_id.contains(text)
                || order.is_some_and(|v| v.contains(text)))
            .then_some((id, origin))
        })
        .collect())
}

#[derive(Default)]
struct Group {
    members: Vec<i64>,
    edges: Vec<Edge>,
}

struct Groups {
    root: Map<i64, i64>,
    groups: Map<i64, Group>,
}

impl Groups {
    fn new(data: &Snapshot) -> Self {
        let mut root = Map::new();
        let mut groups = Map::new();
        let edges = data.edges.values();
        for members in projection::components(
            edges.clone().map(|e| e.primary),
            edges.clone().map(|e| (e.primary, e.secondary)),
        ) {
            let key = members[0];
            for &m in &members {
                root.insert(m, key);
            }
            groups.insert(
                key,
                Group {
                    members,
                    edges: vec![],
                },
            );
        }
        for edge in edges {
            groups
                .entry(root[&edge.primary])
                .or_default()
                .edges
                .push(edge.clone());
        }
        Self { root, groups }
    }

    fn key(&self, id: i64) -> i64 {
        self.root.get(&id).copied().unwrap_or(id)
    }
    fn load(&self, data: &Snapshot, id: i64, graph: &mut Joined) -> FtResult<()> {
        let group = self.groups.get(&self.key(id));
        let members = group.map_or(std::slice::from_ref(&id), |g| g.members.as_slice());
        for member in members {
            let f = &data.records.get(member).ok_or_else(incomplete)?.fact;
            graph.parts.extend(data.graph_parts(f)?);
            graph.facts.push(f.clone());
        }
        if let Some(g) = group {
            graph.edges.extend_from_slice(&g.edges);
        }
        Ok(())
    }
}

#[derive(Default)]
struct Joined {
    facts: Vec<Fact>,
    parts: Vec<Part>,
    edges: Vec<Edge>,
}

impl Joined {
    fn accepts(&mut self, edge: Edge) -> bool {
        self.edges.push(edge);
        let valid = graph::derive(&self.facts, &self.parts, &self.edges, &[]).is_ok();
        self.edges.pop();
        valid
    }
}

pub(super) fn eligible(data: &Snapshot, record: &Record) -> FtResult<Vec<Part>> {
    let mut parts = data.graph_parts(&record.fact)?;
    parts.retain(|p| {
        data.accounts.get(&p.account).is_some_and(|a| {
            a.active
                && a.currencies
                    .as_ref()
                    .is_some_and(|codes| codes.contains(&p.currency))
        })
    });
    Ok(parts)
}

struct Target {
    id: i64,
    origin: String,
    choices: Vec<Choice>,
}

fn select(
    data: &Snapshot,
    anchor: i64,
    origins: Map<i64, String>,
    criteria: &Criteria,
) -> FtResult<Vec<Target>> {
    let source = data
        .records
        .get(&anchor)
        .ok_or_else(|| FtError::not_found("record_not_found"))?;
    if source.fact.draft || !origins.contains_key(&anchor) {
        return Err(FtError::new(422, "relation_endpoint_incompatible"));
    }
    let left = eligible(data, source)?;
    let groups = Groups::new(data);
    let mut result = vec![];
    for (id, origin) in origins {
        if groups.key(id) == groups.key(anchor) {
            continue;
        }
        let row = data.records.get(&id).ok_or_else(incomplete)?;
        if !criteria.matches(&row.fact) {
            continue;
        }
        let right = eligible(data, row)?;
        let mut choices = vec![];
        let mut joined = Joined::default();
        for a in &left {
            for b in &right {
                for &kind in &criteria.kinds {
                    if data.requires_group(kind,a.id,b.id) {continue;}
                    let Ok(edge) = graph::propose(kind, a, b) else {
                        continue;
                    };
                    if joined.facts.is_empty() {
                        groups.load(data, anchor, &mut joined)?;
                        groups.load(data, id, &mut joined)?;
                    }
                    if joined.accepts(edge) {
                        choices.push(Choice {
                            anchor_component_id: a.id.to_string(),
                            target_component_id: b.id.to_string(),
                        });
                        break;
                    }
                }
            }
        }
        if !choices.is_empty() {
            result.push(Target {
                id,
                origin,
                choices,
            });
            if result.len() > criteria.limit {
                break;
            }
        }
    }
    Ok(result)
}

pub(crate) async fn targets(
    state: &AppState,
    access: &WorkspaceAccess,
    raw_id: &str,
    query: Search,
) -> FtResult<Page> {
    let anchor = id(raw_id).map_err(|_| FtError::not_found("record_not_found"))?;
    let criteria = query.normalize()?;
    let limit = criteria.limit;
    let w = &access.workspace;
    let (mut tx, version) = access.begin_read(state).await?;
    let mut data = Snapshot::default();
    let origins = origins(&mut tx, w, anchor, &criteria).await?;
    data.accounts = Snapshot::directory_rows(&mut tx, w)
        .await?
        .1
        .into_iter()
        .map(|a| (a.id, a))
        .collect();
    data.facts(&mut tx, w, None).await?;
    data.links(&mut tx, w, None).await?;
    let (data, mut selected) = crate::diagnostics::blocking(move || {
        let targets = select(&data, anchor, origins, &criteria)?;
        Ok::<_, FtError>((data, targets))
    })
    .await
    .map_err(|_| incomplete())??;
    let next_cursor = (selected.len() > limit).then(|| selected[limit - 1].id.to_string());
    selected.truncate(limit);
    let ids = selected.iter().map(|r| r.id).collect::<Vec<_>>();
    let mut fields = data.source_fields(&mut tx, w, &ids).await?;
    tx.commit().await?;
    let mut items = vec![];
    for target in selected {
        let row = fields.remove(&target.id).ok_or_else(incomplete)?;
        items.push(CashCurrentRecord {
            record_origin: target.origin,
            entry: None,
            transaction_id: row.id,
            state: "posted".into(),
            row_revision: row.row_revision,
            confirmation_status: "confirmed".into(),
            fields: row.fields,
            editable_fields: vec![],
            issues: vec![],
            relations: vec![],
            projection_ref: None,
            component_choices: target.choices,
            unavailable_reason: None,
            ledger_seq: Some(version),
        });
    }
    access.begin_read(state).await?.0.commit().await?;
    Ok(Page { items, next_cursor })
}
