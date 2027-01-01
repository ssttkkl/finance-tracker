use super::{context::snapshot, files::request_body, Entry, Outcome};
use crate::{
    plan_page::{invalid, window},
    workspace_access::{ReadWorkspace, WorkspaceAccess},
    ApiResult, AppState,
};
use axum::{
    extract::{Request, State},
    Json,
};
use ft_contracts::cash_ledger::{
    OnlineDetailRequest, OnlineItemsPage, OnlineItemsRequest, OnlinePlanComponent,
    OnlinePlanDetail, OnlinePlanEntry, OnlinePlanRow, OnlinePlanSummary, OnlineProcessingPage,
    OnlineProcessingRequest, OnlineSkippedRow, OnlineSummaryGroup, OnlineSummaryRequest,
};
use ft_core::{
    cash::{Amount, Monthly, Row},
    json::canonical_digest,
    FtError, FtResult, LedgerTime,
};
use serde_json::json;
use std::collections::BTreeMap;

#[derive(serde::Serialize, serde::Deserialize)]
pub(super) struct Index {
    pub(super) choices: Vec<ft_contracts::cash_ledger::OnlineRowChoice>,
    pub(super) edits: BTreeMap<usize, super::edits::Edit>,
    pub(super) names: BTreeMap<i64, String>,
    all: Vec<usize>,
    confirmed: Vec<usize>,
    pending: Vec<usize>,
    skipped: Vec<usize>,
    #[serde(default)]
    groups: Option<ReviewGroups>,
}
#[derive(Default, serde::Serialize, serde::Deserialize)]
struct ReviewGroups {
    draft: Vec<usize>,
    relation: Vec<usize>,
    deferred: Vec<usize>,
    duplicate: Vec<usize>,
    skip: Vec<usize>,
}

impl ReviewGroups {
    fn new(entry: &Entry, pending: &[usize], skipped: &[usize]) -> Self {
        let mut groups = Self::default();
        for &i in pending {
            let row = &entry.plan.rows[i];
            if row.assigned.draft {
                groups.draft.push(i);
            } else if matches!(entry.plan.outcomes[row.index], Outcome::Later) {
                groups.deferred.push(i);
            } else {
                groups.relation.push(i);
            }
        }
        for &i in skipped {
            if matches!(
                entry.plan.outcomes[i],
                Outcome::Existing | Outcome::Repeated
            ) {
                groups.duplicate.push(i);
            } else {
                groups.skip.push(i);
            }
        }
        groups
    }
}

impl Index {
    pub(super) fn new(
        entry: &Entry,
        choices: Vec<ft_contracts::cash_ledger::OnlineRowChoice>,
        edits: BTreeMap<usize, super::edits::Edit>,
    ) -> FtResult<Self> {
        let mut ordered = Vec::with_capacity(entry.plan.rows.len());
        for (i, row) in entry.plan.rows.iter().enumerate() {
            if entry.plan.relations.folded(row.index) {
                continue;
            }
            let time = display_time(entry, row)?;
            ordered.push((time.micros(), row.index, i));
        }
        ordered.sort_unstable_by(|a, b| b.cmp(a));
        let all: Vec<_> = ordered.into_iter().map(|(_, _, i)| i).collect();
        let (pending, confirmed): (Vec<_>, Vec<_>) = all
            .iter()
            .copied()
            .partition(|i| entry.plan.pending(&entry.plan.rows[*i]));
        let skipped: Vec<_> = entry
            .plan
            .outcomes
            .iter()
            .enumerate()
            .filter_map(|(i, outcome)| skip_reason(*outcome).map(|_| i))
            .collect();
        Ok(Self {
            choices,
            edits,
            names: BTreeMap::new(),
            all,
            confirmed,
            groups: Some(ReviewGroups::new(entry, &pending, &skipped)),
            pending,
            skipped,
        })
    }

