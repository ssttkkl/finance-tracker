use super::snapshot::{incomplete, Entry, Record, Snapshot};
use ft_contracts::cash_ledger::*;
use ft_core::{
    cash::{
        self,
        graph::{self, Part},
        projection::{self, Kind, Projection},
        Fields, Query, Row,
    },
    FtResult,
};
use std::collections::{BTreeMap as Map, BTreeSet as Set};

fn name(kind: Kind) -> &'static str {
    match kind {
        Kind::TransferPair => "transfer_pair",
        Kind::PaymentMirror => "payment_mirror",
        Kind::RefundOffset => "refund_offset",
    }
}

pub(super) struct View<'a> {
    pub(super) id: String,
    entry: &'a Entry,
    root: &'a Record,
    pub(super) projection: Projection,
    data: &'a Snapshot,
}

impl Snapshot {
    pub(super) fn graph_parts(&self, record: &projection::Fact) -> FtResult<Vec<Part>> {
        let mut parts = Vec::new();
        for &id in &self.records[&record.id].components {
            let c = &self.components[&id];
            parts.push(Part {
                id,
                parent: c.parent,
                account: c.account.ok_or_else(incomplete)?,
                amount: c.amount.clone().ok_or_else(incomplete)?,
                currency: c.currency.clone().ok_or_else(incomplete)?,
                record_type: record.record_type.clone(),
                subtype: record.subtype.clone(),
            });
        }
        Ok(parts)
    }

    pub(super) fn projections(&self) -> FtResult<Vec<Projection>> {
        let related: Set<_> = self
            .edges
            .values()
            .flat_map(|e| [e.primary, e.secondary])
            .collect();
        let (joined, singles): (Vec<_>, Vec<_>) = self
            .records
            .values()
            .map(|r| r.fact.clone())
            .partition(|r| related.contains(&r.id));
        if joined.len() != related.len() {
            return Err(incomplete());
        }
        let mut projections = projection::build(&singles, &[])?;
        if !joined.is_empty() {
            let mut parts = Vec::new();
            for record in &joined {
                parts.extend(self.graph_parts(record)?);
            }
            let edges = self.edges.values().cloned().collect::<Vec<_>>();
            let reserved = self
                .funding
                .values()
                .map(|f| f.component)
                .filter(|c| related.contains(&self.components[c].parent))
                .collect::<Vec<_>>();
            projections.extend(graph::derive(&joined, &parts, &edges, &reserved)?);
        }
        Ok(projections)
    }

    pub fn views(&self) -> FtResult<Vec<View<'_>>> {
        self.collect_views(None)
    }

    // 已知 ID 的收支详情也可查看列表隐藏的余额调整。
    pub(super) fn evidence_view(&self, id: &str) -> FtResult<View<'_>> {
        self.collect_views(Some(id))?
            .pop()
            .ok_or_else(|| ft_core::FtError::not_found("not_found"))
    }

    fn collect_views(&self, requested: Option<&str>) -> FtResult<Vec<View<'_>>> {
        let projections = self.projections()?;
        let mut used = Set::new();
        let mut result = Vec::new();
        for projection in projections {
            let id = self.members.get(&projection.root).ok_or_else(incomplete)?;
            if !used.insert(id)
                || projection
                    .members
                    .iter()
                    .any(|m| self.members.get(m) != Some(id))
            {
                return Err(incomplete());
            }
            let entry = self.entries.get(id).ok_or_else(incomplete)?;
            let selected = match requested {
                None => projection.visible || projection.attention > 0,
                Some(target) => target.strip_prefix("cash-entry:") == Some(id.as_str()),
            };
            if selected {
                result.push(View {
                    id: format!("cash-entry:{id}"),
                    entry,
                    root: &self.records[&projection.root],
                    projection,
                    data: self,
                });
            }
        }
        Ok(result)
    }
    pub(super) fn view(&self, id: &str) -> FtResult<View<'_>> {
        self.views()?
            .into_iter()
            .find(|view| view.id == id)
            .ok_or_else(|| ft_core::FtError::not_found("projection_not_found"))
    }
    pub fn current_members(&self, id: &str, version: i64) -> FtResult<CashCurrentMembers> {
        let view = self.view(id)?;
        let members = view
            .projection
            .members
            .iter()
            .map(|id| {
                let row = self.records.get(id).ok_or_else(incomplete)?;
                Ok(CashCurrentMember {
                    transaction_id: id.to_string(),
                    row_revision: row.revision,
                    confirmation_status: if row.fact.draft || row.fact.attention {
                        "pending"
                    } else {
                        "confirmed"
                    }
                    .into(),
                })
            })
            .collect::<FtResult<Vec<_>>>()?;
        Ok(CashCurrentMembers {
            projection_version: version,
            members,
        })
    }

    pub fn options(&self, views: &[View<'_>]) -> CashFilterOptions {
        let mut currencies = Set::new();
        let mut types = Map::new();
        for view in views {
            if let Some(currency) = view
                .root
                .fact
                .normalized_currency()
                .filter(|s| !s.is_empty())
            {
                currencies.insert(currency);
            }
            if let Some(kind) = view.projection.economic {
                let labels = types.entry(kind).or_insert_with(Set::new);
                if let ("internal_transfer", Some(label)) = (kind, view.projection.label) {
                    labels.insert(label.to_owned());
                }
            }
        }
        CashFilterOptions {
            categories: self
                .catalog
                .iter()
                .map(|id| self.categories[id].clone())
                .collect(),
            currencies: currencies.into_iter().collect(),
            economic_types: types
                .into_iter()
                .map(|(kind, labels)| CashEconomicTypeFilterOption {
                    economic_type: kind.into(),
                    business_labels: labels.into_iter().collect(),
                })
                .collect(),
        }
    }
}

