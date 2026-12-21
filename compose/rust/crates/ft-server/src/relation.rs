//! 在导入事务内为单账户流水生成待处理建议。人工关联使用同一套端点校验。
use crate::workspace_access::WorkspaceTx;
use ft_core::{
    cash::{
        graph::{self, Part},
        projection::Kind,
        Amount,
    },
    FtError, FtResult, LedgerTime,
};
use serde_json::json;
use std::collections::BTreeMap;

mod decision;
mod transfers;
pub use decision::decide;
pub(crate) use decision::{merge, set_state};

struct Side {
    part: Part,
    revision: i64,
    account_number: String,
    account_attrs: String,
    counterparty: String,
    occurred: LedgerTime,
}

const DAY: i64 = 86_400_000_000;
const REFUND_WINDOW: i64 = 30 * DAY;

// 这里只处理独立、完整的正式流水，已参与关联或投资划转的组成项不可再用。
const ELIGIBLE: &str = "SELECT CAST(t.id AS BIGINT), t.row_revision, t.record_type, t.record_subtype,
    CAST(t.amount AS TEXT), t.counterparty, CAST(t.occurred_at AS TEXT),
    CAST(c.id AS BIGINT), CAST(c.account_id AS BIGINT), c.currency, CAST(c.amount AS TEXT), t.source_type,
      CASE WHEN t.record_type='refund' THEN CAST(t.relation_metadata AS TEXT) ELSE NULL END,
      t.counterparty_account, CAST(t.counterparty_account_attrs AS TEXT)
    FROM cash_transactions t JOIN cash_transaction_components c
      ON c.workspace_id=t.workspace_id AND c.cash_transaction_id=t.id AND c.ordinal=0
    JOIN accounts a ON a.workspace_id=t.workspace_id AND a.id=t.account_id AND a.active
    WHERE t.workspace_id=$1 AND t.deleted_at IS NULL AND t.record_origin IN ('legacy','import')
      AND t.state='posted' AND t.cash_granularity='atomic' AND t.account_id=c.account_id
      AND upper(c.currency)=upper(t.currency) AND t.amount IS NOT NULL AND c.amount IS NOT NULL
      AND t.occurred_at IS NOT NULL
      AND NOT EXISTS (SELECT 1 FROM transaction_relations r WHERE r.workspace_id=t.workspace_id
          AND r.active AND (r.primary_transaction_id=t.id OR r.secondary_transaction_id=t.id))
      AND NOT EXISTS (SELECT 1 FROM cash_investment_funding_relations f WHERE f.workspace_id=c.workspace_id
          AND f.cash_transaction_component_id=c.id AND f.status='accepted' AND f.active_slot='active')";

type Row = (
    i64,
    i64,
    String,
    String,
    String,
    String,
    String,
    i64,
    i64,
    String,
    String,
    Option<String>,
    Option<String>,
    String,
    String,
);

fn decode(row: Row) -> FtResult<Option<Side>> {
    let (
        parent,
        revision,
        record_type,
        subtype,
        raw,
        counterparty,
        time,
        id,
        account,
        currency,
        component,
        source,
        meta,
        account_number,
        account_attrs,
    ) = row;
    let amount = Amount::from_fact(&raw)?;
    if amount.is_zero()
        || amount != Amount::from_fact(&component)?
        || !graph::valid_record_type(Some(&record_type), Some(&subtype))
    {
        return Ok(None);
    }
    if record_type == "refund"
        && amount.negative()
        && !original_expense(
            source.as_deref().unwrap_or_default(),
            meta.as_deref().unwrap_or_default(),
        )
    {
        return Ok(None);
    }
    let Ok(occurred) = LedgerTime::parse_stored_text(&time) else {
        return Ok(None);
    };
    Ok(Some(Side {
        part: Part {
            id,
            parent,
            account,
            currency,
            amount,
            record_type,
            subtype,
        },
        revision,
        account_number,
        account_attrs,
        counterparty,
        occurred,
    }))
}

