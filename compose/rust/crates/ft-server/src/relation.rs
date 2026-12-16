//! 关系匹配：导入后在同一工作区内找对冲关系，落 `transaction_relations` 与候选行。
//!
//! 规则（确定性，按优先级）：
//! - `transfer_pair`：一出一进、金额绝对值相同、对方相同、间隔 ≤ 3 天，且任一侧 `record_type` 是转账类；
//! - `refund_offset`：一出一进、金额绝对值相同、对方相同、间隔 ≤ 30 天，且都是消费/收入。
//!
//! 命中的关系先以 `state = 'draft'` 落库（即 pending），候选行 `validity = 'valid'`；
//! 采纳转 `confirmed`、拒绝转 `ignored`，并把候选行标成 `stale`（不再参与下一次匹配）。

use ft_core::error::{FtError, FtResult};
use ft_core::time::LedgerTime;
use ft_store::Db;
use serde_json::{json, Value};

use crate::state::AppState;
use crate::workspace_access::WorkspaceTx;

struct Side {
    transaction_id: i64,
    component_id: i64,
    record_type: String,
    amount: String,
    counterparty: String,
    occurred_at: String,
}

const TRANSFER_TYPES: &[&str] = &[
    "transfer_in",
    "transfer_out",
    "withdrawal_in",
    "withdrawal_out",
    "repayment",
];

fn days_between(left: &str, right: &str) -> FtResult<i64> {
    let left = LedgerTime::parse_stored_text(left)?;
    let right = LedgerTime::parse_stored_text(right)?;
    let seconds = (right.micros() - left.micros()).abs() / 1_000_000;
    Ok(seconds / 86_400)
}

fn magnitude(amount: &str) -> String {
    amount.trim_start_matches('-').to_string()
}

fn is_negative(amount: &str) -> bool {
    amount.trim_start().starts_with('-')
}

async fn counterparties(
    tx: &mut WorkspaceTx,
    workspace: &str,
    transaction_id: i64,
) -> FtResult<Option<Side>> {
    let sqlite = "SELECT t.id, t.record_type, t.amount, t.counterparty, t.occurred_at, c.id AS component_id FROM cash_transactions t LEFT JOIN cash_transaction_components c ON c.workspace_id = t.workspace_id AND c.cash_transaction_id = t.id AND c.ordinal = 0 WHERE t.workspace_id = ?1 AND t.id = ?2 AND t.deleted_at IS NULL AND t.state = 'posted' AND t.cash_granularity = 'atomic'";
    let postgres = "SELECT t.id::bigint AS id, t.record_type, t.amount::text AS amount, t.counterparty, t.occurred_at::text AS occurred_at, c.id::bigint AS component_id FROM cash_transactions t LEFT JOIN cash_transaction_components c ON c.workspace_id = t.workspace_id AND c.cash_transaction_id = t.id AND c.ordinal = 0 WHERE t.workspace_id = $1 AND t.id = $2 AND t.deleted_at IS NULL AND t.state = 'posted' AND t.cash_granularity = 'atomic'";
    match tx {
        WorkspaceTx::Sqlite(conn) => {
            match sqlx::query(sqlite).bind(workspace).bind(transaction_id).fetch_optional(&mut **conn).await.map_err(storage)? {
                Some(row) => decode_side(&row).map(Some),
                None => Ok(None),
            }
        }
        WorkspaceTx::Postgres(conn) => {
            match sqlx::query(postgres).bind(workspace).bind(transaction_id).fetch_optional(&mut **conn).await.map_err(storage)? {
                Some(row) => decode_side(&row).map(Some),
                None => Ok(None),
            }
        }
    }
}