    pub(super) fn restore_groups(&mut self, entry: &Entry) -> FtResult<()> {
        if self.groups.is_none() {
            if self.pending.iter().any(|&i| {
                entry
                    .plan
                    .rows
                    .get(i)
                    .is_none_or(|row| row.index >= entry.plan.outcomes.len())
            }) || self.skipped.iter().any(|&i| i >= entry.plan.outcomes.len())
            {
                return Err(changed());
            }
            self.groups = Some(ReviewGroups::new(entry, &self.pending, &self.skipped));
        }
        Ok(())
    }

    fn items(&self, filter: &str) -> FtResult<&[usize]> {
        match filter {
            "all" => Ok(&self.all),
            "pending" => Ok(&self.pending),
            "confirmed" => Ok(&self.confirmed),
            _ => Err(invalid()),
        }
    }
}

fn skip_reason(outcome: Outcome) -> Option<(&'static str, &'static str, &'static str)> {
    match outcome {
        Outcome::Repeated => Some(("duplicate_in_batch", "same_batch", "本次导入中已有相同订单")),
        Outcome::Existing => Some(("duplicate", "already_imported", "账本中已有这笔流水")),
        Outcome::Skipped(issue) => {
            use ft_import::RowIssue;
            let message = match issue {
                RowIssue::Structure => "账单行格式有误，已跳过",
                RowIssue::ProviderId => "交易单号缺失或无效，已跳过",
                RowIssue::Time => "交易时间缺失或无效，已跳过",
                RowIssue::Amount => "金额缺失或无效，已跳过",
                RowIssue::PaymentAmount => "付款方式中的金额无效，已跳过",
                RowIssue::PaymentTotal => "付款金额与账单总额不符，已跳过",
                RowIssue::Currency => "账单币种缺失或无法识别，已跳过",
                RowIssue::Direction => "收支方向缺失或无法识别，已跳过",
                RowIssue::DirectionConflict => "收支方向与金额符号矛盾，已跳过",
            };
            Some(("skip", issue.code(), message))
        }
        Outcome::Conflict => Some((
            "skip",
            "batch_identity_conflict",
            "同一订单在本次账单中的信息不一致",
        )),
        Outcome::ExistingConflict => Some((
            "skip",
            "existing_identity_conflict",
            "订单信息与账本中已有的流水不一致",
        )),
        _ => None,
    }
}

fn changed() -> FtError {
    FtError::conflict("plan_changed")
}

pub(super) async fn load(
    state: &AppState,
    access: &WorkspaceAccess,
    session: &str,
    plan: &str,
) -> FtResult<(Entry, bool)> {
    let current = snapshot(state, access, session).await?;
    if current.id != plan || current.status != "reviewed" {
        return Err(changed());
    }
    let entry = current
        .entry
        .filter(|e| e.online.is_some())
        .ok_or_else(changed)?;
    current.tx.commit().await?;
    Ok((entry, current.writable))
}

pub(super) fn refs(entry: &Entry, session: &str, index: usize) -> (String, String) {
    let line = &entry.data.scan.lines[index];
    let file = entry.data.files[line.file].handle(session);
    (canonical_digest(&json!([file, line.row])), file)
}

pub(super) fn display_fields<'a>(
    entry: &'a Entry,
    planned: &'a super::PlannedRow,
) -> Option<&'a crate::cash::Standalone> {
    entry
        .edit(planned.index)
        .map(|edit| &edit.fields)
        .or_else(|| {
            let update = planned.update.as_ref()?;
            Some(
                if matches!(entry.plan.outcomes[planned.index], Outcome::Later) {
                    &update.current
                } else {
                    &update.effective
                },
            )
        })
}

pub(super) fn preview_time(time: LedgerTime) -> String {
    format!("{}+00:00", time.sqlite_text())
}

