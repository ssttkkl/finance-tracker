use super::{build_plan, context::source_handle, publish_plan, storage, Entry};
use crate::{
    workspace_access::{WorkspaceAccess, WorkspaceTx},
    ApiResult, AppState,
};
use axum::{
    extract::{Request, State},
    Json,
};
use ft_contracts::cash_ledger::{CreateOnlinePlan, OnlinePlanRef};
use ft_core::{FtError, FtResult};
use std::collections::{BTreeMap, BTreeSet};

fn invalid() -> FtError {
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
) -> FtResult<BTreeMap<i64, String>> {
    let mut required = BTreeMap::<i64, BTreeSet<&str>>::new();
    for line in &entry.data.scan.lines {
        let currency = entry.row(line).1.currency.as_str();
        for part in &line.parts {
            if let Some(id) = entry.accounts[part.group] {
                required.entry(id).or_default().insert(currency);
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
    for (id, raw, name) in accounts {
        if let Some(codes) = required.remove(&id) {
            names.insert(id, name);
            let available: BTreeSet<String> = serde_json::from_str(raw.as_deref().unwrap_or("[]"))
                .map_err(|_| FtError::internal("storage_decode_failed"))?;
            if codes.iter().any(|code| !available.contains(*code)) {
                return Err(FtError::new(422, "import_account_currency_required"));
            }
        }
    }
    if !required.is_empty() {
        return Err(FtError::new(422, "import_account_unavailable"));
    }
    Ok(names)
}

pub(crate) async fn create_online_plan(
    State(state): State<AppState>,
    access: WorkspaceAccess,
    request: Request,
) -> ApiResult<OnlinePlanRef> {
    if !request.headers().contains_key("x-ft-workspace-id") {
        return Err(FtError::forbidden("workspace_access_denied").into());
    }
    let bytes = axum::body::to_bytes(request.into_body(), 1024 * 1024)
        .await
        .map_err(|_| FtError::new(413, "import_payload_invalid"))?;
    let input: CreateOnlinePlan = serde_json::from_slice(&bytes).map_err(|_| invalid())?;
    let super::context::Snapshot {
        mut tx,
        seq,
        id: batch,
        revision,
        expires,
        status,
        key,
        entry,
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
    entry.accounts = select(&input, &entry)?;
    let names = check_accounts(&mut tx, &access.workspace, &entry).await?;
    tx.commit().await?;
    entry.plan = build_plan(&state, &access.workspace, &entry).await?;
    entry.online = Some(std::sync::Arc::new(super::pages::Index::new(
        &entry, names,
    )?));
    let draft_count = entry.plan.rows.iter().filter(|p| p.assigned.draft).count() as i32;
    let result = OnlinePlanRef {
        session_id: input.session_id,
        session_revision: revision + 1,
        expires_at: expires.wire_text(),
        plan_id: uuid::Uuid::new_v4().to_string(),
        posted_count: entry.plan.rows.len() as i32 - draft_count,
        draft_count,
        processing_count: entry.plan.outcomes.len() as i32,
    };
    publish_plan(&state, &access, &batch, &key, seq, &result.plan_id, entry).await?;
    Ok(Json(result))
}