async fn opposing_candidates(tx: &mut WorkspaceTx, workspace: &str, side: &Side) -> FtResult<Vec<Side>> {
    let magnitude = magnitude(&side.amount);
    let negative_side = is_negative(&side.amount);
    // 负号一侧往后找配对，正号一侧往前找：这样两端都能触发一次匹配。
    let (operator, order) = if negative_side { (">=", "ASC") } else { ("<=", "DESC") };
    let counterparty = side.counterparty.trim().to_lowercase();
    let allow_empty = TRANSFER_TYPES.contains(&side.record_type.as_str());
    let sqlite = format!("SELECT t.id, t.record_type, t.amount, t.counterparty, t.occurred_at, c.id AS component_id FROM cash_transactions t LEFT JOIN cash_transaction_components c ON c.workspace_id = t.workspace_id AND c.cash_transaction_id = t.id AND c.ordinal = 0 WHERE t.workspace_id = ?1 AND t.id <> ?2 AND t.deleted_at IS NULL AND t.state = 'posted' AND t.cash_granularity = 'atomic' AND REPLACE(t.amount, '-', '') = REPLACE(?3, '-', '') AND lower(trim(t.counterparty)) = ?4 AND t.occurred_at {operator} ?5 AND c.id IS NOT NULL ORDER BY t.occurred_at {order}, t.id LIMIT 20");
    let postgres = format!("SELECT t.id::bigint AS id, t.record_type, t.amount::text AS amount, t.counterparty, t.occurred_at::text AS occurred_at, c.id::bigint AS component_id FROM cash_transactions t LEFT JOIN cash_transaction_components c ON c.workspace_id = t.workspace_id AND c.cash_transaction_id = t.id AND c.ordinal = 0 WHERE t.workspace_id = $1 AND t.id <> $2 AND t.deleted_at IS NULL AND t.state = 'posted' AND t.cash_granularity = 'atomic' AND REPLACE(t.amount::text, '-', '') = REPLACE($3, '-', '') AND lower(trim(t.counterparty)) = $4 AND t.occurred_at {operator} $5::timestamptz AND c.id IS NOT NULL ORDER BY t.occurred_at {order}, t.id LIMIT 20");
    let mut sides = Vec::new();
    match tx {
        WorkspaceTx::Sqlite(conn) => {
            for row in sqlx::query(sqlx::AssertSqlSafe(sqlite))
                .bind(workspace)
                .bind(side.transaction_id)
                .bind(&magnitude)
                .bind(&counterparty)
                .bind(&side.occurred_at)
                .fetch_all(&mut **conn)
                .await
                .map_err(storage)?
            {
                sides.push(decode_side(&row)?);
            }
        }
        WorkspaceTx::Postgres(conn) => {
            for row in sqlx::query(sqlx::AssertSqlSafe(postgres))
                .bind(workspace)
                .bind(side.transaction_id)
                .bind(&magnitude)
                .bind(&counterparty)
                .bind(&side.occurred_at)
                .fetch_all(&mut **conn)
                .await
                .map_err(storage)?
            {
                sides.push(decode_side(&row)?);
            }
        }
    }
    Ok(sides
        .into_iter()
        .filter(|other| is_negative(&other.amount) != negative_side)
        .filter(|other| {
            !counterparty.is_empty() || allow_empty || TRANSFER_TYPES.contains(&other.record_type.as_str())
        })
        .collect())
}

fn decode_side<R>(row: &R) -> FtResult<Side>
where
    R: ft_store::Row,
    for<'a> String: sqlx::Decode<'a, R::Database> + sqlx::Type<R::Database>,
    for<'a> Option<i64>: sqlx::Decode<'a, R::Database> + sqlx::Type<R::Database>,
    for<'a> i64: sqlx::Decode<'a, R::Database> + sqlx::Type<R::Database>,
    for<'a> i32: sqlx::Decode<'a, R::Database> + sqlx::Type<R::Database>,
    for<'a> Option<i32>: sqlx::Decode<'a, R::Database> + sqlx::Type<R::Database>,
    for<'a> &'a str: sqlx::ColumnIndex<R>,
{
    Ok(Side {
        transaction_id: ft_store::rows::get_i64(row, "id")?,
        component_id: ft_store::rows::get_opt_i64(row, "component_id")?
            .ok_or_else(|| FtError::internal("storage_decode_failed"))?,
        record_type: ft_store::rows::get_str(row, "record_type")?,
        amount: ft_store::rows::get_str(row, "amount")?,
        counterparty: ft_store::rows::get_str(row, "counterparty")?,
        occurred_at: ft_store::rows::get_str(row, "occurred_at")?,
    })
}

fn classify(primary: &Side, secondary: &Side) -> FtResult<Option<(&'static str, &'static str, &'static str)>> {
    let gap = days_between(&primary.occurred_at, &secondary.occurred_at)?;
    let transferish = TRANSFER_TYPES.contains(&primary.record_type.as_str())
        || TRANSFER_TYPES.contains(&secondary.record_type.as_str());
    if transferish && gap <= 3 {
        return Ok(Some(("transfer_pair", "p2p_out", "p2p_in")));
    }
    if gap <= 30 {
        return Ok(Some(("refund_offset", "expense", "refund")));
    }
    Ok(None)
}

