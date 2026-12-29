use crate::{
    cash::{replay, storage, Replay},
    catalog, ledger,
    state::AppState,
    workspace_access::{WorkspaceAccess, WorkspaceTx},
};
use ft_contracts::cash_ledger::{
    CashAccountCapabilities, CashAccountPatch, CashAccountView, CreateCashAccount,
    CurrencyRequirements, DeleteCashAccount, UpdateCashAccount,
};
use ft_core::{json::canonical_digest, FtError, FtResult, LedgerTime};
use serde_json::{json, Value};

#[derive(serde::Deserialize)]
#[serde(deny_unknown_fields)]
pub struct Alias {
    account_id: i64,
    alias_type: String,
    alias_value: String,
}

pub async fn register_alias(
    state: &AppState,
    access: &WorkspaceAccess,
    alias: Alias,
) -> FtResult<Value> {
    let value = alias.alias_value.trim();
    let digits = value.bytes().all(|b| b.is_ascii_digit());
    let valid = match alias.alias_type.as_str() {
        "account_identifier" => digits,
        "card_tail" => digits && value.len() == 4,
        "counterparty" => true,
        _ => false,
    };
    if !valid || value.is_empty() || value.chars().count() > 255 {
        return Err(FtError::bad_request("alias_value_invalid"));
    }
    let mut tx = access.begin_write(state).await?;
    let w = &access.workspace;
    let (active, _) = catalog::require_account(&mut tx, w, alias.account_id).await?;
    if !active {
        return Err(FtError::conflict("account_unavailable"));
    }
    let created = tx.execute(
        "INSERT INTO account_aliases (workspace_id,alias_type,alias_value,account_id,created_at,updated_at)
         VALUES ($1,$2,$3,CAST(CAST($4 AS TEXT) AS BIGINT),CURRENT_TIMESTAMP,CURRENT_TIMESTAMP)
         ON CONFLICT(workspace_id,alias_type,alias_value,account_id) DO NOTHING",
        &[w, &alias.alias_type, value, &alias.account_id.to_string()],
    ).await? == 1;
    if created {
        tx.advance(w).await?;
    }
    tx.commit().await?;
    Ok(
        json!({"account_id":alias.account_id, "alias_type":alias.alias_type, "alias_value":value, "created":created}),
    )
}

mod balances;
pub use balances::details;

const MAX_CURRENCY_BYTES: usize = 65_536;

pub(crate) fn invalid() -> FtError {
    FtError::bad_request("account_payload_invalid")
        .with_details(json!({"commit_state":"not_committed"}))
}

// 未指定 view 时，列表和单项使用相同的字段及币种结构。
pub async fn summaries(
    state: &AppState,
    access: &WorkspaceAccess,
    id: Option<i64>,
    active_only: bool,
) -> FtResult<Vec<Value>> {
    type Row = (
        i64,
        String,
        String,
        bool,
        Option<String>,
        i64,
        String,
        String,
    );
    macro_rules! fetch {
        ($db:expr) => {{
            const BASE: &str =
                "SELECT CAST(id AS BIGINT),name,type,active,CAST(currencies AS TEXT),
                CAST(revision AS BIGINT),CAST(created_at AS TEXT),CAST(updated_at AS TEXT)
                FROM accounts WHERE workspace_id=";
            let mut query = sqlx::QueryBuilder::new(BASE);
            query.push_bind(&access.workspace);
            if let Some(id) = id {
                query.push(" AND id=").push_bind(id);
            } else {
                query.push(" ORDER BY id LIMIT 1000");
            }
            query.build_query_as::<Row>().fetch_all(&mut **$db).await
        }};
    }
    let (mut tx, _) = access.begin_read(state).await?;
    let rows = match &mut tx {
        WorkspaceTx::Sqlite(db) => fetch!(db),
        WorkspaceTx::Postgres(db) => fetch!(db),
    }
    .map_err(storage)?;
    tx.commit().await?;
    let mut items = Vec::with_capacity(rows.len());
    for (id, name, kind, active, raw, revision, created_at, updated_at) in rows {
        if active_only && !active {
            continue;
        }
        let currencies: Option<Vec<String>> =
            serde_json::from_str(raw.as_deref().unwrap_or("null"))
                .map_err(|_| FtError::internal("storage_decode_failed"))?;
        items.push(json!({
            "id":id, "name":name, "type":kind, "active":active, "currencies":currencies,
            "revision":revision, "created_at":created_at, "updated_at":updated_at,
        }));
    }
    access.recheck_read(state).await?;
    Ok(items)
}

pub async fn read(
    state: &AppState,
    access: &WorkspaceAccess,
    id: i64,
) -> FtResult<CashAccountView> {
    let (mut tx, _, can_write) = access.begin_read_with_role(state).await?;
    let result = current(&mut tx, &access.workspace, id, can_write).await?;
    tx.commit().await?;
    access.recheck_editability(state, can_write).await?;
    Ok(result)
}

