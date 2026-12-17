use super::*;
use crate::cash_page::record::pending_source;

type Patch = Map<String, Value>;

// 缺原文不表示清空。只有待处理内容明确表示 null 才能清空旧原文。
pub(in crate::cash_page) fn source_patch(
    fields: &Object,
    present: Option<bool>,
    payload: Option<&Object>,
) -> Option<Patch> {
    let clear = present?;
    if payload.is_some() || (!clear && fields.is_empty()) || fields.contains_key("components") {
        return None;
    }
    let patch: Patch = fields
        .iter()
        .filter(|(key, _)| !clear || key.as_str() != "source_payload")
        .map(|(key, raw)| Some((key.clone(), serde_json::from_str(raw.get()).ok()?)))
        .collect::<Option<_>>()?;
    if patch.contains_key("counterparty_account")
        != patch.contains_key("counterparty_account_attrs")
    {
        return None;
    }
    Common::default().update(&patch).ok()?;
    Some(patch)
}

#[derive(Default)]
pub(super) struct Selection {
    pub resolved: Vec<(i64, i64)>,
    pub incoming: Patch,
    pub original_digest: Text,
    pub cleared_metadata: Text,
}

impl Selection {
    async fn clear(&mut self, tx: &mut WorkspaceTx, w: &str, tid: i64) -> FtResult<()> {
        let (payload,metadata)=rows!(tx,w,(Text,Text),
            "SELECT CAST(source_payload AS TEXT),CAST(relation_metadata AS TEXT) FROM cash_transactions WHERE workspace_id=$1 AND id=$2 AND deleted_at IS NULL",tid).pop().ok_or_else(changed)?;
        self.original_digest = Some(canonical_digest(&json!([payload, metadata])));
        let saved =
            decoded::<Option<Object>>(metadata.as_deref().unwrap_or("null"))?.unwrap_or_default();
        let mut identity = Patch::new();
        for key in [
            "_source_account_identifier",
            "file_account_key",
            "card_number",
            "source_display_name",
        ] {
            if let Some(raw) = saved.get(key) {
                let value = decoded::<String>(raw.get())?;
                identity.insert(key.into(), Value::String(value));
            }
        }
        if payload.as_deref().is_some_and(|v| v.trim() != "null") || saved.len() != identity.len() {
            self.cleared_metadata = Some(json!(identity).to_string());
        }
        Ok(())
    }
}

pub(super) async fn selected(
    tx: &mut WorkspaceTx,
    w: &str,
    tid: i64,
    issues: &[Issue],
    change: &Change,
) -> FtResult<Selection> {
    let invalid = || FtError::new(422, "issue_resolution_invalid");
    let mut selection = Selection::default();
    let mut clear = false;
    let incoming = &mut selection.incoming;
    let mut categories = BTreeSet::new();
    let mut conflicts = BTreeSet::new();
    for choice in &change.issue_resolutions {
        let key = id(&choice.issue_id)?;
        let issue = issues
            .iter()
            .find(|i| i.0 == key && i.7 == tid && i.1 == choice.expected_issue_revision)
            .ok_or_else(changed)?;
        if issue.2 != "source_update_pending" {
            return Err(invalid());
        }
        selection.resolved.push((key, issue.1));
        if choice.resolution == "keep_existing" {
            continue;
        }
        let mut fields = decoded::<Option<Object>>(issue.4.as_deref().unwrap_or("null"))
            .map_err(|_| invalid())?
            .ok_or_else(invalid)?;
        let (payload, present) =
            pending_source(&mut fields, issue.5.clone()).map_err(|_| invalid())?;
        let patch = source_patch(&fields, present, payload.as_ref()).ok_or_else(invalid)?;
        clear |= present == Some(true);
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
    for field in conflicts {
        incoming.remove(&field);
    }
    if clear {
        // 合并完所选更新后再派生备注，避免覆盖另一项明确提供的值。
        if !change.patch.contains_key("note") {
            incoming.entry("note").or_insert_with(|| json!(""));
        }
        selection.clear(tx, w, tid).await?;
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
    pub(super) fn adopt(&self, patch: &Patch, flags: &Flags) -> Patch {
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

    pub(super) fn differences(
        &self,
        change: &Change,
        patch: &Patch,
        effective: &Common,
    ) -> FtResult<Vec<Value>> {
        let mut values = patch.clone();
        values.extend(
            change
                .patch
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
                    json!({"transaction_id":change.transaction_id,"field":field,"incoming":incoming,
                    "current":current,"effective":value,"resolution":resolution}),
                );
            }
        }
        Ok(diffs)
    }
}
pub(super) const ACCOUNT: [&str; 2] = ["counterparty_account", "counterparty_account_attrs"];
