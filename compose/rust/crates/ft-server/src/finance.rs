//! 融资关系与组合聚合视图。

use crate::workspace_access::{WorkspaceAccess, WorkspaceTx};
use ft_core::error::{FtError, FtResult};
use ft_core::money::Money;
use ft_core::time::LedgerTime;
use ft_store::Db;
use serde_json::{json, Value};

use crate::state::AppState;

const DIRECTIONS: &[&str] = &["cash_to_investment", "investment_to_cash"];

pub struct FundingInput<'a> {
    pub cash_transaction_component_id: i64,
    pub investment_event_id: i64,
    pub direction: &'a str,
    pub rule_id: &'a str,
    pub evidence: Value,
    pub expected_revision: Option<i64>,
}

/// 现金组成项与投资事件的资金来源关联。`expected_revision` 校验的是现金流水行版本。
pub async fn create_funding_relation(
    state: &AppState,
    access: &WorkspaceAccess,
    input: &FundingInput<'_>,
) -> FtResult<Value> {
    let workspace = access.workspace.as_str();
    let user_id = access.user_id.as_str();
    if !DIRECTIONS.contains(&input.direction) {
        return Err(FtError::bad_request("funding_direction_invalid"));
    }
    let now = LedgerTime::now();
    let mut tx = access.begin_write(state).await?;
    let revision = match &mut tx {
        WorkspaceTx::Sqlite(pool) => sqlx::query_scalar::<_, i64>(
            "SELECT t.row_revision FROM cash_transaction_components c JOIN cash_transactions t ON t.workspace_id = c.workspace_id AND t.id = c.cash_transaction_id AND t.deleted_at IS NULL AND t.state='posted' WHERE c.workspace_id = ?1 AND c.id = ?2",
        )
        .bind(workspace)
        .bind(input.cash_transaction_component_id)
        .fetch_optional(&mut **pool)
        .await
        .map_err(storage)?,
        WorkspaceTx::Postgres(pool) => sqlx::query_scalar::<_, i64>(
            "SELECT t.row_revision::bigint AS row_revision FROM cash_transaction_components c JOIN cash_transactions t ON t.workspace_id = c.workspace_id AND t.id = c.cash_transaction_id AND t.deleted_at IS NULL AND t.state='posted' WHERE c.workspace_id = $1 AND c.id = $2",
        )
        .bind(workspace)
        .bind(input.cash_transaction_component_id)
        .fetch_optional(&mut **pool)
        .await
        .map_err(storage)?,
    };
    let Some(revision) = revision else {
        return Err(FtError::not_found("funding_component_not_found"));
    };
    if let Some(expected) = input.expected_revision {
        if expected != revision {
            return Err(FtError::conflict("funding_revision_mismatch")
                .with_details(json!({ "expected": expected, "actual": revision })));
        }
    }
    let evidence = input.evidence.to_string();
    let id = match &mut tx {
        WorkspaceTx::Sqlite(pool) => sqlx::query_scalar::<_, i64>(
            "INSERT INTO cash_investment_funding_relations (workspace_id, cash_transaction_component_id, investment_event_id, direction, status, rule_id, evidence, active_slot, created_by, created_at) VALUES (?1, ?2, ?3, ?4, 'pending_review', ?5, ?6, 'active', ?7, ?8) RETURNING id",
        )
        .bind(workspace)
        .bind(input.cash_transaction_component_id)
        .bind(input.investment_event_id)
        .bind(input.direction)
        .bind(input.rule_id)
        .bind(&evidence)
        .bind(user_id)
        .bind(now.sqlite_text())
        .fetch_one(&mut **pool)
        .await
        .map_err(conflict_or_storage)?,
        WorkspaceTx::Postgres(pool) => sqlx::query_scalar::<_, i64>(
            "INSERT INTO cash_investment_funding_relations (workspace_id, cash_transaction_component_id, investment_event_id, direction, status, rule_id, evidence, active_slot, created_by, created_at) VALUES ($1, $2, $3, $4, 'pending_review', $5, $6::json, 'active', $7, $8::timestamptz) RETURNING id::bigint",
        )
        .bind(workspace)
        .bind(input.cash_transaction_component_id)
        .bind(input.investment_event_id)
        .bind(input.direction)
        .bind(input.rule_id)
        .bind(&evidence)
        .bind(user_id)
        .bind(now.sqlite_text())
        .fetch_one(&mut **pool)
        .await
        .map_err(conflict_or_storage)?,
    };
    tx.publish(workspace).await?;
    Ok(json!({
        "id": id,
        "cash_transaction_component_id": input.cash_transaction_component_id,
        "investment_event_id": input.investment_event_id,
        "direction": input.direction,
        "status": "pending_review",
        "revision": revision,
    }))
}

