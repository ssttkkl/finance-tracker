use super::*;
use crate::cash_page::identity;
use ft_core::cash::{
    draft_merge::{match_components, Funds, Record},
    Amount,
};
use std::collections::{BTreeMap, BTreeSet};
use write::one;

fn reject() -> FtError {
    FtError::new(422, "issue_resolution_invalid")
}
type Text = Option<String>;

struct Original {
    record: Record,
    signature: String,
    payload: Text,
    parts: Vec<facts::Part>,
}

async fn original(tx: &mut WorkspaceTx, w: &str, tid: i64) -> FtResult<Original> {
    let parent=rows!(tx,w,(Option<i64>,Text,Text,Text,String,Text,Text,Text,Text),
        "SELECT CAST(account_id AS BIGINT),amount,currency,CAST(occurred_at AS TEXT),cash_granularity,
                CAST(source_payload AS TEXT),CAST(relation_metadata AS TEXT),record_id,source_fingerprint
         FROM cash_transactions WHERE workspace_id=$1 AND id=$2 AND deleted_at IS NULL",tid).pop().ok_or_else(changed)?;
    let children=rows!(tx,w,(i64,i64,Option<i64>,Text,Text),
        "SELECT CAST(id AS BIGINT),CAST(ordinal AS BIGINT),CAST(account_id AS BIGINT),amount,currency
         FROM cash_transaction_components WHERE workspace_id=$1 AND cash_transaction_id=$2 ORDER BY ordinal,id",tid);
    let signature = canonical_digest(&json!([parent, children]));
    let funds = |account, amount: &Text, currency: &Text| -> FtResult<Funds> {
        Ok(Funds {
            account,
            amount: amount.as_deref().map(Amount::from_fact).transpose()?,
            currency: currency.clone(),
        })
    };
    let mut parts = Vec::new();
    let mut components = BTreeMap::new();
    for (id, ordinal, account, amount, currency) in children {
        components.insert(id, funds(account, &amount, &currency)?);
        parts.push(facts::Part {
            component_id: id.to_string(),
            ordinal,
            account_id: account.map(|i| i.to_string()),
            amount,
            currency,
        });
    }
    let record = Record {
        funds: funds(parent.0, &parent.1, &parent.2)?,
        occurred: parent
            .3
            .as_deref()
            .map(LedgerTime::parse_stored_text)
            .transpose()?,
        aggregate: parent.4 == "aggregate",
        components,
    };
    Ok(Original {
        record,
        signature,
        parts,
        payload: parent.5,
    })
}

mod candidates;

struct Pair {
    pending_parts: bool,
    candidates: candidates::Candidates,
    alias: Option<(String, String)>,
    moving: usize,
    signature: String,
    source: Original,
    mapping: BTreeMap<i64, i64>,
    target: Original,
}

// 关系、资金匹配或多笔流水共用同一收支时，必须先能转移完整引用。
async fn pair(tx: &mut WorkspaceTx, w: &str, s: i64, t: i64) -> FtResult<Pair> {
    let (evidence, moving) = identity::pair(tx, w, s, t).await?.ok_or_else(reject)?;
    let alias = identity::alias(tx, w, s, t).await?;
    let (isolated,)=rows!(tx,w,(bool,),
        "SELECT (SELECT COUNT(*) FROM cash_entry_members m JOIN cash_entries e ON e.workspace_id=m.workspace_id AND e.id=m.entry_id
            WHERE m.workspace_id=$1 AND m.transaction_id IN ($2,$3)
            AND e.root_transaction_id=m.transaction_id AND e.identity_transaction_id=m.transaction_id
            AND NOT EXISTS(SELECT 1 FROM cash_entry_members b WHERE b.workspace_id=m.workspace_id AND b.entry_id=m.entry_id
                           AND b.transaction_id<>m.transaction_id))=2
            AND NOT EXISTS(SELECT 1 FROM transaction_relations WHERE workspace_id=$1
                AND (primary_transaction_id IN ($2,$3) OR secondary_transaction_id IN ($2,$3) OR anchor_transaction_id IN ($2,$3)))
            AND NOT EXISTS(SELECT 1 FROM cash_investment_funding_relations f JOIN cash_transaction_components c
                ON c.workspace_id=f.workspace_id AND c.id=f.cash_transaction_component_id
                WHERE f.workspace_id=$1 AND c.cash_transaction_id IN ($2,$3))",s,t).pop().ok_or_else(incomplete)?;
    if !isolated {
        return Err(reject());
    }
    let source = original(tx, w, s).await?;
    let target = original(tx, w, t).await?;
    let mapping = match_components(&source.record, &target.record)?;
    let a = &source.record;
    let b = &target.record;
    if a.funds.account.is_some() && b.funds.account.is_none()
        || a.funds.amount.is_some() && b.funds.amount.is_none()
        || a.funds.currency.is_some() && b.funds.currency.is_none()
        || a.occurred.is_some() && b.occurred.is_none()
    {
        return Err(reject());
    }
    let pending_parts = a.components.iter().any(|(key, p)| {
        let placeholder = a.components.len() == 1
            && p.account.is_none()
            && p.amount == a.funds.amount
            && p.currency == a.funds.currency;
        !mapping.contains_key(key)
            && !placeholder
            && (p.account.is_some() || p.amount.is_some() || p.currency.is_some())
    });
    let candidates = candidates::prepare(tx, w, s, t, &mapping).await?;
    Ok(Pair {
        pending_parts,
        moving,
        signature: canonical_digest(&json!([
            alias,
            evidence,
            source.signature,
            target.signature,
            mapping,
            candidates.signature
        ])),
        candidates,
        alias,
        mapping,
        source,
        target,
    })
}

pub(in crate::cash_page) async fn candidate(
    tx: &mut WorkspaceTx,
    w: &str,
    s: i64,
    t: i64,
) -> FtResult<bool> {
    match pair(tx, w, s, t).await {
        Ok(_) => Ok(true),
        Err(e) if e.status == 422 => Ok(false),
        Err(e) => Err(e),
    }
}

pub(super) struct Prepared {
    alias: Option<(String, String)>,
    pub preview: Preview,
    moving: usize,
    source_entry: String,
    target: facts::Prepared,
    moves: references::Moves,
    candidates: candidates::Candidates,
    pending_source: Option<(String, Text)>,
    pending: bool,
    attention: bool,
}

fn protection(row: &facts::Prepared) -> FtResult<BTreeSet<String>> {
    let mut flags: BTreeSet<String> = serde_json::from_str(&row.flags).map_err(|_| incomplete())?;
    let overrides: BTreeMap<String, serde::de::IgnoredAny> =
        serde_json::from_str(&row.overrides).map_err(|_| incomplete())?;
    flags.extend(overrides.into_keys());
    Ok(flags)
}

fn public(
    source: &facts::Prepared,
    target: &mut facts::Prepared,
    patch: &Map<String, Value>,
    incoming: &Map<String, Value>,
) -> FtResult<()> {
    let source_flags = protection(source)?;
    let mut flags = protection(target)?;
    // 仅源草稿有手填账号时，一并继承其配套属性，但不把自动属性标为手填。
    let account = facts::ACCOUNT;
    if account.iter().any(|k| source_flags.contains(*k))
        && !account.iter().any(|k| flags.contains(*k))
    {
        target.entry.account.clone_from(&source.entry.account);
        target.entry.attrs.clone_from(&source.entry.attrs);
    }
    let from = source.entry.fields()?;
    let to = target.entry.fields()?;
    let mut update = Map::new();
    for (k, v) in from.as_object().ok_or_else(incomplete)? {
        if let Some(explicit) = patch.get(k) {
            update.insert(k.clone(), explicit.clone());
            flags.insert(k.clone());
        } else if source_flags.contains(k) {
            if flags.contains(k) && v != &to[k] {
                return Err(FtError::new(422, "source_resolution_conflict"));
            }
            update.insert(k.clone(), v.clone());
            flags.insert(k.clone());
        }
    }
    if patch.keys().any(|k| from.get(k).is_none()) {
        return Err(reject());
    }
    // 显式修正账号时用最终组合校验，旧保护值不能提前排除账单提供的另一半。
    let mut effective = if account.iter().any(|k| patch.contains_key(*k)) {
        let mut fields = incoming.clone();
        fields.retain(|k, _| !flags.contains(k));
        fields
    } else {
        target.entry.adopt(incoming, &flags)
    };
    effective.extend(update);
    target.entry.update(&effective)?;
    flags.retain(|k| from.get(k).is_some());
    target.flags = json!(flags).to_string();
    Ok(())
}

mod references;

pub(super) async fn prepare(
    tx: &mut WorkspaceTx,
    access: &WorkspaceAccess,
    change: &Change,
) -> FtResult<Prepared> {
    let choice = change.merge().ok_or_else(invalid)?;
    let s = id(&change.transaction_id)?;
    let t = id(choice
        .target_transaction_id
        .as_deref()
        .ok_or_else(invalid)?)?;
    let revision = choice.expected_target_revision.ok_or_else(invalid)?;
    let w = &access.workspace;
    let pair = pair(tx, w, s, t).await?;
    let from = facts::inspect(tx, w, s, change.expected_revision).await?;
    let mut to = facts::inspect(tx, w, t, revision).await?;
    if [change.expected_revision, revision, to.entry_rev].contains(&i64::MAX) {
        return Err(changed());
    }
    let moves = references::prepare(tx, w, s, t, &change.issue_resolutions, &pair.mapping).await?;
    let incoming = facts::merge_updates(tx, w, &from.entry_id, change).await?;
    let old_entry = to.entry.clone();
    public(&from, &mut to, &change.patch, &incoming)?;
    let diffs = if change.adopting() {
        old_entry.differences(&t.to_string(), &change.patch, &incoming, &to.entry)?
    } else {
        vec![]
    };
    if let Some(category) = &to.entry.category {
        if rows!(
            tx,
            w,
            (String,),
            "SELECT id FROM cash_categories WHERE workspace_id=$1 AND id=$2",
            category
        )
        .is_empty()
        {
            return Err(FtError::new(422, "invalid_field"));
        }
    }
    to.display["occurred_at"] = json!(pair
        .target
        .record
        .occurred
        .map(|time| format!("{}+00:00", time.sqlite_text())));
    let fields = to.entry.fields()?;
    let mut display = to.display.clone();
    display
        .as_object_mut()
        .ok_or_else(incomplete)?
        .extend(fields.as_object().ok_or_else(incomplete)?.clone());
    let mut member = to.display.clone();
    member.as_object_mut().ok_or_else(incomplete)?.extend(
        to.transaction
            .fields()?
            .as_object()
            .ok_or_else(incomplete)?
            .clone(),
    );
    member["components"] = json!(pair.target.parts);
    member["cash_granularity"] = json!(if pair.target.record.aggregate {
        "aggregate"
    } else {
        "atomic"
    });
    member["account_id"] = json!(pair.target.record.funds.account.map(|n| n.to_string()));
    let mut pending_fields = Map::new();
    for (field, value) in from
        .transaction
        .fields()?
        .as_object()
        .ok_or_else(incomplete)?
    {
        if !change.patch.contains_key(field)
            && !incoming.contains_key(field)
            && !value.is_null()
            && value != &member[field]
            && value != &fields[field]
        {
            pending_fields.insert(field.clone(), value.clone());
        }
    }
    if facts::ACCOUNT
        .iter()
        .any(|k| pending_fields.contains_key(*k))
    {
        let source = from.transaction.fields()?;
        for k in facts::ACCOUNT {
            pending_fields.insert(k.into(), source[k].clone());
        }
    }
    if pair.pending_parts {
        // 没有唯一对应时保留来源分摊，不携带源草稿的本地支付项标识。
        let mut parts = pair.source.parts;
        for part in &mut parts {
            part.component_id.clear();
        }
        pending_fields.insert("components".into(), json!(parts));
    }
    let payload = pair
        .source
        .payload
        .filter(|v| v.trim() != "null" && Some(v) != pair.target.payload.as_ref());
    if payload.is_some() {
        pending_fields.insert("_source_payload_present".into(), json!(true));
    }
    let pending_source =
        (!pending_fields.is_empty()).then(|| (json!(pending_fields).to_string(), payload));
    let mut reasons = moves.reasons.clone();
    if pending_source.is_some() {
        reasons.push(references::reason("source_update_pending", None));
    }
    let attention = !reasons.is_empty();
    let pending = !to.posted || attention;
    let target = t.to_string();
    let item = json!({"preview_item_id":target,"confirmation_status":if pending{"pending"}else{"confirmed"},
        "anticipated_state":if to.posted{"posted"}else{"draft"},"statistics_eligible":to.posted,
        "member_refs":[{"transaction_id":target}],"detail_available":true,"display":display,"attention_reasons":reasons});
    let detail = json!({"preview_item_id":target,"issues":reasons,"relation_choices":[],"relation_effects":[],"field_diffs":diffs,
        "entry":{"fields":fields,"editable_fields":[]},"members":[{"transaction_id":target,"row_revision":revision,
        "planned_action":"merge_draft","fields":member,"editable_fields":[],"allowed_actions":[]}]});
    let signature = canonical_digest(&json!([
        from.signature,
        to.signature,
        pair.signature,
        moves.signature,
        fields,
        to.flags
    ]));
    let mut additional = vec![];
    for diff in &diffs {
        if diff["incoming"] != diff["effective"] {
            additional.push(
                json!({"kind":"field_value_changed","reference":target,"field":diff["field"]}),
            );
        }
    }
    if pending_source.is_some() || !moves.retained.is_empty() {
        additional.push(json!({"kind":"new_attention","reference":target}));
    }
    let preview = Preview {
        items: vec![item],
        summary: json!({"merge_draft":1,"resolve_issue":change.issue_resolutions.len()}),
        detail: vec![detail],
        additional,
        signature,
        can_commit: true,
    };
    Ok(Prepared {
        preview,
        alias: pair.alias,
        candidates: pair.candidates,
        moving: pair.moving,
        source_entry: from.entry_id,
        target: to,
        moves,
        pending_source,
        pending,
        attention,
    })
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
        let change = &plan.command;
        let choice = change.merge().ok_or_else(invalid)?;
        let s = id(&change.transaction_id)?;
        let t = id(choice
            .target_transaction_id
            .as_deref()
            .ok_or_else(invalid)?)?;
        let rev = choice.expected_target_revision.ok_or_else(invalid)?;
        self.candidates.save(tx, w, t, rev).await?;
        self.moves.save(tx, w, t, rev, self.pending_source).await?;
        let moved=rows!(tx,w,(i64,),
            "UPDATE cash_source_bindings SET transaction_id=$3,revision=revision+1,updated_at=CURRENT_TIMESTAMP
                WHERE workspace_id=$1 AND transaction_id=$2 AND revision<9223372036854775807 RETURNING CAST(id AS BIGINT)",s,t);
        if let Some((source, digest)) = self.alias {
            one!(tx,"INSERT INTO cash_source_bindings(workspace_id,transaction_id,source_type,source_scope_kind,source_scope_key,identity_kind,identity_key,identity_strength,strategy_version,coverage,created_at,updated_at)
            VALUES(?1,?2,?3,'file_local','import-record-v1','file_occurrence',?4,'file_local','import-record-v1','{}',CURRENT_TIMESTAMP,CURRENT_TIMESTAMP)",
            "INSERT INTO cash_source_bindings(workspace_id,transaction_id,source_type,source_scope_kind,source_scope_key,identity_kind,identity_key,identity_strength,strategy_version,coverage,created_at,updated_at)
            VALUES($1,$2,$3,'file_local','import-record-v1','file_occurrence',$4,'file_local','import-record-v1','{}',CURRENT_TIMESTAMP,CURRENT_TIMESTAMP)",w,t,source,digest);
        }
        if moved.len() != self.moving {
            return Err(changed());
        }
        one!(
            tx,
            "DELETE FROM cash_entries WHERE workspace_id=?1 AND id=?2 AND root_transaction_id=?3",
            "DELETE FROM cash_entries WHERE workspace_id=$1 AND id=$2 AND root_transaction_id=$3",
            w,
            self.source_entry,
            s
        );
        one!(tx,"UPDATE cash_transactions SET deleted_at=CURRENT_TIMESTAMP,deleted_by=?1,delete_reason='merge_draft',row_revision=row_revision+1
                WHERE workspace_id=?2 AND id=?3 AND row_revision=?4 AND state='draft' AND deleted_at IS NULL",
             "UPDATE cash_transactions SET deleted_at=CURRENT_TIMESTAMP,deleted_by=$1,delete_reason='merge_draft',row_revision=row_revision+1
                WHERE workspace_id=$2 AND id=$3 AND row_revision=$4 AND state='draft' AND deleted_at IS NULL", &access.user_id,w,s,change.expected_revision);
        one!(tx,"UPDATE cash_transactions SET row_revision=row_revision+1 WHERE workspace_id=?1 AND id=?2 AND row_revision=?3 AND deleted_at IS NULL",
                "UPDATE cash_transactions SET row_revision=row_revision+1 WHERE workspace_id=$1 AND id=$2 AND row_revision=$3 AND deleted_at IS NULL",w,t,rev);
        write::entry(tx, w, &self.target).await?;
        write::record(
            tx,
            access,
            change,
            Some(plan),
            key,
            write::ResultRows {
                outcomes: vec![(t.to_string(), "merged_draft")],
                summary: json!({"merged_draft":1,"resolved_issues":change.issue_resolutions.len()}),
                pending: i64::from(self.pending),
                attention: usize::from(self.attention),
                no_changes: false,
                relations: vec![],
            },
        )
        .await
    }
}
