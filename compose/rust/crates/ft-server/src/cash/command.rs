use super::{replay, storage, Replay, WorkspaceAccess, WorkspaceTx};
use crate::state::AppState;
use axum::http::HeaderMap;
use chrono::{Datelike, Timelike};
use ft_contracts::cash_ledger::{CashCreationOutcome, CashCreationReceipt, ManualCashCommand};
use ft_core::{cash::Amount, json::canonical_digest, FtError, FtResult, LedgerTime};
use serde_json::{json, Value};

mod transfer;
pub use transfer::transfer;

fn invalid(code: &'static str) -> FtError {
    FtError::bad_request(code).with_details(json!({"commit_state":"not_committed"}))
}

pub async fn command(
    state: &AppState,
    access: &WorkspaceAccess,
    headers: &HeaderMap,
    key: &str,
    body: Value,
) -> FtResult<Value> {
    let [id] = accounts(headers)?;
    let digest = canonical_digest(&json!({"account_id":id,"body":body}));
    let manual = [
        "category_id",
        "note",
        "counterparty",
        "counterparty_account",
        "counterparty_account_attrs",
    ]
    .into_iter()
    .filter(|field| body.get(*field).is_some())
    .collect::<Vec<_>>();
    let manual = json!(manual).to_string();
    let input: ManualCashCommand =
        serde_json::from_value(body).map_err(|_| invalid("invalid_record"))?;
    let w = &access.workspace;
    let user = &access.user_id;
    let mut tx = access.begin_write(state).await?;
    if let Some(saved) = replay(
        &mut tx,
        w,
        user,
        key,
        Replay::Creation("cash_create_manual", &digest),
    )
    .await?
    {
        return Ok(saved);
    }
    let row = Row::validate(&input)?;
    let valid = eligible_account_kind(&mut tx, w, id, &input.account_name, &input.currency)
        .await?
        .is_some();
    if valid {
        if let Some(category) = &input.category_id {
            check_category(&mut tx, w, category).await?;
        }
    }
    let now = LedgerTime::now()
        .utc()
        .to_rfc3339_opts(chrono::SecondsFormat::Micros, true);
    let transaction = if valid {
        let entry = uuid::Uuid::new_v4().to_string();
        let write = EntryWrite {
            workspace: w,
            now: &now,
            entry: &entry,
            manual: &manual,
            pair: None,
        };
        Some(write.insert(&mut tx, &input, id, &row, true).await?.0)
    } else {
        None
    };
    let receipt = finish(
        &mut tx,
        access,
        key,
        &digest,
        &now,
        transaction,
        "cash_create_manual",
    )
    .await?;
    tx.commit().await?;
    Ok(receipt)
}

fn accounts<const N: usize>(headers: &HeaderMap) -> FtResult<[i64; N]> {
    if !headers.contains_key("x-ft-workspace-id") {
        return Err(FtError::forbidden("workspace_access_denied"));
    }
    let mut header = headers.get_all("x-ft-account-ids").iter();
    let raw = header
        .next()
        .and_then(|h| h.to_str().ok())
        .filter(|_| header.next().is_none())
        .ok_or_else(|| invalid("invalid_account"))?;
    let mut parts = raw.split(',');
    let mut ids = [0; N];
    for id in &mut ids {
        *id = parts
            .next()
            .and_then(|s| s.parse().ok())
            .filter(|x| *x > 0)
            .ok_or_else(|| invalid("invalid_account"))?;
    }
    if parts.next().is_some() {
        return Err(invalid("invalid_account"));
    }
    Ok(ids)
}

struct EntryWrite<'a> {
    workspace: &'a str,
    now: &'a str,
    entry: &'a str,
    manual: &'a str,
    pair: Option<&'a str>,
}

