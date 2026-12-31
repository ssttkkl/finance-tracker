//! 独立流水和收支维护。预览正文仅在有界暂存中，数据库只保存可消费的计划标记。
mod addition;
use addition::{removal, suggestion};
mod direct;
pub(crate) use direct::{direct, Saved};
mod facts;
mod merge;
pub(super) use facts::{source_patch, supports_transfer_edit};
pub(super) use merge::candidate;
mod pages;
pub use pages::items;
mod store;
mod write;

use super::snapshot::{incomplete, rows};
use crate::{
    state::AppState,
    workspace_access::{WorkspaceAccess, WorkspaceTx},
};
use ft_core::{
    json::{canonical_digest, sha256_hex},
    FtError, FtResult, LedgerTime,
};
use serde::Deserialize;
use serde_json::{json, Map, Value};
use std::sync::Arc;
pub(crate) use store::Store;
use uuid::Uuid;

#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
struct MemberPatch {
    transaction_id: String,
    patch: Map<String, Value>,
}
#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
struct Resolution {
    issue_id: String,
    expected_issue_revision: i64,
    resolution: String,
    target_transaction_id: Option<String>,
    expected_target_revision: Option<i64>,
}
#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
#[derive(Default)]
struct Change {
    #[serde(default)]
    issue_resolutions: Vec<Resolution>,
    intent: String,
    entry_id: Option<String>,
    restore_note_token: Option<String>,
    expected_entry_revision: Option<i64>,
    transaction_id: String,
    expected_revision: i64,
    patch: Map<String, Value>,
    edit_context_id: Option<String>,
    previous_plan_id: Option<String>,
    expected_plan_revision: Option<i64>,
    #[serde(default)]
    member_patches: Vec<MemberPatch>,
    #[serde(default)]
    relation_choices: Vec<suggestion::Decision>,
    #[serde(default)]
    relation_additions: Vec<addition::Addition>,
}
impl Change {
    fn merge(&self) -> Option<&Resolution> {
        self.issue_resolutions
            .iter()
            .find(|r| r.resolution == "merge_into")
    }
    fn removing(&self) -> bool {
        self.relation_choices
            .first()
            .is_some_and(suggestion::Decision::removes)
    }
    fn writes_parts(&self, granularity: &str) -> bool {
        self.patch.contains_key("components")
            || (granularity == "atomic"
                && ["amount", "currency", "account_id"]
                    .iter()
                    .any(|field| self.patch.contains_key(*field)))
    }
    fn independent(&self) -> bool {
        self.issue_resolutions
            .iter()
            .any(|r| r.resolution == "create_independent")
    }
    fn adopting(&self) -> bool {
        self.issue_resolutions
            .iter()
            .any(|r| r.resolution == "apply_source")
    }
    fn issues_only(&self) -> bool {
        self.intent == "resolve_issue" && self.patch.is_empty()
    }
    fn draft_action(&self) -> &str {
        if self.intent == "resolve_issue" {
            "update_draft"
        } else {
            &self.intent
        }
    }
    fn finalize(&self) -> bool {
        self.intent == "finalize_draft"
    }
    fn edit_entry(&self) -> bool {
        self.intent == "edit_entry"
    }
    fn validate(&self) -> FtResult<()> {
        if self.intent == "maintain_relations" {
            if !self.issue_resolutions.is_empty()
                || !self.member_patches.is_empty()
                || !self.patch.is_empty()
                || self.entry_id.is_some()
                || self.expected_entry_revision.is_some()
                || self.restore_note_token.is_some()
                || self.expected_revision <= 0
            {
                return Err(invalid());
            }
            return match (
                self.relation_additions.as_slice(),
                self.relation_choices.as_slice(),
            ) {
                ([], []) => Ok(()),
                ([addition], []) => addition.validate(),
                ([], [decision]) => decision.validate(),
                ([addition], [decision]) if decision.ignores() => {
                    decision.validate()?;
                    addition.validate()
                }
                _ => Err(invalid()),
            };
        }
        if !self.relation_additions.is_empty() || !self.relation_choices.is_empty() {
            return Err(invalid());
        }
        let resolving = self.intent == "resolve_issue";
        if self.issue_resolutions.len() > 100
            || (resolving && self.issue_resolutions.is_empty())
            || (!self.issue_resolutions.is_empty() && !resolving && !self.finalize())
        {
            return Err(invalid());
        }
        let mut selected = std::collections::BTreeSet::new();
        if self.merge().is_some() {
            let other_actions = self
                .issue_resolutions
                .iter()
                .filter(|choice| {
                    !matches!(choice.resolution.as_str(), "keep_existing" | "apply_source")
                })
                .count();
            if other_actions != 1 || !self.member_patches.is_empty() {
                return Err(invalid());
            }
        }
        for choice in &self.issue_resolutions {
            if choice.resolution == "merge_into" {
                let target = id(choice
                    .target_transaction_id
                    .as_deref()
                    .ok_or_else(invalid)?)?;
                if !resolving
                    || target == id(&self.transaction_id)?
                    || choice.expected_target_revision.is_none_or(|v| v < 1)
                {
                    return Err(invalid());
                }
            } else if choice.target_transaction_id.is_some()
                || choice.expected_target_revision.is_some()
            {
                return Err(invalid());
            }
            if choice.expected_issue_revision < 1
                || !matches!(
                    choice.resolution.as_str(),
                    "keep_existing" | "apply_source" | "create_independent" | "merge_into"
                )
                || !selected.insert(id(&choice.issue_id)?)
            {
                return Err(invalid());
            }
        }
        let valid = match self.intent.as_str() {
            "save_draft" | "finalize_draft" | "resolve_issue" => {
                self.entry_id.is_none()
                    && self.expected_entry_revision.is_none()
                    && self.restore_note_token.is_none()
            }
            "edit_entry" => {
                self.entry_id.as_ref().is_some_and(|id| !id.is_empty())
                    && self.expected_entry_revision.is_some_and(|r| r > 0)
            }
            _ => false,
        };
        if !valid || self.expected_revision < 1 {
            return Err(invalid());
        }
        Ok(())
    }
}
struct Plan {
    id: String,
    context: String,
    revision: i64,
    expires: LedgerTime,
    command: Change,
    signature: String,
    detail: Vec<Value>,
    view: Value,
}
fn invalid() -> FtError {
    FtError::bad_request("plan_input_invalid")
}
fn changed() -> FtError {
    FtError::conflict("plan_changed")
}
fn expired() -> FtError {
    FtError::new(410, "plan_expired")
}
fn id(s: &str) -> FtResult<i64> {
    s.parse::<i64>()
        .ok()
        .filter(|i| *i > 0 && i.to_string() == s)
        .ok_or_else(invalid)
}
fn opaque(length: usize) -> String {
    sha256_hex(&Uuid::new_v4().to_string())[..length].to_owned()
}
pub fn ours(s: &str) -> bool {
    // 内部标记也不能交给通用计划接口处理。
    s.starts_with("mp_") || s.starts_with("ed-")
}
pub fn scope(headers: &axum::http::HeaderMap) -> FtResult<()> {
    if !headers.contains_key(ft_contracts::workspace::WORKSPACE_HEADER) {
        return Err(FtError::forbidden("workspace_access_denied"));
    }
    Ok(())
}

