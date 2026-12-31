use super::{storage, Group, WorkspaceTx};
use crate::{workspace_access::ReadWorkspace, ApiResult, AppState};
use axum::{extract::State, Json};
use ft_contracts::cash_ledger::{
    ImportContextRequest, OnlineImportContext, OnlineImportFile, OnlineImportSource,
};
use ft_core::{FtError, FtResult, LedgerTime};
use std::collections::BTreeSet;

pub(super) struct Suggestion {
    pub id: i64,
    revision: i64,
    basis: &'static str,
}

pub(super) async fn suggestion(
    tx: &mut WorkspaceTx,
    w: &str,
    group: &Group,
) -> FtResult<Option<Suggestion>> {
    if !group.reusable {
        return Ok(None);
    }
    const SQL:&str="SELECT CAST(a.id AS BIGINT), CAST(a.revision AS BIGINT), 0 AS priority
      FROM statement_account_mappings m JOIN accounts a ON a.workspace_id=m.workspace_id AND a.id=m.account_id
      WHERE m.workspace_id=$1 AND m.source_type=$2 AND m.identity_kind='funding_group_v1' AND m.source_account_key=$3
        AND a.active AND a.type IN ('cash','loan','lend')
      UNION ALL
      SELECT DISTINCT CAST(a.id AS BIGINT), CAST(a.revision AS BIGINT), 1 AS priority
      FROM account_aliases x JOIN accounts a ON a.workspace_id=x.workspace_id AND a.id=x.account_id
      WHERE x.workspace_id=$1 AND a.active AND a.type IN ('cash','loan','lend')
        AND ((x.alias_type='account_identifier' AND x.alias_value=$4) OR (x.alias_type='card_tail' AND x.alias_value=$5))
      ORDER BY priority LIMIT 2";
    let number = group.identifier.as_deref();
    let tail = number.and_then(|n| n.get(n.len().saturating_sub(4)..));
    macro_rules! fetch {
        ($db:expr) => {
            sqlx::query_as::<_, (i64, i64, i32)>(SQL)
                .bind(w)
                .bind(group.source.as_str())
                .bind(&group.key)
                .bind(number)
                .bind(tail)
                .fetch_all(&mut **$db)
                .await
                .map_err(storage)?
        };
    }
    let candidates = match tx {
        WorkspaceTx::Sqlite(db) => fetch!(db),
        WorkspaceTx::Postgres(db) => fetch!(db),
    };
    Ok(match candidates.as_slice() {
        [(id, revision, 0), ..] => Some(Suggestion {
            id: *id,
            revision: *revision,
            basis: "confirmed_mapping",
        }),
        [(id, revision, 1)] => Some(Suggestion {
            id: *id,
            revision: *revision,
            basis: "account_alias",
        }),
        _ => None,
    })
}

pub(crate) async fn import_context(
    State(state): State<AppState>,
    ReadWorkspace(access): ReadWorkspace,
    request: axum::extract::Request,
) -> ApiResult<OnlineImportContext> {
    let ImportContextRequest { session_id } = super::files::request_body(request).await?;
    let Snapshot {
        mut tx,
        id,
        revision: session_revision,
        expires,
        status,
        entry,
        ..
    } = snapshot(&state, &access, &session_id).await?;
    let view = render(
        &mut tx,
        &access.workspace,
        session_id,
        session_revision,
        expires,
        (status == "reviewed").then_some(id),
        entry.as_ref(),
    )
    .await?;
    tx.commit().await?;
    access.recheck_read(&state).await?;
    Ok(Json(view))
}

pub(super) struct Snapshot {
    pub writable: bool,
    pub tx: WorkspaceTx,
    pub seq: i64,
    pub id: String,
    pub revision: i64,
    pub expires: LedgerTime,
    pub status: String,
    pub key: Option<String>,
    pub entry: Option<super::Entry>,
}

pub(super) async fn snapshot(
    state: &AppState,
    access: &crate::workspace_access::WorkspaceAccess,
    session_id: &str,
) -> FtResult<Snapshot> {
    // 并发上传或预览会在提交后移除原暂存内容。未命中时用新事务区分换版和过期。
    let mut missing_revision = None;
    loop {
        let (mut tx, seq, writable) = access.begin_read_with_role(state).await?;
        const SQL: &str = "SELECT id,session_revision,CAST(expires_at AS TEXT),status,staged_key
        FROM cash_import_batches WHERE session_id=$1 AND workspace_id=$2 AND user_id=$3";
        type Row = (String, i64, String, String, Option<String>);
        macro_rules! fetch {
            ($db:expr) => {
                sqlx::query_as::<_, Row>(SQL)
                    .bind(&session_id)
                    .bind(&access.workspace)
                    .bind(&access.user_id)
                    .fetch_optional(&mut **$db)
                    .await
                    .map_err(storage)?
            };
        }
        let (id, session_revision, expires, status, key) = match &mut tx {
            WorkspaceTx::Sqlite(db) => fetch!(db),
            WorkspaceTx::Postgres(db) => fetch!(db),
        }
        .ok_or_else(|| FtError::not_found("import_batch_not_found"))?;
        let expires = LedgerTime::parse_stored_text(&expires)?;
        if status == "expired" || expires.micros() <= LedgerTime::now().micros() {
            return Err(FtError::new(410, "import_batch_expired"));
        }
        if status == "committed" {
            return Err(FtError::conflict("import_batch_already_committed"));
        }
        let entry = if status == "created" {
            None
        } else {
            let key = key
                .as_deref()
                .ok_or_else(|| FtError::new(410, "import_batch_expired"))?;
            match state.staging.get(key).await {
                Ok(value) => Some(value),
                Err(error) if error.status == 410 => {
                    tx.commit().await?;
                    match missing_revision {
                        None => {
                            missing_revision = Some(session_revision);
                            continue;
                        }
                        Some(revision) if revision != session_revision => {
                            return Err(FtError::conflict("plan_changed"))
                        }
                        _ => return Err(error),
                    }
                }
                Err(error) => return Err(error),
            }
        };
        return Ok(Snapshot {
            writable,
            tx,
            seq,
            id,
            revision: session_revision,
            expires,
            status,
            key,
            entry,
        });
    }
}