impl EntryWrite<'_> {
    async fn insert(
        &self,
        tx: &mut WorkspaceTx,
        input: &ManualCashCommand,
        id: i64,
        row: &Row<'_>,
        root: bool,
    ) -> FtResult<(i64, i64)> {
        let Self {
            workspace: w,
            now,
            entry,
            manual,
            pair,
        } = *self;
        let origin = if pair.is_some() {
            "manual_transfer"
        } else {
            "manual"
        };
        let subtype = input.record_subtype.as_deref().unwrap_or("not_applicable");
        macro_rules! save {
            ($db:expr, $insert:literal, $component:literal, $entry:literal, $member:literal) => {{
                let db = &mut **$db;
                let transaction: i64 = sqlx::query_scalar($insert)
                    .bind(w)
                    .bind(id)
                    .bind(&row.occurred)
                    .bind(&row.amount)
                    .bind(&input.currency)
                    .bind(row.party)
                    .bind(row.note)
                    .bind(now)
                    .bind(&input.record_type)
                    .bind(row.party_account)
                    .bind(&row.attrs)
                    .bind(&input.category_id)
                    .bind(origin)
                    .bind(pair)
                    .bind(subtype)
                    .fetch_one(&mut *db)
                    .await
                    .map_err(storage)?;
                let component: i64 = sqlx::query_scalar($component)
                    .bind(w)
                    .bind(transaction)
                    .bind(id)
                    .bind(&row.amount)
                    .bind(&input.currency)
                    .fetch_one(&mut *db)
                    .await
                    .map_err(storage)?;
                if root {
                    sqlx::query($entry)
                        .bind(entry)
                        .bind(w)
                        .bind(transaction)
                        .bind(&input.category_id)
                        .bind(row.note)
                        .bind(row.party)
                        .bind(row.party_account)
                        .bind(&row.attrs)
                        .bind(manual)
                        .execute(&mut *db)
                        .await
                        .map_err(storage)?;
                }
                sqlx::query($member)
                    .bind(w)
                    .bind(transaction)
                    .bind(entry)
                    .bind(&row.standalone)
                    .bind(manual)
                    .execute(&mut *db)
                    .await
                    .map_err(storage)?;
                (transaction, component)
            }};
        }
        Ok(match tx {
        WorkspaceTx::Sqlite(db)=>save!(db,
            "INSERT INTO cash_transactions (workspace_id, account_id, occurred_at, amount, currency, counterparty, note, created_at, deleted_by, delete_reason, record_type, counterparty_account, record_subtype, counterparty_account_attrs, category_id, cash_granularity, state, row_revision, record_origin,manual_transfer_id) VALUES (?1,?2,?3,?4,?5,?6,?7,?8,'','',?9,?10,?15,?11,?12,'atomic','posted',1,?13,?14) RETURNING id",
            "INSERT INTO cash_transaction_components (workspace_id,cash_transaction_id,account_id,amount,currency,ordinal,label,source_key,metadata_json) VALUES (?1,?2,?3,?4,?5,0,'','','{}') RETURNING id",
            "INSERT INTO cash_entries (id,workspace_id,root_transaction_id,revision,category_id,note,counterparty,counterparty_account,counterparty_account_attrs,manual_fields,split_inherit,identity_transaction_id) VALUES (?1,?2,?3,1,?4,?5,?6,?7,?8,?9,1,?3)",
            "INSERT INTO cash_entry_members (workspace_id,transaction_id,entry_id,standalone_values,standalone_manual_fields) VALUES (?1,?2,?3,?4,?5)"),
        WorkspaceTx::Postgres(db)=>save!(db,
            "INSERT INTO cash_transactions (workspace_id, account_id, occurred_at, amount, currency, counterparty, note, created_at, deleted_by, delete_reason, record_type, counterparty_account, record_subtype, counterparty_account_attrs, category_id, cash_granularity, state, row_revision, record_origin,manual_transfer_id) VALUES ($1,$2,$3::timestamptz,$4::numeric,$5,$6,$7,$8::timestamptz,'','',$9,$10,$15,$11::json,$12,'atomic','posted',1,$13,$14) RETURNING id::bigint",
            "INSERT INTO cash_transaction_components (workspace_id,cash_transaction_id,account_id,amount,currency,ordinal,label,source_key,metadata_json) VALUES ($1,$2,$3,$4::numeric,$5,0,'','','{}'::json) RETURNING id::bigint",
            "INSERT INTO cash_entries (id,workspace_id,root_transaction_id,revision,category_id,note,counterparty,counterparty_account,counterparty_account_attrs,manual_fields,split_inherit,identity_transaction_id) VALUES ($1,$2,$3,1,$4,$5,$6,$7,$8::json,$9::json,true,$3)",
            "INSERT INTO cash_entry_members (workspace_id,transaction_id,entry_id,standalone_values,standalone_manual_fields) VALUES ($1,$2,$3,$4::json,$5::json)"),
    })
    }
}

