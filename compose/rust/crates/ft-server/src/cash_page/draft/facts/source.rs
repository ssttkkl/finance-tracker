use super::*;
use crate::cash_page::record::pending_source;

type Patch = Map<String, Value>;

// 缺原文不表示清空。只有待处理内容明确表示 null 才能清空旧原文。
pub(in crate::cash_page) fn source_patch(
    fields: &Object,
    present: Option<bool>,
    payload: Option<&Object>,
    preview_note: Option<(&str, bool)>,
) -> Option<Patch> {
    let replace = present?;
    if (!replace && (payload.is_some() || fields.is_empty())) || fields.contains_key("components") {
        return None;
    }
    let mut patch: Patch = fields
        .iter()
        .filter(|(key, _)| !replace || key.as_str() != "source_payload")
        .map(|(key, raw)| Some((key.clone(), serde_json::from_str(raw.get()).ok()?)))
        .collect::<Option<_>>()?;
    if patch.contains_key("counterparty_account")
        != patch.contains_key("counterparty_account_attrs")
    {
        return None;
    }
    Common::default().update(&patch).ok()?;
    if let (true, Some((kind, protected))) = (replace, preview_note) {
        derive_note(&mut patch, kind, payload, protected).ok()?;
    }
    Some(patch)
}

fn derive_note(
    patch: &mut Patch,
    kind: &str,
    payload: Option<&Object>,
    protected: bool,
) -> FtResult<()> {
    if !patch.contains_key("note") {
        let value = ft_import::effects::source_note(kind, payload.unwrap_or(&Object::new()));
        if let Err(error) =
            Common::default().update(&Patch::from_iter([("note".into(), json!(value))]))
        {
            if protected {
                return Ok(());
            }
            return Err(error);
        }
        patch.insert("note".into(), Value::String(value));
    }
    Ok(())
}

#[derive(Default)]
pub(super) struct Selection {
    pub resolved: Vec<(i64, i64)>,
    pub incoming: Patch,
    pub source_edit: Option<SourceEdit>,
}

pub(in crate::cash_page::draft) enum SourceUpdate {
    Replace { payload: Text, metadata: String },
    Metadata(String),
}

enum Reason {
    Replace(Option<Object>),
    Amount,
    Type,
}

pub(super) struct SourceEdit {
    kind: String,
    reason: Reason,
    previous: Text,
    metadata: Text,
    pub digest: String,
}

fn encode(value: &Object) -> FtResult<String> {
    serde_json::to_string(value).map_err(|_| incomplete())
}

impl SourceEdit {
    async fn load(tx: &mut WorkspaceTx, w: &str, tid: i64, reason: Reason) -> FtResult<Self> {
        let (kind,previous,metadata)=rows!(tx,w,(Text,Text,Text),
            "SELECT source_type,CAST(source_payload AS TEXT),CAST(relation_metadata AS TEXT) FROM cash_transactions WHERE workspace_id=$1 AND id=$2 AND deleted_at IS NULL",tid).pop().ok_or_else(changed)?;
        let digest = canonical_digest(&json!([kind, previous, metadata]));
        Ok(Self {
            kind: kind.unwrap_or_default(),
            reason,
            previous,
            metadata,
            digest,
        })
    }

    pub async fn draft(
        tx: &mut WorkspaceTx,
        w: &str,
        tid: i64,
        patch: &Patch,
    ) -> FtResult<Option<Self>> {
        let reason = if patch.contains_key("amount") {
            Reason::Amount
        } else if patch.contains_key("record_type") || patch.contains_key("record_subtype") {
            Reason::Type
        } else {
            return Ok(None);
        };
        Ok(Some(Self::load(tx, w, tid, reason).await?))
    }

    pub fn update(&self, amount: Option<&str>) -> FtResult<Option<SourceUpdate>> {
        let saved = decoded::<Option<Object>>(self.metadata.as_deref().unwrap_or("null"))?
            .unwrap_or_default();
        let mut changed_payload = None;
        let metadata = match &self.reason {
            Reason::Type => ft_import::effects::stored(&saved),
            Reason::Amount | Reason::Replace(_) => {
                let previous =
                    decoded::<Option<Object>>(self.previous.as_deref().unwrap_or("null"))?;
                let fields = if let Reason::Replace(payload) = &self.reason {
                    // 原始单元格保留数字字面量，不能经由浮点数比较或重写。
                    let next = payload.as_ref().map(encode).transpose()?;
                    if previous.as_ref().map(encode).transpose()? != next {
                        changed_payload = Some(next);
                    }
                    payload.as_ref()
                } else {
                    previous.as_ref()
                };
                let amount = amount.map(ft_core::cash::Amount::from_fact).transpose()?;
                ft_import::effects::explain(
                    &self.kind,
                    fields.unwrap_or(&Object::new()),
                    amount.as_ref(),
                    &saved,
                )
            }
        };
        let metadata = Value::Object(metadata).to_string();
        if let Some(payload) = changed_payload {
            return Ok(Some(SourceUpdate::Replace { payload, metadata }));
        }
        if encode(&saved)? == encode(&decoded(&metadata)?)? {
            return Ok(None);
        }
        Ok(Some(SourceUpdate::Metadata(metadata)))
    }
}

