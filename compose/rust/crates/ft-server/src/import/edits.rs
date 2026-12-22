use super::{pages::refs, Entry, PlannedRow};
use crate::{cash::Standalone, workspace_access::WorkspaceTx};
use ft_contracts::cash_ledger::OnlineEntryChoice;
use ft_core::{json::canonical_digest, FtError, FtResult};
use serde_json::json;
use std::collections::{BTreeMap, BTreeSet};

pub(super) const FIELDS: [&str; 5] = [
    "category_id",
    "note",
    "counterparty",
    "counterparty_account",
    "counterparty_account_attrs",
];

fn invalid() -> FtError {
    FtError::bad_request("plan_input_invalid")
}
fn changed() -> FtError {
    FtError::conflict("plan_changed")
}

#[derive(Clone, serde::Serialize, serde::Deserialize)]
pub(super) struct Edit {
    pub fields: Standalone,
    pub manual: Vec<String>,
}

pub(super) fn reference(session: &str, row: &str, planned: &PlannedRow) -> String {
    canonical_digest(&json!(["entry", session, row, planned.identity]))
}

fn targets<'a>(entry: &'a Entry, session: &'a str) -> impl Iterator<Item = (String, usize)> + 'a {
    entry
        .plan
        .rows
        .iter()
        .filter(|p| p.update.is_none())
        .map(move |p| {
            let (row, _) = refs(entry, session, p.index);
            (reference(session, &row, p), p.index)
        })
}

fn imported_fields(raw: &ft_import::ParsedRow) -> Standalone {
    Standalone {
        counterparty_account: raw.counterparty_account.clone(),
        counterparty_account_attrs: raw.counterparty_account_attrs.clone(),
        ..Standalone::new(&raw.note, &raw.counterparty)
    }
}

pub(super) fn choices(
    previous: &Entry,
    current: &Entry,
    session: &str,
    choices: Option<Vec<OnlineEntryChoice>>,
) -> FtResult<BTreeMap<usize, Edit>> {
    let Some(choices) = choices else {
        let Some(old) = &previous.online else {
            return Ok(BTreeMap::new());
        };
        if old.edits.is_empty() {
            return Ok(BTreeMap::new());
        }
        let required: BTreeSet<_> = targets(previous, session)
            .filter(|(_, i)| old.edits.contains_key(i))
            .collect();
        if targets(current, session)
            .filter(|pair| required.contains(pair))
            .count()
            != old.edits.len()
        {
            return Err(changed());
        }
        return Ok(old.edits.clone());
    };
    if choices.is_empty() {
        return Ok(BTreeMap::new());
    }
    if previous.online.is_none() {
        return Err(changed());
    }
    let authorized: BTreeSet<_> = targets(previous, session).collect();
    let available: BTreeMap<_, _> = targets(current, session)
        .filter(|pair| authorized.contains(pair))
        .collect();
    let mut edits = BTreeMap::new();
    for choice in choices {
        let index = *available.get(&choice.edit_ref).ok_or_else(changed)?;
        if edits.contains_key(&index) || choice.patch.is_empty() {
            return Err(invalid());
        }
        let (_, raw) = current.row(&current.data.scan.lines[index]);
        let mut fields = imported_fields(raw);
        let manual: Vec<String> = choice.patch.keys().cloned().collect();
        for (field, value) in choice.patch {
            macro_rules! read {
                () => {
                    serde_json::from_str(value.get()).map_err(|_| invalid())?
                };
            }
            match field.as_str() {
                "note" => fields.note = read!(),
                "counterparty" => fields.counterparty = read!(),
                "category_id" => fields.category_id = read!(),
                "counterparty_account" => fields.counterparty_account = read!(),
                "counterparty_account_attrs" => fields.counterparty_account_attrs = read!(),
                _ => return Err(invalid()),
            }
        }
        let invalid_text = |text: &str, limit| text.contains('\0') || text.chars().count() > limit;
        if manual.iter().any(|field| match field.as_str() {
            "category_id" => fields
                .category_id
                .as_ref()
                .is_some_and(|id| id.is_empty() || id.contains('\0')),
            "note" => invalid_text(&fields.note, 4096),
            "counterparty" => invalid_text(&fields.counterparty, 512),
            "counterparty_account" => invalid_text(&fields.counterparty_account, 512),
            "counterparty_account_attrs" => fields
                .counterparty_account_attrs
                .iter()
                .any(|s| s.contains('\0')),
            _ => true,
        }) {
            return Err(invalid());
        }
        edits.insert(index, Edit { fields, manual });
    }
    Ok(edits)
}

pub(super) fn restored(entry: &Entry, session: &str) -> FtResult<Vec<OnlineEntryChoice>> {
    let Some(index) = &entry.online else {
        return Ok(Vec::new());
    };
    let mut choices = Vec::with_capacity(index.edits.len());
    for (&i, edit) in &index.edits {
        let position = entry
            .plan
            .rows
            .binary_search_by_key(&i, |p| p.index)
            .map_err(|_| changed())?;
        let planned = &entry.plan.rows[position];
        let (row, _) = refs(entry, session, i);
        let fields = json!(&edit.fields);
        let mut patch = BTreeMap::new();
        for key in &edit.manual {
            let value = fields.get(key).ok_or_else(changed)?;
            patch.insert(
                key.clone(),
                serde_json::value::to_raw_value(value).map_err(|_| changed())?,
            );
        }
        choices.push(OnlineEntryChoice {
            edit_ref: reference(session, &row, planned),
            patch,
        });
    }
    Ok(choices)
}

pub(super) async fn categories(
    tx: &mut WorkspaceTx,
    workspace: &str,
    entry: &Entry,
    confirm: bool,
) -> FtResult<()> {
    let Some(index) = &entry.online else {
        return Ok(());
    };
    let categories: BTreeSet<_> = index
        .edits
        .values()
        .filter_map(|edit| edit.fields.category_id.as_deref())
        .collect();
    for category in categories {
        crate::cash::check_category(tx, workspace, category)
            .await
            .map_err(|e| {
                if e.code != "invalid_category" {
                    e
                } else if confirm {
                    changed()
                } else {
                    invalid()
                }
            })?;
    }
    Ok(())
}

impl Entry {
    pub(super) fn standalone(
        &self,
        index: usize,
        row: &ft_import::ParsedRow,
    ) -> (std::borrow::Cow<'_, Standalone>, &[String]) {
        match self.edit(index) {
            Some(edit) => (std::borrow::Cow::Borrowed(&edit.fields), &edit.manual),
            None => (std::borrow::Cow::Owned(imported_fields(row)), &[]),
        }
    }

    pub(super) fn edit(&self, index: usize) -> Option<&Edit> {
        self.online.as_ref()?.edits.get(&index)
    }
}