async fn eligible_account_kind(
    tx: &mut WorkspaceTx,
    w: &str,
    id: i64,
    name: &str,
    currency: &str,
) -> FtResult<Option<String>> {
    const QUERY: &str = "SELECT name, CAST(currencies AS TEXT),type FROM accounts
        WHERE workspace_id=$1 AND id=$2 AND active AND type IN ('cash','loan','lend')";
    type Account = (String, Option<String>, String);
    let account = match tx {
        WorkspaceTx::Sqlite(db) => sqlx::query_as::<_, Account>(QUERY)
            .bind(w)
            .bind(id)
            .fetch_optional(&mut **db)
            .await
            .map_err(storage)?,
        WorkspaceTx::Postgres(db) => sqlx::query_as::<_, Account>(
            "SELECT name, CAST(currencies AS TEXT),type FROM accounts
        WHERE workspace_id=$1 AND id=$2 AND active AND type IN ('cash','loan','lend') FOR SHARE",
        )
        .bind(w)
        .bind(id)
        .fetch_optional(&mut **db)
        .await
        .map_err(storage)?,
    };
    let Some((_, raw, kind)) = account.filter(|(actual, ..)| actual == name) else {
        return Ok(None);
    };
    let codes: Vec<String> = serde_json::from_str(raw.as_deref().unwrap_or("[]"))
        .map_err(|_| FtError::internal("storage_decode_failed"))?;
    Ok(codes
        .iter()
        .any(|code| code.eq_ignore_ascii_case(currency))
        .then_some(kind))
}

pub(crate) async fn check_category(tx: &mut WorkspaceTx, w: &str, category: &str) -> FtResult<()> {
    const QUERY: &str = "SELECT id FROM cash_categories WHERE workspace_id=$1 AND id=$2";
    if category.is_empty() || category.contains('\0') {
        return Err(invalid("invalid_category"));
    }
    let found: Option<String> = match tx {
        WorkspaceTx::Sqlite(db) => sqlx::query_scalar(QUERY)
            .bind(w)
            .bind(category)
            .fetch_optional(&mut **db)
            .await
            .map_err(storage)?,
        WorkspaceTx::Postgres(db) => sqlx::query_scalar(
            "SELECT id FROM cash_categories WHERE workspace_id=$1 AND id=$2 FOR SHARE",
        )
        .bind(w)
        .bind(category)
        .fetch_optional(&mut **db)
        .await
        .map_err(storage)?,
    };
    found.ok_or_else(|| invalid("invalid_category"))?;
    Ok(())
}

async fn finish(
    tx: &mut WorkspaceTx,
    access: &WorkspaceAccess,
    key: &str,
    digest: &str,
    now: &str,
    transaction: Option<i64>,
    kind: &str,
) -> FtResult<Value> {
    let version = if transaction.is_some() {
        "UPDATE workspaces SET ledger_seq=ledger_seq+1 WHERE id=$1 RETURNING ledger_seq"
    } else {
        "SELECT ledger_seq FROM workspaces WHERE id=$1"
    };
    let w = &access.workspace;
    let seq: i64 = match tx {
        WorkspaceTx::Sqlite(db) => sqlx::query_scalar(version)
            .bind(w)
            .fetch_one(&mut **db)
            .await
            .map_err(storage)?,
        WorkspaceTx::Postgres(db) => sqlx::query_scalar(version)
            .bind(w)
            .fetch_one(&mut **db)
            .await
            .map_err(storage)?,
    };
    let receipt_id = uuid::Uuid::new_v4().to_string();
    let receipt = json!(CashCreationReceipt {
        receipt_id: receipt_id.clone(),
        operation_kind: kind.into(),
        committed: true,
        created_at: now.into(),
        ledger_seq: seq.to_string(),
        retained_transaction_id: transaction.map(|id| id.to_string()),
        status: if transaction.is_some() {
            "success"
        } else {
            "failed"
        }
        .into(),
        commit_outcome: transaction.is_none().then(|| CashCreationOutcome {
            has_business_writes: false,
            has_new_failures: true,
            reason_codes: vec!["account_changed".into()]
        })
    });
    macro_rules! store {
        ($db:expr,$sql:literal) => {
            sqlx::query($sql)
                .bind(&receipt_id)
                .bind(w)
                .bind(&access.user_id)
                .bind(key)
                .bind(digest)
                .bind(receipt.to_string())
                .bind(now)
                .bind(kind)
                .execute(&mut **$db)
                .await
                .map_err(storage)?
        };
    }
    match tx {
        WorkspaceTx::Sqlite(db) => {
            store!(db,"INSERT INTO cash_mutation_receipts (id,workspace_id,user_id,idempotency_key,request_digest,operation_kind,result_summary,created_at) VALUES (?1,?2,?3,?4,?5,?8,?6,?7)");
        }
        WorkspaceTx::Postgres(db) => {
            store!(db,"INSERT INTO cash_mutation_receipts (id,workspace_id,user_id,idempotency_key,request_digest,operation_kind,result_summary,created_at) VALUES ($1,$2,$3,$4,$5,$8,$6::json,$7::timestamptz)");
        }
    }
    Ok(receipt)
}

