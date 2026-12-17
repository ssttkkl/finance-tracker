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

pub(super) fn parse_amount(raw: &str) -> FtResult<Amount> {
    if raw.len() > 96
        || !raw
            .bytes()
            .all(|b| b.is_ascii_digit() || matches!(b, b'-' | b'.' | b'+'))
    {
        return Err(invalid_part());
    }
    Amount::parse(raw).map_err(|_| invalid_part())
}

pub(super) struct Posting<'a> {
    pub atomic_edit: bool,
    pub occurred: LedgerTime,
    pub kind: &'a str,
    pub subtype: &'a str,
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
    posting: Option<Posting<'_>>,
) -> FtResult<(Vec<Part>, Vec<String>, Value)> {
    let saved=rows!(tx,w,(i64,i64,Option<i64>,Text,Text),
        "SELECT CAST(id AS BIGINT),CAST(ordinal AS BIGINT),CAST(account_id AS BIGINT),amount,currency FROM cash_transaction_components
         WHERE workspace_id=$1 AND cash_transaction_id=$2 ORDER BY ordinal,id",tid);
    let mut parts = Vec::<Part>::new();
    let mut accounts = vec![];
    if (posting.is_some()||patch.is_some()) && !rows!(tx,w,(i64,),"SELECT CAST(f.id AS BIGINT) FROM cash_investment_funding_relations f
            JOIN cash_transaction_components c ON c.workspace_id=f.workspace_id AND c.id=f.cash_transaction_component_id
            WHERE f.workspace_id=$1 AND c.cash_transaction_id=$2 LIMIT 1",tid).is_empty(){return Err(changed())}
    if let Some(raw) = patch {
        let items = raw.as_array().ok_or_else(invalid_part)?;
        if items.is_empty() || items.len() != saved.len() || !items.iter().all(Value::is_object) {
            return Err(invalid_part());
        }
    }
    if posting.as_ref().is_some_and(|p| p.atomic_edit) {
        let [(component, ordinal, ..)] = saved.as_slice() else {
            return Err(invalid_part());
        };
        let owner = account.ok_or_else(invalid_part)?;
        let part = Part {
            component_id: component.to_string(),
            ordinal: *ordinal,
            account_id: Some(owner.to_string()),
            currency: currency.map(String::from),
            amount: amount.map(String::from),
        };
        if let Some(raw) = patch {
            let [explicit]: [Part; 1] =
                serde_json::from_value(raw.clone()).map_err(|_| invalid_part())?;
            if explicit.component_id != part.component_id
                || explicit.ordinal != part.ordinal
                || explicit.account_id != part.account_id
                || explicit.currency != part.currency
                || explicit.amount.as_deref().map(parse_amount).transpose()?
                    != amount.and_then(|s| Amount::from_fact(s).ok())
            {
                return Err(invalid_part());
            }
        }
        accounts.push((owner, currency));
        parts.push(part);
    } else if let Some(value) = patch {
        if granularity != "aggregate" {
            return Err(invalid_part());
        }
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
                let value = parse_amount(s)?;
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
    } else if posting.is_some() {
        for (component, ordinal, account_id, value, code) in &saved {
            accounts.push((account_id.ok_or_else(invalid_part)?, code.as_deref()));
            parts.push(Part {
                component_id: component.to_string(),
                ordinal: *ordinal,
                account_id: account_id.map(|n| n.to_string()),
                amount: value.clone(),
                currency: code.clone(),
            });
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
        if patch.is_some() || posting.is_some() {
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
    if let Some(post) = posting {
        use ft_core::cash::{graph, projection::Fact};
        let code = currency.ok_or_else(invalid_part)?;
        if !matches!(granularity, "atomic" | "aggregate")
            || !code.bytes().all(|c| c.is_ascii_uppercase())
        {
            return Err(invalid_part());
        }
        let amount =
            Amount::from_fact(amount.ok_or_else(invalid_part)?).map_err(|_| invalid_part())?;
        let fact = Fact {
            id: tid,
            account,
            occurred: Some(post.occurred),
            created: None,
            amount: Some(amount),
            currency: Some(code.into()),
            source: String::new(),
            source_key: vec![],
            funding: None,
            aggregate: granularity == "aggregate",
            draft: false,
            attention: false,
            record_type: post.kind.into(),
            subtype: post.subtype.into(),
        };
        let mut children = Vec::with_capacity(parts.len());
        for p in &parts {
            if p.currency.as_deref() != Some(code) {
                return Err(invalid_part());
            }
            children.push(graph::Part {
                id: id(&p.component_id)?,
                parent: tid,
                account: id(p.account_id.as_deref().ok_or_else(invalid_part)?)?,
                currency: code.into(),
                amount: Amount::from_fact(p.amount.as_deref().ok_or_else(invalid_part)?)
                    .map_err(|_| invalid_part())?,
                record_type: post.kind.into(),
                subtype: post.subtype.into(),
            });
        }
        graph::derive(&[fact], &children, &[], &[]).map_err(|_| invalid_part())?;
        if patch.is_none() && !post.atomic_edit {
            parts.clear();
        }
    }
    Ok((parts, names, json!([saved, revisions])))
}
