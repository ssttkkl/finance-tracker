use super::*;
use serde_json::value::{to_raw_value, RawValue};
use std::collections::{BTreeMap, BTreeSet};
mod source;
pub(in crate::cash_page) use source::source_patch;
pub(super) use source::{SourceUpdate, ACCOUNT};
type Issue = (
    i64,
    i64,
    String,
    Text,
    Text,
    Text,
    bool,
    i64,
    String,
    String,
);
mod funds;
pub(super) mod group;
mod manual;
mod pair;
pub(in crate::cash_page) use pair::supports_transfer_edit;
mod parts;
pub(super) use parts::Part;

type Text = Option<String>;
type Object = BTreeMap<String, Box<RawValue>>;
type Flags = BTreeSet<String>;
fn decoded<T: serde::de::DeserializeOwned>(s: &str) -> FtResult<T> {
    serde_json::from_str(s).map_err(|_| incomplete())
}
fn invalid_field() -> FtError {
    FtError::new(422, "invalid_field")
}

#[derive(Default, Clone, PartialEq)]
pub(super) struct Common {
    pub note: String,
    pub party: String,
    pub account: String,
    pub attrs: String,
    pub category: Text,
}
impl Common {
    pub(super) fn fields(&self) -> FtResult<Value> {
        Ok(json!({"note":self.note, "counterparty":self.party,
            "counterparty_account":self.account, "counterparty_account_attrs":decoded::<Vec<String>>(&self.attrs)?,
            "category_id":self.category}))
    }

    fn differs(&self, field: &str, value: &Value) -> FtResult<bool> {
        Ok(match field {
            "note" => value != &self.note,
            "counterparty" => value != &self.party,
            "counterparty_account" => value != &self.account,
            "counterparty_account_attrs" => value != &decoded::<Value>(&self.attrs)?,
            "category_id" => value != &json!(self.category),
            _ => return Err(FtError::new(422, "field_not_editable")),
        })
    }
    pub(super) fn update(&mut self, patch: &Map<String, Value>) -> FtResult<()> {
        for (field, value) in patch {
            let text = |max| {
                value
                    .as_str()
                    .filter(|s| !s.contains('\0') && s.chars().count() <= max)
                    .map(String::from)
                    .ok_or_else(invalid_field)
            };
            match field.as_str() {
                "note" => self.note = text(4096)?,
                "counterparty" => self.party = text(512)?,
                "counterparty_account" => self.account = text(512)?,
                "counterparty_account_attrs" => self.attrs = value.to_string(),
                "category_id" => {
                    self.category = if value.is_null() {
                        None
                    } else {
                        Some(text(64)?)
                    }
                }
                "components" => (),
                _ => return Err(FtError::new(422, "field_not_editable")),
            }
        }
        if patch.contains_key("counterparty_account")
            || patch.contains_key("counterparty_account_attrs")
        {
            let attrs: Vec<String> =
                serde_json::from_str(&self.attrs).map_err(|_| invalid_field())?;
            if !crate::relation::merge::valid_account(&self.account, &attrs) {
                return Err(invalid_field());
            }
        }
        Ok(())
    }
}