pub(super) fn can_preview(entry: &super::Entry) -> bool {
    let lines = &entry.data.scan.lines;
    entry.data.files.iter().all(|file| file.issue.is_none())
        && !lines.is_empty()
        && lines
            .iter()
            .all(|line| matches!(line.issue, None | Some("funding_unrecognized")))
}

pub(super) fn source_handle(session: &str, group: &Group) -> String {
    ft_core::json::canonical_digest(&serde_json::json!([session, group.key]))
}

pub(super) async fn render(
    tx: &mut WorkspaceTx,
    workspace: &str,
    session_id: String,
    session_revision: i64,
    expires: LedgerTime,
    last_plan_id: Option<String>,
    entry: Option<&super::Entry>,
) -> FtResult<OnlineImportContext> {
    let mut view = OnlineImportContext {
        session_id,
        session_revision,
        expires_at: expires.wire_text(),
        state: "open".into(),
        files: Vec::new(),
        source_accounts: Vec::new(),
        can_preview: false,
        last_plan_id,
        row_choices: Vec::new(),
        entry_choices: Vec::new(),
    };
    if let Some(entry) = entry {
        if let (Some(_), Some(index)) = (&view.last_plan_id, &entry.online) {
            view.row_choices = index.choices.clone();
            view.entry_choices = super::edits::restored(entry, &view.session_id)?;
        }
        let data = &entry.data;
        let mut revisions = std::collections::BTreeMap::new();
        if entry.accounts.iter().any(Option::is_some)
            || data.selections.values().any(Option::is_some)
        {
            const SQL:&str = "SELECT CAST(id AS BIGINT),CAST(revision AS BIGINT) FROM accounts WHERE workspace_id=$1";
            macro_rules! load {
                ($db:expr) => {
                    sqlx::query_as::<_, (i64, i64)>(SQL)
                        .bind(workspace)
                        .fetch_all(&mut **$db)
                        .await
                        .map_err(storage)?
                };
            }
            revisions.extend(match tx {
                WorkspaceTx::Sqlite(db) => load!(db),
                WorkspaceTx::Postgres(db) => load!(db),
            });
        }
        for stored in &data.files {
            let file = &stored.document;
            view.files.push(OnlineImportFile {
                file_ref: stored.handle(&view.session_id),
                client_file_ref: stored.reference.clone(),
                selection_order: stored.order.selection_order.map(i64::from),
                source_type: file.source_type.map(|source| source.as_str().to_owned()),
                status: match stored.issue {
                    None => "ready",
                    Some("import_password_required" | "import_password_invalid") => {
                        "password_required"
                    }
                    Some(_) => "failed",
                }
                .to_owned(),
                issue_code: stored.issue.map(str::to_owned),
                recognized_row_count: file.row_count() as i32,
            });
        }
        let mut currencies = vec![BTreeSet::new(); data.scan.groups.len()];
        for line in &data.scan.lines {
            for part in &line.parts {
                if let Some(group) = part.group {
                    currencies[group].insert(entry.row(line).1.currency.as_str());
                }
            }
        }
        for (index, (group, codes)) in data.scan.groups.iter().zip(currencies).enumerate() {
            let choice = suggestion(tx, workspace, group).await?;
            let recorded = entry
                .accounts
                .get(index)
                .or_else(|| data.selections.get(&group.key));
            let selected = recorded
                .copied()
                .flatten()
                .filter(|id| revisions.contains_key(id));
            view.source_accounts.push(OnlineImportSource {
                source_account_ref: source_handle(&view.session_id, group),
                source_type: group.source.as_str().into(),
                display_name: group.name.clone(),
                currencies: codes.into_iter().map(str::to_owned).collect(),
                row_count: group.count as i32,
                suggested_account_id: choice.as_ref().map(|s| s.id.to_string()),
                expected_account_revision: choice.as_ref().map(|s| s.revision),
                basis: choice.map_or("none", |s| s.basis).into(),
                selection_recorded: recorded.is_some(),
                selected_account_id: selected.map(|id| id.to_string()),
                selected_account_revision: selected.map(|id| revisions[&id]),
            });
        }
        view.can_preview = can_preview(entry);
    }
    Ok(view)
}
