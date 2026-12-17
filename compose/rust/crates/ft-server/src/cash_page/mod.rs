pub(crate) mod association;
mod catalog;
pub(crate) mod draft;
pub(crate) mod category_write;
pub(crate) use catalog::{account_list, cash_catalog};
mod evidence;
pub(crate) use evidence::{cash_evidence, funding_evidence};
mod identity;
mod record;
pub(super) use record::cash_record;
mod sources;
pub(super) use sources::cash_sources;
mod snapshot;
mod views;

use crate::{workspace_access::ReadWorkspace, ApiResult, AppState};
use axum::{
    extract::{rejection::JsonRejection, State},
    Json,
};
use ft_contracts::cash_ledger::*;
use ft_core::{
    cash::{Filters, PageRequest, Query},
    FtError, FtResult,
};
use snapshot::Snapshot;

fn normalize(f: CashFilters, zone: &str) -> FtResult<Query> {
    Filters {
        date_from: f.date_from,
        date_to: f.date_to,
        account_id: f.account_id,
        counterparty: f.counterparty,
        category_id: f.category_id,
        uncategorized: f.uncategorized,
        currency: f.currency,
        amount_min: f.amount_min,
        amount_max: f.amount_max,
        economic_type: f.economic_type,
        business_label: f.business_label,
        composition: f.composition,
        state: f.state,
        confirmation_status: f.confirmation_status,
        hide_zero_amount: f.hide_zero_amount,
        import_transaction_ids: f.import_transaction_ids,
    }
    .normalize(Some(zone))
}

pub(super) async fn cash_members(
    State(state): State<AppState>,
    ReadWorkspace(access): ReadWorkspace,
    request: Result<Json<CashMembersRequest>, JsonRejection>,
) -> ApiResult<CashCurrentMembers> {
    let Json(body) = request.map_err(|_| FtError::bad_request("invalid_request"))?;
    let (mut tx, version) = access.begin_read(&state).await?;
    let data = Snapshot::load(&mut tx, &access.workspace).await?;
    tx.commit().await?;
    Ok(Json(
        tokio::task::spawn_blocking(move || data.current_members(&body.projection_id, version))
            .await
            .map_err(|_| snapshot::incomplete())??,
    ))
}

pub(super) async fn cash_page(
    State(state): State<AppState>,
    ReadWorkspace(access): ReadWorkspace,
    request: Result<Json<CashPageRequest>, JsonRejection>,
) -> ApiResult<CashPage> {
    let Json(body) = request.map_err(|_| FtError::bad_request("invalid_filter"))?;
    let query = normalize(body.filters, &body.timezone)?;
    let page = PageRequest {
        limit: body.limit,
        start_index: body.start_index,
        cursor: body.cursor,
        expected_snapshot: body.expected_snapshot,
    };
    let (mut tx, version) = access.begin_read(&state).await?;
    if let Some(expected) = body.expected_ledger_seq {
        if page.start_index.is_none() || page.cursor.is_some() || expected < 0 {
            return Err(FtError::bad_request("invalid_cursor").into());
        }
        if expected != version {
            return Err(FtError::conflict("read_snapshot_changed").into());
        }
    }
    let scope = query.scope(&access.workspace, version);
    scope.validate(&page)?;
    let data = Snapshot::load(&mut tx, &access.workspace).await?;
    tx.commit().await?;
    Ok(Json(
        tokio::task::spawn_blocking(move || build(data, version, query, scope, page))
            .await
            .map_err(|_| FtError::internal("projection.incomplete"))??,
    ))
}

fn build(
    data: Snapshot,
    version: i64,
    query: Query,
    scope: ft_core::cash::Scope,
    page: PageRequest,
) -> FtResult<CashPage> {
    query.validate_category(|id| data.categories.contains_key(id))?;
    let views = data.views()?;
    let filter_options = data.options(&views);
    let mut matched = Vec::new();
    let mut entries = Vec::new();
    for view in &views {
        if let Some(entry) = view.selected(&query) {
            entries.push(entry);
            matched.push(view);
        }
    }
    let selection = scope.select(&entries, &page)?;
    let totals = selection.totals;
    let total = i32::try_from(totals.total).map_err(|_| snapshot::incomplete())?;
    let start_index = page.start_index;
    Ok(CashPage {
        projection_version: version,
        items: selection
            .indices
            .iter()
            .map(|&idx| matched[idx].render(version))
            .collect(),
        page_size: page.limit,
        filters: query.filters().clone(),
        filter_options,
        monthly_summaries: monthly_views(totals.summaries),
        pending_item_count: totals.pending as i64,
        month_positions: totals
            .positions
            .into_iter()
            .map(|p| CashMonthPosition {
                month: p.month,
                start_index: p.start_index as i32,
                end_index: p.end_index as i32,
            })
            .collect(),
        start_index,
        items_before: selection.before.map(|n| n as i32),
        items_after: selection.after.map(|n| n as i32),
        total_count: start_index.map(|_| total),
        next_cursor: selection.next,
        snapshot: selection.snapshot,
    })
}

pub(crate) async fn confirmed_group(
    tx: &mut crate::workspace_access::WorkspaceTx,
    workspace: &str,
    relation: i64,
) -> FtResult<ft_core::cash::projection::Projection> {
    let data = Snapshot::load(tx, workspace).await?;
    data.projections()
        .map_err(|e| FtError::conflict(e.code))?
        .into_iter()
        .find(|p| p.relations.contains(&i128::from(relation)))
        .ok_or_else(|| FtError::conflict("relation_endpoint_incomplete"))
}

pub(crate) fn monthly_views(summaries: Vec<ft_core::cash::Summary>) -> Vec<CashMonthlySummary> {
    summaries
        .into_iter()
        .map(|s| CashMonthlySummary {
            month: s.month,
            currencies: s
                .currencies
                .into_iter()
                .map(|c| CashMonthlyCurrencySummary {
                    currency: c.currency,
                    income: c.income,
                    expense: c.expense,
                })
                .collect(),
        })
        .collect()
}
