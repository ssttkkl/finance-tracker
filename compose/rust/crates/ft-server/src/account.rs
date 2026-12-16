use crate::{
    cash::{replay, storage, Replay},
    ledger,
    state::AppState,
    workspace_access::{WorkspaceAccess, WorkspaceTx},
};
use ft_contracts::cash_ledger::CreateCashAccount;
use ft_core::{json::canonical_digest, FtError, FtResult, LedgerTime};
use serde_json::{json, Value};

fn invalid() -> FtError {
    FtError::bad_request("account_payload_invalid")
        .with_details(json!({"commit_state":"not_committed"}))
}

pub async fn read(state: &AppState, access: &WorkspaceAccess, id: i64) -> FtResult<Value> {
    let (mut tx, _, can_write) = access.begin_read_with_role(state).await?;
    let result = current(&mut tx, &access.workspace, id, can_write).await?;
    tx.commit().await?;
    Ok(result)
}

async fn current(tx: &mut WorkspaceTx, w: &str, id: i64, can_write: bool) -> FtResult<Value> {
    const SQL: &str = "SELECT name,type,active,CAST(currencies AS TEXT),CAST(revision AS BIGINT)
        FROM accounts WHERE workspace_id=$1 AND id=$2 AND type IN ('cash','loan','lend')";
    type Account = (String, String, bool, Option<String>, i64);
    let (name, kind, active, raw, revision) = match tx {
        WorkspaceTx::Sqlite(db) => sqlx::query_as::<_, Account>(SQL)
            .bind(w)
            .bind(id)
            .fetch_optional(&mut **db)
            .await
            .map_err(storage)?,
        WorkspaceTx::Postgres(db) => sqlx::query_as::<_, Account>(SQL)
            .bind(w)
            .bind(id)
            .fetch_optional(&mut **db)
            .await
            .map_err(storage)?,
    }
    .ok_or_else(|| FtError::not_found("account_not_found"))?;
    let currencies: Vec<String> = serde_json::from_str(raw.as_deref().unwrap_or("[]"))
        .map_err(|_| FtError::internal("storage_decode_failed"))?;
    Ok(
        json!({"account_id":id.to_string(),"name":name,"type":kind,"active":active,"currencies":currencies,
        "account_revision":revision,"deleted":false,"capabilities":{"can_update":can_write,"can_delete":false}}),
    )
}

pub async fn create(
    state: &AppState,
    access: &WorkspaceAccess,
    key: &str,
    raw: Value,
) -> FtResult<Value> {
    let digest = canonical_digest(&raw);
    let input: CreateCashAccount = serde_json::from_value(raw).map_err(|_| invalid())?;
    if !matches!(input.r#type.as_str(), "cash" | "loan" | "lend")
        || input.currencies.is_empty()
        || input.currencies.len() > 100
    {
        return Err(invalid());
    }
    let w = &access.workspace;
    let user = &access.user_id;
    let mut tx = access.begin_write(state).await?;
    if let Some(receipt) = replay(
        &mut tx,
        w,
        user,
        key,
        Replay::Account("account_create", &digest),
    )
    .await?
    {
        return Ok(receipt["account"].clone());
    }
    let id =
        ledger::insert_account(&mut tx, w, &input.name, &input.r#type, &input.currencies)
            .await
            .map_err(|error| match error.code {
                "account_name_conflict" => FtError::conflict("account_name_unavailable")
                    .with_details(json!({"commit_state":"not_committed"})),
                "account_name_invalid" | "invalid_currency" => invalid(),
                _ => error,
            })?;
    let mut account = current(&mut tx, w, id, true).await?;
    let receipt_id = uuid::Uuid::new_v4().to_string();
    account["receipt_id"] = json!(receipt_id);
    account["committed"] = json!(true);
    let now = LedgerTime::now().wire_text();
    macro_rules! save {
        ($db:expr,$sql:literal)=>{{
            let version:i64=sqlx::query_scalar("UPDATE workspaces SET ledger_seq=ledger_seq+1 WHERE id=$1 RETURNING ledger_seq")
                .bind(w).fetch_one(&mut **$db).await.map_err(storage)?;
            let receipt=json!({"receipt_id":receipt_id,"committed":true,"created_at":now,
                "operation_kind":"account_create","account":account,"account_id":id.to_string(),
                "account_revision":account["account_revision"],"ledger_seq":version.to_string()});
            sqlx::query($sql).bind(&receipt_id).bind(w).bind(user).bind(key).bind(&digest).bind(receipt.to_string()).bind(&now)
                .execute(&mut **$db).await.map_err(storage)?;
        }};
    }
    match &mut tx{
        WorkspaceTx::Sqlite(db)=>save!(db,"INSERT INTO cash_mutation_receipts (id,workspace_id,user_id,idempotency_key,request_digest,operation_kind,result_summary,created_at) VALUES ($1,$2,$3,$4,$5,'account_create',$6,$7)"),
        WorkspaceTx::Postgres(db)=>save!(db,"INSERT INTO cash_mutation_receipts (id,workspace_id,user_id,idempotency_key,request_digest,operation_kind,result_summary,created_at) VALUES ($1,$2,$3,$4,$5,'account_create',$6::json,$7::timestamptz)"),
    }
    tx.commit().await?;
    Ok(account)
}