struct Preview {
    items: Vec<Value>,
    summary: Value,
    detail: Vec<Value>,
    additional: Vec<Value>,
    signature: String,
    can_commit: bool,
}

async fn entry_preview(
    tx: &mut WorkspaceTx,
    access: &WorkspaceAccess,
    command: &Change,
) -> FtResult<Preview> {
    let updated = facts::prepare(tx, access, command).await?;
    let item = updated.item(command);
    let mut additional:Vec<_>=updated.problems.iter().map(|(_,field)|json!({"kind":"new_attention","reference":command.transaction_id,"field":field})).collect();
    for diff in &updated.diffs {
        if diff["incoming"] != diff["effective"] {
            additional.push(json!({"kind":"field_value_changed","reference":command.transaction_id,"field":diff["field"]}));
        }
    }
    let mut detail = updated.members.as_ref().map(|members| json!({
        "preview_item_id":command.transaction_id,"issues":item["attention_reasons"],
        "relation_choices":[],"relation_effects":[],"field_diffs":updated.diffs,"members":members
    }));
    if let Some(transfer) = updated.transfer.as_ref().filter(|t| t.remove) {
        let reference = transfer.relation.to_string();
        additional.push(json!({"kind":"relation_changed","reference":reference}));
        let detail = detail.as_mut().ok_or_else(incomplete)?;
        detail["relation_effects"] = json!([{"kind":"transfer_pair","relation_id":reference,"effect":"removed",
            "member_refs":[{"transaction_id":command.transaction_id},{"transaction_id":transfer.peer.to_string()}]}]);
    }
    if let (Some(detail), true) = (&mut detail, command.adopting()) {
        detail["entry"] = json!({"fields":updated.entry.fields()?, "editable_fields":[]});
    }
    Ok(Preview {
        items: vec![item],
        summary: updated.summary(command, true),
        detail: detail.into_iter().collect(),
        additional,
        signature: updated.signature,
        can_commit: true,
    })
}