impl View<'_> {
    fn category(&self) -> Option<&CashCategory> {
        self.entry
            .category
            .as_ref()
            .and_then(|id| self.data.categories.get(id))
    }
    pub(super) fn relation_pending(&self) -> bool {
        self.projection.members.iter().any(|id| {
            self.data.records[id].codes.contains("relation_pending")
        })
    }

    pub fn selected(&self, query: &Query) -> Option<cash::Entry<'_>> {
        let p = &self.projection;
        let fact = &self.root.fact;
        let row = Row {
            occurred: p.occurred,
            economic: p.economic,
            currency: fact.currency.as_deref(),
            amount: p.amount.as_ref(),
            eligible: p.eligible,
            attention: p.attention,
        };
        let members = p.members.iter().map(i64::to_string).collect::<Vec<_>>();
        let accounts = p
            .members
            .iter()
            .flat_map(|id| &self.data.records[id].components)
            .filter_map(|id| self.data.components[id].account)
            .map(|id| id.to_string())
            .collect::<Vec<_>>();
        let account = fact.account.map(|id| id.to_string());
        let fields = Fields {
            row: &row,
            state: p.state,
            relation_pending: self.relation_pending(),
            account: account.as_deref(),
            members: &members.iter().map(String::as_str).collect::<Vec<_>>(),
            component_accounts: &accounts.iter().map(String::as_str).collect::<Vec<_>>(),
            category_id: self.entry.category.as_deref(),
            category_path: &self
                .category()
                .into_iter()
                .flat_map(|c| &c.path)
                .map(|v| v.id.as_str())
                .collect::<Vec<_>>(),
            label: p.label,
            compositions: &p.compositions.iter().map(|&k| name(k)).collect::<Vec<_>>(),
            counterparty: &self.entry.counterparty,
            note: &self.entry.note,
        };
        query.accepts(&fields).then_some(cash::Entry {
            id: &self.id,
            sort_at: p.sort_at,
            missing_time: self.root.fact.occurred.is_none(),
            row,
        })
    }

    fn transfer(&self) -> Option<CashTransfer> {
        let component = |id: &i64| {
            let c = self.data.components.get(id)?;
            Some((
                self.data.accounts.get(&c.account?)?.clone(),
                c.amount.as_ref()?.to_string(),
                c.currency.clone()?,
            ))
        };
        let (from, to) = if let Some(edge) = self
            .projection
            .relations
            .iter()
            .map(|id| &self.data.edges[id])
            .find(|e| e.kind == Kind::TransferPair)
        {
            (component(&edge.from)?, component(&edge.to)?)
        } else {
            let link = self.data.funding.get(&self.projection.funding?)?;
            let cash = component(&link.component)?;
            let investment = (
                self.data.accounts.get(&link.account)?.clone(),
                link.amount.as_ref()?.to_string(),
                link.currency.clone(),
            );
            if link.incoming {
                (cash, investment)
            } else {
                (investment, cash)
            }
        };
        Some(CashTransfer {
            from_account: from.0,
            from_amount: from.1,
            from_currency: from.2,
            to_account: to.0,
            to_amount: to.1,
            to_currency: to.2,
        })
    }

    pub fn render(&self, version: i64) -> CashProjection {
        let p = &self.projection;
        let f = &self.root.fact;
        let mut counts = Map::new();
        for id in &p.relations {
            *counts.entry(name(self.data.edges[id].kind)).or_insert(0) += 1;
        }
        let mut codes = Set::new();
        let mut source_types = Vec::new();
        for id in &p.members {
            let r = &self.data.records[id];
            codes.extend(r.codes.iter().cloned());
            if !r.fact.source.is_empty() && !source_types.contains(&r.fact.source) {
                source_types.push(r.fact.source.clone())
            }
        }
        let mut seen = Set::new();
        let component_accounts = self
            .root
            .components
            .iter()
            .filter(|_| f.account.is_none())
            .filter_map(|id| self.data.components[id].account)
            .filter(|id| seen.insert(*id))
            .filter_map(|id| self.data.accounts.get(&id).cloned())
            .collect();
        CashProjection {
            component_accounts,
            projection_id: self.id.clone(),
            occurred_at: f.occurred.map(|t| format!("{}+00:00", t.sqlite_text())),
            account: f
                .account
                .and_then(|id| self.data.accounts.get(&id).cloned()),
            counterparty: self.entry.counterparty.clone(),
            category: self.category().cloned(),
            note: self.entry.note.clone(),
            amount: p.amount.as_ref().map(ToString::to_string),
            currency: f.currency.clone(),
            economic_type: p.economic.map(String::from),
            business_label: p.label.map(String::from),
            composition: counts.keys().map(|&k| k.into()).collect(),
            member_count: p.members.len() as i32,
            accepted_relation_summary: counts
                .into_iter()
                .map(|(k, count)| AcceptedRelationSummary {
                    kind: k.into(),
                    count,
                })
                .collect(),
            source_type: self.root.source.clone(),
            source_types,
            record_id: self.root.record_id.clone(),
            visible: p.visible,
            hidden_reason: p.hidden.map(String::from),
            transfer: self.transfer(),
            state: p.state.into(),
            statistics_eligible: p.eligible,
            attention_count: p.attention as i64,
            confirmation_status: p.confirmation().into(),
            projection_version: Some(version),
            entry_id: Some(self.entry.id.clone()),
            transaction_id: f.id.to_string(),
            record_type: (!f.record_type.is_empty()).then(|| f.record_type.clone()),
            record_subtype: (!f.subtype.is_empty()).then(|| f.subtype.clone()),
            attention_codes: codes.into_iter().collect(),
        }
    }
}