// 仅微信明确标记为原支出的负向退款能作为自动发现的消费端。
fn original_expense(source: &str, raw: &str) -> bool {
    if source != "wechat" {
        return false;
    }
    let Ok(meta) = serde_json::from_str::<serde_json::Value>(raw) else {
        return false;
    };
    if meta["_wechat_direction"] != "支出" {
        return false;
    }
    let Some(status) = meta["platform_status"].as_str().map(str::trim) else {
        return false;
    };
    if matches!(status, "已全额退款" | "对方已退还") {
        return true;
    }
    // 微信状态可在金额前后带说明。这里仅识别金额起始，实际抵扣金额取现金组成项。
    let spaces = |c: char| c.is_ascii_whitespace() || c == '\u{b}';
    status.split("已退款").skip(1).any(|suffix| {
        let after_bracket = suffix
            .strip_prefix(['(', '（'])
            .unwrap_or(suffix)
            .trim_start_matches(spaces);
        let amount = after_bracket
            .strip_prefix('¥')
            .unwrap_or(after_bracket)
            .trim_start_matches(spaces);
        amount.as_bytes().first().is_some_and(u8::is_ascii_digit)
    })
}

#[derive(Clone, PartialEq, Eq, PartialOrd, Ord)]
struct Key {
    kind: Kind,
    negative: bool,
    amount: Amount,
    currency: String,
    account: Option<i64>,
    counterparty: String,
}

impl Side {
    fn key(&self) -> Option<Key> {
        let negative = self.part.amount.negative();
        let counterparty = self.counterparty.trim().to_lowercase();
        let kind = match (self.part.record_type.as_str(), negative) {
            ("consumption" | "investment_out", true) | ("refund", _)
                if !counterparty.is_empty() =>
            {
                Kind::RefundOffset
            }
            ("transfer_in" | "withdrawal_in" | "fx_in", false)
            | ("transfer_out" | "withdrawal_out" | "fx_out", true)
            | ("repayment", _) => Kind::TransferPair,
            _ => return None,
        };
        Some(Key {
            kind,
            negative,
            amount: self.part.amount.magnitude(),
            currency: self.part.currency.to_ascii_uppercase(),
            account: (kind == Kind::RefundOffset).then_some(self.part.account),
            counterparty,
        })
    }
}

// 只保留本批可能用到的方向和金额，在有序时间范围内查找对侧。
type Index = BTreeMap<Key, BTreeMap<(i64, i64), Side>>;
async fn scan(
    tx: &mut WorkspaceTx,
    workspace: &str,
    ids: &[i64],
    transfers: &mut transfers::Transfers,
) -> FtResult<(BTreeMap<i64, (Key, i64)>, Index)> {
    let filter = match tx {
        WorkspaceTx::Sqlite(_) => "t.id IN (SELECT value FROM json_each($2))",
        WorkspaceTx::Postgres(_) => {
            "t.id IN (SELECT CAST(value AS BIGINT) FROM json_array_elements_text($2::json))"
        }
    };
    let sql = format!("{ELIGIBLE} AND {filter}");
    let raw = json!(ids).to_string();
    let rows = match tx {
        WorkspaceTx::Sqlite(db) => {
            sqlx::query_as::<_, Row>(sqlx::AssertSqlSafe(sql))
                .bind(workspace)
                .bind(&raw)
                .fetch_all(&mut **db)
                .await
        }
        WorkspaceTx::Postgres(db) => {
            sqlx::query_as::<_, Row>(sqlx::AssertSqlSafe(sql))
                .bind(workspace)
                .bind(&raw)
                .fetch_all(&mut **db)
                .await
        }
    }
    .map_err(storage)?;
    let mut index = Index::new();
    let mut anchors = BTreeMap::new();
    let mut low = i64::MAX;
    let mut high = i64::MIN;
    for row in rows {
        let Some(side) = decode(row)? else { continue };
        let Some(mut key) = side.key() else { continue };
        let time = side.occurred.micros();
        low = low.min(time);
        high = high.max(time);
        if key.kind == Kind::TransferPair {
            transfers.track(side, true);
            continue;
        }
        anchors.insert(side.part.parent, (key.clone(), time));
        index
            .entry(key.clone())
            .or_default()
            .insert((time, side.part.parent), side);
        key.negative = !key.negative;
        index.entry(key).or_default();
    }
    if low > high {
        return Ok((anchors, index));
    }
    // 两种落库时间格式允许带时区。数据库粗筛为时区偏移和日期分隔符各多留一天，精确窗口统一在 UTC 下判断。
    let first = LedgerTime::parse_stored_text("0001-01-01T00:00:00Z")?.micros();
    let last = LedgerTime::parse_stored_text("9999-12-31T23:59:59.999999Z")?.micros();
    let start = LedgerTime::from_micros((low - REFUND_WINDOW - 2 * DAY).max(first))?.sqlite_text();
    let end = LedgerTime::from_micros((high + REFUND_WINDOW + 2 * DAY).min(last))?.sqlite_text();
    let range = match tx {
        WorkspaceTx::Sqlite(_) => "t.occurred_at BETWEEN $3 AND $4",
        WorkspaceTx::Postgres(_) => "t.occurred_at BETWEEN $3::timestamptz AND $4::timestamptz",
    };
    let sql = format!("{ELIGIBLE} AND t.id>$2 AND {range} ORDER BY t.id LIMIT 512");
    let mut last = 0i64;
    loop {
        macro_rules! page {
            ($db:expr) => {
                sqlx::query_as::<_, Row>(sqlx::AssertSqlSafe(sql.as_str()))
                    .bind(workspace)
                    .bind(last)
                    .bind(&start)
                    .bind(&end)
                    .fetch_all(&mut **$db)
                    .await
            };
        }
        let rows = match tx {
            WorkspaceTx::Sqlite(db) => page!(db),
            WorkspaceTx::Postgres(db) => page!(db),
        }
        .map_err(storage)?;
        let done = rows.len() < 512;
        for row in rows {
            last = row.0;
            let Some(side) = decode(row)? else { continue };
            let Some(key) = side.key() else { continue };
            if key.kind == Kind::TransferPair {
                transfers.track(side, false);
            } else if let Some(bucket) = index.get_mut(&key) {
                bucket.insert((side.occurred.micros(), last), side);
            }
        }
        if done {
            break;
        }
    }
    Ok((anchors, index))
}

