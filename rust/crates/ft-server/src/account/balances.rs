use super::*;
use ft_contracts::cash_ledger::{CashAccountBalance, CashAccountDetails};
use ft_core::cash::{graph, Amount};
use futures_util::TryStreamExt;
use std::collections::BTreeMap;

// 已确认的同笔支付按分项连接，同一父流水的其他分项仍各自计入余额。
const MIRRORS: &str = "
    WITH eligible AS MATERIALIZED (
        SELECT c.id FROM cash_transaction_components c JOIN cash_transactions t
          ON t.workspace_id=c.workspace_id AND t.id=c.cash_transaction_id
        WHERE c.workspace_id=$1 AND c.account_id=$2 AND t.state='posted' AND t.deleted_at IS NULL
    )
    SELECT CAST(primary_component_id AS BIGINT), CAST(secondary_component_id AS BIGINT)
    FROM transaction_relations
    WHERE workspace_id=$1 AND kind='payment_mirror' AND active AND state='confirmed'
      AND primary_component_id IN (SELECT id FROM eligible)
      AND secondary_component_id IN (SELECT id FROM eligible)";

// 组成项已记入对应账户，不能再累加父金额。早期单笔流水可能没有组成项。
const BALANCES: &str = "
    SELECT CAST(c.id AS BIGINT), CASE WHEN c.id IS NULL THEN t.currency ELSE c.currency END,
           CAST(CASE WHEN c.id IS NULL THEN t.amount ELSE c.amount END AS TEXT)
    FROM cash_transactions t
    LEFT JOIN cash_transaction_components c
      ON c.workspace_id=t.workspace_id AND c.cash_transaction_id=t.id
    WHERE t.workspace_id=$1 AND t.state='posted' AND t.deleted_at IS NULL
      AND (c.account_id=$2 OR (c.id IS NULL AND t.account_id=$2 AND t.cash_granularity='atomic'))
      AND (t.record_origin IN ('manual','manual_transfer')
           OR t.record_subtype='internal_account_transfer'
           OR COALESCE(t.record_type,'other') NOT IN ('transfer_in','transfer_out'))";

fn balance_text(amount: Amount) -> String {
    let value = amount.to_string();
    match value.split_once('.') {
        None => format!("{value}.00"),
        Some((_, digits)) if digits.len() == 1 => format!("{value}0"),
        _ => value,
    }
}

pub async fn details(
    state: &AppState,
    access: &WorkspaceAccess,
    id: i64,
) -> FtResult<CashAccountDetails> {
    let (mut tx, _, can_write) = access.begin_read_with_role(state).await?;
    let account = current(&mut tx, &access.workspace, id, can_write).await?;
    let mut totals = BTreeMap::<String, Amount>::new();
    macro_rules! accumulate {
        ($db:expr) => {{
            let links = sqlx::query_as::<_, (i64, i64)>(MIRRORS)
                .bind(&access.workspace)
                .bind(id)
                .fetch_all(&mut **$db)
                .await
                .map_err(storage)?;
            let groups = graph::representatives(links.iter().map(|p| p.0), links.iter().copied());
            let mut counted = BTreeMap::new();
            let mut rows = sqlx::query_as::<_, (Option<i64>, String, String)>(BALANCES)
                .bind(&access.workspace)
                .bind(id)
                .fetch(&mut **$db);
            while let Some((part, mut currency, raw)) = rows.try_next().await.map_err(storage)? {
                currency.make_ascii_uppercase();
                let amount = Amount::from_fact(&raw)?;
                if let Some(group) = part.and_then(|p| groups.get(&p)) {
                    if let Some((unit, value)) = counted.get(group) {
                        if unit != &currency || value != &amount {
                            return Err(FtError::internal("relation_amount_invalid"));
                        }
                        continue;
                    }
                    counted.insert(*group, (currency.clone(), amount.clone()));
                }
                *totals.entry(currency).or_default() += &amount;
            }
        }};
    }
    match &mut tx {
        WorkspaceTx::Sqlite(db) => accumulate!(db),
        WorkspaceTx::Postgres(db) => accumulate!(db),
    }
    tx.commit().await?;
    access.recheck_editability(state, can_write).await?;
    let balances = totals
        .into_iter()
        .map(|(currency, amount)| CashAccountBalance {
            name: account.name.clone(),
            r#type: account.r#type.clone(),
            active: account.active,
            currency,
            balance: balance_text(amount),
        })
        .collect();
    Ok(CashAccountDetails { account, balances })
}
