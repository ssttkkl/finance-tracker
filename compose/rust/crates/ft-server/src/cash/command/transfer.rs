use super::*;
use ft_contracts::cash_ledger::ManualTransferCommand;

const KIND: &str = "cash_create_transfer";

fn positive(raw: &str) -> FtResult<Amount> {
    let value = Amount::parse(raw).map_err(|_| invalid("invalid_amount"))?;
    if value.negative() || value.is_zero() {
        return Err(invalid("invalid_amount"));
    }
    Ok(value)
}

pub async fn transfer(
    state: &AppState,
    access: &WorkspaceAccess,
    headers: &HeaderMap,
    key: &str,
    body: Value,
) -> FtResult<Value> {
    let [from, to] = accounts(headers)?;
    let digest = canonical_digest(&json!({"from":from,"to":to,"body":body}));
    let manual = if body.get("note").is_some() {
        r#"["note"]"#
    } else {
        "[]"
    };
    let input: ManualTransferCommand =
        serde_json::from_value(body).map_err(|_| invalid("invalid_record"))?;
    let w = &access.workspace;
    let mut tx = access.begin_write(state).await?;
    if let Some(receipt) = replay(
        &mut tx,
        w,
        &access.user_id,
        key,
        Replay::Creation(KIND, &digest),
    )
    .await?
    {
        return Ok(receipt);
    }
    let exchange = input.from_currency != input.to_currency;
    if from == to && !exchange {
        return Err(invalid("invalid_account"));
    }
    let amount = positive(&input.amount)?;
    let received = match (exchange, input.to_amount.as_deref()) {
        (true, Some(raw)) => positive(raw)?,
        (false, None) => amount.clone(),
        _ => return Err(invalid("invalid_amount")),
    };
    let leg = |account: &str, currency: &str, record_type: &str| ManualCashCommand {
        account_name: account.to_owned(),
        currency: currency.to_owned(),
        occurred_at: format!("{}T{}Z", input.date, input.time),
        amount: if record_type.ends_with("_out") {
            format!("-{amount}")
        } else {
            received.to_string()
        },
        record_type: record_type.to_owned(),
        record_subtype: Some(
            if exchange {
                "currency_exchange"
            } else {
                "ordinary_transfer"
            }
            .into(),
        ),
        counterparty: None,
        counterparty_account: None,
        counterparty_account_attrs: None,
        note: input.note.clone(),
        category_id: None,
    };
    let out = leg(
        &input.from_account,
        &input.from_currency,
        if exchange { "fx_out" } else { "transfer_out" },
    );
    let incoming = leg(
        &input.to_account,
        &input.to_currency,
        if exchange { "fx_in" } else { "transfer_in" },
    );
    let outgoing_row = Row::from_amount(&out, Amount::parse(&out.amount)?)?;
    let incoming_row = Row::from_amount(&incoming, received)?;
    let now = LedgerTime::now()
        .utc()
        .to_rfc3339_opts(chrono::SecondsFormat::Micros, true);
    let valid = valid_account(&mut tx, w, from, &out.account_name, &out.currency).await?
        && valid_account(&mut tx, w, to, &incoming.account_name, &incoming.currency).await?;
    let result = if valid {
        let pair = uuid::Uuid::new_v4().to_string();
        let entry = uuid::Uuid::new_v4().to_string();
        let write = EntryWrite {
            workspace: w,
            now: &now,
            entry: &entry,
            manual,
            pair: Some(&pair),
        };
        let first = write
            .insert(&mut tx, &out, from, &outgoing_row, true)
            .await?;
        let second = write
            .insert(&mut tx, &incoming, to, &incoming_row, false)
            .await?;
        connect(&mut tx, access, first, second).await?;
        Some(first.0)
    } else {
        None
    };
    let receipt = finish(&mut tx, access, key, &digest, &now, result, KIND).await?;
    tx.commit().await?;
    Ok(receipt)
}

async fn connect(
    tx: &mut WorkspaceTx,
    access: &WorkspaceAccess,
    first: (i64, i64),
    second: (i64, i64),
) -> FtResult<()> {
    const SQL:&str="INSERT INTO transaction_relations
        (workspace_id,kind,primary_transaction_id,secondary_transaction_id,anchor_transaction_id,
        primary_component_id,secondary_component_id,anchor_component_id,primary_role,secondary_role,
        created_by,decided_by,decided_at,state,decision_source)
        VALUES ($1,'transfer_pair',$2,$3,$2,$4,$5,$4,'outgoing','incoming',$6,$6,CURRENT_TIMESTAMP,'confirmed','manual')";
    macro_rules! connect_pair {
        ($db:expr) => {
            sqlx::query(SQL)
                .bind(&access.workspace)
                .bind(first.0)
                .bind(second.0)
                .bind(first.1)
                .bind(second.1)
                .bind(&access.user_id)
                .execute(&mut **$db)
                .await
                .map_err(storage)?
        };
    }
    match tx {
        WorkspaceTx::Sqlite(db) => {
            connect_pair!(db);
        }
        WorkspaceTx::Postgres(db) => {
            connect_pair!(db);
        }
    }
    Ok(())
}