pub(super) struct Prepared {
    pub signature: String,
    pub diffs: Vec<Value>,
    pub write_common: bool,
    pub source_update: Option<SourceUpdate>,
    pub transfer: Option<suggestion::TransferReview>,
    pub pair: Option<pair::Pair>,
    common_changed: bool,
    pub members: Option<Value>,
    pub transaction: Common,
    pub entry: Common,
    pub entry_id: String,
    pub entry_rev: i64,
    pub flags: String,
    pub standalone: Option<(String, String)>,
    pub overrides: String,
    pub parts: Vec<Part>,
    pub resolved: Vec<(i64, i64)>,
    pub funds: Option<funds::Funds>,
    pub problems: Vec<funds::Problem>,
    pub attention: BTreeSet<String>,
    pub duplicate: bool,
    pub financial: Option<manual::Manual>,
    pub write_entry: bool,
    pub posted: bool,
    pub display: Value,
    reasons: Vec<Value>,
}
impl Prepared {
    pub fn results(&self, command: &Change) -> Vec<(String, &'static str)> {
        if let Some(pair) = &self.pair {
            return pair.results(&command.transaction_id, self.common_changed);
        }
        vec![(command.transaction_id.clone(), self.outcome(command))]
    }
    pub fn summary(&self, command: &Change, preview: bool) -> Value {
        let mut counts = BTreeMap::new();
        for (_, outcome) in self.results(command) {
            let key = if preview && outcome == "updated_posted" {
                "update_posted"
            } else if preview && outcome != "duplicate" {
                command.draft_action()
            } else {
                outcome
            };
            *counts.entry(key).or_insert(0) += 1;
        }
        if preview && command.independent() {
            counts.insert("create_independent", 1);
        }
        if !command.issue_resolutions.is_empty() {
            let key = if preview {
                "resolve_issue"
            } else {
                "resolved_issues"
            };
            counts.insert(key, command.issue_resolutions.len());
        }
        if self.transfer.as_ref().is_some_and(|t| t.remove) {
            counts.insert("relations_removed", 1);
        }
        json!(counts)
    }
    pub fn pending(&self) -> bool {
        !self.posted || !self.reasons.is_empty()
    }
    pub fn outcome(&self, command: &Change) -> &'static str {
        if self.duplicate {
            "duplicate"
        } else if self.posted && !command.finalize() {
            "updated_posted"
        } else if command.finalize() {
            "finalized_draft"
        } else {
            "saved_draft"
        }
    }
    pub fn item(&self, command: &Change) -> Value {
        let id = &command.transaction_id;
        let confirmation = if self.pending() {
            "pending"
        } else {
            "confirmed"
        };
        let state = if self.posted { "posted" } else { "draft" };
        let members = match self.members.as_ref().and_then(Value::as_array) {
            Some(group) => group
                .iter()
                .map(|m| json!({"transaction_id":m["transaction_id"]}))
                .collect::<Vec<_>>(),
            None => vec![json!({"transaction_id":id})],
        };
        json!({"preview_item_id":id,"confirmation_status":confirmation,"anticipated_state":state,
            "display":self.display,"statistics_eligible":self.posted,"member_refs":members,
            "attention_reasons":self.reasons,"detail_available":self.members.is_some()})
    }
}

pub(super) async fn prepare(
    tx: &mut WorkspaceTx,
    access: &WorkspaceAccess,
    change: &Change,
) -> FtResult<Prepared> {
    if change.patch.is_empty()
        && change.member_patches.is_empty()
        && change.issue_resolutions.is_empty()
        && !change.finalize()
    {
        return Err(invalid());
    }
    load(tx, &access.workspace, change).await
}

pub(super) async fn inspect(
    tx: &mut WorkspaceTx,
    w: &str,
    tid: i64,
    revision: i64,
) -> FtResult<Prepared> {
    let read = Change {
        intent: "resolve_issue".into(),
        transaction_id: tid.to_string(),
        expected_revision: revision,
        ..Default::default()
    };
    load(tx, w, &read).await
}

