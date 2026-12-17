use super::*;
use ft_core::cash::Amount;

#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
pub(crate) struct Part {
    pub component_id: String,
    pub ordinal: i64,
    #[serde(deserialize_with = "Option::deserialize")]
    pub account_id: Text,
    #[serde(deserialize_with = "Option::deserialize")]
    pub currency: Text,
    #[serde(deserialize_with = "Option::deserialize")]
    pub amount: Text,
}
fn invalid_part() -> FtError {
    FtError::new(422, "invalid_components")
}

pub(super) async fn prepare(
    tx: &mut WorkspaceTx,
    w: &str,
    tid: i64,
    account: Option<i64>,
    granularity: &str,
    amount: Option<&str>,
    currency: Option<&str>,
    patch: Option<&Value>,
) -> FtResult<(Vec<Part>, Vec<String>, Value)> {
    let saved=rows!(tx,w,(i64,i64,Option<i64>,Text,Text),
        "SELECT CAST(id AS BIGINT),CAST(ordinal AS BIGINT),CAST(account_id AS BIGINT),amount,currency FROM cash_transaction_components
         WHERE workspace_id=$1 AND cash_transaction_id=$2 ORDER BY ordinal,id",tid);
    let mut parts = Vec::<Part>::new();
    let mut accounts = vec![];
    if let Some(value) = patch {
        if granularity != "aggregate"
            || saved.is_empty()
            || value
                .as_array()
                .is_none_or(|a| a.len() != saved.len() || !a.iter().all(Value::is_object))
        {
            return Err(invalid_part());
        }
        if !rows!(tx,w,(i64,),"SELECT CAST(f.id AS BIGINT) FROM cash_investment_funding_relations f
            JOIN cash_transaction_components c ON c.workspace_id=f.workspace_id AND c.id=f.cash_transaction_component_id
            WHERE f.workspace_id=$1 AND c.cash_transaction_id=$2 LIMIT 1",tid).is_empty(){return Err(changed())}
        parts = serde_json::from_value(value.clone()).map_err(|_| invalid_part())?;
        let parent = amount
            .map(Amount::from_fact)
            .transpose()
            .map_err(|_| incomplete())?;
        let mut total = Amount::default();
        let mut complete = true;
        for ((component, ordinal, ..), part) in saved.iter().zip(&parts) {
            if part.component_id != component.to_string() || part.ordinal != *ordinal {
                return Err(invalid_part());
            }
            if let Some(code) = part.currency.as_deref() {
                if code.len() != 3
                    || !code.bytes().all(|c| c.is_ascii_uppercase())
                    || currency.is_some_and(|v| v != code)
                {
                    return Err(invalid_part());
                }
            }
            if let Some(s) = &part.amount {
                if s.len() > 96
                    || !s
                        .bytes()
                        .all(|b| b.is_ascii_digit() || matches!(b, b'-' | b'.' | b'+'))
                {
                    return Err(invalid_part());
                }
                let value = Amount::parse(s).map_err(|_| invalid_part())?;
                if !value.is_zero()
                    && parent
                        .as_ref()
                        .is_some_and(|p| p.negative() != value.negative())
                {
                    return Err(invalid_part());
                }
                total += &value;
            } else {
                complete = false
            }
            if let Some(raw) = &part.account_id {
                accounts.push((
                    id(raw).map_err(|_| invalid_part())?,
                    part.currency.as_deref().or(currency),
                ));
            }
        }
        if parent.is_some_and(|p| total.magnitude() > p.magnitude() || (complete && total != p)) {
            return Err(invalid_part());
        }
    } else if let Some(id) = account {
        accounts.push((id, None))
    } else {
        accounts.extend(saved.iter().filter_map(|row| row.2.map(|id| (id, None))))
    }
    let mut names = vec![];
    let mut seen = BTreeSet::new();
    let mut revisions = vec![];
    for (id, code) in accounts {
        if let WorkspaceTx::Postgres(db) = tx {
            sqlx::query("SELECT id FROM accounts WHERE workspace_id=$1 AND id=$2 FOR SHARE")
                .bind(w)
                .bind(id)
                .execute(&mut **db)
                .await
                .map_err(|_| FtError::new(503, "storage_unavailable"))?;
        }
        let (name,active,kind,allowed,revision)=rows!(tx,w,(String,bool,String,Text,i64),
            "SELECT name,active,type,CAST(currencies AS TEXT),revision FROM accounts WHERE workspace_id=$1 AND id=$2",id).pop().ok_or_else(invalid_part)?;
        if patch.is_some() {
            let allowed = decoded::<Option<Vec<String>>>(allowed.as_deref().unwrap_or("null"))?
                .unwrap_or_default();
            if !active
                || !matches!(kind.as_str(), "cash" | "loan" | "lend")
                || code.is_some_and(|c| !allowed.iter().any(|v| v == c))
            {
                return Err(invalid_part());
            }
        }
        if seen.insert(id) {
            names.push(name);
            revisions.push((id, revision));
        }
    }
    Ok((parts, names, json!([saved, revisions])))
}
