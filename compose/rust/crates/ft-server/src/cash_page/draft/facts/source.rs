use super::*;
use crate::cash_page::record::pending_source;

type Patch = Map<String, Value>;

// 一份账单更新须能完整处理。正文、固定字段和不明标记不能被静默丢弃。
pub(in crate::cash_page) fn source_patch(fields: &Object, present: Option<bool>) -> Option<Patch> {
    if present != Some(false) || fields.is_empty() || fields.contains_key("components") {
        return None;
    }
    let patch: Patch = fields
        .iter()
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

pub(super) async fn selected(
    tx: &mut WorkspaceTx,
    w: &str,
    tid: i64,
    issues: &[Issue],
    change: &Change,
) -> FtResult<(Vec<(i64, i64)>, Patch)> {
    let invalid = || FtError::new(422, "issue_resolution_invalid");
    let mut resolved = vec![];
    let mut incoming = Patch::new();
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
        resolved.push((key, issue.1));
        if choice.resolution == "keep_existing" {
            continue;
        }
        let mut fields = decoded::<Option<Object>>(issue.4.as_deref().unwrap_or("null"))
            .map_err(|_| invalid())?
            .ok_or_else(invalid)?;
        let (_, present) = pending_source(&mut fields, issue.5.clone()).map_err(|_| invalid())?;
        let patch = source_patch(&fields, present).ok_or_else(invalid)?;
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
    Ok((resolved, incoming))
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