struct Row<'a> {
    amount: String,
    occurred: String,
    party: &'a str,
    note: &'a str,
    party_account: &'a str,
    attrs: String,
    standalone: String,
}
impl<'a> Row<'a> {
    fn validate(input: &'a ManualCashCommand) -> FtResult<Self> {
        let amount = Amount::parse(&input.amount).map_err(|_| invalid("invalid_amount"))?;
        if !matches!(input.record_type.as_str(), "consumption" | "income")
            || input
                .record_subtype
                .as_deref()
                .is_some_and(|s| s != "not_applicable")
        {
            return Err(invalid("invalid_record"));
        }
        if !amount.is_zero() && amount.negative() != (input.record_type == "consumption") {
            return Err(invalid("invalid_amount"));
        }
        Self::from_amount(input, amount)
    }
    fn from_amount(input: &'a ManualCashCommand, amount: Amount) -> FtResult<Self> {
        if input.currency.len() != 3 || !input.currency.bytes().all(|c| c.is_ascii_uppercase()) {
            return Err(invalid("invalid_currency"));
        }
        if !input.occurred_at.is_ascii() || !input.occurred_at.ends_with('Z') {
            return Err(invalid("invalid_datetime"));
        }
        let time = chrono::DateTime::parse_from_rfc3339(&input.occurred_at)
            .map_err(|_| invalid("invalid_datetime"))?;
        if !(1..=9999).contains(&time.year())
            || time.nanosecond() >= 1_000_000_000
            || time.nanosecond() % 1000 != 0
            || input.occurred_at.len() > 27
        {
            return Err(invalid("invalid_datetime"));
        }
        let occurred = time.to_rfc3339_opts(chrono::SecondsFormat::Micros, true);
        let party = input.counterparty.as_deref().unwrap_or("");
        let party_account = input.counterparty_account.as_deref().unwrap_or("");
        let note = input.note.as_deref().unwrap_or("");
        let attrs = input
            .counterparty_account_attrs
            .as_deref()
            .unwrap_or_default();
        if !match attrs {
            [] => party_account.trim().is_empty(),
            [kind] => {
                !party_account.trim().is_empty()
                    && matches!(kind.as_str(), "full" | "tail" | "masked")
            }
            _ => false,
        } {
            return Err(invalid("invalid_record"));
        }
        if party.chars().count() > 512
            || party_account.chars().count() > 512
            || note.chars().count() > 4096
            || [party, party_account, note]
                .iter()
                .any(|s| s.contains('\0'))
            || attrs.iter().any(|s| s.contains('\0'))
        {
            return Err(invalid("invalid_record"));
        }
        let standalone = json!({"category_id":input.category_id,"note":note,"counterparty":party,
            "counterparty_account":party_account,"counterparty_account_attrs":attrs})
        .to_string();
        Ok(Self {
            amount: amount.to_string(),
            occurred,
            party,
            note,
            party_account,
            attrs: json!(attrs).to_string(),
            standalone,
        })
    }
}