async fn current(
    tx: &mut WorkspaceTx,
    w: &str,
    id: i64,
    can_write: bool,
) -> FtResult<CashAccountView> {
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
    let can_delete = can_write && !active && catalog::account_usage(tx, w, id).await? == (0, false);
    Ok(CashAccountView {
        account_id: id.to_string(),
        name,
        r#type: kind,
        active,
        currencies,
        account_revision: revision,
        deleted: false,
        capabilities: CashAccountCapabilities {
            can_update: can_write,
            can_delete,
        },
    })
}

pub async fn create(
    state: &AppState,
    access: &WorkspaceAccess,
    key: &str,
    input: CreateCashAccount,
) -> FtResult<Value> {
    let digest = canonical_digest(&json!(input));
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
    let id = ledger::insert_account(&mut tx, w, &input.name, &input.r#type, &input.currencies)
        .await
        .map_err(|error| match error.code {
            "account_name_conflict" => FtError::conflict("account_name_unavailable")
                .with_details(json!({"commit_state":"not_committed"})),
            "account_name_invalid" | "invalid_currency" => invalid(),
            _ => error,
        })?;
    let account = current(&mut tx, w, id, true).await?;
    save(tx, access, key, &digest, "account_create", account).await
}

fn refused(mut e: FtError) -> FtError {
    if e.status < 500 {
        if e.code == "account_name_conflict" {
            e.code = "account_name_unavailable";
        }
        e.details.get_or_insert_with(|| json!({}))["commit_state"] = json!("not_committed");
    }
    e
}

pub enum Change {
    Patch(Box<serde_json::value::RawValue>),
    Delete(DeleteCashAccount),
    Append(Vec<String>, i64),
}

impl Change {
    fn input(self, id: i64) -> FtResult<(i64, Option<CashAccountPatch>, String)> {
        let digest = |body: Value| canonical_digest(&json!({"account_id":id,"body":body}));
        match self {
            Self::Delete(input) => Ok((input.expected_revision, None, digest(json!(input)))),
            Self::Append(codes, revision) => {
                if codes.is_empty() || codes.len() > 100 {
                    return Err(invalid());
                }
                ledger::validate_currencies(&codes).map_err(|_| invalid())?;
                let digest = canonical_digest(
                    &json!({"account_id":id,"append":codes,"expected_revision":revision}),
                );
                Ok((
                    revision,
                    Some(CashAccountPatch {
                        name: None,
                        active: None,
                        currencies: Some(codes),
                    }),
                    digest,
                ))
            }
            Self::Patch(raw) => {
                // 从原文读取才能拒绝同名字段。原始对象区分缺省字段与显式 null，也用于计算收据摘要。
                let input: UpdateCashAccount = crate::object_input(&raw).ok_or_else(invalid)?;
                let body: Value = crate::object_input(&raw).ok_or_else(invalid)?;
                let fields = body["patch"].as_object().ok_or_else(invalid)?;
                if fields.is_empty() || fields.values().any(Value::is_null) {
                    return Err(invalid());
                }
                if input.patch.name.as_ref().is_some_and(|n| {
                    n.trim().is_empty() || n.contains('\0') || n.trim().chars().count() > 255
                }) {
                    return Err(invalid());
                }
                if let Some(codes) = &input.patch.currencies {
                    if codes.len() > 100 {
                        return Err(invalid());
                    }
                    ledger::validate_currencies(codes).map_err(|_| invalid())?;
                }
                Ok((input.expected_revision, Some(input.patch), digest(body)))
            }
        }
    }
}

pub async fn edit(
    state: &AppState,
    access: &WorkspaceAccess,
    key: &str,
    id: i64,
    change: Change,
) -> FtResult<Value> {
    let kind = if matches!(change, Change::Delete(_)) {
        "account_delete"
    } else {
        "account_update"
    };
    let append = matches!(change, Change::Append(..));
    let (revision, patch, digest) = change.input(id)?;
    if revision <= 0 || revision == i64::MAX || id <= 0 {
        return Err(invalid());
    }
    let w = &access.workspace;
    let mut tx = access.begin_write(state).await?;
    if let Some(receipt) = replay(
        &mut tx,
        w,
        &access.user_id,
        key,
        Replay::Account(kind, &digest),
    )
    .await
    .map_err(refused)?
    {
        return Ok(receipt["account"].clone());
    }
    if let WorkspaceTx::Postgres(db) = &mut tx {
        sqlx::query("SELECT id FROM accounts WHERE workspace_id=$1 AND id=$2 FOR UPDATE")
            .bind(w)
            .bind(id)
            .fetch_optional(&mut **db)
            .await
            .map_err(storage)?;
    }
    let mut account = current(&mut tx, w, id, true).await.map_err(refused)?;
    if account.account_revision != revision {
        return Err(refused(FtError::conflict("account_changed")));
    }
    if let Some(mut patch) = patch {
        if append {
            let mut current = account.currencies;
            for code in patch.currencies.take().ok_or_else(invalid)? {
                if !current.contains(&code) {
                    current.push(code);
                }
            }
            if current.len() > 100 {
                return Err(invalid());
            }
            patch.currencies = Some(current);
        }
        catalog::change_account(
            &mut tx,
            w,
            id,
            patch.name.as_deref().map(str::trim),
            patch.active,
            patch.currencies.as_deref(),
        )
        .await
        .map_err(refused)?;
        account = current(&mut tx, w, id, true).await?;
    } else {
        catalog::remove_account(&mut tx, w, id, account.active)
            .await
            .map_err(refused)?;
        account.deleted = true;
        account.account_revision = revision + 1;
        account.capabilities = CashAccountCapabilities {
            can_update: false,
            can_delete: false,
        };
    }
    save(tx, access, key, &digest, kind, account).await
}

async fn save(
    mut tx: WorkspaceTx,
    access: &WorkspaceAccess,
    key: &str,
    digest: &str,
    kind: &str,
    account: CashAccountView,
) -> FtResult<Value> {
    let w = &access.workspace;
    let user = &access.user_id;
    let receipt_id = uuid::Uuid::new_v4().to_string();
    let mut account = json!(account);
    account["receipt_id"] = json!(receipt_id);
    account["committed"] = json!(true);
    let now = LedgerTime::now().wire_text();
    macro_rules! save {
        ($db:expr,$sql:literal)=>{{
            let version:i64=sqlx::query_scalar("UPDATE workspaces SET ledger_seq=ledger_seq+1 WHERE id=$1 RETURNING ledger_seq")
                .bind(w).fetch_one(&mut **$db).await.map_err(storage)?;
            let receipt=json!({"receipt_id":receipt_id,"committed":true,"created_at":now,
                "operation_kind":kind,"account":account,"account_id":account["account_id"],
                "account_revision":account["account_revision"],"ledger_seq":version.to_string()});
            sqlx::query($sql).bind(&receipt_id).bind(w).bind(user).bind(key).bind(digest).bind(kind).bind(receipt.to_string()).bind(&now)
                .execute(&mut **$db).await.map_err(storage)?;
        }};
    }
    match &mut tx{
        WorkspaceTx::Sqlite(db)=>save!(db,"INSERT INTO cash_mutation_receipts (id,workspace_id,user_id,idempotency_key,request_digest,operation_kind,result_summary,created_at) VALUES ($1,$2,$3,$4,$5,$6,$7,$8)"),
        WorkspaceTx::Postgres(db)=>save!(db,"INSERT INTO cash_mutation_receipts (id,workspace_id,user_id,idempotency_key,request_digest,operation_kind,result_summary,created_at) VALUES ($1,$2,$3,$4,$5,$6,$7::json,$8::timestamptz)"),
    }
    tx.commit().await?;
    Ok(account)
}

fn currency_batch(raw: &[u8]) -> FtResult<Vec<(i64, String, Change)>> {
    if raw.len() > MAX_CURRENCY_BYTES {
        return Err(invalid());
    }
    // Serde 也允许按字段顺序解码数组。先检查对象结构，再从原文解码以拒绝重复字段。
    let body: Value = serde_json::from_slice(raw).map_err(|_| invalid())?;
    let items = body
        .get("items")
        .and_then(Value::as_array)
        .ok_or_else(invalid)?;
    if !(1..=100).contains(&items.len()) || !items.iter().all(Value::is_object) {
        return Err(invalid());
    }
    let batch: CurrencyRequirements = serde_json::from_slice(raw).map_err(|_| invalid())?;
    let mut ids = std::collections::HashSet::new();
    let mut keys = std::collections::HashSet::new();
    let mut commands = Vec::with_capacity(batch.items.len());
    for item in batch.items {
        let id = item.account_id.parse::<i64>().map_err(|_| invalid())?;
        let key = item.idempotency_key;
        if id <= 0
            || id.to_string() != item.account_id
            || !ids.insert(id)
            || item.expected_revision <= 0
            || item.expected_revision == i64::MAX
            || key.is_empty()
            || key.len() > 255
            || !keys.insert(key.clone())
            || !key
                .bytes()
                .all(|b| b.is_ascii_alphanumeric() || b"_:.~-".contains(&b))
            || item.currencies.is_empty()
            || item.currencies.len() > 100
        {
            return Err(invalid());
        }
        let mut codes = Vec::new();
        for currency in item.currencies {
            let code = currency.trim().to_ascii_uppercase();
            if !codes.contains(&code) {
                codes.push(code);
            }
        }
        ledger::validate_currencies(&codes).map_err(|_| invalid())?;
        commands.push((id, key, Change::Append(codes, item.expected_revision)));
    }
    Ok(commands)
}

pub async fn ensure_currencies(
    state: &AppState,
    access: &WorkspaceAccess,
    raw: &[u8],
) -> FtResult<Value> {
    let commands = currency_batch(raw)?;
    let mut results = Vec::with_capacity(commands.len());
    for (number, key, change) in commands {
        let id = number.to_string();
        let result = edit(state, access, &key, number, change).await;
        results.push(match result {
            Ok(account)=>json!({"account_id":id,"status":"updated","account":account}),
            Err(e) if e.status<500 && !matches!(e.status,401|403)=>json!({"account_id":id,"status":"failed",
                "error":{"code":e.code,"status":e.status,"message":e.code,"commit_state":"not_committed"}}),
            Err(e)=>return Err(e)
        });
    }
    Ok(json!({"results":results}))
}
