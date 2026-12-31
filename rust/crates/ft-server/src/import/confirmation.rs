use super::{confirm_plan, files::request_body, pages::refs, storage, Entry, Outcome};
use crate::{
    workspace_access::{ReadWorkspace, WorkspaceAccess, WorkspaceTx},
    ApiResult, AppState,
};
use axum::{
    extract::{Request, State},
    Json,
};
use ft_contracts::cash_ledger::{
    CashCreationOutcome, ConfirmOnlineImport as Command, OnlineImportReceipt as Receipt,
    OnlineImportResolution as Resolution, OnlineReceiptRequest,
};
use ft_core::{json::canonical_digest, FtError, FtResult, LedgerTime};
use serde_json::json;

pub(super) fn digest(command: &Command) -> String {
    canonical_digest(&json!(["confirm_online_import", command]))
}

fn invalid() -> FtError {
    FtError::internal("storage_decode_failed")
}

async fn input(request: Request) -> Result<(String, Command), crate::ApiError> {
    let key = crate::account_key(request.headers())?;
    let command: Command = request_body(request).await?;
    if command.session_id.is_empty()
        || command.plan_id.is_empty()
        || command.expected_session_revision < 1
    {
        return Err(FtError::bad_request("import_confirm_invalid").into());
    }
    Ok((key, command))
}

pub(crate) async fn confirm_online_import(
    State(state): State<AppState>,
    access: WorkspaceAccess,
    request: Request,
) -> ApiResult<Receipt> {
    let (key, command) = input(request).await?;
    let receipt = super::diagnostic::observe(async {
        let value = confirm_plan(&state, &access, &command.plan_id, &key, Some(&command)).await?;
        serde_json::from_value(value)
            .map_err(|_| super::diagnostic::stage(invalid(), "database_commit"))
    })
    .await?;
    Ok(Json(receipt))
}

fn display_status(written: bool, duplicates: i32, conflicts: i32) -> &'static str {
    match (conflicts > 0, written, duplicates > 0) {
        (true, false, false) => "failed",
        (true, _, _) => "partial",
        (false, false, _) => "no_changes",
        (false, true, _) => "completed",
    }
}

fn outcome(inserted: i64) -> CashCreationOutcome {
    CashCreationOutcome {
        has_business_writes: inserted > 0,
        has_new_failures: false,
        reason_codes: Vec::new(),
    }
}

pub(super) fn receipt(
    command: &Command,
    entry: &Entry,
    id: &str,
    now: LedgerTime,
    seq: i64,
    inserted: i64,
    drafts: i64,
) -> Receipt {
    let (duplicate_count, skipped_count) = entry.plan.excluded_counts();
    let (updated_count, deferred_count) = entry.plan.update_counts();
    let written = inserted + i64::from(updated_count) + i64::from(deferred_count);
    Receipt {
        receipt_id: id.into(),
        session_id: command.session_id.clone(),
        session_revision: command.expected_session_revision,
        plan_id: command.plan_id.clone(),
        created_at: now.wire_text(),
        operation_kind: "import_confirm".into(),
        committed: true,
        updated_count,
        deferred_count,
        status: display_status(written > 0, duplicate_count, skipped_count).into(),
        commit_outcome: outcome(written),
        posted_count: (inserted - drafts) as i32,
        draft_count: drafts as i32,
        duplicate_count,
        skipped_count,
        ledger_seq: seq.to_string(),
    }
}