pub async fn preview(state: &AppState, access: &WorkspaceAccess, body: Value) -> FtResult<Value> {
    let size = serde_json::to_vec(&body).map_err(|_| invalid())?.len();
    if !body.is_object()
        || body
            .get("issue_resolutions")
            .is_some_and(|v| v.as_array().is_none_or(|a| !a.iter().all(Value::is_object)))
        || body.get("relation_choices").is_some_and(|v| {
            v.as_array()
                .is_none_or(|a| a.len() > 1 || !a.iter().all(Value::is_object))
        })
        || body.get("relation_additions").is_some_and(|v| {
            v.as_array()
                .is_none_or(|a| a.len() > 1 || !a.iter().all(Value::is_object))
        })
        || body.get("member_patches").is_some_and(|v| {
            v.as_array()
                .is_none_or(|a| !matches!(a.len(), 0 | 2) || !a.iter().all(Value::is_object))
        })
        || size > 1024 * 1024
    {
        return Err(invalid());
    }
    let command: Change = serde_json::from_value(body).map_err(|_| invalid())?;
    command.validate()?;
    let mut tx = access.begin_write(state).await?;
    let now = LedgerTime::now();
    let (context, revision, expires) = match (
        &command.edit_context_id,
        &command.previous_plan_id,
        command.expected_plan_revision,
    ) {
        (None, None, None) => (
            opaque(43),
            1,
            LedgerTime::from_micros(now.micros() + state.config.staging_ttl_seconds * 1_000_000)?,
        ),
        (Some(ctx), Some(prev), Some(rev)) if ours(prev) => {
            let old = store::current(&mut tx, state, access, prev).await?;
            if &old.context != ctx
                || old.revision != rev
                || old.command.transaction_id != command.transaction_id
            {
                return Err(changed());
            }
            (
                ctx.clone(),
                rev.checked_add(1).ok_or_else(invalid)?,
                old.expires,
            )
        }
        _ => return Err(invalid()),
    };

    let id = format!("mp_{context}.{}", opaque(16));
    let Preview {
        items,
        summary,
        detail,
        additional,
        signature,
        can_commit,
    } = if command.merge().is_some() {
        merge::prepare(&mut tx, access, &command).await?.preview
    } else if let [addition] = command.relation_additions.as_slice() {
        addition.prepare(&mut tx, access, &command).await?.preview
    } else if command.removing() {
        removal::prepare(&mut tx, access, &command).await?.preview
    } else if command.intent == "maintain_relations" {
        suggestion::prepare(&mut tx, access, &command)
            .await?
            .preview
    } else {
        entry_preview(&mut tx, access, &command).await?
    };
    let confirmed = items
        .iter()
        .filter(|item| item["confirmation_status"] == "confirmed")
        .count();
    let view = json!({"plan_id":id,"edit_context_id":context,"plan_revision":revision,"expires_at":expires.wire_text(),
        "summary":summary,"item_counts":{"confirmed":confirmed,"pending":items.len()-confirmed},"can_commit":can_commit,
        "items":items,"pages":{"items":null},"invalidated_choices":[],"additional_effects":additional});
    let plan = Arc::new(Plan {
        id,
        context,
        revision,
        expires,
        detail,
        command,
        signature,
        view,
    });
    let view = pages::first_page(&plan.view)?;
    store::publish(tx, state, access, plan, size).await?;
    Ok(view)
}

