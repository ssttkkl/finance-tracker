//! 从当前收支查找完整决定组，试算解除后每一笔收支。
use super::*;
use std::collections::{BTreeMap, BTreeSet};
mod fields;
mod save;
use fields::{Entry, Fields};

#[derive(serde::Serialize)]
struct Link {
    id: i64,
    revision: i64,
    kind: String,
    group: Option<String>,
    entry: String,
    primary: i64,
    secondary: i64,
}
struct Choice {
    key: String,
    links: Vec<Link>,
    entries: BTreeSet<String>,
}
struct Scope {
    anchor: i64,
    entries: BTreeMap<String, Entry>,
    choices: Vec<Choice>,
}

async fn load(tx: &mut WorkspaceTx, access: &WorkspaceAccess, command: &Change) -> FtResult<Scope> {
    let w = &access.workspace;
    let anchor = id(&command.transaction_id)?;
    let root = endpoint(tx, w, anchor, command.expected_revision).await?;
    // 联合决定可能横跨多笔收支。只展开包含当前收支的决定组，不连带处理其他关系。
    type Row = (
        i64,
        i64,
        String,
        Option<String>,
        String,
        Option<String>,
        Option<String>,
        i64,
        Option<i64>,
    );
    let selected=rows!(tx,w,Row,
        "WITH local_links AS (SELECT r.id,r.decision_group_id FROM transaction_relations r
          JOIN cash_entry_members m ON m.workspace_id=r.workspace_id AND m.transaction_id=r.primary_transaction_id
          WHERE m.workspace_id=$1 AND m.entry_id=$2 AND r.active AND r.state='confirmed')
         SELECT CAST(r.id AS BIGINT),r.row_revision,r.kind,r.decision_group_id,r.state,m.entry_id,n.entry_id,
             CAST(r.primary_transaction_id AS BIGINT),CAST(r.secondary_transaction_id AS BIGINT)
         FROM transaction_relations r
          LEFT JOIN cash_entry_members m ON m.workspace_id=r.workspace_id AND m.transaction_id=r.primary_transaction_id
          LEFT JOIN cash_entry_members n ON n.workspace_id=r.workspace_id AND n.transaction_id=r.secondary_transaction_id
         WHERE r.workspace_id=$1 AND r.active AND (r.id IN (SELECT id FROM local_links)
           OR r.decision_group_id IN (SELECT decision_group_id FROM local_links WHERE decision_group_id IS NOT NULL))
         ORDER BY r.id",&root);
    let mut groups = BTreeMap::new();
    let mut unavailable = BTreeSet::new();
    for (id, revision, kind, group, state, entry, other, primary, secondary) in selected {
        let unit = (group.clone(), group.is_none().then_some(id));
        if state != "confirmed" || entry != other || revision == i64::MAX {
            unavailable.insert(unit);
            continue;
        }
        groups.entry(unit).or_insert_with(Vec::new).push(Link {
            id,
            revision,
            kind,
            group,
            entry: entry.ok_or_else(changed)?,
            primary,
            secondary: secondary.ok_or_else(changed)?,
        });
    }
    let mut entries = BTreeMap::new();
    let mut choices = vec![];
    for (unit, links) in groups {
        if unavailable.contains(&unit) {
            continue;
        }
        let ids: BTreeSet<_> = links.iter().map(|r| r.entry.clone()).collect();
        let mut signatures = vec![];
        for key in &ids {
            if !entries.contains_key(key) {
                entries.insert(key.clone(), Entry::load(tx, w, key.clone()).await?);
            }
            signatures.push(entries[key].signature.clone());
        }
        let hash = canonical_digest(&json!([w, root, links, signatures]));
        choices.push(Choice {
            key: format!("sg_{}", &hash[..40]),
            links,
            entries: ids,
        });
    }
    Ok(Scope {
        anchor,
        entries,
        choices,
    })
}

fn refs(ids: impl IntoIterator<Item = i64>) -> Value {
    Value::Array(
        ids.into_iter()
            .map(|id| json!({"transaction_id":id.to_string()}))
            .collect(),
    )
}

struct Part {
    old: String,
    projection: Projection,
    fields: Fields,
    retain: bool,
    revision: i64,
    identity: i64,
}

struct Split {
    option: Value,
    parts: Vec<Part>,
    differs: bool,
}

