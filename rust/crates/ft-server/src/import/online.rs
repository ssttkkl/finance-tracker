use super::{build_plan, context::source_handle, publish_plan, storage, Entry};
use crate::{
    workspace_access::{WorkspaceAccess, WorkspaceTx},
    ApiResult, AppState,
};
use axum::{
    extract::{Request, State},
    Json,
};
use ft_contracts::cash_ledger::{CreateOnlinePlan, OnlinePlanRef, OnlineRowChoice};
use ft_core::{FtError, FtResult};
use std::collections::{BTreeMap, BTreeSet};

pub(super) fn invalid() -> FtError {
    FtError::bad_request("plan_input_invalid")
}

fn select(input: &CreateOnlinePlan, entry: &Entry) -> FtResult<Vec<Option<i64>>> {
    let mut targets = BTreeMap::new();
    for choice in &input.account_selections {
        let id = match (&choice.account_id, choice.expected_account_revision) {
            (None, None) => None,
            (Some(text), Some(rev)) if rev > 0 => Some(
                text.parse::<i64>()
                    .ok()
                    .filter(|id| *id > 0 && id.to_string() == *text)
                    .ok_or_else(invalid)?,
            ),
            _ => return Err(invalid()),
        };
        if targets
            .insert(choice.source_account_ref.clone(), id)
            .is_some()
        {
            return Err(invalid());
        }
    }
    let ids = entry
        .data
        .scan
        .groups
        .iter()
        .map(|group| {
            targets
                .remove(&source_handle(&input.session_id, group))
                .flatten()
        })
        .collect();
    if !targets.is_empty() {
        return Err(invalid());
    }
    Ok(ids)
}

pub(super) async fn check_accounts(
    tx: &mut WorkspaceTx,
    w: &str,
    entry: &Entry,
    preview: bool,
) -> FtResult<BTreeMap<i64, String>> {
    let mut required = BTreeMap::<i64, BTreeSet<&str>>::new();
    // 预览检查用户选择的账户归属，币种和提交依赖只取最终分摊。
    if preview {
        for id in entry.accounts.iter().flatten() {
            required.entry(*id).or_default();
        }
    }
    let mut explicit = BTreeSet::new();
    for row in &entry.plan.rows {
        let currency = entry
            .row(&entry.data.scan.lines[row.index])
            .1
            .currency
            .as_str();
        for id in row.assigned.parts.iter().filter_map(|part| part.account) {
            required.entry(id).or_default().insert(currency);
            if row.manual_parts {
                explicit.insert(id);
            }
        }
    }
    let mut names = BTreeMap::new();
    if required.is_empty() {
        return Ok(names);
    }
    const SQL: &str = "SELECT CAST(id AS BIGINT),CAST(currencies AS TEXT),name FROM accounts
        WHERE workspace_id=$1 AND active AND type IN ('cash','loan','lend')";
    macro_rules! load {
        ($db:expr) => {
            sqlx::query_as::<_, (i64, Option<String>, String)>(SQL)
                .bind(w)
                .fetch_all(&mut **$db)
                .await
                .map_err(storage)?
        };
    }
    let accounts = match tx {
        WorkspaceTx::Sqlite(db) => load!(db),
        WorkspaceTx::Postgres(db) => load!(db),
    };
    let mut missing = BTreeMap::new();
    for (id, raw, name) in accounts {
        if let Some(codes) = required.remove(&id) {
            let available: BTreeSet<String> = serde_json::from_str(raw.as_deref().unwrap_or("[]"))
                .map_err(|_| FtError::internal("storage_decode_failed"))?;
            let absent: Vec<_> = codes
                .into_iter()
                .filter(|code| !available.contains(*code))
                .collect();
            if !absent.is_empty() {
                missing.insert(
                    id,
                    serde_json::json!({"account_id":id,"name":name,"currencies":absent}),
                );
            }
            names.insert(id, name);
        }
    }
    if required.keys().any(|id| explicit.contains(id)) {
        return Err(invalid());
    }
    if !required.is_empty() {
        return Err(FtError::new(422, "import_account_unavailable"));
    }
    if !missing.is_empty() {
        return Err(
            FtError::new(422, "import_account_currency_required").with_details(
                serde_json::json!({"missing_currencies":missing.into_values().collect::<Vec<_>>()}),
            ),
        );
    }
    Ok(names)
}