pub async fn decide_funding_relation(
    state: &AppState,
    access: &WorkspaceAccess,
    relation_id: i64,
    decision: &str,
    expected_revision: Option<i64>,
) -> FtResult<Value> {
    let workspace = access.workspace.as_str();
    let user_id = access.user_id.as_str();
    let status = match decision {
        "accept" => "accepted",
        "reject" => "rejected",
        other => {
            return Err(FtError::bad_request("funding_decision_invalid")
                .with_details(json!({ "decision": other })))
        }
    };
    let mut tx = access.begin_write(state).await?;
    let current = match &mut tx {
        WorkspaceTx::Sqlite(pool) => sqlx::query_scalar::<_, i64>(
            "SELECT t.row_revision FROM cash_investment_funding_relations r JOIN cash_transaction_components c ON c.workspace_id = r.workspace_id AND c.id = r.cash_transaction_component_id JOIN cash_transactions t ON t.workspace_id = c.workspace_id AND t.id = c.cash_transaction_id AND t.deleted_at IS NULL AND t.state='posted' WHERE r.workspace_id = ?1 AND r.id = ?2",
        )
        .bind(workspace)
        .bind(relation_id)
        .fetch_optional(&mut **pool)
        .await
        .map_err(storage)?,
        WorkspaceTx::Postgres(pool) => sqlx::query_scalar::<_, i64>(
            "SELECT t.row_revision::bigint AS row_revision FROM cash_investment_funding_relations r JOIN cash_transaction_components c ON c.workspace_id = r.workspace_id AND c.id = r.cash_transaction_component_id JOIN cash_transactions t ON t.workspace_id = c.workspace_id AND t.id = c.cash_transaction_id AND t.deleted_at IS NULL AND t.state='posted' WHERE r.workspace_id = $1 AND r.id = $2",
        )
        .bind(workspace)
        .bind(relation_id)
        .fetch_optional(&mut **pool)
        .await
        .map_err(storage)?,
    }.ok_or_else(|| FtError::not_found("funding_relation_not_found"))?;
    if let Some(expected) = expected_revision {
        if current != expected {
            return Err(FtError::conflict("funding_revision_mismatch")
                .with_details(json!({ "expected": expected, "actual": current })));
        }
    }
    let now = LedgerTime::now();
    let affected = match &mut tx {
        WorkspaceTx::Sqlite(pool) => sqlx::query(
            "UPDATE cash_investment_funding_relations SET status = ?1, decided_by = ?2, decided_at = ?3, decision_reason = ?1 WHERE workspace_id = ?4 AND id = ?5",
        )
        .bind(status)
        .bind(user_id)
        .bind(now.sqlite_text())
        .bind(workspace)
        .bind(relation_id)
        .execute(&mut **pool)
        .await
        .map_err(storage)?
        .rows_affected(),
        WorkspaceTx::Postgres(pool) => sqlx::query(
            "UPDATE cash_investment_funding_relations SET status = $1, decided_by = $2, decided_at = $3::timestamptz, decision_reason = $1 WHERE workspace_id = $4 AND id = $5",
        )
        .bind(status)
        .bind(user_id)
        .bind(now.sqlite_text())
        .bind(workspace)
        .bind(relation_id)
        .execute(&mut **pool)
        .await
        .map_err(storage)?
        .rows_affected(),
    };
    if affected == 0 {
        return Err(FtError::not_found("funding_relation_not_found"));
    }
    tx.publish(workspace).await?;
    Ok(json!({ "id": relation_id, "status": status, "decided_by": user_id }))
}

pub async fn list_funding_relations(state: &AppState, workspace: &str) -> FtResult<Value> {
    let items = match &state.db {
        Db::Sqlite(pool) => {
            let rows = sqlx::query("SELECT id, cash_transaction_component_id, investment_event_id, direction, status, rule_id, created_by, active_slot FROM cash_investment_funding_relations WHERE workspace_id = ?1 ORDER BY id")
                .bind(workspace)
                .fetch_all(pool)
                .await
                .map_err(storage)?;
            rows.iter()
                .map(decode_funding)
                .collect::<FtResult<Vec<Value>>>()?
        }
        Db::Postgres(pool) => {
            let rows = sqlx::query("SELECT id::bigint AS id, cash_transaction_component_id::bigint AS cash_transaction_component_id, investment_event_id::bigint AS investment_event_id, direction, status, rule_id, created_by, active_slot FROM cash_investment_funding_relations WHERE workspace_id = $1 ORDER BY id")
                .bind(workspace)
                .fetch_all(pool)
                .await
                .map_err(storage)?;
            rows.iter()
                .map(decode_funding)
                .collect::<FtResult<Vec<Value>>>()?
        }
    };
    Ok(json!({ "items": items }))
}

