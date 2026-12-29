use super::*;
use ft_core::cash::{Amount, TransferTypes};
use manual::Manual;

pub(in super::super) struct Leg {
    pub id: i64,
    pub revision: i64,
    pub component: i64,
    pub values: Manual,
    pub changed: bool,
    original: Manual,
    group: String,
}

pub(in super::super) struct Pair {
    pub relation: i64,
    pub revision: i64,
    pub legs: [Leg; 2],
    pub accounts: Vec<String>,
    pub signature: Value,
    pub submitted: bool,
}
impl Pair {
    pub fn details(&self, tid: &str, common: bool) -> Value {
        Value::Array(self.legs.iter().map(|leg| {
            let v = &leg.values;
            let id = leg.id.to_string();
            let action = if leg.changed || (common && id == tid) { "update_posted" } else { "duplicate" };
            let account = v.account.to_string();
            json!({"transaction_id":id,"row_revision":leg.revision,"planned_action":action,
                "editable_fields":[],"allowed_actions":[],"fields":{
                "account_id":account,"amount":v.amount,"currency":v.currency,"cash_granularity":"atomic",
                "occurred_at":format!("{}+00:00",v.occurred.sqlite_text()),"record_type":v.kind,"record_subtype":v.subtype,
                "components":[{"component_id":leg.component.to_string(),"ordinal":0,"account_id":account,
                    "amount":v.amount,"currency":v.currency}]}})
        }).collect())
    }
    pub fn changed(&self) -> bool {
        self.legs.iter().any(|l| l.changed)
    }
    pub fn results(&self, tid: &str, common: bool) -> Vec<(String, &'static str)> {
        self.legs
            .iter()
            .filter(|leg| self.submitted || leg.id.to_string() == tid)
            .map(|leg| {
                let id = leg.id.to_string();
                let changed = leg.changed || (common && id == tid);
                (
                    id,
                    if changed {
                        "updated_posted"
                    } else {
                        "duplicate"
                    },
                )
            })
            .collect()
    }
}
fn invalid_pair() -> FtError {
    FtError::new(422, "relation_endpoint_incompatible")
}

async fn read_leg(
    tx: &mut WorkspaceTx,
    w: &str,
    tid: i64,
    component: i64,
    patch: Option<&Map<String, Value>>,
) -> FtResult<Leg> {
    let rows=rows!(tx,w,(i64,String,i64,String,String,String,String,String),
        "SELECT t.row_revision,t.manual_transfer_id,CAST(t.account_id AS BIGINT),t.amount,t.currency,CAST(t.occurred_at AS TEXT),t.record_type,t.record_subtype
         FROM cash_transactions t JOIN cash_transaction_components c ON c.workspace_id=t.workspace_id AND c.cash_transaction_id=t.id
         WHERE t.workspace_id=$1 AND t.id=$2 AND c.id=$3 AND c.ordinal=0 AND t.record_origin='manual_transfer'
         AND t.state='posted' AND t.cash_granularity='atomic' AND t.deleted_at IS NULL AND t.manual_transfer_id<>''
         AND c.account_id=t.account_id AND c.currency=t.currency AND c.amount=t.amount
         AND NOT EXISTS(SELECT 1 FROM cash_transaction_components other WHERE other.workspace_id=t.workspace_id AND other.cash_transaction_id=t.id AND other.id<>c.id)",
        tid,component);
    let (revision, group, account, amount, currency, occurred, kind, subtype) =
        rows.into_iter().next().ok_or_else(changed)?;
    let original = Manual {
        account,
        amount: Amount::from_fact(&amount)?.to_string(),
        currency,
        occurred: LedgerTime::parse_stored_text(&occurred)?,
        kind,
        subtype,
    };
    let values = match patch {
        Some(fields) => {
            if fields.keys().any(|f| {
                !matches!(
                    f.as_str(),
                    "amount" | "currency" | "account_id" | "occurred_at"
                )
            }) {
                return Err(FtError::new(422, "field_not_editable"));
            }
            original.patched(fields)?
        }
        None => original.clone(),
    };
    Ok(Leg {
        id: tid,
        component,
        revision,
        group,
        values,
        original,
        changed: false,
    })
}

struct Endpoints {
    relation: i64,
    revision: i64,
    trusted: bool,
    legs: [Leg; 2],
}

pub(in crate::cash_page) async fn supports_transfer_edit(
    tx: &mut WorkspaceTx,
    w: &str,
    entry: &str,
) -> FtResult<bool> {
    match endpoints(tx, w, entry, &[]).await {
        Ok(pair) => Ok(pair.trusted),
        Err(err) if matches!(err.code, "plan_changed" | "relation_endpoint_incompatible") => {
            Ok(false)
        }
        Err(err) => Err(err),
    }
}