/// 更新来源后，自动建议必须重新取证。已决定的关联与手工方案保持原样。
pub(crate) async fn retire_suggestions(
    tx: &mut WorkspaceTx,
    workspace: &str,
    transaction: i64,
) -> FtResult<()> {
    const SQL: &str = "SELECT CAST(id AS BIGINT) FROM transaction_relations
        WHERE workspace_id=$1 AND (primary_transaction_id=$2 OR secondary_transaction_id=$2)
          AND active AND state='draft' AND created_by='matcher' AND decision_source='rule'
          AND decision_group_id IS NULL";
    macro_rules! suggestions {
        ($db:expr) => {
            sqlx::query_scalar::<_, i64>(SQL)
                .bind(workspace)
                .bind(transaction)
                .fetch_all(&mut **$db)
                .await
                .map_err(storage)?
        };
    }
    let ids = match tx {
        WorkspaceTx::Sqlite(db) => suggestions!(db),
        WorkspaceTx::Postgres(db) => suggestions!(db),
    };
    for id in ids {
        let id = id.to_string();
        let changed = tx.execute(
            "UPDATE transaction_relations SET active=false,row_revision=row_revision+1
             WHERE workspace_id=$1 AND id=CAST(CAST($2 AS TEXT) AS BIGINT) AND row_revision<9223372036854775807",
            &[workspace, &id],
        ).await?;
        if changed != 1 {
            return Err(FtError::conflict("plan_changed"));
        }
        tx.execute(
            "UPDATE cash_relation_candidates SET validity='stale'
             WHERE workspace_id=$1 AND relation_id=CAST(CAST($2 AS TEXT) AS BIGINT) AND validity='valid'",
            &[workspace, &id],
        ).await?;
    }
    Ok(())
}

