use super::{files::request_body, storage};
use crate::{
    workspace_access::{ReadWorkspace, WorkspaceAccess, WorkspaceTx},
    ApiResult, AppState,
};
use axum::{
    extract::{Request, State},
    Json,
};
use ft_contracts::cash_ledger::{OnlineImportResult, OnlineResultsPage, OnlineResultsRequest};
use ft_core::{FtError, FtResult};

fn invalid() -> FtError {
    FtError::bad_request("import_result_page_invalid")
}

pub(crate) async fn online_import_results(
    State(state): State<AppState>,
    ReadWorkspace(access): ReadWorkspace,
    request: Request,
) -> ApiResult<OnlineResultsPage> {
    let input: OnlineResultsRequest = request_body(request).await?;
    let after = input
        .after
        .parse::<i64>()
        .ok()
        .filter(|id| *id >= 0 && id.to_string() == input.after)
        .ok_or_else(invalid)?;
    if !(1..=200).contains(&input.limit)
        || !matches!(input.result_kind.as_str(), "row" | "relation")
    {
        return Err(invalid().into());
    }
    let (mut tx, version) = access.begin_read(&state).await?;
    require_owner(&mut tx, &access, &input.receipt_id).await?;
    // 结果属于提交时的收据，跳转目标以读取本页时仍存在的账本成员为准。
    const PAGE: &str =
        "SELECT CAST(r.id AS BIGINT),r.item_ref,r.outcome,r.code,r.operation_ref,r.transaction_id,
        r.relation_id,r.account_id FROM cash_mutation_results r
        WHERE r.workspace_id=$1 AND r.receipt_id=$2 AND r.result_kind=$3 AND r.id >= $4
        ORDER BY r.id LIMIT $5";
    type Text = Option<String>;
    type Record = (i64, String, String, Text, Text, Text, Text, Text);
    macro_rules! read {
        ($db:expr) => {{
            sqlx::query_as::<_, Record>(PAGE)
                .bind(&access.workspace)
                .bind(&input.receipt_id)
                .bind(&input.result_kind)
                .bind(after)
                .bind(i64::from(input.limit) + 1 + i64::from(after > 0))
                .fetch_all(&mut **$db)
                .await
                .map_err(storage)?
        }};
    }
    let records = match &mut tx {
        WorkspaceTx::Sqlite(db) => read!(db),
        WorkspaceTx::Postgres(db) => read!(db),
    };
    let mut records = records.into_iter();
    if after > 0 && (records.next().map(|r| r.0) != Some(after) || records.len() == 0) {
        return Err(invalid().into());
    }
    let more = records.len() > input.limit as usize;
    let mut items = Vec::new();

    for (id, item_ref, outcome, code, operation_ref, transaction_id, relation_id, account_id) in
        records.take(input.limit as usize)
    {
        items.push(OnlineImportResult {
            result_id: id.to_string(),
            item_ref,
            outcome,
            code,
            operation_ref,
            transaction_id,
            relation_id,
            account_id,
        });
    }
    let ids = items
        .iter()
        .filter_map(|r| r.transaction_id.as_deref())
        .map(|id| {
            id.parse::<i64>()
                .map_err(|_| FtError::internal("storage_decode_failed"))
        })
        .collect::<Result<Vec<_>, _>>()?;
    let projection_refs = crate::cash_page::import_projections(tx, &access.workspace, ids).await?;
    let next_after = items.last().filter(|_| more).map(|r| r.result_id.clone());
    access.recheck_read(&state).await?;
    Ok(Json(OnlineResultsPage {
        receipt_id: input.receipt_id,
        result_kind: input.result_kind,
        items,
        next_after,
        projection_refs,
        projection_version: version,
    }))
}

async fn require_owner(
    tx: &mut WorkspaceTx,
    access: &WorkspaceAccess,
    receipt: &str,
) -> FtResult<()> {
    const OWNER:&str="SELECT r.id FROM cash_mutation_receipts r
        JOIN cash_import_batches b ON b.id=r.plan_id AND b.workspace_id=r.workspace_id AND b.user_id=r.user_id
        WHERE r.workspace_id=$1 AND r.user_id=$2 AND r.id=$3 AND r.operation_kind='import_confirm'
        AND r.context_kind='import_batch' AND b.status='committed'";
    macro_rules! check {
        ($db:expr) => {{
            sqlx::query(OWNER)
                .bind(&access.workspace)
                .bind(&access.user_id)
                .bind(receipt)
                .fetch_optional(&mut **$db)
                .await
                .map_err(storage)?
                .ok_or_else(|| FtError::not_found("receipt_not_found"))?;
        }};
    }
    match tx {
        WorkspaceTx::Sqlite(db) => check!(db),
        WorkspaceTx::Postgres(db) => check!(db),
    }
    Ok(())
}

pub(crate) async fn changed_transactions(
    tx: &mut WorkspaceTx,
    access: &WorkspaceAccess,
    receipt: &str,
) -> FtResult<std::collections::BTreeSet<String>> {
    require_owner(tx, access, receipt).await?;
    const CHANGED: &str = "SELECT transaction_id FROM cash_mutation_results
        WHERE workspace_id=$1 AND receipt_id=$2 AND result_kind='row'
        AND outcome IN ('posted','draft','updated','deferred') AND transaction_id IS NOT NULL";
    macro_rules! read {
        ($db:expr) => {{
            sqlx::query_scalar::<_, String>(CHANGED)
                .bind(&access.workspace)
                .bind(receipt)
                .fetch_all(&mut **$db)
                .await
                .map_err(storage)?
        }};
    }
    let ids = match tx {
        WorkspaceTx::Sqlite(db) => read!(db),
        WorkspaceTx::Postgres(db) => read!(db),
    };
    Ok(ids.into_iter().collect())
}