async fn endpoints(
    tx: &mut WorkspaceTx,
    w: &str,
    entry: &str,
    patches: &[MemberPatch],
) -> FtResult<Endpoints> {
    let ids=rows!(tx,w,(i64,i64),
        "SELECT CAST(m.transaction_id AS BIGINT),CAST(e.root_transaction_id AS BIGINT)
        FROM cash_entry_members m JOIN cash_entries e ON e.workspace_id=m.workspace_id AND e.id=m.entry_id
        WHERE m.workspace_id=$1 AND m.entry_id=$2 ORDER BY m.transaction_id",entry);
    let [(a, root), (b, _)] = ids.as_slice() else {
        return Err(changed());
    };
    let relations=rows!(tx,w,(i64,i64,i64,Option<i64>,Option<i64>,Option<i64>,bool,bool),
        "SELECT CAST(id AS BIGINT),row_revision,CAST(primary_transaction_id AS BIGINT),CAST(secondary_transaction_id AS BIGINT),
         CAST(primary_component_id AS BIGINT),CAST(secondary_component_id AS BIGINT),
         COALESCE(kind='transfer_pair' AND state='confirmed' AND decision_source='manual'
          AND primary_role='outgoing' AND secondary_role='incoming' AND anchor_transaction_id=primary_transaction_id
          AND anchor_component_id=primary_component_id,false),COALESCE(rule_id='manual.transfer.v1',false)
         FROM transaction_relations WHERE workspace_id=$1 AND active AND (primary_transaction_id IN ($2,$3)
         OR secondary_transaction_id IN ($2,$3) OR anchor_transaction_id IN ($2,$3))",a,b);
    let [(relation, revision, out, Some(inc), Some(first), Some(second), true, trusted)] =
        relations.as_slice()
    else {
        return Err(changed());
    };
    if root != out || !(out == a && inc == b || out == b && inc == a) {
        return Err(changed());
    }
    let submitted = !patches.is_empty();
    if submitted && !trusted {
        return Err(changed());
    }
    let fields = |tid: i64| {
        if !submitted {
            return Ok(None);
        }
        let member = patches
            .iter()
            .find(|m| m.transaction_id == tid.to_string())
            .ok_or_else(invalid)?;
        Ok::<_, FtError>(Some(&member.patch))
    };
    let legs = [
        read_leg(tx, w, *out, *first, fields(*out)?).await?,
        read_leg(tx, w, *inc, *second, fields(*inc)?).await?,
    ];
    if legs[0].group != legs[1].group {
        return Err(changed());
    }
    validate_amounts(&legs[0].original, &legs[1].original)?;
    Ok(Endpoints {
        relation: *relation,
        revision: *revision,
        trusted: *trusted,
        legs,
    })
}

fn validate_amounts(left: &Manual, right: &Manual) -> FtResult<bool> {
    let exchange = left.currency != right.currency;
    let debit = Amount::from_fact(&left.amount)?;
    let credit = Amount::from_fact(&right.amount)?;
    if !debit.negative()
        || credit.negative()
        || credit.is_zero()
        || (!exchange && (left.account == right.account || debit.magnitude() != credit))
    {
        return Err(invalid_pair());
    }
    Ok(exchange)
}

pub(super) async fn prepare(
    tx: &mut WorkspaceTx,
    w: &str,
    entry: &str,
    change: &Change,
) -> FtResult<Pair> {
    let Endpoints {
        relation,
        revision,
        trusted,
        mut legs,
    } = endpoints(tx, w, entry, &change.member_patches).await?;
    let submitted = !change.member_patches.is_empty();
    let exchange = validate_amounts(&legs[0].values, &legs[1].values)?;
    let mut accounts = Vec::new();
    let mut evidence = vec![];
    let mut loan = false;
    for leg in &legs {
        let v = &leg.values;
        let (_, names, snapshot, _) = parts::prepare(
            tx,
            w,
            parts::Transaction {
                id: leg.id,
                account: Some(v.account),
                granularity: "atomic",
                amount: Some(&v.amount),
                currency: Some(&v.currency),
            },
            None,
            None,
            submitted.then_some(parts::Posting {
                occurred: v.occurred,
                kind: &v.kind,
                subtype: &v.subtype,
                atomic_edit: true,
            }),
        )
        .await?;
        if accounts.is_empty() || v.account != legs[0].values.account {
            accounts.extend(names);
        }
        let (kind,) = rows!(
            tx,
            w,
            (String,),
            "SELECT type FROM accounts WHERE workspace_id=$1 AND id=$2",
            v.account
        )
        .pop()
        .ok_or_else(changed)?;
        loan |= kind == "loan";
        evidence.push(json!([
            leg.id,
            leg.revision,
            leg.component,
            leg.group,
            leg.original.occurred.micros(),
            leg.original.kind,
            leg.original.subtype,
            kind,
            snapshot
        ]));
    }
    if submitted {
        let types = TransferTypes::classify(exchange, loan);
        for (leg, kind) in legs.iter_mut().zip([types.outgoing, types.incoming]) {
            leg.values.kind = kind.to_owned();
            leg.values.subtype = types.subtype.to_owned();
            leg.changed = leg.values != leg.original;
            if leg.changed && (leg.revision == i64::MAX || revision == i64::MAX) {
                return Err(changed());
            }
        }
    }
    Ok(Pair {
        relation,
        revision,
        legs,
        accounts,
        signature: json!([relation, revision, trusted, evidence]),
        submitted,
    })
}