/// 收据保留本次提交的关联状态，后续接受或拒绝建议不会改写原结果。
pub(super) async fn save_relations(
    tx: &mut WorkspaceTx,
    workspace: &str,
    receipt: &str,
    relations: &[i64],
) -> FtResult<()> {
    if relations.is_empty() {
        return Ok(());
    }
    let ids = json!(relations).to_string();
    macro_rules! save {
        ($filter:literal) => {
            tx.execute(
                concat!(
                    "INSERT INTO cash_mutation_results
                    (workspace_id, receipt_id, result_kind, item_ref, outcome, relation_id)
                    SELECT workspace_id, $2, 'relation', CAST(id AS TEXT), state,
                           CAST(id AS TEXT)
                    FROM transaction_relations WHERE workspace_id=$1 AND id IN (",
                    $filter,
                    ") ORDER BY id"
                ),
                &[workspace, receipt, &ids],
            )
            .await?
        };
    }
    let count = match tx {
        WorkspaceTx::Sqlite(_) => save!("SELECT value FROM json_each($3)"),
        WorkspaceTx::Postgres(_) => {
            save!("SELECT value::bigint FROM json_array_elements_text($3::text::json)")
        }
    };
    if count != relations.len() as u64 {
        return Err(invalid());
    }
    Ok(())
}

pub(super) async fn save_rows(
    tx: &mut WorkspaceTx,
    workspace: &str,
    session: &str,
    id: &str,
    entry: &Entry,
    saved: &[(usize, i64)],
) -> FtResult<()> {
    for (planned, (index, transaction)) in entry.plan.rows.iter().zip(saved) {
        if planned.index != *index {
            return Err(invalid());
        }
        if planned.update.is_some() {
            continue;
        }
        for code in super::pages::issues(entry, planned) {
            let field = match code.as_str() {
                "incomplete_record" => Some("record_type"),
                "account_missing" => Some("account_id"),
                "allocation_amount_missing" | "allocation_amount_mismatch" => Some("components"),
                _ => None,
            };
            const SQL: &str = "INSERT INTO cash_transaction_issues
                (workspace_id,transaction_id,issue_key,code,field_path,origin,created_at,updated_at)
                VALUES ($1,$2,$3,$4,$5,'{}',CURRENT_TIMESTAMP,CURRENT_TIMESTAMP)";
            macro_rules! insert {
                ($db:expr) => {{
                    sqlx::query(SQL)
                        .bind(workspace)
                        .bind(*transaction)
                        .bind(format!("import:{code}"))
                        .bind(code)
                        .bind(field)
                        .execute(&mut **$db)
                        .await
                        .map_err(|e| super::diagnostic::row(storage(e), entry, session, *index))?;
                }};
            }
            match tx {
                WorkspaceTx::Sqlite(db) => insert!(db),
                WorkspaceTx::Postgres(db) => insert!(db),
            }
        }
    }
    super::bank::persist(tx, workspace, entry, saved).await?;
    let mut saved = saved.iter().peekable();
    for (index, outcome) in entry.plan.outcomes.iter().enumerate() {
        let target = saved
            .next_if(|(i, _)| *i == index)
            .map(|(_, id)| id.to_string());
        let (action, code) = outcome.describe();
        if target.is_some() != matches!(action, "posted" | "draft" | "updated" | "deferred") {
            return Err(invalid());
        }
        let (reference, _) = refs(entry, session, index);
        const SQL:&str="INSERT INTO cash_mutation_results (workspace_id,receipt_id,result_kind,item_ref,outcome,code,transaction_id)
            VALUES ($1,$2,'row',$3,$4,$5,$6)";
        macro_rules! insert {
            ($db:expr) => {{
                sqlx::query(SQL)
                    .bind(workspace)
                    .bind(id)
                    .bind(reference)
                    .bind(action)
                    .bind(code)
                    .bind(target)
                    .execute(&mut **$db)
                    .await
                    .map_err(|e| super::diagnostic::row(storage(e), entry, session, index))?;
            }};
        }
        match tx {
            WorkspaceTx::Sqlite(db) => insert!(db),
            WorkspaceTx::Postgres(db) => insert!(db),
        }
    }
    if saved.next().is_some() {
        return Err(invalid());
    }
    Ok(())
}

pub(crate) async fn online_import_receipt(
    State(state): State<AppState>,
    ReadWorkspace(access): ReadWorkspace,
    request: Request,
) -> ApiResult<Receipt> {
    let input: OnlineReceiptRequest = request_body(request).await?;
    let invalid_selector = || FtError::bad_request("import_receipt_invalid");
    let (receipt_id, key) = match (
        input.receipt_id.as_deref(),
        input.idempotency_key.as_deref(),
    ) {
        (Some(id), None)
            if !id.trim().is_empty() && !id.contains('\0') && id.chars().count() <= 255 =>
        {
            (Some(id), None)
        }
        (None, Some(key)) => (
            None,
            Some(crate::normalized_idempotency_key(key).ok_or_else(invalid_selector)?),
        ),
        _ => return Err(invalid_selector().into()),
    };
    let (mut tx, _) = access.begin_read(&state).await?;
    const QUERY:&str = "SELECT r.id,b.session_id,b.id,b.session_revision
        FROM cash_mutation_receipts r JOIN cash_import_batches b
        ON b.id=r.plan_id AND b.workspace_id=r.workspace_id AND b.user_id=r.user_id
        WHERE r.workspace_id=$1 AND r.user_id=$2 AND (r.id=$3 OR r.idempotency_key=$4)
        AND r.operation_kind='import_confirm' AND r.context_kind='import_batch' AND b.status='committed'";
    macro_rules! lookup {
        ($db:expr) => {
            sqlx::query_as::<_, (String, String, String, i64)>(QUERY)
                .bind(&access.workspace)
                .bind(&access.user_id)
                .bind(receipt_id)
                .bind(key)
                .fetch_optional(&mut **$db)
                .await
                .map_err(storage)?
        };
    }
    let (id, session_id, plan_id, expected_session_revision) = match &mut tx {
        WorkspaceTx::Sqlite(db) => lookup!(db),
        WorkspaceTx::Postgres(db) => lookup!(db),
    }
    .ok_or_else(|| FtError::not_found("receipt_not_found"))?;
    let command = Command {
        session_id,
        plan_id,
        expected_session_revision,
    };
    let receipt = resolve(&state, &mut tx, &access, &command)
        .await?
        .receipt
        .filter(|r| {
            r.receipt_id == id
                && r.plan_id == command.plan_id
                && r.operation_kind == "import_confirm"
        })
        .ok_or_else(invalid)?;
    tx.commit().await?;
    access.recheck_read(&state).await?;
    Ok(Json(receipt))
}

pub(crate) async fn resolve_online_import(
    State(state): State<AppState>,
    access: WorkspaceAccess,
    request: Request,
) -> ApiResult<Resolution> {
    let (key, command) = input(request).await?;
    let mut tx = access.begin_write(&state).await?;
    let replay = crate::cash::replay(
        &mut tx,
        &access.workspace,
        &access.user_id,
        &key,
        crate::cash::Replay::OnlineImport(digest(&command)),
    )
    .await?;
    let result = if let Some(value) = replay {
        committed(serde_json::from_value(value).map_err(|_| invalid())?)
    } else {
        resolve(&state, &mut tx, &access, &command).await?
    };
    tx.commit().await?;
    Ok(Json(result))
}

fn committed(receipt: Receipt) -> Resolution {
    Resolution {
        status: "committed".into(),
        receipt: Some(receipt),
    }
}

async fn resolve(
    state: &AppState,
    tx: &mut WorkspaceTx,
    access: &WorkspaceAccess,
    command: &Command,
) -> FtResult<Resolution> {
    const SQL: &str =
        "SELECT b.id,b.session_revision,b.status,b.staged_key,CAST(b.expires_at AS TEXT),
       b.preview_ledger_seq,w.ledger_seq,r.id,CAST(r.result_summary AS TEXT),r.context_digest,CAST(r.created_at AS TEXT),CAST(b.row_count AS BIGINT)
       FROM cash_import_batches b JOIN workspaces w ON b.workspace_id=w.id
       LEFT JOIN cash_mutation_receipts r ON r.workspace_id=b.workspace_id AND r.user_id=b.user_id
         AND r.plan_id=b.id AND r.operation_kind='import_confirm' AND r.context_kind='import_batch'
       WHERE b.session_id=$1 AND b.workspace_id=$2 AND b.user_id=$3";
    type Facts = (
        String,
        i64,
        String,
        Option<String>,
        String,
        Option<i64>,
        i64,
        Option<String>,
        Option<String>,
        Option<String>,
        Option<String>,
        i64,
    );
    macro_rules! fetch {
        ($db:expr) => {
            sqlx::query_as::<_, Facts>(SQL)
                .bind(&command.session_id)
                .bind(&access.workspace)
                .bind(&access.user_id)
                .fetch_optional(&mut **$db)
                .await
                .map_err(storage)?
        };
    }
    let (
        plan,
        revision,
        status,
        key,
        expires,
        baseline,
        seq,
        receipt_id,
        summary,
        context,
        created,
        row_count,
    ) = match tx {
        WorkspaceTx::Sqlite(db) => fetch!(db),
        WorkspaceTx::Postgres(db) => fetch!(db),
    }
    .ok_or_else(|| FtError::not_found("import_batch_not_found"))?;
    if status == "committed" {
        if (plan == command.plan_id && revision != command.expected_session_revision)
            || (plan != command.plan_id && revision <= command.expected_session_revision)
        {
            return Err(FtError::conflict("plan_changed"));
        }
        let context = context.ok_or_else(invalid)?;
        if context == ft_core::json::sha256_hex(&plan) {
            let actual = Command {
                session_id: command.session_id.clone(),
                plan_id: plan,
                expected_session_revision: revision,
            };
            let receipt = cli_receipt(
                tx,
                &access.workspace,
                &actual,
                receipt_id.ok_or_else(invalid)?,
                summary.ok_or_else(invalid)?,
                created.ok_or_else(invalid)?,
            )
            .await?;
            validate_count(&receipt, row_count)?;
            return Ok(committed(receipt));
        }
        if context != ft_core::json::sha256_hex(&command.session_id) {
            return Err(invalid());
        }
        let receipt: Receipt =
            serde_json::from_str(&summary.ok_or_else(invalid)?).map_err(|_| invalid())?;
        if receipt_id.as_ref() != Some(&receipt.receipt_id)
            || receipt.session_id != command.session_id
            || receipt.plan_id != plan
            || receipt.session_revision != revision
            || !receipt.committed
        {
            return Err(invalid());
        }
        validate_count(&receipt, row_count)?;
        return Ok(committed(receipt));
    }
    let retryable = status == "reviewed"
        && baseline == Some(seq)
        && plan == command.plan_id
        && revision == command.expected_session_revision
        && LedgerTime::parse_stored_text(&expires)? > LedgerTime::now()
        && match state.staging.get(key.as_deref().ok_or_else(invalid)?).await {
            Ok(entry) => entry.online.is_some(),
            Err(error) if error.status == 410 => false,
            Err(error) => return Err(error),
        };
    Ok(Resolution {
        status: if retryable {
            "retryable"
        } else {
            "not_committed"
        }
        .into(),
        receipt: None,
    })
}

impl super::Plan {
    pub(super) fn pending(&self, row: &super::PlannedRow) -> bool {
        row.assigned.draft
            || matches!(self.outcomes[row.index], Outcome::Later)
            || self.relations.pending(row.index)
    }

    pub(super) fn creation_counts(&self) -> (i32, i32) {
        let (mut posted, mut drafts) = (0, 0);
        for row in self.rows.iter().filter(|row| row.update.is_none()) {
            if row.assigned.draft {
                drafts += 1
            } else {
                posted += 1
            }
        }
        (posted, drafts)
    }

    pub(super) fn update_counts(&self) -> (i32, i32) {
        let mut updated = 0;
        let mut deferred = 0;
        for outcome in &self.outcomes {
            match outcome {
                Outcome::Updated => updated += 1,
                Outcome::Later => deferred += 1,
                _ => {}
            }
        }
        (updated, deferred)
    }

    pub(super) fn excluded_counts(&self) -> (i32, i32) {
        let mut duplicate_count = 0;
        let mut skipped_count = 0;
        for outcome in &self.outcomes {
            match outcome {
                Outcome::Existing | Outcome::Repeated => duplicate_count += 1,
                Outcome::Skipped(_) | Outcome::Conflict | Outcome::ExistingConflict => {
                    skipped_count += 1
                }
                _ => {}
            }
        }
        (duplicate_count, skipped_count)
    }
}

pub(super) async fn lock_accounts(
    tx: &mut WorkspaceTx,
    workspace: &str,
    entry: &Entry,
) -> FtResult<()> {
    let mut ids = entry
        .plan
        .rows
        .iter()
        .flat_map(|row| row.assigned.parts.iter().filter_map(|part| part.account))
        .collect::<std::collections::BTreeSet<_>>();
    if entry.online.is_none() {
        ids.extend(entry.accounts.iter().flatten().copied());
    }
    for id in ids {
        let available = match tx {
            WorkspaceTx::Sqlite(db) => sqlx::query("SELECT id FROM accounts WHERE workspace_id=?1 AND id=?2 AND active AND type IN ('cash','loan','lend')")
              .bind(workspace).bind(id).fetch_optional(&mut **db).await.map_err(storage)?.is_some(),
            WorkspaceTx::Postgres(db) => sqlx::query("SELECT id FROM accounts WHERE workspace_id=$1 AND id=$2 AND active AND type IN ('cash','loan','lend') FOR SHARE")
              .bind(workspace).bind(id).fetch_optional(&mut **db).await.map_err(storage)?.is_some(),
        };
        if !available {
            return Err(FtError::conflict("plan_changed"));
        }
    }
    Ok(())
}

pub(crate) fn batch_receipt(
    id: &str,
    batch: &str,
    mut summary: serde_json::Value,
) -> FtResult<ft_contracts::ImportReceipt> {
    let fields = summary.as_object_mut().ok_or_else(invalid)?;
    let entries = fields.remove("entries").ok_or_else(invalid)?;
    if fields.get("inserted") != Some(&entries)
        || fields.contains_key("receipt_id")
        || uuid::Uuid::parse_str(id).is_err()
    {
        return Err(invalid());
    }
    fields.insert("receipt_id".into(), json!(id));
    ft_contracts::ImportReceipt::decode(&summary, batch).ok_or_else(invalid)
}

async fn cli_receipt(
    tx: &mut WorkspaceTx,
    workspace: &str,
    command: &Command,
    id: String,
    summary: String,
    created: String,
) -> FtResult<Receipt> {
    let saved = batch_receipt(
        &id,
        &command.plan_id,
        serde_json::from_str(&summary).map_err(|_| invalid())?,
    )?;
    const SQL:&str="SELECT outcome,COUNT(*) FROM cash_mutation_results WHERE workspace_id=$1 AND receipt_id=$2 AND result_kind='row' GROUP BY outcome";
    macro_rules! counts {
        ($db:expr) => {
            sqlx::query_as::<_, (String, i64)>(SQL)
                .bind(workspace)
                .bind(&id)
                .fetch_all(&mut **$db)
                .await
                .map_err(storage)?
        };
    }
    let rows = match tx {
        WorkspaceTx::Sqlite(db) => counts!(db),
        WorkspaceTx::Postgres(db) => counts!(db),
    };
    let mut result = Receipt {
        receipt_id: id,
        session_id: command.session_id.clone(),
        plan_id: command.plan_id.clone(),
        session_revision: command.expected_session_revision,
        operation_kind: "import_confirm".into(),
        committed: true,
        created_at: LedgerTime::parse_stored_text(&created)?.wire_text(),
        ledger_seq: saved.ledger_seq.to_string(),
        status: String::new(),
        commit_outcome: outcome(i64::from(saved.inserted) + i64::from(saved.updated)),
        updated_count: 0,
        deferred_count: 0,
        posted_count: 0,
        draft_count: 0,
        duplicate_count: 0,
        skipped_count: 0,
    };
    for (outcome, count) in rows {
        let count = i32::try_from(count).map_err(|_| invalid())?;
        match outcome.as_str() {
            "posted" => result.posted_count = count,
            "updated" => result.updated_count = count,
            "draft" => result.draft_count = count,
            "duplicate" | "batch_duplicate" => result.duplicate_count += count,
            "skipped" => result.skipped_count = count,
            _ => return Err(invalid()),
        }
    }
    if saved.inserted != result.posted_count + result.draft_count
        || saved.updated != result.updated_count
        || saved.drafts != result.draft_count
    {
        return Err(invalid());
    }
    result.status = display_status(
        saved.inserted > 0 || saved.updated > 0,
        result.duplicate_count,
        result.skipped_count,
    )
    .into();
    Ok(result)
}

fn validate_count(receipt: &Receipt, expected: i64) -> FtResult<()> {
    let counts = [
        receipt.posted_count,
        receipt.updated_count,
        receipt.deferred_count,
        receipt.draft_count,
        receipt.duplicate_count,
        receipt.skipped_count,
    ];
    if counts.iter().any(|n| *n < 0) || counts.into_iter().map(i64::from).sum::<i64>() != expected {
        return Err(invalid());
    }
    Ok(())
}