pub(crate) async fn match_transactions(
    tx: &mut WorkspaceTx,
    workspace: &str,
    ids: &[i64],
) -> FtResult<Vec<i64>> {
    if ids.is_empty() {
        return Ok(Vec::new());
    }
    let mut transfers = transfers::Transfers::default();
    let (anchors, mut index) = scan(tx, workspace, ids, &mut transfers).await?;
    let mut created = transfers.suggest(tx, workspace).await?;
    for id in ids {
        let Some((key, time)) = anchors.get(id) else {
            continue;
        };
        let time = *time;
        let Some(side) = index.get(key).and_then(|b| b.get(&(time, *id))) else {
            continue;
        };
        let mut opposite = key.clone();
        opposite.negative = !key.negative;
        let window = REFUND_WINDOW;
        let (lo, hi) = if key.negative {
            (time, time + window)
        } else {
            (time - window, time)
        };
        let Some(bucket) = index.get(&opposite) else {
            continue;
        };
        let mut candidates = bucket.range((lo, 0)..=(hi, i64::MAX));
        // 延续单对建议的先后顺序。相同时间只按 ID 稳定排序，不据此自动确认。
        let candidate = if key.negative {
            candidates.next()
        } else {
            candidates
                .next_back()
                .and_then(|((at, _), _)| bucket.range((*at, 0)..).next())
        };
        let Some((&position, other)) = candidate else {
            continue;
        };
        let (primary, secondary) = if key.negative {
            (side, other)
        } else {
            (other, side)
        };
        let Ok(edge) = graph::propose(key.kind, &primary.part, &secondary.part) else {
            continue;
        };
        let relation = persist_relation(
            tx,
            workspace,
            "refund_offset",
            primary,
            secondary,
            &edge.roles.0,
            &edge.roles.1,
        )
        .await?;
        index.get_mut(key).and_then(|b| b.remove(&(time, *id)));
        index.get_mut(&opposite).and_then(|b| b.remove(&position));
        created.push(relation);
    }
    Ok(created)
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
        "amount": primary.part.amount.magnitude().to_string(),
        "gap_days": (secondary.occurred.micros()-primary.occurred.micros()) / DAY,
    })
    .to_string();
    let now = LedgerTime::now();
    let relation_id = match tx {
        WorkspaceTx::Sqlite(conn) => sqlx::query_scalar::<_, i64>(
            "INSERT INTO transaction_relations (workspace_id, kind, primary_transaction_id, secondary_transaction_id, anchor_transaction_id, primary_component_id, secondary_component_id, anchor_component_id, primary_role, secondary_role, applied_amount, created_by, created_at, state, active, evidence, row_revision, decision_source) VALUES (?1, ?2, ?3, ?4, ?3, ?5, ?6, ?5, ?7, ?8, ?9, 'matcher', ?10, 'draft', 1, ?11, 1, 'rule') RETURNING id",
        )
        .bind(workspace)
        .bind(kind)
        .bind(primary.part.parent)
        .bind(secondary.part.parent)
        .bind(primary.part.id)
        .bind(secondary.part.id)
        .bind(primary_role)
        .bind(secondary_role)
        .bind(primary.part.amount.magnitude().to_string())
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
        .bind(primary.part.parent)
        .bind(secondary.part.parent)
        .bind(primary.part.id)
        .bind(secondary.part.id)
        .bind(primary_role)
        .bind(secondary_role)
        .bind(primary.part.amount.magnitude().to_string())
        .bind(now.sqlite_text())
        .bind(&evidence)
        .fetch_one(&mut **conn)
        .await
        .map_err(storage)?,
    };
    for side in [primary, secondary] {
        match tx {
            WorkspaceTx::Sqlite(conn) => {
                sqlx::query("INSERT INTO cash_relation_candidates (workspace_id, relation_id, candidate_transaction_id, candidate_component_id, expected_row_revision, evidence, validity) VALUES (?1, ?2, ?3, ?4, ?5, ?6, 'valid')")
                    .bind(workspace)
                    .bind(relation_id)
                    .bind(side.part.parent)
                    .bind(side.part.id)
                    .bind(side.revision)
                    .bind(&evidence)
                    .execute(&mut **conn)
                    .await
                    .map_err(storage)?;
            }
            WorkspaceTx::Postgres(conn) => {
                sqlx::query("INSERT INTO cash_relation_candidates (workspace_id, relation_id, candidate_transaction_id, candidate_component_id, expected_row_revision, evidence, validity) VALUES ($1, $2, $3, $4, $5, $6::json, 'valid')")
                    .bind(workspace)
                    .bind(relation_id)
                    .bind(side.part.parent)
                    .bind(side.part.id)
                    .bind(side.revision)
                    .bind(&evidence)
                    .execute(&mut **conn)
                    .await
                    .map_err(storage)?;
            }
        }
    }
    Ok(relation_id)
}

fn storage(error: sqlx::Error) -> FtError {
    crate::cash::storage(error)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn wechat_original_expense_evidence() {
        let valid = |status: &str| {
            original_expense(
                "wechat",
                &json!({"platform_status":status,"_wechat_direction":"支出"}).to_string(),
            )
        };
        for status in [
            "已全额退款",
            "对方已退还",
            "已退款(¥\t18.00)",
            "已退款¥18",
            "已完成，已退款（¥18.00）至零钱",
        ] {
            assert!(valid(status), "{status}");
        }
        for status in [
            "退款处理中",
            "已退款",
            "已退款(¥　18.00)",
            "已退款¥¥18",
            "已退款　18",
        ] {
            assert!(!valid(status), "{status}");
        }
    }
}
