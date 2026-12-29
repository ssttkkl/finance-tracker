use super::evidence::source_snapshot;
use crate::{
    cash::storage,
    cash_page::funding_evidence,
    state::AppState,
    workspace_access::{WorkspaceAccess, WorkspaceTx},
};
use ft_contracts::{cash_ledger::AccountReference, investment::*};
use ft_core::{cash::Amount, FtError, FtResult, LedgerTime};
use ft_store::rows::{get_bool, get_i64, get_opt_str, get_str};
use sqlx::Row;

fn missing() -> FtError {
    FtError::not_found("not_found")
}

fn instant(text: &str) -> FtResult<String> {
    let time = LedgerTime::parse_stored_text(text)
        .map_err(|_| FtError::internal("storage_decode_failed"))?;
    Ok(time
        .utc()
        .to_rfc3339_opts(chrono::SecondsFormat::AutoSi, false))
}

fn quantity(raw: Option<String>) -> FtResult<Option<String>> {
    raw.map(|raw| {
        let amount = Amount::from_fact(&raw)?.to_string();
        let (integer, fraction) = amount.split_once('.').unwrap_or((&amount, ""));
        Ok(format!("{integer}.{fraction:0<18}"))
    })
    .transpose()
}

fn decode<R: Row>(row: &R) -> FtResult<(i64, InvestmentEvidence)>
where
    for<'a> String: sqlx::Decode<'a, R::Database> + sqlx::Type<R::Database>,
    for<'a> Option<String>: sqlx::Decode<'a, R::Database> + sqlx::Type<R::Database>,
    for<'a> i64: sqlx::Decode<'a, R::Database> + sqlx::Type<R::Database>,
    for<'a> i32: sqlx::Decode<'a, R::Database> + sqlx::Type<R::Database>,
    for<'a> bool: sqlx::Decode<'a, R::Database> + sqlx::Type<R::Database>,
    for<'a> &'a str: sqlx::ColumnIndex<R>,
{
    let id = get_i64(row, "id")?;
    let source_type = get_opt_str(row, "source_type")?;
    let record_id = get_str(row, "record_id")?;
    let event_id = match source_type.as_deref() {
        None | Some("") => format!("ledger:{id}"),
        Some(source) => format!("{source}:{record_id}"),
    };
    let asset = |ticker, amount| -> FtResult<InvestmentAsset> {
        Ok(InvestmentAsset {
            ticker: get_opt_str(row, ticker)?.filter(|v| !v.is_empty()),
            amount: quantity(get_opt_str(row, amount)?)?,
        })
    };
    let event = InvestmentEvent {
        event_id,
        source_type,
        record_id,
        occurred_at: instant(&get_str(row, "occurred_at")?)?,
        account: AccountReference {
            id: get_i64(row, "account_id")?,
            name: get_str(row, "name")?,
            r#type: get_str(row, "type")?,
            active: get_bool(row, "active")?,
            currencies: None,
        },
        record_type: get_str(row, "record_type")?,
        record_subtype: get_str(row, "record_subtype")?,
        currency: get_str(row, "currency")?,
        note: get_str(row, "note")?,
        from_asset: asset("from_ticker", "from_amount")?,
        to_asset: asset("to_ticker", "to_amount")?,
        commission: InvestmentCommission {
            amount: quantity(get_opt_str(row, "commission")?)?,
            asset: get_opt_str(row, "commission_asset")?.filter(|v| !v.is_empty()),
        },
        relations: vec![],
    };
    let snapshot = source_snapshot(get_opt_str(row, "source_payload")?.as_deref());
    Ok((
        id,
        InvestmentEvidence {
            data_version: 0,
            event,
            source_snapshot: snapshot,
            relations: vec![],
        },
    ))
}