fn apply_rows(
    entry: &Entry,
    session: &str,
    plan: &mut super::Plan,
    choices: &mut [OnlineRowChoice],
) -> FtResult<()> {
    use super::Outcome;
    if choices.is_empty() {
        return Ok(());
    }
    let mut pending = BTreeMap::new();
    for choice in choices {
        if pending.insert(choice.row_ref.clone(), choice).is_some() {
            return Err(invalid());
        }
    }
    let mut actions = BTreeMap::new();
    for (i, (_, identity)) in entry.identified().enumerate() {
        let row = super::pages::refs(entry, session, i).0;
        let Some(choice) = pending.remove(row.as_str()) else {
            continue;
        };
        match (plan.outcomes[i], choice.action.as_str()) {
            (Outcome::Updated, "apply" | "defer" | "keep_existing") if choice.patch.is_empty() => {}
            (Outcome::Existing, "keep_existing") if choice.patch.is_empty() => (),
            (
                Outcome::Repeated
                | Outcome::Posted
                | Outcome::Ambiguous
                | Outcome::Draft
                | Outcome::MissingType
                | Outcome::Unrecognized
                | Outcome::MissingAccount,
                "defer" | "apply",
            ) => (),
            _ => return Err(invalid()),
        }
        if actions.insert(identity, choice).is_some() {
            return Err(invalid());
        }
    }
    if !pending.is_empty() {
        return Err(invalid());
    }
    for row in &mut plan.rows {
        let Some(choice) = actions.remove(&row.identity) else {
            continue;
        };
        choice.row_ref = super::pages::refs(entry, session, row.index).0;
        if let Some(update) = &row.update {
            plan.outcomes[row.index] = match choice.action.as_str() {
                "apply" if choice.patch.is_empty() => Outcome::Updated,
                "defer" if update.can_defer && choice.patch.is_empty() => Outcome::Later,
                "keep_existing" if choice.patch.is_empty() => Outcome::Existing,
                _ => return Err(invalid()),
            };
            continue;
        }
        if !choice.patch.is_empty() {
            let outcome = super::allocation::apply(entry, session, row, choice)?;
            if matches!(plan.outcomes[row.index], Outcome::Ambiguous) {
                row.assigned.draft = true;
            } else {
                plan.outcomes[row.index] = outcome;
            }
        }
        if choice.action == "defer" && !row.assigned.draft {
            row.assigned.draft = true;
            plan.outcomes[row.index] = Outcome::Deferred;
        }
    }
    plan.rows
        .retain(|r| !matches!(plan.outcomes[r.index], Outcome::Existing));
    Ok(())
}

pub(crate) async fn create_online_plan(
    State(state): State<AppState>,
    access: WorkspaceAccess,
    request: Request,
) -> Result<axum::response::Response, crate::ApiError> {
    if !request.headers().contains_key("x-ft-workspace-id") {
        return Err(FtError::forbidden("workspace_access_denied").into());
    }
    let bytes = axum::body::to_bytes(request.into_body(), 1024 * 1024)
        .await
        .map_err(|_| FtError::new(413, "import_payload_invalid"))?;
    let input: CreateOnlinePlan = super::files::object(&bytes).map_err(|_| invalid())?;
    // 保留原始请求直接反序列化时的重复字段检查，再校验三种选择的元素形状。
    let shape: serde_json::Value = serde_json::from_slice(&bytes).map_err(|_| invalid())?;
    for field in ["account_selections", "entry_choices", "row_choices"] {
        if let Some(items) = shape[field].as_array() {
            if items.iter().any(|item| !item.is_object()) {
                return Err(invalid().into());
            }
        }
    }
    super::jobs::schedule(state, access, move |state, access| async move {
        let Json(plan) = super::diagnostic::preparing(
            "row_planning",
            create_online_plan_request(state, access, input),
        )
        .await?;
        Ok(super::jobs::Preview::Plan(plan))
    })
    .await
}

async fn create_online_plan_request(
    state: AppState,
    access: WorkspaceAccess,
    input: CreateOnlinePlan,
) -> ApiResult<OnlinePlanRef> {
    let super::context::Snapshot {
        tx,
        seq,
        id: batch,
        revision,
        expires,
        status,
        key,
        entry,
        ..
    } = super::context::snapshot(&state, &access, &input.session_id).await?;
    if revision != input.expected_session_revision
        || !matches!(status.as_str(), "uploaded" | "reviewed")
        || input.previous_plan_id.as_ref() != (status == "reviewed").then_some(&batch)
    {
        return Err(FtError::conflict("plan_changed").into());
    }
    let key = key.ok_or_else(|| FtError::new(410, "import_batch_expired"))?;
    let mut entry = entry.ok_or_else(|| FtError::conflict("plan_changed"))?;
    if !super::context::can_preview(&entry) {
        return Err(invalid().into());
    }
    let previous = entry.clone();
    entry.accounts = select(&input, &entry)?;
    tx.commit().await?;
    let mut plan = build_plan(&state, &access.workspace, &entry).await?;
    let session = input.session_id.clone();
    let (mut entry, choices, edits) = crate::diagnostics::blocking(move || {
        let mut choices = input.row_choices.unwrap_or_else(|| {
            previous
                .online
                .as_ref()
                .map(|index| index.choices.clone())
                .unwrap_or_default()
        });
        apply_rows(&entry, &session, &mut plan, &mut choices)?;
        entry.plan = std::sync::Arc::new(plan);
        let edits = super::edits::choices(&previous, &entry, &session, input.entry_choices)?;
        Ok::<_, FtError>((entry, choices, edits))
    })
    .await
    .map_err(|_| FtError::internal("import_plan_failed"))??;
    super::pairing::prepare(&state, &access, seq, &mut entry, &edits, None).await?;
    let entry = crate::diagnostics::blocking(move || {
        let index = super::pages::Index::new(&entry, choices, edits)?;
        entry.online = Some(std::sync::Arc::new(index));
        Ok::<_, FtError>(entry)
    })
    .await
    .map_err(|_| FtError::internal("import_plan_failed"))??;
    let (posted_count, draft_count) = entry.plan.creation_counts();
    let result = OnlinePlanRef {
        session_id: input.session_id,
        session_revision: revision + 1,
        expires_at: expires.wire_text(),
        plan_id: uuid::Uuid::new_v4().to_string(),
        posted_count,
        draft_count,
        processing_count: entry.plan.outcomes.len() as i32,
    };
    publish_plan(&state, &access, &batch, &key, seq, &result.plan_id, entry).await?;
    Ok(Json(result))
}
