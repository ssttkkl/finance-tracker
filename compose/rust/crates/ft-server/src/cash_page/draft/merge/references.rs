use super::*;
use serde_json::value::{to_raw_value, RawValue};

pub(super) struct Moves {
    pub signature: String,
    pub reasons: Vec<Value>,
    selected: BTreeMap<i64, i64>,
    pub retained: Vec<(i64, String, Text)>,
    candidates: Vec<(i64, i64, bool)>,
}

pub(super) fn reason(code: &str, field: Option<&str>) -> Value {
    let (message, next) = ft_contracts::cash_ledger::cash_issue_reason(code);
    json!({"code":code,"message":message,"field_path":field,"blocking_scope":"row","next_action":next})
}

// 仅替换待处理分摊中的本地支付项引用。原文和其他数值不经过浮点转换。
fn remap(raw: Text, mapping: &BTreeMap<i64, i64>) -> FtResult<Text> {
    type Object = BTreeMap<String, Box<RawValue>>;
    let Some(ref value) = raw else {
        return Ok(None);
    };
    let Ok(mut fields) = serde_json::from_str::<Object>(value) else {
        return Ok(raw);
    };
    let Some(parts) = fields.get_mut("components") else {
        return Ok(raw);
    };
    let mut list = serde_json::from_str::<Vec<Object>>(parts.get()).map_err(|_| reject())?;
    for part in &mut list {
        if let Some(key) = part.remove("component_id") {
            let old = key
                .get()
                .trim_matches('"')
                .parse::<i64>()
                .map_err(|_| reject())?;
            if let Some(new) = mapping.get(&old) {
                part.insert(
                    "component_id".into(),
                    to_raw_value(&new.to_string()).map_err(|_| incomplete())?,
                );
            }
        }
    }
    *parts = to_raw_value(&list).map_err(|_| incomplete())?;
    Ok(Some(
        serde_json::to_string(&fields).map_err(|_| incomplete())?,
    ))
}