/// 对给定流水跑一遍匹配，返回新建的关系条数。已在关系里或已有候选的流水会被跳过。
pub async fn match_transactions(tx: &mut WorkspaceTx, workspace: &str, transaction_ids: &[i64]) -> FtResult<usize> {
    let mut created = 0usize;
    for id in transaction_ids {
        let Some(side) = counterparties(tx, workspace, *id).await? else { continue };
        if relation_exists(tx, workspace, side.transaction_id).await? {
            continue;
        }
        for other in opposing_candidates(tx, workspace, &side).await? {
            if relation_exists(tx, workspace, other.transaction_id).await? {
                continue;
            }
            let (primary, secondary) = if is_negative(&side.amount) { (&side, &other) } else { (&other, &side) };
            let Some((kind, primary_role, secondary_role)) = classify(primary, secondary)? else { continue };
            persist_relation(tx, workspace, kind, primary, secondary, primary_role, secondary_role).await?;
            created += 1;
            break;
        }
    }
    Ok(created)
}

async fn relation_exists(tx: &mut WorkspaceTx, workspace: &str, transaction_id: i64) -> FtResult<bool> {
    let count: i64 = match tx {
        WorkspaceTx::Sqlite(conn) => sqlx::query_scalar(
            "SELECT count(*) FROM transaction_relations r WHERE r.workspace_id = ?1 AND r.active = 1 AND (r.primary_transaction_id = ?2 OR r.secondary_transaction_id = ?2)",
        )
        .bind(workspace)
        .bind(transaction_id)
        .fetch_one(&mut **conn)
        .await
        .map_err(storage)?,
        WorkspaceTx::Postgres(conn) => sqlx::query_scalar(
            "SELECT count(*) FROM transaction_relations r WHERE r.workspace_id = $1 AND r.active = true AND (r.primary_transaction_id = $2 OR r.secondary_transaction_id = $2)",
        )
        .bind(workspace)
        .bind(transaction_id)
        .fetch_one(&mut **conn)
        .await
        .map_err(storage)?,
    };
    Ok(count > 0)
}

async fn persist_relation(
    tx: &mut WorkspaceTx,
    workspace: &str,
    kind: &str,
    primary: &Side,
    secondary: &Side,
    primary_role: &str,
    secondary_role: &str,
) -> FtResult<i64> {
    let evidence = json!({
        "rule": kind,
        "amount": magnitude(&primary.amount),
        "counterparty": primary.counterparty.trim(),
        "gap_days": days_between(&primary.occurred_at, &secondary.occurred_at)?,
    })
    .to_string();
    let now = LedgerTime::now();
    let relation_id = match tx {
        WorkspaceTx::Sqlite(conn) => sqlx::query_scalar::<_, i64>(
            "INSERT INTO transaction_relations (workspace_id, kind, primary_transaction_id, secondary_transaction_id, anchor_transaction_id, primary_component_id, secondary_component_id, anchor_component_id, primary_role, secondary_role, applied_amount, created_by, created_at, state, active, evidence, row_revision, decision_source) VALUES (?1, ?2, ?3, ?4, ?3, ?5, ?6, ?5, ?7, ?8, ?9, 'matcher', ?10, 'draft', 1, ?11, 1, 'rule') RETURNING id",
        )
        .bind(workspace)
        .bind(kind)
        .bind(primary.transaction_id)
        .bind(secondary.transaction_id)
        .bind(primary.component_id)
        .bind(secondary.component_id)
        .bind(primary_role)
        .bind(secondary_role)
        .bind(magnitude(&primary.amount))
        .bind(now.sqlite_text())
        .bind(&evidence)
        .fetch_one(&mut **conn)
        .await
        .map_err(storage)?,
        WorkspaceTx::Postgres(conn) => sqlx::query_scalar::<_, i64>(
            "INSERT INTO transaction_relations (workspace_id, kind, primary_transaction_id, secondary_transaction_id, anchor_transaction_id, primary_component_id, secondary_component_id, anchor_component_id, primary_role, secondary_role, applied_amount, created_by, created_at, state, active, evidence, row_revision, decision_source) VALUES ($1, $2, $3, $4, $3, $5, $6, $5, $7, $8, $9::numeric, 'matcher', $10::timestamptz, 'draft', true, $11::json, 1, 'rule') RETURNING id::bigint",
        )
        .bind(workspace)
        .bind(kind)
        .bind(primary.transaction_id)
        .bind(secondary.transaction_id)
        .bind(primary.component_id)
        .bind(secondary.component_id)
        .bind(primary_role)
        .bind(secondary_role)
        .bind(magnitude(&primary.amount))
        .bind(now.sqlite_text())
        .bind(&evidence)
        .fetch_one(&mut **conn)
        .await
        .map_err(storage)?,
    };
    for side in [primary,secondary] {
        match tx {
            WorkspaceTx::Sqlite(conn) => {
                sqlx::query("INSERT INTO cash_relation_candidates (workspace_id, relation_id, candidate_transaction_id, candidate_component_id, expected_row_revision, evidence, validity) VALUES (?1, ?2, ?3, ?4, 1, ?5, 'valid')")
                    .bind(workspace)
                    .bind(relation_id)
                    .bind(side.transaction_id)
                    .bind(side.component_id)
                    .bind(&evidence)
                    .execute(&mut **conn)
                    .await
                    .map_err(storage)?;
            }
            WorkspaceTx::Postgres(conn) => {
                sqlx::query("INSERT INTO cash_relation_candidates (workspace_id, relation_id, candidate_transaction_id, candidate_component_id, expected_row_revision, evidence, validity) VALUES ($1, $2, $3, $4, 1, $5::json, 'valid')")
                    .bind(workspace)
                    .bind(relation_id)
                    .bind(side.transaction_id)
                    .bind(side.component_id)
                    .bind(&evidence)
                    .execute(&mut **conn)
                    .await
                    .map_err(storage)?;
            }
        }
    }
    Ok(relation_id)
}