async fn entry_issues(tx: &mut WorkspaceTx, w: &str, entry_id: &str) -> FtResult<Vec<Issue>> {
    Ok(rows!(tx,w,Issue,
        "SELECT CAST(i.id AS BIGINT),i.revision,i.code,i.field_path,CAST(i.pending_fields AS TEXT),CAST(i.pending_source_payload AS TEXT),
            EXISTS(SELECT 1 FROM cash_issue_candidates c WHERE c.workspace_id=i.workspace_id AND c.issue_id=i.id), CAST(i.transaction_id AS BIGINT),i.issue_key,CAST(i.origin AS TEXT)
            FROM cash_transaction_issues i JOIN cash_entry_members m ON m.workspace_id=i.workspace_id AND m.transaction_id=i.transaction_id
            WHERE i.workspace_id=$1 AND m.entry_id=$2 ORDER BY i.id",entry_id))
}

pub(super) async fn merge_updates(
    tx: &mut WorkspaceTx,
    w: &str,
    entry_id: &str,
    change: &Change,
) -> FtResult<Map<String, Value>> {
    if !change.adopting() {
        return Ok(Map::new());
    }
    let issues = entry_issues(tx, w, entry_id).await?;
    let tid = id(&change.transaction_id)?;
    let incoming = source::selected(tx, w, tid, &issues, change, false, false)
        .await?
        .incoming;
    Ok(incoming)
}

async fn load(tx: &mut WorkspaceTx, w: &str, change: &Change) -> FtResult<Prepared> {
    let tid = id(&change.transaction_id)?;
    let patch = &change.patch;
    let row=rows!(tx,w,(String,i64,Text,Text,Text,Text,Text,Option<i64>,String,String,String,String,String,Text,Text,String),
        "SELECT state,row_revision,CAST(occurred_at AS TEXT),amount,currency,record_type,record_subtype,CAST(account_id AS BIGINT),
         cash_granularity,note,counterparty,counterparty_account,CAST(counterparty_account_attrs AS TEXT),category_id,CAST(manual_overrides AS TEXT),record_origin
         FROM cash_transactions WHERE workspace_id=$1 AND id=$2 AND deleted_at IS NULL",tid).pop().ok_or_else(||FtError::not_found("record_not_found"))?;
    let original = json!(row);
    let (
        state,
        rev,
        occurred,
        amount,
        currency,
        kind,
        subtype,
        account_id,
        granularity,
        note,
        party,
        account,
        attrs,
        category,
        manual,
        origin,
    ) = row;
    if rev != change.expected_revision {
        return Err(FtError::conflict("record_changed"));
    }
    if change.edit_entry() {
        if state != "posted" {
            return Err(FtError::conflict("posted_required"));
        }
    } else if state != "draft"
        && !change.issues_only()
        && !(change.intent == "resolve_issue" && change.adopting())
    {
        return Err(FtError::conflict("draft_required"));
    }
    let is_pair = change.edit_entry() && origin == "manual_transfer";
    if !is_pair && !change.member_patches.is_empty() {
        return Err(invalid());
    }
    let member=rows!(tx,w,(String,i64,String,String,String,String,Text,String,String,String,i64,i64,bool),
        "SELECT e.id,e.revision,e.note,e.counterparty,e.counterparty_account,CAST(e.counterparty_account_attrs AS TEXT),e.category_id,
        CAST(e.manual_fields AS TEXT),CAST(m.standalone_values AS TEXT),CAST(m.standalone_manual_fields AS TEXT),
        CAST(e.root_transaction_id AS BIGINT),CAST(e.identity_transaction_id AS BIGINT),
        EXISTS(SELECT 1 FROM cash_entry_members o WHERE o.workspace_id=m.workspace_id AND o.entry_id=m.entry_id AND o.transaction_id<>m.transaction_id)
        FROM cash_entry_members m JOIN cash_entries e ON e.workspace_id=m.workspace_id AND e.id=m.entry_id
        WHERE m.workspace_id=$1 AND m.transaction_id=$2",tid).pop().ok_or_else(changed)?;
    let before = json!(member);
    let mut transaction = Common {
        note,
        party,
        account,
        attrs,
        category,
    };
    let (
        entry_id,
        entry_rev,
        note,
        party,
        account,
        attrs,
        category,
        flags,
        standalone,
        standalone_flags,
        source_id,
        identity,
        multi,
    ) = member;
    if (multi && !change.edit_entry() && (!change.issues_only() || change.adopting()))
        || (!multi && (source_id != tid || identity != tid))
    {
        return Err(changed());
    }
    let mut entry = Common {
        note,
        party,
        account,
        attrs,
        category,
    };
    let pair = if is_pair {
        Some(pair::prepare(tx, w, &entry_id, change).await?)
    } else {
        None
    };
    let issues = entry_issues(tx, w, &entry_id).await?;
    let independent = if change.independent() {
        if state != "draft" || multi {
            return Err(FtError::new(422, "issue_resolution_invalid"));
        }
        Some(
            super::super::identity::independent(tx, w, tid)
                .await?
                .ok_or_else(|| FtError::new(422, "source_identity_conflict"))?,
        )
    } else {
        None
    };
    let mut flags: Flags = decoded(&flags)?;
    let mut standalone_flags: Flags = decoded(&standalone_flags)?;
    let mut standalone: Object = decoded(&standalone)?;
    let mut overrides =
        decoded::<Option<Object>>(manual.as_deref().unwrap_or("null"))?.unwrap_or_default();
    let posted_issue = change.intent == "resolve_issue" && state == "posted";
    let source::Selection {
        mut resolved,
        incoming,
        mut source_edit,
    } = source::selected(
        tx,
        w,
        tid,
        &issues,
        change,
        flags.contains("note"),
        posted_issue,
    )
    .await?;
    let old_transaction = transaction.clone();
    let old_entry = entry.clone();
    let original_flags = flags.clone();
    let automatic = entry.adopt(&incoming, &flags);
    let mut transaction_patch = automatic.clone();
    // 手填的收支备注不覆盖来源流水的账单备注。
    if posted_issue {
        if let Some(note) = incoming.get("note") {
            transaction_patch.insert("note".into(), note.clone());
        }
    }
    // 同一账号字段有多份冲突值时，显式修改只能确定收支公共值，不能猜测来源账号。
    if source::ACCOUNT
        .iter()
        .filter(|k| incoming.contains_key(**k))
        .count()
        == 1
    {
        for field in source::ACCOUNT {
            transaction_patch.remove(field);
        }
    }
    let protected_account = source::ACCOUNT
        .iter()
        .any(|k| standalone_flags.contains(*k));
    for (field, value) in &automatic {
        if !standalone_flags.contains(field)
            && !(protected_account && source::ACCOUNT.contains(&field.as_str()))
        {
            standalone.insert(field.clone(), to_raw_value(value).map_err(|_| invalid())?);
        }
    }
    let mut effective = patch.clone();
    let mut financial = None;
    let mut atomic_edit = false;
    if change.edit_entry() {
        if change.entry_id.as_ref() != Some(&entry_id)
            || change.expected_entry_revision != Some(entry_rev)
        {
            return Err(FtError::conflict("entry_changed"));
        }
        if let Some(expected) = &change.restore_note_token {
            let (kind,payload,source_rev)=rows!(tx,w,(Text,Text,i64),
                "SELECT source_type,CAST(source_payload AS TEXT),row_revision FROM cash_transactions WHERE workspace_id=$1 AND id=$2",source_id)
                .pop().ok_or_else(changed)?;
            let (note, token) = super::super::record::original_note(
                source_id,
                source_rev,
                kind.as_deref(),
                payload.as_deref().unwrap_or("null"),
            )?;
            if expected != &token
                || patch.get("note").and_then(Value::as_str) != Some(note.as_str())
            {
                return Err(FtError::conflict("record_changed"));
            }
        }
        if patch.keys().any(|k| manual::financial(k)) {
            if multi || origin != "manual" || granularity != "atomic" {
                return Err(FtError::new(422, "field_not_editable"));
            }
            let saved = manual::Manual {
                account: account_id.ok_or_else(incomplete)?,
                amount: ft_core::cash::Amount::from_fact(
                    amount.as_deref().ok_or_else(incomplete)?,
                )?
                .to_string(),
                currency: currency.clone().ok_or_else(incomplete)?,
                occurred: LedgerTime::parse_stored_text(
                    occurred.as_deref().ok_or_else(incomplete)?,
                )?,
                kind: kind.clone().ok_or_else(incomplete)?,
                subtype: subtype.clone().ok_or_else(incomplete)?,
            };
            let next = saved.patched(patch)?;
            financial = (next != saved).then_some(next);
            atomic_edit = true;
        }
        for (field, value) in patch {
            if manual::financial(field) || !entry.differs(field, value)? {
                effective.remove(field);
            }
        }
    } else if posted_issue {
        if patch.keys().any(|k| manual::financial(k)) {
            return Err(invalid_field());
        }
    } else {
        effective.retain(|k, _| !manual::financial(k));
        transaction_patch.extend(effective.clone());
    }
    transaction.update(&transaction_patch)?;
    let mut public_patch = automatic;
    public_patch.extend(effective.clone());
    entry.update(&public_patch)?;
    let diffs = if change.adopting() {
        old_entry.differences(&change.transaction_id, &change.patch, &incoming, &entry)?
    } else {
        vec![]
    };
    for (field, value) in &effective {
        let raw = || to_raw_value(value).map_err(|_| invalid());
        if !change.edit_entry() && !posted_issue {
            overrides.insert(field.clone(), raw()?);
        }
        if field != "components" {
            standalone.insert(field.clone(), raw()?);
            flags.insert(field.clone());
            standalone_flags.insert(field.clone());
        }
    }
    if let Some(category) = &entry.category {
        if rows!(
            tx,
            w,
            (String,),
            "SELECT id FROM cash_categories WHERE workspace_id=$1 AND id=$2",
            category
        )
        .is_empty()
        {
            return Err(invalid_field());
        }
    }
    let mut protected = BTreeSet::new();
    for (id, _, _, _, fields, source, candidates, ..) in &issues {
        let empty = match fields.as_deref().map(str::trim) {
            None | Some("null" | "[]") => true,
            Some(text) => serde_json::from_str::<Object>(text).is_ok_and(|m| m.is_empty()),
        };
        if !empty || *candidates || source.as_deref().is_some_and(|s| s.trim() != "null") {
            protected.insert(*id);
        }
    }
    let relations=rows!(tx,w,(i64,i64,bool,i64),
        "SELECT CAST(r.id AS BIGINT),r.row_revision,
         COALESCE(r.active AND r.state='draft' AND m.transaction_id IN (r.primary_transaction_id,r.secondary_transaction_id),false),
         CAST(m.transaction_id AS BIGINT)
         FROM cash_entry_members m JOIN transaction_relations r ON r.workspace_id=m.workspace_id
         AND m.transaction_id IN (r.primary_transaction_id,r.secondary_transaction_id,r.anchor_transaction_id)
         WHERE m.workspace_id=$1 AND m.entry_id=$2 ORDER BY r.id,m.transaction_id",&entry_id);
    for (key, _) in &resolved {
        protected.remove(key);
    }
    let mut draft_funds = None;
    let (account_id, amount, currency, occurred, kind, subtype, granularity) =
        if let Some(next) = &financial {
            (
                Some(next.account),
                Some(next.amount.clone()),
                Some(next.currency.clone()),
                Some(next.occurred.sqlite_text()),
                Some(next.kind.clone()),
                Some(next.subtype.clone()),
                granularity,
            )
        } else if !change.edit_entry() && !change.issues_only() && !posted_issue {
            let mut values = funds::Funds {
                amount,
                currency,
                account: account_id,
                occurred,
                kind,
                subtype,
                granularity,
            };
            values.apply(patch)?;
            let effective = (
                values.account,
                values.amount.clone(),
                values.currency.clone(),
                values.occurred.clone(),
                values.kind.clone(),
                values.subtype.clone(),
                values.granularity.clone(),
            );
            draft_funds = Some(values);
            effective
        } else {
            (
                account_id,
                amount,
                currency,
                occurred,
                kind,
                subtype,
                granularity,
            )
        };
    if !relations.is_empty()
        && (atomic_edit || change.finalize() || change.writes_parts(&granularity))
    {
        return Err(changed());
    }
    let posting = if atomic_edit {
        Some(parts::Posting {
            occurred: LedgerTime::parse_stored_text(occurred.as_deref().ok_or_else(incomplete)?)?,
            kind: kind.as_deref().ok_or_else(incomplete)?,
            subtype: subtype.as_deref().ok_or_else(incomplete)?,
            atomic_edit: true,
        })
    } else if change.finalize() {
        if !protected.is_empty() {
            return Err(FtError::new(422, "posting_incomplete"));
        }
        Some(parts::Posting {
            atomic_edit: false,
            occurred: occurred
                .as_deref()
                .and_then(|s| LedgerTime::parse_stored_text(s).ok())
                .ok_or_else(invalid_field)?,
            kind: kind.as_deref().ok_or_else(invalid_field)?,
            subtype: subtype.as_deref().ok_or_else(invalid_field)?,
        })
    } else {
        None
    };
    let group = if multi && pair.is_none() {
        Some(
            group::prepare(
                tx,
                w,
                &entry_id,
                source_id,
                identity,
                tid,
                !effective.is_empty(),
            )
            .await?,
        )
    } else {
        None
    };
    let (parts, names, source, mut problems) = if let Some(group) = &group {
        (
            vec![],
            group.accounts.clone(),
            canonical_digest(&group.members).into(),
            vec![],
        )
    } else if let Some(transfer) = &pair {
        (
            vec![],
            transfer.accounts.clone(),
            transfer.signature.clone(),
            vec![],
        )
    } else {
        parts::prepare(
            tx,
            w,
            parts::Transaction {
                id: tid,
                account: account_id,
                granularity: &granularity,
                amount: amount.as_deref(),
                currency: currency.as_deref(),
            },
            patch.get("components"),
            draft_funds.as_ref().map(|_| change),
            posting,
        )
        .await?
    };
    if let Some(funds) = &draft_funds {
        funds.validate_repayment(tx, w, tid, &parts).await?;
    }
    let occurred = occurred
        .map(|s| LedgerTime::parse_stored_text(&s).map(|t| t.wire_text()))
        .transpose()?;
    let mut display = json!({"occurred_at":occurred,"amount":amount,"currency":currency,"record_type":kind,
        "record_subtype":subtype,"note":entry.note,"counterparty":entry.party,"counterparty_account":entry.account,
        "counterparty_account_attrs":decoded::<Vec<String>>(&entry.attrs)?,"category_id":entry.category,"accounts":names});
    if let Some(transfer) = &pair {
        let primary = &transfer.legs[0].values;
        display["amount"] = json!("0");
        display["currency"] = json!(primary.currency);
        display["occurred_at"] = json!(format!("{}+00:00", primary.occurred.sqlite_text()));
        display["record_type"] = json!(primary.kind);
        display["record_subtype"] = json!(primary.subtype);
    }
    if source_edit.is_none() && draft_funds.is_some() && origin == "import" {
        source_edit = source::SourceEdit::draft(tx, w, tid, patch).await?;
    }
    let original_digest = source_edit.as_ref().map(|r| &r.digest);
    let source_update = source_edit
        .as_ref()
        .map(|r| r.update(amount.as_deref()))
        .transpose()?
        .flatten();
    let write_common =
        draft_funds.is_none() && (transaction != old_transaction || source_update.is_some());
    let entry_changed = entry != old_entry || flags != original_flags;
    let source_only = change.issues_only() || posted_issue;
    let source_changed = write_common || entry_changed;
    let mut members = if let Some(f) = &draft_funds {
        let mut fields = display.clone();
        fields
            .as_object_mut()
            .ok_or_else(incomplete)?
            .remove("accounts");
        fields["components"] = json!(parts);
        fields["cash_granularity"] = json!(f.granularity);
        fields["account_id"] = json!(f.account.map(|a| a.to_string()));
        fields["occurred_at"] = json!(f
            .occurred
            .as_deref()
            .map(LedgerTime::parse_stored_text)
            .transpose()?
            .map(|v| format!("{}+00:00", v.sqlite_text())));
        Some(
            json!([{"transaction_id":change.transaction_id,"row_revision":rev,"planned_action":change.draft_action(),
            "fields":fields,"editable_fields":[],"allowed_actions":[]}]),
        )
    } else if let Some(group) = group {
        display
            .as_object_mut()
            .ok_or_else(incomplete)?
            .extend(group.display);
        Some(group.members)
    } else {
        pair.as_ref()
            .map(|p| p.details(&change.transaction_id, !effective.is_empty()))
    };
    if source_only && (change.adopting() || change.independent()) {
        let action = if !source_changed {
            "duplicate"
        } else if posted_issue {
            "update_posted"
        } else {
            "update_draft"
        };
        let mut fields = display.clone();
        let common = transaction.fields()?;
        for (key, value) in common.as_object().ok_or_else(incomplete)? {
            fields[key] = value.clone();
        }
        members = Some(
            json!([{"transaction_id":change.transaction_id,"row_revision":rev,"planned_action":action,
            "fields":fields,"editable_fields":[],"allowed_actions":[]}]),
        );
    }
    let transfer = if posted_issue
        && !multi
        && change.adopting()
        && write_common
        && source::ACCOUNT.iter().all(|k| incoming.contains_key(*k))
        && relations.iter().any(|r| r.2)
    {
        suggestion::review_transfer(tx, w, tid, &entry, source_update.as_ref()).await?
    } else {
        None
    };
    let signature = canonical_digest(&json!([
        transfer,
        original,
        before,
        issues,
        relations,
        source,
        display,
        patch,
        original_digest,
        independent
    ]));
    if let Some(f) = &draft_funds {
        problems.extend(f.missing(&parts));
        for (id, rev, code, path, ..) in &issues {
            if !protected.contains(id) && f.corrected(code, patch, &parts) {
                if let Some(i) = problems.iter().position(|(new, field)| {
                    let allocation = *new == "allocation_amount_missing"
                        && matches!(
                            code.as_str(),
                            "allocation_missing" | "allocation_amount_missing"
                        );
                    if allocation {
                        path.as_deref().is_none_or(|old| old == *field)
                    } else {
                        *new == code && path.as_deref() == Some(*field)
                    }
                }) {
                    problems.remove(i);
                } else {
                    resolved.push((*id, *rev));
                }
            }
        }
        if change.finalize() && (resolved.len() != issues.len() || !problems.is_empty()) {
            return Err(FtError::new(422, "posting_incomplete"));
        }
    }
    let cleared: BTreeSet<_> = resolved.iter().map(|r| r.0).collect();
    let mut attention: BTreeSet<_> = issues
        .iter()
        .filter(|i| !cleared.contains(&i.0))
        .map(|i| i.7.to_string())
        .collect();
    let pending = relations.iter().filter(|r| {
        r.2 && !transfer
            .as_ref()
            .is_some_and(|t| t.remove && t.relation == r.0)
    });
    attention.extend(pending.clone().map(|r| r.3.to_string()));
    let mut reasons:Vec<Value>=issues.iter().filter(|(id,..)|!cleared.contains(id)).map(|(_,_,code,field,..)|{
        let (message,next)=ft_contracts::cash_ledger::cash_issue_reason(code);
        json!({"code":code,"message":message,"field_path":field,"blocking_scope":"row","next_action":next})
    }).collect();
    if pending.count() > 0 && !reasons.iter().any(|r| r["code"] == "relation_pending") {
        let code = "relation_pending";
        let (message, next) = ft_contracts::cash_ledger::cash_issue_reason(code);
        reasons.push(json!({"code":code,"message":message,"field_path":null,"blocking_scope":"row","next_action":next}));
    }
    for &(code, field) in &problems {
        attention.insert(change.transaction_id.clone());
        let (message, next) = ft_contracts::cash_ledger::cash_issue_reason(code);
        reasons.push(json!({"code":code,"message":message,"field_path":field,"blocking_scope":"row","next_action":next}));
    }
    let pair_changed = pair.as_ref().is_some_and(|p| p.changed());
    Ok(Prepared {
        diffs,
        write_common,
        source_update,
        transfer,
        members,
        pair,
        common_changed: !effective.is_empty(),
        duplicate: source_only && !source_changed
            || change.edit_entry() && effective.is_empty() && financial.is_none() && !pair_changed,
        financial,
        write_entry: if source_only {
            entry_changed
        } else {
            !change.edit_entry() || !effective.is_empty() || pair_changed
        },
        posted: state == "posted" || change.finalize(),
        funds: draft_funds,
        problems,
        attention,
        resolved,
        signature,
        transaction,
        entry,
        entry_id,
        entry_rev,
        parts,
        display,
        reasons,
        flags: json!(flags).to_string(),
        standalone: if multi {
            None
        } else {
            Some((
                serde_json::to_string(&standalone).map_err(|_| incomplete())?,
                json!(standalone_flags).to_string(),
            ))
        },
        overrides: serde_json::to_string(&overrides).map_err(|_| incomplete())?,
    })
}
