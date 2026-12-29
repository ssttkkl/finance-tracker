//! 在调用方持有的账本快照中筛选投资流水。只读取排序和筛选需要的列。
use ft_core::{
    investment::{Event, Inputs, Page, Selection},
    FtError, FtResult, LedgerTime,
};
use futures_util::{TryStream, TryStreamExt};
use sqlx::{Postgres, Sqlite, Transaction};

const INDEX: &str = "SELECT CAST(e.id AS BIGINT), CAST(e.occurred_at AS TEXT),
    CAST(e.account_id AS BIGINT), a.type, e.record_type, e.from_ticker, e.to_ticker
    FROM investment_events e JOIN accounts a
    ON a.workspace_id=e.workspace_id AND a.id=e.account_id
    WHERE e.workspace_id=$1 AND a.type IN ('security','crypto')";
type IndexRow = (i64, String, i64, String, String, String, String);

async fn select(
    mut page: Page,
    mut rows: impl TryStream<Ok = IndexRow, Error = sqlx::Error> + Unpin,
) -> FtResult<Selection> {
    while let Some((id, at, account_id, account_type, record_type, from, to)) = rows
        .try_next()
        .await
        .map_err(|_| FtError::new(503, "storage_unavailable"))?
    {
        page.consider(Event {
            id,
            occurred: LedgerTime::parse_stored_text(&at)
                .map_err(|_| FtError::internal("storage_decode_failed"))?,
            account_id,
            account_type: &account_type,
            record_type: &record_type,
            from_ticker: &from,
            to_ticker: &to,
        });
    }
    page.finish()
}

pub async fn sqlite_page(
    tx: &mut Transaction<'_, Sqlite>,
    workspace: &str,
    version: i64,
    inputs: Inputs,
) -> FtResult<Selection> {
    let page = inputs.start(workspace, version)?;
    select(page, sqlx::query_as(INDEX).bind(workspace).fetch(&mut **tx)).await
}

pub async fn postgres_page(
    tx: &mut Transaction<'_, Postgres>,
    workspace: &str,
    version: i64,
    inputs: Inputs,
) -> FtResult<Selection> {
    let page = inputs.start(workspace, version)?;
    select(page, sqlx::query_as(INDEX).bind(workspace).fetch(&mut **tx)).await
}