// 待确认建议可能在银行卡一侧。排序和月度合计仍用账本选定的支付平台时间。
fn display_time(entry: &Entry, planned: &super::PlannedRow) -> FtResult<LedgerTime> {
    if let Some(pair) = entry.plan.relations.accepted(planned.index) {
        if pair.same_batch_payment() {
            return LedgerTime::from_micros(pair.primary.occurred);
        }
    }
    LedgerTime::parse_stored_text(&planned.occurred_at_utc)
}

// 同批支付只累计代表项。对侧已在账本时，补充来源不增加支出。
fn eligible(entry: &Entry, planned: &super::PlannedRow) -> bool {
    !planned.assigned.draft
        && planned.update.is_none()
        && entry
            .plan
            .relations
            .accepted(planned.index)
            .is_none_or(|pair| pair.same_batch_payment())
}

fn row(
    entry: &Entry,
    index: &Index,
    session: &str,
    plan: &str,
    position: usize,
) -> FtResult<OnlinePlanRow> {
    let planned = &entry.plan.rows[position];
    let (row_ref, file_ref) = refs(entry, session, planned.index);
    let line = &entry.data.scan.lines[planned.index];
    let (_, raw) = entry.row(line);
    let assigned = &planned.assigned;
    let mut accounts = Vec::new();
    for part in &assigned.parts {
        if let Some(id) = part.account {
            let name = index.names.get(&id).ok_or_else(changed)?;
            if !accounts.contains(name) {
                accounts.push(name.clone());
            }
        }
    }
    let mut issue_codes = issues(entry, planned);
    if entry.plan.relations.pending(planned.index) {
        issue_codes.push("relation_pending".into());
    }
    let fields = display_fields(entry, planned);
    Ok(OnlinePlanRow {
        preview_item_id: format!("{}.{}", position, canonical_digest(&json!([plan, row_ref]))),
        row_ref,
        file_ref,
        is_update: planned.update.is_some(),
        confirmation_status: if entry.plan.pending(planned) {
            "pending"
        } else {
            "confirmed"
        }
        .into(),
        anticipated_state: assigned.state().into(),
        statistics_eligible: eligible(entry, planned),
        occurred_at: preview_time(display_time(entry, planned)?),
        record_type: raw.record_type.clone(),
        record_subtype: raw.record_subtype.clone(),
        amount: raw.amount.clone(),
        net_amount: entry
            .plan
            .relations
            .accepted(planned.index)
            .filter(|_| planned.update.is_none())
            .map(|pair| {
                pair.projection()?
                    .amount
                    .filter(|amount| match pair.kind.as_str() {
                        "payment_mirror" => amount.negative(),
                        "refund_offset" => amount.is_zero(),
                        _ => false,
                    })
                    .ok_or_else(changed)
            })
            .transpose()?
            .map(|amount| amount.to_string()),
        currency: raw.currency.clone(),
        counterparty: fields
            .map_or(&raw.counterparty, |e| &e.counterparty)
            .clone(),
        note: fields.map_or(&raw.note, |e| &e.note).clone(),
        accounts,
        category_id: fields.and_then(|e| e.category_id.clone()),
        issue_codes,
    })
}

pub(crate) async fn online_plan_items(
    State(state): State<AppState>,
    ReadWorkspace(access): ReadWorkspace,
    request: Request,
) -> ApiResult<OnlineItemsPage> {
    let input: OnlineItemsRequest = request_body(request).await?;
    let (entry, _) = load(&state, &access, &input.session_id, &input.plan_id).await?;
    let index = entry.online.as_ref().ok_or_else(changed)?;
    let group = input.confirmation_status.as_str();
    let indices = match group {
        "draft" | "relation" | "deferred" => {
            let groups = index.groups.as_ref().ok_or_else(changed)?;
            match group {
                "draft" => &groups.draft,
                "relation" => &groups.relation,
                _ => &groups.deferred,
            }
        }
        _ => index.items(group)?,
    };
    let range = window(
        &input.plan_id,
        &input.confirmation_status,
        input.limit,
        input.start_index,
        input.cursor.as_deref(),
        indices.len(),
    )?;
    let items = indices[range.start..range.end]
        .iter()
        .map(|&i| row(&entry, index, &input.session_id, &input.plan_id, i))
        .collect::<FtResult<Vec<_>>>()?;
    access.recheck_read(&state).await?;
    Ok(Json(OnlineItemsPage {
        session_id: input.session_id,
        plan_id: input.plan_id,
        start_index: range.start as i32,
        total_count: indices.len() as i32,
        next_cursor: range.next,
        items,
    }))
}