async fn relations(tx: &mut WorkspaceTx, w: &str, id: i64) -> FtResult<Vec<InvestmentRelation>> {
    const QUERY:&str = "SELECT r.direction,r.rule_id,CAST(a.id AS BIGINT),a.name,a.type,a.active,
        c.amount,c.currency,CAST(t.occurred_at AS TEXT),t.counterparty,t.note,t.source_type,t.record_id,CAST(r.evidence AS TEXT)
        FROM cash_investment_funding_relations r JOIN cash_transaction_components c
          ON c.workspace_id=r.workspace_id AND c.id=r.cash_transaction_component_id
        JOIN accounts a ON a.workspace_id=c.workspace_id AND a.id=c.account_id
        JOIN cash_transactions t ON t.workspace_id=c.workspace_id AND t.id=c.cash_transaction_id AND t.deleted_at IS NULL
        WHERE r.workspace_id=$1 AND r.investment_event_id=$2 AND r.status='accepted' AND r.active_slot='active'
        ORDER BY r.id";
    type Related = (
        String,
        String,
        i64,
        String,
        String,
        bool,
        String,
        String,
        String,
        String,
        String,
        Option<String>,
        String,
        String,
    );
    let rows: Vec<Related> = match tx {
        WorkspaceTx::Sqlite(db) => {
            sqlx::query_as(QUERY)
                .bind(w)
                .bind(id)
                .fetch_all(&mut **db)
                .await
        }
        WorkspaceTx::Postgres(db) => {
            sqlx::query_as(QUERY)
                .bind(w)
                .bind(id)
                .fetch_all(&mut **db)
                .await
        }
    }
    .map_err(storage)?;
    let mut result = Vec::with_capacity(rows.len());
    for (
        direction,
        rule_id,
        id,
        name,
        kind,
        active,
        amount,
        cash_currency,
        time,
        cash_counterparty,
        cash_note,
        cash_source_type,
        cash_record_id,
        raw,
    ) in rows
    {
        let safe = funding_evidence(&raw)?;
        let evidence = serde_json::from_str(
            &serde_json::to_string(&safe)
                .map_err(|_| FtError::internal("storage_decode_failed"))?,
        )
        .map_err(|_| FtError::internal("storage_decode_failed"))?;
        result.push(InvestmentRelation {
            kind: "cash_investment_funding".into(),
            status: "accepted".into(),
            direction,
            rule_id,
            cash_account: AccountReference {
                id,
                name,
                r#type: kind,
                active,
                currencies: None,
            },
            cash_amount: Amount::from_fact(&amount)?.to_string(),
            cash_currency,
            cash_occurred_at: instant(&time)?,
            cash_counterparty,
            cash_note,
            cash_source_type,
            cash_record_id,
            evidence,
        });
    }
    Ok(result)
}

pub(crate) async fn evidence(
    state: &AppState,
    access: &WorkspaceAccess,
    identity: &str,
) -> FtResult<InvestmentEvidence> {
    let (source, record) = identity
        .split_once(':')
        .filter(|(s, r)| !s.is_empty() && !r.is_empty() && !identity.contains('\0'))
        .ok_or_else(missing)?;
    let (mut tx, version) = access.begin_read(state).await?;
    macro_rules! read {
        ($db:expr,$condition:literal,$($arg:expr),+) => {{
            let row=sqlx::query(concat!("SELECT e.id,e.account_id,a.name,a.type,a.active,
                e.source_type,e.record_id,CAST(e.source_payload AS TEXT) AS source_payload,
                CAST(e.occurred_at AS TEXT) AS occurred_at,e.record_type,e.record_subtype,e.currency,e.note,
                e.from_ticker,e.from_amount,e.to_ticker,e.to_amount,e.commission,e.commission_asset
                FROM investment_events e JOIN accounts a ON a.workspace_id=e.workspace_id AND a.id=e.account_id
                WHERE e.workspace_id=$1 AND ",$condition))
                .bind(&access.workspace)$(.bind($arg))+.fetch_optional(&mut **$db).await.map_err(storage)?
                .ok_or_else(missing)?;
            decode(&row)?
        }};
    }
    macro_rules! find {
        ($db:expr) => {{
            if source == "ledger" {
                let id = record.parse::<i64>().map_err(|_| missing())?;
                if id <= 0 || id.to_string() != record {
                    return Err(missing());
                }
                read!(
                    $db,
                    "e.id=$2 AND (e.source_type IS NULL OR e.source_type='')",
                    id
                )
            } else {
                read!($db, "e.source_type=$2 AND e.record_id=$3", source, record)
            }
        }};
    }
    let (id, mut detail) = match &mut tx {
        WorkspaceTx::Sqlite(db) => find!(db),
        WorkspaceTx::Postgres(db) => find!(db),
    };
    detail.data_version = version;
    detail.relations = relations(&mut tx, &access.workspace, id).await?;
    detail.event.relations = detail.relations.clone();
    tx.commit().await?;
    let (check, _) = access.begin_read(state).await?;
    check.commit().await?;
    Ok(detail)
}