impl Choice {
    fn split(
        &self,
        entries: &mut BTreeMap<String, Entry>,
        inherit: Option<bool>,
    ) -> FtResult<Split> {
        let mut diffs = vec![];
        let mut parts = vec![];
        let mut members = BTreeSet::new();
        for key in &self.entries {
            let entry = entries.get_mut(key).ok_or_else(changed)?;
            members.extend(entry.data.members.keys().copied());
            let mut removed = Vec::new();
            for link in self.links.iter().filter(|l| &l.entry == key) {
                removed.push(
                    entry
                        .data
                        .edges
                        .remove(&(link.id as i128))
                        .ok_or_else(changed)?,
                );
            }
            let result = entry.data.projections();
            for edge in removed {
                entry.data.edges.insert(edge.id, edge);
            }
            let projections = result.map_err(|e| FtError::new(422, e.code))?;
            let split = projections.len() > 1;
            for projection in projections {
                let root = projection.root;
                let retain = projection.members.contains(&entry.identity);
                let mut fields = Fields {
                    values: entry.original.get(&root).ok_or_else(changed)?.clone(),
                    manual: BTreeSet::new(),
                };
                if split {
                    for id in &projection.members {
                        let member = entry.standalone.get(id).ok_or_else(changed)?;
                        diffs.extend(entry.shared.diffs(member, &refs([*id])));
                    }
                    // 独立值可能还保存金额等流水信息，只恢复受保护的公共字段。
                    fields.apply(entry.standalone.get(&root).ok_or_else(changed)?)?;
                }
                if !split || inherit == Some(true) {
                    fields.apply(&entry.shared)?;
                }
                let identity = if retain {
                    entry.identity
                } else {
                    *projection.members.iter().min().ok_or_else(changed)?
                };
                let revision = if retain {
                    let increase = i64::from(split || entry.root != root)
                        + i64::from(entry.shared.values != fields.values);
                    entry.revision.checked_add(increase).ok_or_else(changed)?
                } else {
                    1
                };
                parts.push(Part {
                    old: key.clone(),
                    projection,
                    fields,
                    retain,
                    identity,
                    revision,
                });
            }
        }
        let first = self.links.first().ok_or_else(changed)?;
        let relations: Vec<_> = self
            .links
            .iter()
            .map(|link| {
                json!({"kind":link.kind,
            "member_refs":refs([link.primary,link.secondary])})
            })
            .collect();
        let ids: Vec<_> = self.links.iter().map(|l| l.id.to_string()).collect();
        let option = json!({"suggestion_id":self.key,"kind":first.kind,
            "action":"accept","allowed_actions":["remove"],"candidates":[],"relation_ids":ids,
            "relations":relations,"member_refs":refs(members),"split_field_diffs":diffs});
        Ok(Split {
            option,
            parts,
            differs: !diffs.is_empty(),
        })
    }
}

pub(in crate::cash_page::draft) async fn options(
    tx: &mut WorkspaceTx,
    access: &WorkspaceAccess,
    command: &Change,
) -> FtResult<Vec<Value>> {
    let Scope {
        mut entries,
        choices,
        ..
    } = load(tx, access, command).await?;
    crate::diagnostics::blocking(move || {
        let mut options = Vec::new();
        for choice in choices {
            match choice.split(&mut entries, None) {
                Ok(split) => options.push(split.option),
                Err(e) if e.status == 422 => continue,
                Err(e) => return Err(e),
            }
        }
        Ok(options)
    })
    .await
    .map_err(|_| incomplete())?
}

pub(in crate::cash_page::draft) struct Prepared {
    pub(in crate::cash_page::draft) preview: Preview,
    links: Vec<Link>,
    parts: Vec<Part>,
    members: BTreeMap<i64, Fields>,
    attention: usize,
}

pub(in crate::cash_page::draft) async fn prepare(
    tx: &mut WorkspaceTx,
    access: &WorkspaceAccess,
    command: &Change,
) -> FtResult<Prepared> {
    let Scope {
        mut entries,
        choices,
        anchor,
    } = load(tx, access, command).await?;
    let decision = command.relation_choices.first().ok_or_else(invalid)?;
    let choice = choices
        .into_iter()
        .find(|c| c.key == decision.suggestion_id)
        .ok_or_else(changed)?;
    let inherit = decision.inherit_common_fields;
    crate::diagnostics::blocking(move||{
        let Split{mut option,mut parts,differs}=choice.split(&mut entries,inherit)?;
        if differs && inherit.is_none(){return Err(FtError::new(422,"inheritance_required"))}
        if !differs && inherit.is_some(){return Err(invalid())}
        option["action"]=json!("remove");
        option["inherit_common_fields"]=json!(inherit);
        parts.sort_by_key(|p|(!p.projection.members.contains(&anchor),p.projection.root));
        let mut items=vec![];
        let mut detail=vec![];
        let mut members=BTreeMap::new();
        let mut attention=None;
        for part in &parts{
            let group=&part.projection;
            let entry=entries.get_mut(&part.old).ok_or_else(changed)?;
            let target=if group.members.contains(&anchor){
                attention=Some(usize::from(entry.data.records.get(&anchor).ok_or_else(changed)?.fact.attention));
                anchor
            }else{group.root};
            let mut sources=BTreeMap::new();
            for &id in &group.members{
                sources.insert(id,entry.sources.remove(&id).ok_or_else(changed)?);
                let mut member=entry.standalone.remove(&id).ok_or_else(changed)?;
                if inherit==Some(true) && group.members.len()<entry.data.members.len(){ member.apply(&entry.shared)?; }
                members.insert(id,member);
            }
            let rendered=facts::group::render(&entry.data,sources,group,target,false)?;
            let mut display=rendered.display;
            display.extend(part.fields.values.clone());
            display.insert("accounts".into(),json!(rendered.accounts));
            items.push(json!({"preview_item_id":target.to_string(),
                "confirmation_status":if group.attention>0 {"pending"}else{"confirmed"},
                "anticipated_state":"posted","display":display,"statistics_eligible":group.eligible,
                "member_refs":refs(group.members.iter().copied()),"attention_reasons":[],"detail_available":true}));
            detail.push(json!({"preview_item_id":target.to_string(),"issues":[],"field_diffs":[],
                "relation_choices":if target==anchor{vec![&option]}else{vec![]},"relation_effects":[],"members":rendered.members}));
        }
        let signature=canonical_digest(&json!([choice.key,items,detail,inherit]));
        let preview=Preview{items,detail,signature,additional:vec![],can_commit:true,summary:json!({"relations_removed":choice.links.len()})};
        Ok(Prepared{preview,links:choice.links,parts,members,attention:attention.ok_or_else(changed)?})
    }).await.map_err(|_|incomplete())?
}