/// 采纳或拒绝：`adopt` → `confirmed`，`reject` → `ignored`；候选行同时失效。
pub async fn decide(
    state: &AppState,
    workspace: &str,
    user_id: &str,
    relation_id: i64,
    decision: &str,
) -> FtResult<Value> {
    let state_value = match decision {
        "adopt" => "confirmed",
        "reject" => "ignored",
        other => {
            return Err(FtError::bad_request("relation_decision_invalid")
                .with_details(json!({ "decision": other })))
        }
    };
    let now = LedgerTime::now();
    let affected = match &state.db {
        Db::Sqlite(pool) => sqlx::query(
            "UPDATE transaction_relations SET state = ?1, decided_by = ?2, decided_at = ?3, decision_reason = ?1, row_revision = row_revision + 1 WHERE workspace_id = ?4 AND id = ?5",
        )
        .bind(state_value)
        .bind(user_id)
        .bind(now.sqlite_text())
        .bind(workspace)
        .bind(relation_id)
        .execute(pool)
        .await
        .map_err(storage)?
        .rows_affected(),
        Db::Postgres(pool) => sqlx::query(
            "UPDATE transaction_relations SET state = $1, decided_by = $2, decided_at = $3::timestamptz, decision_reason = $1, row_revision = row_revision + 1 WHERE workspace_id = $4 AND id = $5",
        )
        .bind(state_value)
        .bind(user_id)
        .bind(now.sqlite_text())
        .bind(workspace)
        .bind(relation_id)
        .execute(pool)
        .await
        .map_err(storage)?
        .rows_affected(),
    };
    if affected == 0 {
        return Err(FtError::not_found("relation_not_found"));
    }
    match &state.db {
        Db::Sqlite(pool) => {
            sqlx::query("UPDATE cash_relation_candidates SET validity = 'stale' WHERE workspace_id = ?1 AND relation_id = ?2")
                .bind(workspace)
                .bind(relation_id)
                .execute(pool)
                .await
                .map_err(storage)?;
        }
        Db::Postgres(pool) => {
            sqlx::query("UPDATE cash_relation_candidates SET validity = 'stale' WHERE workspace_id = $1 AND relation_id = $2")
                .bind(workspace)
                .bind(relation_id)
                .execute(pool)
                .await
                .map_err(storage)?;
        }
    }
    Ok(json!({ "id": relation_id, "state": state_value, "decided_by": user_id }))
}

fn storage(error: sqlx::Error) -> FtError {
    crate::cash::storage(error)
}