pub(super) async fn prepare(
    tx: &mut WorkspaceTx,
    w: &str,
    s: i64,
    t: i64,
    choices: &[Resolution],
    mapping: &BTreeMap<i64, i64>,
) -> FtResult<Moves> {
    let issues=rows!(tx,w,(i64,i64,i64,String,String,Text,Text,Text,Text),
        "SELECT CAST(id AS BIGINT),CAST(transaction_id AS BIGINT),revision,issue_key,code,field_path,
         CAST(pending_fields AS TEXT),CAST(created_at AS TEXT),CAST(updated_at AS TEXT)
         FROM cash_transaction_issues WHERE workspace_id=$1 AND transaction_id IN ($2,$3) ORDER BY id",s,t);
    let refs=rows!(tx,w,(i64,i64,i64,i64,i64,i64,String,Text,Text,String),
        "SELECT CAST(c.id AS BIGINT),CAST(c.issue_id AS BIGINT),CAST(i.transaction_id AS BIGINT),CAST(c.candidate_transaction_id AS BIGINT),
         c.expected_row_revision,i.revision,i.issue_key,CAST(i.pending_fields AS TEXT),CAST(i.pending_source_payload AS TEXT),CAST(i.origin AS TEXT)
         FROM cash_issue_candidates c JOIN cash_transaction_issues i ON i.workspace_id=c.workspace_id AND i.id=c.issue_id
         WHERE c.workspace_id=$1 AND (c.candidate_transaction_id IN ($2,$3) OR i.transaction_id IN ($2,$3)) ORDER BY c.id",s,t);
    let mut selected = BTreeMap::new();
    for choice in choices {
        let issue = id(&choice.issue_id)?;
        let row = issues
            .iter()
            .find(|r| r.0 == issue && r.1 == s && r.2 == choice.expected_issue_revision)
            .ok_or_else(changed)?;
        match (choice.resolution.as_str(), row.4.as_str()) {
            ("merge_into", "source_identity_ambiguous") => {
                if !refs.iter().any(|r| r.1 == issue && r.3 == t) {
                    return Err(changed());
                }
            }
            ("keep_existing" | "apply_source", "source_update_pending") => {}
            _ => return Err(reject()),
        }
        selected.insert(issue, row.2);
    }
    let signature = canonical_digest(&json!([issues, refs]));
    let mut occupied: BTreeSet<_> = issues
        .iter()
        .filter(|r| r.1 == t)
        .map(|r| r.3.clone())
        .collect();
    let mut retained = vec![];
    let mut reasons = vec![];
    for (issue, parent, rev, mut key, code, field, pending, ..) in issues {
        if selected.contains_key(&issue) {
            continue;
        }
        reasons.push(reason(&code, field.as_deref()));
        if parent == s {
            if rev == i64::MAX {
                return Err(changed());
            }
            let mut n = 0;
            while !occupied.insert(key.clone()) {
                key = format!("merge-{issue}-{n}");
                n += 1;
            }
            retained.push((issue, key, remap(pending, mapping)?));
        }
    }
    let existing: BTreeSet<_> = refs.iter().filter(|r| r.3 == t).map(|r| r.1).collect();
    let mut candidates = vec![];
    for (key, issue, owner, other, _, rev, ..) in refs {
        if selected.contains_key(&issue) || (other != s && other != t) {
            continue;
        }
        let own = owner == s || owner == t;
        if other == s || own {
            if rev == i64::MAX {
                return Err(changed());
            }
            candidates.push((key, issue, own || existing.contains(&issue)));
        }
    }
    Ok(Moves {
        signature,
        reasons,
        selected,
        retained,
        candidates,
    })
}
impl Moves {
    pub(super) async fn save(
        self,
        tx: &mut WorkspaceTx,
        w: &str,
        t: i64,
        rev: i64,
        pending: Option<(String, Text)>,
    ) -> FtResult<()> {
        for (issue, revision) in self.selected {
            one!(
                tx,
                "DELETE FROM cash_transaction_issues WHERE workspace_id=?1 AND id=?2 AND revision=?3",
                "DELETE FROM cash_transaction_issues WHERE workspace_id=$1 AND id=$2 AND revision=$3",
                w,issue,revision
            );
        }
        let mut touched = BTreeSet::new();
        for (issue, key, fields) in self.retained {
            one!(tx,"UPDATE cash_transaction_issues SET transaction_id=?1,issue_key=?2,pending_fields=?3,revision=revision+1,updated_at=CURRENT_TIMESTAMP WHERE workspace_id=?4 AND id=?5",
                "UPDATE cash_transaction_issues SET transaction_id=$1,issue_key=$2,pending_fields=$3::json,revision=revision+1,updated_at=CURRENT_TIMESTAMP WHERE workspace_id=$4 AND id=$5",t,key,fields,w,issue);
            touched.insert(issue);
        }
        for (key, issue, remove) in self.candidates {
            if remove {
                one!(
                    tx,
                    "DELETE FROM cash_issue_candidates WHERE workspace_id=?1 AND id=?2",
                    "DELETE FROM cash_issue_candidates WHERE workspace_id=$1 AND id=$2",
                    w,
                    key
                );
            } else {
                one!(tx,"UPDATE cash_issue_candidates SET candidate_transaction_id=?1,expected_row_revision=?2 WHERE workspace_id=?3 AND id=?4",
                    "UPDATE cash_issue_candidates SET candidate_transaction_id=$1,expected_row_revision=$2 WHERE workspace_id=$3 AND id=$4",t,rev,w,key);
            }
            if touched.insert(issue) {
                one!(tx,"UPDATE cash_transaction_issues SET revision=revision+1,updated_at=CURRENT_TIMESTAMP WHERE workspace_id=?1 AND id=?2",
                    "UPDATE cash_transaction_issues SET revision=revision+1,updated_at=CURRENT_TIMESTAMP WHERE workspace_id=$1 AND id=$2",w,issue);
            }
        }
        if let Some((fields, payload)) = pending {
            one!(tx,"INSERT INTO cash_transaction_issues(workspace_id,transaction_id,issue_key,code,pending_fields,pending_source_payload,origin,created_at,updated_at)
                VALUES(?1,?2,?3,'source_update_pending',?4,?5,'{}',CURRENT_TIMESTAMP,CURRENT_TIMESTAMP)",
                "INSERT INTO cash_transaction_issues(workspace_id,transaction_id,issue_key,code,pending_fields,pending_source_payload,origin,created_at,updated_at)
                VALUES($1,$2,$3,'source_update_pending',$4::json,$5::json,'{}',CURRENT_TIMESTAMP,CURRENT_TIMESTAMP)",
                w,t,Uuid::new_v4().to_string(),fields,payload);
        }
        Ok(())
    }
}