fn decode_funding<R>(row: &R) -> FtResult<Value>
where
    R: ft_store::Row,
    for<'a> String: sqlx::Decode<'a, R::Database> + sqlx::Type<R::Database>,
    for<'a> i64: sqlx::Decode<'a, R::Database> + sqlx::Type<R::Database>,
    for<'a> i32: sqlx::Decode<'a, R::Database> + sqlx::Type<R::Database>,
    for<'a> &'a str: sqlx::ColumnIndex<R>,
{
    Ok(json!({
        "id": ft_store::rows::get_i64(row, "id")?,
        "cash_transaction_component_id": ft_store::rows::get_i64(row, "cash_transaction_component_id")?,
        "investment_event_id": ft_store::rows::get_i64(row, "investment_event_id")?,
        "direction": ft_store::rows::get_str(row, "direction")?,
        "status": ft_store::rows::get_str(row, "status")?,
        "rule_id": ft_store::rows::get_str(row, "rule_id")?,
        "created_by": ft_store::rows::get_str(row, "created_by")?,
    }))
}

/// 组合聚合：SQL 只负责取「月份 × 币种 × 记录类型 × 金额」，求和放到 Rust 侧用 `Money` 做。
///
/// SQLite 没有十进制类型，`sum(CAST(amount AS REAL))` 会走 IEEE754，和 PG 的 `numeric` 求和
/// 在末位可能不同；金额合计必须精确，所以两端都按明细行取出、用 `Money`（`Decimal`）相加。
pub async fn portfolio_summary(
    state: &AppState,
    workspace: &str,
    from: Option<&str>,
    to: Option<&str>,
) -> FtResult<Value> {
    let from = from.unwrap_or("0000-01-01T00:00:00Z").to_string();
    let to = to.unwrap_or("9999-12-31T23:59:59Z").to_string();
    let rows: Vec<(String, Option<String>, String, String)> = match &state.db {
        Db::Sqlite(pool) => {
            let rows = sqlx::query("SELECT substr(occurred_at, 1, 7) AS month, currency, record_type, cast(amount AS TEXT) AS amount FROM cash_transactions WHERE workspace_id = ?1 AND deleted_at IS NULL AND state = 'posted' AND occurred_at >= ?2 AND occurred_at <= ?3 ORDER BY month, currency, record_type")
                .bind(workspace)
                .bind(&from)
                .bind(&to)
                .fetch_all(pool)
                .await
                .map_err(storage)?;
            rows.iter()
                .map(|row| {
                    Ok((
                        ft_store::rows::get_str(row, "month")?,
                        ft_store::rows::get_opt_str(row, "currency")?,
                        ft_store::rows::get_str(row, "record_type")?,
                        ft_store::rows::get_str(row, "amount")?,
                    ))
                })
                .collect::<FtResult<Vec<_>>>()?
        }
        Db::Postgres(pool) => {
            let rows = sqlx::query("SELECT to_char(occurred_at, 'YYYY-MM') AS month, currency, record_type, amount::text AS amount FROM cash_transactions WHERE workspace_id = $1 AND deleted_at IS NULL AND state = 'posted' AND occurred_at >= $2::timestamptz AND occurred_at <= $3::timestamptz ORDER BY 1, 2, 3")
                .bind(workspace)
                .bind(&from)
                .bind(&to)
                .fetch_all(pool)
                .await
                .map_err(storage)?;
            rows.iter()
                .map(|row| {
                    Ok((
                        ft_store::rows::get_str(row, "month")?,
                        ft_store::rows::get_opt_str(row, "currency")?,
                        ft_store::rows::get_str(row, "record_type")?,
                        ft_store::rows::get_str(row, "amount")?,
                    ))
                })
                .collect::<FtResult<Vec<_>>>()?
        }
    };
    type Bucket = ((String, Option<String>, String), i64, ft_core::money::Money);
    let mut buckets: Vec<Bucket> = Vec::new();
    for (month, currency, record_type, amount) in rows {
        let key = (month, currency, record_type);
        let value = Money::parse(&amount)?;
        match buckets.last_mut() {
            Some((last_key, count, total)) if *last_key == key => {
                *count += 1;
                *total = ft_core::money::Money::from_decimal(total.decimal() + value.decimal())?;
            }
            _ => buckets.push((key, 1, value)),
        }
    }
    let buckets: Vec<Value> = buckets
        .into_iter()
        .map(|((month, currency, record_type), count, total)| {
            json!({
                "month": month,
                "currency": currency,
                "record_type": record_type,
                "rows": count,
                "total": total.canonical_text(),
            })
        })
        .collect();
    Ok(json!({ "from": from, "to": to, "buckets": buckets }))
}

fn conflict_or_storage(error: sqlx::Error) -> FtError {
    if crate::cash::is_unique_violation(&error) {
        FtError::conflict("funding_relation_exists")
    } else {
        storage(error)
    }
}

fn storage(error: sqlx::Error) -> FtError {
    crate::cash::storage(error)
}