pub async fn get(
    state: &AppState,
    access: &WorkspaceAccess,
    key: &str,
    context: bool,
) -> FtResult<Value> {
    let (mut tx, _) = access.begin_read(state).await?;
    let plan = if context {
        store::by_context(&mut tx, state, access, key).await?
    } else {
        store::current(&mut tx, state, access, key).await?
    };
    tx.commit().await?;
    let view = pages::first_page(&plan.view)?;
    access.recheck_read(state).await?;
    Ok(view)
}

pub async fn item(
    state: &AppState,
    access: &WorkspaceAccess,
    plan_id: &str,
    item: &str,
) -> FtResult<Value> {
    let (mut tx, _) = access.begin_read(state).await?;
    let plan = store::current(&mut tx, state, access, plan_id).await?;
    tx.commit().await?;
    let detail = plan
        .detail
        .iter()
        .find(|detail| detail["preview_item_id"] == item)
        .cloned()
        .ok_or_else(|| FtError::not_found("plan_item_not_found"))?;
    access.recheck_read(state).await?;
    Ok(detail)
}

fn digest(plan: &str, revision: i64) -> String {
    canonical_digest(&json!(["save_draft", plan, revision]))
}

async fn receipt(
    tx: &mut WorkspaceTx,
    access: &WorkspaceAccess,
    key: &str,
    id: Option<&str>,
    expected: Option<String>,
) -> FtResult<Option<Value>> {
    let Some((receipt_id,kind,plan,hash,raw))=rows!(tx,&access.workspace,(String,String,Option<String>,String,String),
        "SELECT id,operation_kind,plan_id,request_digest,CAST(result_summary AS TEXT) FROM cash_mutation_receipts
         WHERE workspace_id=$1 AND user_id=$2 AND idempotency_key=$3",&access.user_id,key).pop() else{return Ok(None)};
    let operation = if id.is_some() {
        "mutation"
    } else {
        "save_draft"
    };
    if kind != operation || plan.as_deref() != id || expected.is_some_and(|digest| hash != digest) {
        return Err(FtError::conflict("mutation_idempotency_conflict"));
    }
    let saved: Value = serde_json::from_str(&raw).map_err(|_| incomplete())?;
    if saved["receipt_id"] != receipt_id
        || saved["plan_id"].as_str() != id
        || saved["committed"] != true
        || saved["operation_kind"] != operation
    {
        return Err(incomplete());
    }
    Ok(Some(saved))
}

enum Prepared {
    Merge(Box<merge::Prepared>),
    Entry(Box<facts::Prepared>),
    Addition(Box<addition::Prepared>),
    Suggestion(Box<suggestion::Prepared>),
    Removal(Box<removal::Prepared>),
}

async fn verify(tx: &mut WorkspaceTx, access: &WorkspaceAccess, plan: &Plan) -> FtResult<Prepared> {
    if plan.view["can_commit"] != true {
        return Err(changed());
    }
    if plan.command.intent == "maintain_relations" || plan.command.merge().is_some() {
        let stale = |e: FtError| if e.status == 422 { changed() } else { e };
        let result = if plan.command.merge().is_some() {
            Prepared::Merge(Box::new(
                merge::prepare(tx, access, &plan.command)
                    .await
                    .map_err(stale)?,
            ))
        } else if plan.command.removing() {
            Prepared::Removal(Box::new(
                removal::prepare(tx, access, &plan.command)
                    .await
                    .map_err(stale)?,
            ))
        } else if let [addition] = plan.command.relation_additions.as_slice() {
            Prepared::Addition(Box::new(
                addition
                    .prepare(tx, access, &plan.command)
                    .await
                    .map_err(stale)?,
            ))
        } else {
            Prepared::Suggestion(Box::new(
                suggestion::prepare(tx, access, &plan.command)
                    .await
                    .map_err(stale)?,
            ))
        };
        let preview = match &result {
            Prepared::Merge(m) => &m.preview,
            Prepared::Addition(add) => &add.preview,
            Prepared::Suggestion(choice) => &choice.preview,
            Prepared::Removal(split) => &split.preview,
            Prepared::Entry(_) => return Err(changed()),
        };
        if preview.signature != plan.signature || !preview.can_commit {
            return Err(changed());
        }
        if LedgerTime::now().micros() >= plan.expires.micros() {
            return Err(expired());
        }
        return Ok(result);
    }
    let prepared = facts::prepare(tx, access, &plan.command)
        .await
        .map_err(|e| if e.status == 422 { changed() } else { e })?;
    if prepared.signature != plan.signature {
        return Err(changed());
    }
    capacity(tx, access, &plan.command, &prepared).await?;
    if LedgerTime::now().micros() >= plan.expires.micros() {
        return Err(expired());
    }
    Ok(Prepared::Entry(Box::new(prepared)))
}

async fn capacity(
    tx: &mut WorkspaceTx,
    access: &WorkspaceAccess,
    command: &Change,
    prepared: &facts::Prepared,
) -> FtResult<()> {
    if prepared.entry_rev == i64::MAX
        || command.expected_revision == i64::MAX
        || rows!(
            tx,
            &access.workspace,
            (i64,),
            "SELECT ledger_seq FROM workspaces WHERE id=$1"
        )
        .pop()
        .ok_or_else(incomplete)?
        .0 == i64::MAX
    {
        return Err(changed());
    }
    Ok(())
}

pub async fn commit(
    state: &AppState,
    access: &WorkspaceAccess,
    id: &str,
    body: &Value,
    key: &str,
) -> FtResult<Value> {
    let revision = body["expected_plan_revision"]
        .as_i64()
        .filter(|n| *n > 0)
        .ok_or_else(invalid)?;
    if body.as_object().is_none_or(|o| o.len() != 1) {
        return Err(invalid());
    }
    let mut tx = access.begin_write(state).await?;
    if let Some(saved) = receipt(&mut tx, access, key, Some(id), Some(digest(id, revision))).await?
    {
        return Ok(saved);
    }
    let plan = store::current(&mut tx, state, access, id).await?;
    if plan.revision != revision {
        return Err(changed());
    }
    let prepared = verify(&mut tx, access, &plan).await?;
    store::consume(&mut tx, access, id).await?;
    let result = match prepared {
        Prepared::Merge(m) => m.save(&mut tx, access, &plan, key).await?,
        Prepared::Entry(entry) => {
            write::apply(&mut tx, access, &plan.command, Some(&plan), *entry, key).await?
        }
        Prepared::Removal(split) => split.save(&mut tx, access, &plan, key).await?,
        Prepared::Suggestion(choice) => choice.save(&mut tx, access, &plan, key).await?,
        Prepared::Addition(added) => added.save(&mut tx, access, &plan, key).await?,
    };
    tx.commit().await?;
    state.drafts.remove(id);
    Ok(result)
}

pub async fn resolve(state: &AppState, access: &WorkspaceAccess, body: &Value) -> FtResult<Value> {
    let id = body["plan_id"].as_str().ok_or_else(invalid)?;
    let key = body["idempotency_key"]
        .as_str()
        .filter(|v| crate::normalized_idempotency_key(v) == Some(*v))
        .ok_or_else(invalid)?;
    if body.as_object().is_none_or(|o| o.len() != 2) {
        return Err(invalid());
    }
    let mut tx = access.begin_write(state).await?;
    if let Some(saved) = receipt(&mut tx, access, key, Some(id), None).await? {
        return Ok(json!({"status":"committed","receipt":saved}));
    }
    let retry = match store::current(&mut tx, state, access, id).await {
        Ok(plan) => match verify(&mut tx, access, &plan).await {
            Ok(_) => true,
            Err(e) if matches!(e.status, 400 | 404 | 409 | 410 | 422) => false,
            Err(e) => return Err(e),
        },
        Err(e) if matches!(e.status, 409 | 410) => false,
        Err(e) => return Err(e),
    };
    let cancelled = !retry && store::cancel(&mut tx, access, id).await? == 1;
    tx.commit().await?;
    if cancelled {
        state.drafts.remove(id);
    }
    Ok(json!({"status":if retry{"retry_original"}else{"not_committed"}}))
}