pub(crate) async fn online_plan_processing(
    State(state): State<AppState>,
    ReadWorkspace(access): ReadWorkspace,
    request: Request,
) -> ApiResult<OnlineProcessingPage> {
    let input: OnlineProcessingRequest = request_body(request).await?;
    let (entry, _) = load(&state, &access, &input.session_id, &input.plan_id).await?;
    let index = entry.online.as_ref().ok_or_else(changed)?;
    let group = input.group.as_deref();
    let indices = match group {
        None => &index.skipped,
        Some("duplicate") => &index.groups.as_ref().ok_or_else(changed)?.duplicate,
        Some("skip") => &index.groups.as_ref().ok_or_else(changed)?.skip,
        _ => return Err(invalid().into()),
    };
    if input.original_row_ref.is_some() && (input.limit != 1 || group.is_none()) {
        return Err(invalid().into());
    }
    let range = window(
        &input.plan_id,
        group.unwrap_or("processing"),
        input.limit,
        input.start_index,
        input.cursor.as_deref(),
        indices.len(),
    )?;
    let mut items = Vec::new();
    for &i in &indices[range.start..range.end] {
        let (row_ref, file_ref) = refs(&entry, &input.session_id, i);
        let (action, code, message) = skip_reason(entry.plan.outcomes[i]).ok_or_else(changed)?;
        let (position_kind, row_number) = entry
            .source_position(&entry.data.scan.lines[i])
            .map(|(kind, number)| (kind.to_owned(), number as i32))
            .unzip();
        let (_, raw) = entry.row(&entry.data.scan.lines[i]);
        let source_payload = match &input.original_row_ref {
            Some(key) if key == &row_ref => {
                Some(serde_json::from_str(raw.original.json()?).map_err(|_| changed())?)
            }
            Some(_) => return Err(invalid().into()),
            None => None,
        };
        let display = group.is_some();
        let occurred_at = LedgerTime::local_wall_clock_to_utc(&raw.occurred_at)
            .and_then(|s| LedgerTime::parse_stored_text(&s).ok())
            .map(preview_time)
            .filter(|_| display);
        items.push(OnlineSkippedRow {
            source_payload,
            occurred_at,
            counterparty: (display && !raw.counterparty.is_empty())
                .then(|| raw.counterparty.clone()),
            currency: (display
                && raw.currency.len() == 3
                && raw.currency.bytes().all(|b| b.is_ascii_uppercase()))
            .then(|| raw.currency.clone()),
            amount: display
                .then(|| Amount::from_fact(&raw.amount).ok())
                .flatten()
                .map(|v| v.to_string()),
            row_ref,
            position_kind,
            row_number,
            file_ref,
            planned_action: action.into(),
            code: code.into(),
            message: message.into(),
        });
    }
    access.recheck_read(&state).await?;
    Ok(Json(OnlineProcessingPage {
        session_id: input.session_id,
        plan_id: input.plan_id,
        start_index: range.start as i32,
        total_count: indices.len() as i32,
        next_cursor: range.next,
        items,
    }))
}

pub(crate) async fn online_plan_summary(
    State(state): State<AppState>,
    ReadWorkspace(access): ReadWorkspace,
    request: Request,
) -> ApiResult<OnlinePlanSummary> {
    let input: OnlineSummaryRequest = request_body(request).await?;
    let (entry, writable) = load(&state, &access, &input.session_id, &input.plan_id).await?;
    let summary = crate::diagnostics::blocking(move || summarize(input, entry, writable))
        .await
        .map_err(|_| FtError::internal("summary_failed"))??;
    access.recheck_editability(&state, writable).await?;
    Ok(Json(summary))
}

