use super::*;

type Text = Option<String>;

pub(super) async fn read(
    tx: &mut WorkspaceTx,
    w: &str,
    id: i64,
    data: &Snapshot,
    editable: bool,
    single: bool,
    note_protected: bool,
) -> FtResult<Vec<CashRecordIssue>> {
    let mut issues = Vec::new();
    let records = rows!(tx,w,(i64,i64,String,Text,Text,Text),
        "SELECT CAST(id AS BIGINT),CAST(revision AS BIGINT),code,field_path,CAST(pending_fields AS TEXT),CAST(pending_source_payload AS TEXT)
         FROM cash_transaction_issues WHERE workspace_id=$1 AND transaction_id=$2 ORDER BY id",id);
    for (issue, revision, code, field_path, pending, payload) in records {
        let (pending_fields, pending_source_payload, present) =
            pending_source(pending.as_deref(), payload.as_deref());
        let (message, action) = reason(&code, field_path.as_deref());
        let allowed_resolutions = if editable && code == "source_update_pending" {
            let mut actions = vec![];
            if single
                && super::super::draft::source_patch(
                    &pending_fields,
                    present,
                    pending_source_payload.as_ref(),
                    Some((
                        &data.records.get(&id).ok_or_else(incomplete)?.fact.source,
                        note_protected,
                    )),
                )
                .is_some_and(|patch| {
                    patch
                        .get("category_id")
                        .and_then(|v| v.as_str())
                        .is_none_or(|id| data.categories.contains_key(id))
                })
            {
                actions.push("apply_source".into());
            }
            actions.push("keep_existing".into());
            actions
        } else {
            vec![]
        };
        issues.push(CashRecordIssue {
            issue_id: issue.to_string(),
            revision,
            code,
            message,
            field_path,
            blocking_scope: "row".into(),
            next_action: action.into(),
            after_import_action: None,
            allowed_resolutions,
            pending_fields,
            pending_source_payload,
            pending_source_payload_present: present,
            candidates: vec![],
        });
    }
    if issues
        .iter()
        .any(|issue| issue.code == "source_identity_ambiguous")
    {
        if editable
            && single
            && data.records.get(&id).is_some_and(|row| row.fact.draft)
            && super::super::identity::independent(tx, w, id)
                .await?
                .is_some()
        {
            for issue in issues
                .iter_mut()
                .filter(|i| i.code == "source_identity_ambiguous")
            {
                issue.allowed_resolutions.push("create_independent".into());
            }
        }
        let mut choices: BTreeMap<String, Vec<_>> = BTreeMap::new();
        let candidates = rows!(tx,w,(i64,i64,String,String),
            "SELECT CAST(i.id AS BIGINT),CAST(t.id AS BIGINT),t.counterparty,t.note
             FROM cash_transaction_issues i JOIN cash_issue_candidates c ON c.workspace_id=i.workspace_id AND c.issue_id=i.id
             JOIN cash_transactions t ON t.workspace_id=c.workspace_id AND t.id=c.candidate_transaction_id
             WHERE i.workspace_id=$1 AND i.transaction_id=$2 AND i.code='source_identity_ambiguous'
             AND t.deleted_at IS NULL ORDER BY i.id,t.id",id);
        let can_merge =
            editable && single && data.records.get(&id).is_some_and(|row| row.fact.draft);
        let mut eligible = std::collections::BTreeSet::new();
        for (issue, target, counterparty, note) in candidates {
            if can_merge && super::super::draft::candidate(tx, w, id, target).await? {
                eligible.insert(target.to_string());
            }
            let row = data.records.get(&target).ok_or_else(incomplete)?;
            let mut accounts = vec![];
            for component in &row.components {
                if let Some(account) = data
                    .components
                    .get(component)
                    .and_then(|c| c.account)
                    .and_then(|i| data.accounts.get(&i))
                {
                    if !accounts.contains(&account.name) {
                        accounts.push(account.name.clone())
                    }
                }
            }
            choices
                .entry(issue.to_string())
                .or_default()
                .push(CashIdentityCandidate {
                    transaction_id: target.to_string(),
                    row_revision: row.revision,
                    state: if row.fact.draft { "draft" } else { "posted" }.into(),
                    display: CashPlanDisplay {
                        occurred_at: row
                            .fact
                            .occurred
                            .map(|t| format!("{}+00:00", t.sqlite_text())),
                        amount: row.fact.amount.as_ref().map(ToString::to_string),
                        currency: row.fact.currency.clone(),
                        counterparty: Some(counterparty),
                        note: Some(note),
                        accounts,
                        category_id: None,
                        counterparty_account: None,
                        counterparty_account_attrs: None,
                        record_type: None,
                        record_subtype: None,
                    },
                });
        }
        for issue in &mut issues {
            issue.candidates = choices.remove(&issue.issue_id).unwrap_or_default();
            if issue
                .candidates
                .iter()
                .any(|c| eligible.contains(&c.transaction_id))
            {
                issue
                    .candidates
                    .retain(|c| eligible.contains(&c.transaction_id));
                issue.allowed_resolutions.push("merge_into".into());
            }
        }
    }
    Ok(issues)
}

fn reason(code: &str, field: Option<&str>) -> (String, &'static str) {
    if code == "fixed_field_conflict" {
        let label = match field {
            Some("amount") => Some("金额"),
            Some("currency") => Some("币种"),
            Some("occurred_at") => Some("时间"),
            Some("account_id") => Some("账户"),
            Some("components") => Some("账户分摊"),
            _ => None,
        };
        if let Some(label) = label {
            return (
                format!("已有流水的{label}与账单不同，未更新"),
                "open_record",
            );
        }
    }
    let (message, action) = cash_issue_reason(code);
    (message.to_owned(), action)
}

pub(in crate::cash_page) fn pending_source(
    pending: Option<&str>,
    payload: Option<&str>,
) -> (Fields, Option<Fields>, Option<bool>) {
    // 无效内容仍可由用户保留现有值，但不能当成缺省或明确清空。
    let parse =
        |value: Option<&str>| serde_json::from_str::<Option<Fields>>(value.unwrap_or("null"));
    let (Ok(fields), Ok(original)) = (parse(pending), parse(payload)) else {
        return (Fields::new(), None, None);
    };
    let mut fields = fields.unwrap_or_default();
    let mut valid = true;
    let explicit = fields
        .remove("_source_payload_present")
        .and_then(|v| match v.get() {
            "true" => Some(true),
            "false" => Some(false),
            _ => {
                valid = false;
                None
            }
        });
    if let Some(v) = fields.remove("_source_explanation") {
        valid &= v.get() == "null" || v.get().starts_with('{');
    }
    let allowed = permissions(true, true, true);
    let count = fields.len();
    fields.retain(|key, _| allowed.contains(key));
    let present = explicit.unwrap_or(original.is_some());
    if !valid || fields.len() != count || !present && (original.is_some() || fields.is_empty()) {
        return (fields, original, None);
    }
    if (explicit.is_some() || original.is_some()) && fields.contains_key("source_payload") {
        return (fields, original, None);
    }
    if !present {
        if let Some(raw) = fields.get("source_payload") {
            return match parse(Some(raw.get())) {
                Ok(value) => (fields, value, Some(true)),
                Err(_) => (Fields::new(), None, None),
            };
        }
    }
    (fields, original, Some(present))
}