pub(super) async fn selected(
    tx: &mut WorkspaceTx,
    w: &str,
    tid: i64,
    issues: &[Issue],
    change: &Change,
    note_protected: bool,
    posted_issue: bool,
) -> FtResult<Selection> {
    let invalid = || FtError::new(422, "issue_resolution_invalid");
    let mut selection = Selection::default();
    let mut replacement: Option<Option<Object>> = None;
    let incoming = &mut selection.incoming;
    let mut categories = BTreeSet::new();
    let mut conflicts = BTreeSet::new();
    for choice in &change.issue_resolutions {
        // 合并目标和身份证据由合并计划校验，此处只处理伴随的账单更新。
        if choice.resolution == "merge_into" {
            continue;
        }
        let key = id(&choice.issue_id)?;
        let issue = issues
            .iter()
            .find(|i| i.0 == key && i.7 == tid && i.1 == choice.expected_issue_revision)
            .ok_or_else(changed)?;
        if choice.resolution == "create_independent" {
            if issue.2 != "source_identity_ambiguous" {
                return Err(invalid());
            }
            selection.resolved.push((key, issue.1));
            continue;
        }
        if issue.2 != "source_update_pending" {
            return Err(invalid());
        }
        selection.resolved.push((key, issue.1));
        if choice.resolution == "keep_existing" {
            continue;
        }
        let (fields, payload, present) = pending_source(issue.4.as_deref(), issue.5.as_deref());
        let patch = source_patch(&fields, present, payload.as_ref(), None).ok_or_else(invalid)?;
        if present == Some(true) {
            if change.merge().is_some() {
                return Err(invalid());
            }
            if let Some(prior) = &replacement {
                if prior.as_ref().map(encode).transpose()?
                    != payload.as_ref().map(encode).transpose()?
                {
                    return Err(FtError::new(422, "source_resolution_conflict"));
                }
            } else {
                replacement = Some(payload);
            }
        }
        if let Some(category) = patch.get("category_id").and_then(Value::as_str) {
            if categories.insert(category.to_owned())
                && rows!(
                    tx,
                    w,
                    (String,),
                    "SELECT id FROM cash_categories WHERE workspace_id=$1 AND id=$2",
                    category
                )
                .is_empty()
            {
                return Err(invalid());
            }
        }
        for (field, value) in patch {
            if incoming
                .get(&field)
                .is_some_and(|previous| previous != &value)
            {
                if !change.patch.contains_key(&field) {
                    return Err(FtError::new(422, "source_resolution_conflict"));
                }
                conflicts.insert(field.clone());
            }
            incoming.insert(field, value);
        }
    }
    if let Some(payload) = replacement {
        let edit = SourceEdit::load(tx, w, tid, Reason::Replace(payload)).await?;
        // 正式收支手填备注仅影响收支。草稿手填备注也写入流水。
        let draft_override = !posted_issue && change.patch.contains_key("note");
        if let (false, Reason::Replace(payload)) = (draft_override, &edit.reason) {
            derive_note(incoming, &edit.kind, payload.as_ref(), note_protected)?;
        }
        selection.source_edit = Some(edit);
    }
    // 多份账单值冲突时，用户填写的公共值不能作为来源值。
    for field in conflicts {
        incoming.remove(&field);
    }
    Ok(selection)
}

impl Common {
    fn field(&self, key: &str) -> FtResult<Value> {
        Ok(match key {
            "note" => json!(self.note),
            "counterparty" => json!(self.party),
            "counterparty_account" => json!(self.account),
            "counterparty_account_attrs" => decoded(&self.attrs)?,
            "category_id" => json!(self.category),
            _ => return Err(invalid_field()),
        })
    }
    pub(in crate::cash_page::draft) fn adopt(&self, patch: &Patch, flags: &Flags) -> Patch {
        let mut automatic = patch.clone();
        automatic.retain(|field, _| !flags.contains(field));
        // 账号和属性是一个值。只保留其中一项会组成无效账号时，两项都保留。
        if self.clone().update(&automatic).is_err() && ACCOUNT.iter().any(|k| flags.contains(*k)) {
            for key in ACCOUNT {
                automatic.remove(key);
            }
        }
        automatic
    }

    pub(in crate::cash_page::draft) fn differences(
        &self,
        transaction_id: &str,
        explicit: &Patch,
        patch: &Patch,
        effective: &Common,
    ) -> FtResult<Vec<Value>> {
        let mut values = patch.clone();
        values.extend(
            explicit
                .iter()
                .filter(|(key, _)| !manual::financial(key))
                .map(|(key, v)| (key.clone(), v.clone())),
        );
        let mut diffs = vec![];
        for (field, incoming) in values {
            let current = self.field(&field)?;
            let value = effective.field(&field)?;
            if value != current || value != incoming {
                let resolution = if incoming == value {
                    "apply"
                } else {
                    "protected"
                };
                diffs.push(
                    json!({"transaction_id":transaction_id,"field":field,"incoming":incoming,
                    "current":current,"effective":value,"resolution":resolution}),
                );
            }
        }
        Ok(diffs)
    }
}
pub(in crate::cash_page::draft) const ACCOUNT: [&str; 2] =
    ["counterparty_account", "counterparty_account_attrs"];