fn group(monthly: Monthly) -> OnlineSummaryGroup {
    let sum = monthly.finish();
    OnlineSummaryGroup {
        count: sum.total as i32,
        months: crate::cash_page::monthly_views(sum.summaries),
    }
}

fn summarize(
    input: OnlineSummaryRequest,
    entry: Entry,
    can_commit: bool,
) -> FtResult<OnlinePlanSummary> {
    let mut all = Monthly::for_timezone(&input.timezone)?;
    let mut pending = Monthly::for_timezone(&input.timezone)?;
    let mut confirmed = Monthly::for_timezone(&input.timezone)?;
    let index = entry.online.as_ref().ok_or_else(changed)?;
    for &position in &index.all {
        let planned = &entry.plan.rows[position];
        let (_, raw) = entry.row(&entry.data.scan.lines[planned.index]);
        let needs_attention = entry.plan.pending(planned);
        let eligible = eligible(&entry, planned);
        let amount = eligible
            .then(|| Amount::from_fact(&raw.amount))
            .transpose()?;
        let economic = amount.as_ref().and_then(|value| {
            ft_core::cash::projection::standalone_economic(
                &raw.record_type,
                &raw.record_subtype,
                value,
            )
        });
        let row = Row {
            occurred: Some(display_time(&entry, planned)?),
            economic,
            currency: Some(&raw.currency),
            amount: amount.as_ref(),
            eligible,
            attention: usize::from(needs_attention),
        };
        all.add_preview(&row)?;
        let filtered = if needs_attention {
            &mut pending
        } else {
            &mut confirmed
        };
        filtered.add_preview(&row)?;
    }
    let (duplicate_count, skipped_count) = entry.plan.excluded_counts();
    let (updated_count, deferred_count) = entry.plan.update_counts();
    let (posted_count, draft_count) = entry.plan.creation_counts();
    Ok(OnlinePlanSummary {
        folded_count: (entry.plan.rows.len() - index.all.len()) as i32,
        posted_count,
        draft_count,
        updated_count,
        deferred_count,
        session_id: input.session_id,
        plan_id: input.plan_id,
        timezone: input.timezone,
        all: group(all),
        confirmed: group(confirmed),
        pending: group(pending),
        can_commit,
        duplicate_count,
        skipped_count,
    })
}

