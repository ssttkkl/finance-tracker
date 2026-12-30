use super::*;
use ft_core::cash::Amount;

#[derive(Deserialize, serde::Serialize)]
#[serde(deny_unknown_fields)]
pub(crate) struct Part {
    #[serde(default, skip_serializing_if = "String::is_empty")]
    pub component_id: String,
    pub ordinal: i64,
    #[serde(deserialize_with = "Option::deserialize")]
    pub account_id: Text,
    #[serde(deserialize_with = "Option::deserialize")]
    pub currency: Text,
    #[serde(deserialize_with = "Option::deserialize")]
    pub amount: Text,
}
pub(super) type Stored = (i64, i64, Option<i64>, Text, Text);
pub(super) fn invalid_part() -> FtError {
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

pub(super) struct Transaction<'a> {
    pub id: i64,
    pub account: Option<i64>,
    pub granularity: &'a str,
    pub amount: Option<&'a str>,
    pub currency: Option<&'a str>,
}

pub(super) async fn prepare(
    tx: &mut WorkspaceTx,
    w: &str,
    transaction: Transaction<'_>,
    patch: Option<&Value>,
    draft: Option<&Change>,
    posting: Option<Posting<'_>>,
) -> FtResult<(Vec<Part>, Vec<String>, Value, Vec<funds::Problem>)> {
    let Transaction {
        id: tid,
        account,
        granularity,
        amount,
        currency,
    } = transaction;
    let mut problems = Vec::new();
    let saved=rows!(tx,w,(i64,i64,Option<i64>,Text,Text),
        "SELECT CAST(id AS BIGINT),CAST(ordinal AS BIGINT),CAST(account_id AS BIGINT),amount,currency FROM cash_transaction_components
         WHERE workspace_id=$1 AND cash_transaction_id=$2 ORDER BY ordinal,id",tid);
    let mut parts = Vec::<Part>::new();
    let mut accounts = vec![];
    let writes_parts = draft.is_some_and(|d| d.writes_parts(granularity));
    if posting.is_some() || writes_parts {
        let preserves_parts = posting.as_ref().is_some_and(|p| !p.atomic_edit) && !writes_parts;
        let occupied=rows!(tx,w,(bool,),
            "SELECT EXISTS(SELECT 1 FROM cash_investment_funding_relations f
                JOIN cash_transaction_components c ON c.workspace_id=f.workspace_id AND c.id=f.cash_transaction_component_id
                WHERE f.workspace_id=$1 AND c.cash_transaction_id=$2)
             OR EXISTS(SELECT 1 FROM cash_relation_candidates WHERE workspace_id=$1 AND candidate_transaction_id=$2
                AND candidate_component_id IS NOT NULL AND (validity <> 'stale' OR NOT $3))",
             tid,preserves_parts).pop().ok_or_else(incomplete)?.0;
        if occupied {
            return Err(changed());
        }
    }
    if let Some(input) = draft {
        parts = funds::components(&saved, &input.patch, account, granularity, amount, currency)?;
        if let Some(owner) = account {
            accounts.push((owner, currency));
        }
        for part in &parts {
            if let Some(raw) = &part.account_id {
                accounts.push((
                    id(raw).map_err(|_| invalid_part())?,
                    part.currency.as_deref().or(currency),
                ));
            }
        }
    } else if posting.as_ref().is_some_and(|p| p.atomic_edit) {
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
            if !raw
                .as_array()
                .is_some_and(|a| a.iter().all(Value::is_object))
            {
                return Err(invalid_part());
            }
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
        if draft.is_some() || patch.is_some() || posting.is_some() {
            let allowed = decoded::<Option<Vec<String>>>(allowed.as_deref().unwrap_or("null"))?
                .unwrap_or_default();
            let code = if !active || !matches!(kind.as_str(), "cash" | "loan" | "lend") {
                Some("account_unavailable")
            } else if code.is_some_and(|c| !allowed.iter().any(|v| v == c)) {
                Some("account_currency_missing")
            } else {
                None
            };
            if let Some(reason) = code {
                if posting.is_some()
                    || patch.is_some()
                    || draft.is_some_and(|d| {
                        d.patch.contains_key("currency")
                            || (d.patch.contains_key("account_id") && account == Some(id))
                    })
                {
                    return Err(invalid_part());
                }
                if !problems.contains(&(reason, "account_id")) {
                    problems.push((reason, "account_id"));
                }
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
            imported: false,
            funding: None,
            aggregate: granularity == "aggregate",
            draft: false,
            attention: false,
            record_type: post.kind.into(),
            subtype: post.subtype.into(),
        };
        let mut children = Vec::with_capacity(parts.len());
        for (position, p) in parts.iter().enumerate() {
            if p.currency.as_deref() != Some(code) {
                return Err(invalid_part());
            }
            children.push(graph::Part {
                id: if draft.is_some() {
                    position as i64 + 1
                } else {
                    id(&p.component_id)?
                },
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
    }
    Ok((parts, names, json!([saved, revisions]), problems))
}
