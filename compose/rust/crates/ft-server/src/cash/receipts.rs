use super::*;

async fn owner_key(tx: &mut WorkspaceTx, access: &WorkspaceAccess, id: &str) -> FtResult<String> {
    const SQL: &str = "SELECT user_id, idempotency_key FROM cash_mutation_receipts
        WHERE workspace_id=$1 AND id=$2";
    let found: Option<(String, String)> = match tx {
        WorkspaceTx::Sqlite(conn) => {
            sqlx::query_as(SQL)
                .bind(&access.workspace)
                .bind(id)
                .fetch_optional(&mut **conn)
                .await
        }
        WorkspaceTx::Postgres(conn) => {
            sqlx::query_as(SQL)
                .bind(&access.workspace)
                .bind(id)
                .fetch_optional(&mut **conn)
                .await
        }
    }
    .map_err(storage)?;
    let (owner, key) = found.ok_or_else(|| FtError::not_found("receipt_not_found"))?;
    if owner != access.user_id {
        return Err(FtError::forbidden("receipt_access_denied"));
    }
    Ok(key)
}

pub(crate) async fn receipt_by_key(
    state: &AppState,
    access: &WorkspaceAccess,
    key: &str,
) -> FtResult<Value> {
    let (mut tx, _) = access.begin_read(state).await?;
    let receipt = replay(
        &mut tx,
        &access.workspace,
        &access.user_id,
        key,
        Replay::Lookup,
    )
    .await?
    .ok_or_else(|| FtError::not_found("receipt_not_found"))?;
    tx.commit().await?;
    access.recheck_read(state).await?;
    Ok(receipt)
}

pub(crate) async fn receipt_by_id(
    state: &AppState,
    access: &WorkspaceAccess,
    id: &str,
) -> FtResult<Value> {
    let (mut tx, _) = access.begin_read(state).await?;
    let key = owner_key(&mut tx, access, id).await?;
    let receipt = replay(
        &mut tx,
        &access.workspace,
        &access.user_id,
        &key,
        Replay::Lookup,
    )
    .await?
    .filter(|value| value["receipt_id"] == id)
    .ok_or_else(|| FtError::internal("storage_decode_failed"))?;
    tx.commit().await?;
    access.recheck_read(state).await?;
    Ok(receipt)
}

fn invalid() -> FtError {
    FtError::bad_request("import_payload_invalid")
}

fn page_bounds(query: Vec<(String, String)>) -> FtResult<(i64, i64)> {
    let mut after = None;
    let mut limit = None;
    let mut workspace = None;
    for (key, value) in query {
        let target = match key.as_str() {
            "after" if after.is_none() => &mut after,
            "limit" if limit.is_none() => &mut limit,
            "workspace_id" if workspace.is_none() => {
                workspace = Some(value);
                continue;
            }
            _ => return Err(invalid()),
        };
        let n = value.parse::<i64>().map_err(|_| invalid())?;
        if n < 0 || n.to_string() != value {
            return Err(invalid());
        }
        *target = Some(n);
    }
    let limit = limit.unwrap_or(50);
    if !(1..=200).contains(&limit) {
        return Err(invalid());
    }
    Ok((after.unwrap_or(0), limit))
}

type ResultRow = (
    i64,
    String,
    String,
    Option<String>,
    Option<String>,
    Option<String>,
    Option<String>,
    Option<String>,
);

pub(crate) async fn result_page(
    state: &AppState,
    access: &WorkspaceAccess,
    id: &str,
    kind: &str,
    query: Vec<(String, String)>,
) -> FtResult<Value> {
    let (after, limit) = page_bounds(query)?;
    let (mut tx, version) = access.begin_read(state).await?;
    owner_key(&mut tx, access, id).await?;
    const SQL:&str = "SELECT CAST(id AS BIGINT) AS id,item_ref,outcome,code,operation_ref,transaction_id,relation_id,account_id
         FROM cash_mutation_results WHERE workspace_id=$1 AND receipt_id=$2 AND result_kind=$3
         AND id>$4 ORDER BY id LIMIT $5";
    macro_rules! rows {
        ($conn:expr) => {
            sqlx::query_as::<_, ResultRow>(SQL)
                .bind(&access.workspace)
                .bind(id)
                .bind(kind)
                .bind(after)
                .bind(limit + 1)
                .fetch_all(&mut **$conn)
                .await
        };
    }
    let mut rows = match &mut tx {
        WorkspaceTx::Sqlite(conn) => rows!(conn),
        WorkspaceTx::Postgres(conn) => rows!(conn),
    }
    .map_err(storage)?;
    let more = rows.len() > limit as usize;
    rows.truncate(limit as usize);
    let next = rows.last().filter(|_| more).map(|row| row.0.to_string());
    let refs = projections(&mut tx, &access.workspace, &rows).await?;
    tx.commit().await?;
    access.recheck_read(state).await?;
    let items: Vec<_> = rows
        .into_iter()
        .map(
            |(
                id,
                item_ref,
                outcome,
                code,
                operation_ref,
                transaction_id,
                relation_id,
                account_id,
            )| {
                let message = code
                    .as_deref()
                    .map(|code| ft_contracts::cash_ledger::cash_issue_reason(code).0);
                json!({"result_id":id.to_string(),"result_kind":kind,"item_ref":item_ref,
        "outcome":outcome,"code":code,"message":message,"operation_ref":operation_ref,
        "transaction_id":transaction_id,"relation_id":relation_id,"account_id":account_id})
            },
        )
        .collect();
    Ok(json!({"items":items,"next_after":next,"projection_version":version,"projection_refs":refs}))
}

// 收据保留写入时的结果，只有跳转目标随当前账本变化。
async fn projections(
    tx: &mut WorkspaceTx,
    workspace: &str,
    rows: &[ResultRow],
) -> FtResult<Vec<Value>> {
    let ids: Vec<i64> = rows
        .iter()
        .filter_map(|row| {
            let text = row.5.as_deref()?;
            let id = text.parse::<i64>().ok()?;
            (id > 0 && id.to_string() == text).then_some(id)
        })
        .collect();
    if ids.is_empty() {
        return Ok(Vec::new());
    }
    macro_rules! targets {
        ($condition:literal) => {
            concat!(
                "SELECT CAST(m.transaction_id AS BIGINT), m.entry_id
        FROM cash_entry_members m JOIN cash_transactions t
        ON t.workspace_id=m.workspace_id AND t.id=m.transaction_id
        WHERE m.workspace_id=$1 AND t.deleted_at IS NULL AND m.transaction_id ",
                $condition,
                " ORDER BY m.transaction_id"
            )
        };
    }
    let entries: Vec<(i64, String)> = match tx {
        WorkspaceTx::Sqlite(conn) => {
            sqlx::query_as(targets!("IN (SELECT value FROM json_each($2))"))
                .bind(workspace)
                .bind(json!(ids).to_string())
                .fetch_all(&mut **conn)
                .await
        }
        WorkspaceTx::Postgres(conn) => {
            sqlx::query_as(targets!("= ANY($2)"))
                .bind(workspace)
                .bind(ids)
                .fetch_all(&mut **conn)
                .await
        }
    }
    .map_err(storage)?;
    Ok(entries.into_iter().map(|(id,entry)|json!({"transaction_id":id.to_string(),"projection_id":format!("cash-entry:{entry}")})).collect())
}