pub(crate) async fn online_plan_detail(
    State(state): State<AppState>,
    ReadWorkspace(access): ReadWorkspace,
    request: Request,
) -> ApiResult<OnlinePlanDetail> {
    let input: OnlineDetailRequest = request_body(request).await?;
    let (entry, writable) = load(&state, &access, &input.session_id, &input.plan_id).await?;
    let index = entry.online.as_ref().ok_or_else(changed)?;
    let missing = || FtError::not_found("plan_item_not_found");
    let pos = input
        .preview_item_id
        .split_once('.')
        .and_then(|(n, _)| n.parse::<usize>().ok())
        .filter(|i| {
            entry
                .plan
                .rows
                .get(*i)
                .is_some_and(|row| !entry.plan.relations.folded(row.index))
        })
        .ok_or_else(missing)?;
    let item = row(&entry, index, &input.session_id, &input.plan_id, pos)?;
    if item.preview_item_id != input.preview_item_id {
        return Err(missing().into());
    }
    let planned = &entry.plan.rows[pos];
    let (source, raw) = entry.row(&entry.data.scan.lines[planned.index]);
    let components = planned
        .assigned
        .parts
        .iter()
        .enumerate()
        .map(|(ordinal, part)| {
            let group = part.source(&entry);
            OnlinePlanComponent {
                ordinal: ordinal as i32,
                source_account_ref: group
                    .map(|g| super::context::source_handle(&input.session_id, g)),
                label: group.map(|g| g.name.clone()).unwrap_or_default(),
                account_id: part.account.map(|id| id.to_string()),
                amount: part.amount.map(|m| m.canonical_text()),
                currency: raw.currency.clone(),
            }
        })
        .collect();
    let fields = display_fields(&entry, planned);
    let common = OnlinePlanEntry {
        edit_ref: super::edits::reference(&input.session_id, &item.row_ref, planned),
        editable_fields: if writable && planned.update.is_none() {
            super::edits::FIELDS.map(String::from).to_vec()
        } else {
            vec![]
        },
        note: item.note.clone(),
        counterparty: item.counterparty.clone(),
        category_id: item.category_id.clone(),
        counterparty_account: fields
            .map_or(&raw.counterparty_account, |e| &e.counterparty_account)
            .clone(),
        counterparty_account_attrs: fields
            .map_or(&raw.counterparty_account_attrs, |e| {
                &e.counterparty_account_attrs
            })
            .clone(),
    };
    let relations =
        super::pairing::detail(&state, &access, &entry, &input.session_id, planned).await?;
    access.recheck_editability(&state, writable).await?;
    let source_time = preview_time(LedgerTime::parse_stored_text(&planned.occurred_at_utc)?);
    Ok(Json(OnlinePlanDetail {
        source_occurred_at: (item.occurred_at != source_time).then_some(source_time),
        relations,
        changes: planned
            .update
            .as_ref()
            .map(|u| u.changes.clone())
            .unwrap_or_default(),
        source_note: raw.note.clone(),
        source_counterparty: raw.counterparty.clone(),
        session_id: input.session_id,
        plan_id: input.plan_id,
        item,
        entry: common,
        editable_fields: if writable && planned.update.is_none() && planned.assigned.parts.len() > 1
        {
            vec!["components".into()]
        } else {
            vec![]
        },
        allowed_actions: if !writable {
            vec![]
        } else if planned.update.as_ref().is_some_and(|u| !u.can_defer) {
            vec!["apply".into()]
        } else {
            vec!["apply".into(), "defer".into()]
        },
        planned_action: if matches!(entry.plan.outcomes[planned.index], Outcome::Later) {
            "defer_update"
        } else if planned.update.is_some() {
            "update_posted"
        } else if planned.assigned.draft {
            "save_draft"
        } else {
            "create_posted"
        }
        .into(),
        source_type: source.into(),
        source_payload: serde_json::from_str(raw.original.json()?).map_err(|_| changed())?,
        account_id: planned.assigned.account().map(|id| id.to_string()),
        components,
    }))
}

pub(super) fn issues(entry: &Entry, planned: &super::PlannedRow) -> Vec<String> {
    let line = &entry.data.scan.lines[planned.index];
    let assigned = &planned.assigned;
    if matches!(entry.plan.outcomes[planned.index], Outcome::Later) {
        return vec!["source_update_pending".into()];
    }
    let mut issues = Vec::new();
    if matches!(entry.plan.outcomes[planned.index], Outcome::Ambiguous) {
        issues.push("source_identity_ambiguous".into());
    }
    if entry.row(line).1.record_type.is_empty() {
        issues.push("incomplete_record".into());
    }
    if let Some(code) = line.issue {
        issues.push(code.to_string());
    }
    if assigned.parts.iter().any(|part| part.account.is_none()) {
        issues.push("account_missing".into());
    }
    if assigned.parts.iter().any(|part| part.amount.is_none()) {
        issues.push("allocation_amount_missing".into());
    }
    if assigned.amount_mismatch {
        issues.push("allocation_amount_mismatch".into());
    }
    if matches!(entry.plan.outcomes[planned.index], Outcome::Deferred) {
        issues.push("posting_incomplete".into());
    }
    issues
}
