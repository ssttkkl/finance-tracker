use super::*;
use ft_contracts::cash_ledger::{CashAccountBalance, CashAccountDetails, CashAccountView};
use ft_core::cash::Amount;
use futures_util::TryStreamExt;
use std::collections::BTreeMap;

// 组成项已记入对应账户，不能再累加父金额。早期单笔流水可能没有组成项。
const BALANCES: &str = "
    SELECT CASE WHEN c.id IS NULL THEN t.currency ELSE c.currency END,
           CAST(CASE WHEN c.id IS NULL THEN t.amount ELSE c.amount END AS TEXT)
    FROM cash_transactions t
    LEFT JOIN cash_transaction_components c
      ON c.workspace_id=t.workspace_id AND c.cash_transaction_id=t.id
    WHERE t.workspace_id=$1 AND t.state='posted' AND t.deleted_at IS NULL
      AND (c.account_id=$2 OR (c.id IS NULL AND t.account_id=$2 AND t.cash_granularity='atomic'))
      AND (t.record_origin IN ('manual','manual_transfer')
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
    let account: CashAccountView =
        serde_json::from_value(current(&mut tx, &access.workspace, id, can_write).await?)
            .map_err(|_| FtError::internal("storage_decode_failed"))?;
    let mut totals = BTreeMap::<String, Amount>::new();
    macro_rules! accumulate {
        ($db:expr) => {{
            let mut rows = sqlx::query_as::<_, (String, String)>(BALANCES)
                .bind(&access.workspace)
                .bind(id)
                .fetch(&mut **$db);
            while let Some((currency, raw)) = rows.try_next().await.map_err(storage)? {
                *totals.entry(currency).or_default() += &Amount::from_fact(&raw)?;
            }
        }};
    }
    match &mut tx {
        WorkspaceTx::Sqlite(db) => accumulate!(db),
        WorkspaceTx::Postgres(db) => accumulate!(db),
    }
    tx.commit().await?;
    let (check, _, writable) = access.begin_read_with_role(state).await?;
    check.commit().await?;
    if can_write != writable {
        return Err(FtError::conflict("workspace_conflict"));
    }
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
