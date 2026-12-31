use super::*;

macro_rules! one {
    ($tx:ident,$sqlite:literal,$postgres:literal,$($v:expr),+)=>{{
        let n=match $tx {
            WorkspaceTx::Sqlite(db)=>sqlx::query($sqlite)$(.bind($v))+.execute(&mut **db).await.map(|r|r.rows_affected()),
            WorkspaceTx::Postgres(db)=>sqlx::query($postgres)$(.bind($v))+.execute(&mut **db).await.map(|r|r.rows_affected()),
        }.map_err(|_|FtError::new(503,"storage_unavailable"))?;
        if n!=1{return Err(changed())}
    }}
}

pub(super) use one;

pub(super) async fn apply(
    tx: &mut WorkspaceTx,
    access: &WorkspaceAccess,
    command: &Change,
    plan: Option<&Plan>,
    p: facts::Prepared,
    key: &str,
) -> FtResult<Value> {
    let w = &access.workspace;
    let tid = id(&command.transaction_id)?;
    let pending = i64::from(p.pending());
    let outcomes = p.results(command);
    let summary = p.summary(command, false);
    if let Some(f) = &p.funds {
        let t = &p.transaction;
        let state = if command.finalize() {
            "posted"
        } else {
            "draft"
        };
        one!(tx,"UPDATE cash_transactions SET note=?1,counterparty=?2,counterparty_account=?3,counterparty_account_attrs=?4,category_id=?5,
        state=?10,manual_overrides=?6,row_revision=row_revision+1,amount=?11,currency=?12,account_id=?13,
        occurred_at=?14,record_type=?15,record_subtype=?16,cash_granularity=?17 WHERE workspace_id=?7 AND id=?8 AND row_revision=?9 AND state='draft' AND deleted_at IS NULL",
        "UPDATE cash_transactions SET note=$1,counterparty=$2,counterparty_account=$3,counterparty_account_attrs=$4::json,category_id=$5,
        state=$10,manual_overrides=$6::json,row_revision=row_revision+1,amount=$11,currency=$12,account_id=$13,
        occurred_at=$14::timestamptz,record_type=$15,record_subtype=$16,cash_granularity=$17 WHERE workspace_id=$7 AND id=$8 AND row_revision=$9 AND state='draft' AND deleted_at IS NULL",
        &t.note,&t.party,&t.account,&t.attrs,&t.category,&p.overrides,w,tid,command.expected_revision,state,&f.amount,&f.currency,f.account,&f.occurred,&f.kind,&f.subtype,&f.granularity);
    }
    if p.write_common {
        let t = &p.transaction;
        one!(tx,"UPDATE cash_transactions SET note=?1,counterparty=?2,counterparty_account=?3,counterparty_account_attrs=?4,category_id=?5,
        row_revision=row_revision+1 WHERE workspace_id=?6 AND id=?7 AND row_revision=?8 AND deleted_at IS NULL",
        "UPDATE cash_transactions SET note=$1,counterparty=$2,counterparty_account=$3,counterparty_account_attrs=$4::json,category_id=$5,
        row_revision=row_revision+1 WHERE workspace_id=$6 AND id=$7 AND row_revision=$8 AND deleted_at IS NULL",
        &t.note,&t.party,&t.account,&t.attrs,&t.category,w,tid,command.expected_revision);
    }
    if let Some(update) = &p.source_update {
        let revision = command
            .expected_revision
            .checked_add(1)
            .ok_or_else(changed)?;
        match update {
            facts::SourceUpdate::Replace { payload, metadata } => {
                one!(tx,"UPDATE cash_transactions SET source_payload=?5,relation_metadata=?1 WHERE workspace_id=?2 AND id=?3 AND row_revision=?4 AND deleted_at IS NULL",
                    "UPDATE cash_transactions SET source_payload=$5::json,relation_metadata=$1::json WHERE workspace_id=$2 AND id=$3 AND row_revision=$4 AND deleted_at IS NULL",
                    metadata,w,tid,revision,payload);
            }
            facts::SourceUpdate::Metadata(metadata) => {
                one!(tx,"UPDATE cash_transactions SET relation_metadata=?1 WHERE workspace_id=?2 AND id=?3 AND row_revision=?4 AND deleted_at IS NULL",
                    "UPDATE cash_transactions SET relation_metadata=$1::json WHERE workspace_id=$2 AND id=$3 AND row_revision=$4 AND deleted_at IS NULL",
                    metadata,w,tid,revision);
            }
        }
    }
    let mut movements = vec![];
    if let Some(next) = &p.financial {
        movements.push((tid, command.expected_revision, next, "manual"));
    }
    if let Some(pair) = &p.pair {
        for leg in pair.legs.iter().filter(|leg| leg.changed) {
            movements.push((leg.id, leg.revision, &leg.values, "manual_transfer"));
        }
    }
    for (transaction, revision, next, origin) in movements {
        let occurred = format!("{}Z", next.occurred.sqlite_text());
        one!(tx,"UPDATE cash_transactions SET account_id=?1,amount=?2,currency=?3,occurred_at=?4,record_type=?5,record_subtype=?6,
          row_revision=row_revision+1 WHERE workspace_id=?7 AND id=?8 AND row_revision=?9 AND state='posted' AND record_origin=?10 AND deleted_at IS NULL",
        "UPDATE cash_transactions SET account_id=$1,amount=$2::numeric,currency=$3,occurred_at=$4::timestamptz,record_type=$5,record_subtype=$6,
          row_revision=row_revision+1 WHERE workspace_id=$7 AND id=$8 AND row_revision=$9 AND state='posted' AND record_origin=$10 AND deleted_at IS NULL",
        next.account,&next.amount,&next.currency,&occurred,&next.kind,&next.subtype,w,transaction,revision,origin);
    }
    if let Some(pair) = p.pair.as_ref().filter(|p| p.changed()) {
        for leg in pair.legs.iter().filter(|leg| leg.changed) {
            let v = &leg.values;
            one!(tx,"UPDATE cash_transaction_components SET account_id=?1,amount=?2,currency=?3 WHERE workspace_id=?4 AND cash_transaction_id=?5 AND id=?6 AND ordinal=0",
                 "UPDATE cash_transaction_components SET account_id=$1,amount=$2,currency=$3 WHERE workspace_id=$4 AND cash_transaction_id=$5 AND id=$6 AND ordinal=0",
                v.account,&v.amount,&v.currency,w,leg.id,leg.component);
        }
        one!(tx,"UPDATE transaction_relations SET row_revision=row_revision+1 WHERE workspace_id=?1 AND id=?2 AND row_revision=?3 AND active",
             "UPDATE transaction_relations SET row_revision=row_revision+1 WHERE workspace_id=$1 AND id=$2 AND row_revision=$3 AND active",
             w,pair.relation,pair.revision);
    }
    if !command.edit_entry() || p.financial.is_some() {
        let replace = command.patch.contains_key("components");
        let draft_parts = p
            .funds
            .as_ref()
            .is_some_and(|f| command.writes_parts(&f.granularity));
        if replace {
            reserve_ordinals(tx, w, tid, &p.parts).await?;
        }
        if draft_parts || p.financial.is_some() {
            for part in &p.parts {
                let account = part.account_id.as_deref().map(id).transpose()?;
                if part.component_id.is_empty() {
                    one!(tx,"INSERT INTO cash_transaction_components(workspace_id,cash_transaction_id,ordinal,account_id,amount,currency) VALUES(?1,?2,?3,?4,?5,?6)",
                         "INSERT INTO cash_transaction_components(workspace_id,cash_transaction_id,ordinal,account_id,amount,currency) VALUES($1,$2,$3,$4,$5,$6)",
                         w,tid,part.ordinal,account,&part.amount,&part.currency);
                } else {
                    one!(tx,"UPDATE cash_transaction_components SET account_id=?1,amount=?2,currency=?3,ordinal=?7 WHERE workspace_id=?4 AND cash_transaction_id=?5 AND id=?6",
                         "UPDATE cash_transaction_components SET account_id=$1,amount=$2,currency=$3,ordinal=$7 WHERE workspace_id=$4 AND cash_transaction_id=$5 AND id=$6",
                         account,&part.amount,&part.currency,w,tid,id(&part.component_id)?,part.ordinal);
                }
            }
        }
        for &(issue, revision) in &p.resolved {
            one!(tx,"DELETE FROM cash_transaction_issues WHERE workspace_id=?1 AND transaction_id=?2 AND id=?3 AND revision=?4",
             "DELETE FROM cash_transaction_issues WHERE workspace_id=$1 AND transaction_id=$2 AND id=$3 AND revision=$4",
             w,tid,issue,revision);
        }
        for &(code, field) in &p.problems {
            one!(tx,"INSERT INTO cash_transaction_issues(workspace_id,transaction_id,issue_key,code,field_path,origin,created_at,updated_at)
            VALUES(?1,?2,?3,?4,?5,'{}',CURRENT_TIMESTAMP,CURRENT_TIMESTAMP)",
             "INSERT INTO cash_transaction_issues(workspace_id,transaction_id,issue_key,code,field_path,origin,created_at,updated_at)
            VALUES($1,$2,$3,$4,$5,'{}',CURRENT_TIMESTAMP,CURRENT_TIMESTAMP)",
            w,tid,Uuid::new_v4().to_string(),code,field);
        }
    }
    if p.write_entry {
        entry(tx, w, &p).await?;
        if let Some((standalone, standalone_flags)) = &p.standalone {
            one!(tx,"UPDATE cash_entry_members SET standalone_values=?1,standalone_manual_fields=?2 WHERE workspace_id=?3 AND entry_id=?4 AND transaction_id=?5",
        "UPDATE cash_entry_members SET standalone_values=$1::json,standalone_manual_fields=$2::json WHERE workspace_id=$3 AND entry_id=$4 AND transaction_id=$5",
        standalone,standalone_flags,w,&p.entry_id,tid);
        }
    }
    let mut relations = Vec::new();
    if let Some(check) = p.transfer.as_ref() {
        if check.remove {
            crate::relation::retire_suggestion(tx, w, check.relation).await?;
            relations.push((check.relation, "removed"));
        } else {
            one!(tx,"UPDATE cash_relation_candidates SET expected_row_revision=expected_row_revision+1
                WHERE workspace_id=?1 AND relation_id=?2 AND candidate_transaction_id=?3 AND expected_row_revision=?4 AND validity='valid'",
                "UPDATE cash_relation_candidates SET expected_row_revision=expected_row_revision+1
                WHERE workspace_id=$1 AND relation_id=$2 AND candidate_transaction_id=$3 AND expected_row_revision=$4 AND validity='valid'",
                w,check.relation,tid,command.expected_revision);
        }
    }
    let no_changes = p.duplicate && command.issue_resolutions.is_empty();
    let attention = outcomes
        .iter()
        .filter(|(id, _)| p.attention.contains(id))
        .count();
    record(
        tx,
        access,
        command,
        plan,
        key,
        ResultRows {
            outcomes,
            summary,
            pending,
            no_changes,
            attention,
            relations,
        },
    )
    .await
}

pub(super) async fn entry(tx: &mut WorkspaceTx, w: &str, p: &facts::Prepared) -> FtResult<()> {
    let e = &p.entry;
    one!(tx,"UPDATE cash_entries SET note=?1,counterparty=?2,counterparty_account=?3,counterparty_account_attrs=?4,category_id=?5,
         manual_fields=?6,revision=revision+1 WHERE workspace_id=?7 AND id=?8 AND revision=?9",
         "UPDATE cash_entries SET note=$1,counterparty=$2,counterparty_account=$3,counterparty_account_attrs=$4::json,category_id=$5,
         manual_fields=$6::json,revision=revision+1 WHERE workspace_id=$7 AND id=$8 AND revision=$9",
         &e.note,&e.party,&e.account,&e.attrs,&e.category,&p.flags,w,&p.entry_id,p.entry_rev);
    Ok(())
}

pub(super) struct ResultRows {
    pub outcomes: Vec<(String, &'static str)>,
    pub summary: Value,
    pub pending: i64,
    pub no_changes: bool,
    pub attention: usize,
    pub relations: Vec<(i64, &'static str)>,
}

pub(super) async fn record(
    tx: &mut WorkspaceTx,
    access: &WorkspaceAccess,
    command: &Change,
    plan: Option<&Plan>,
    key: &str,
    rows: ResultRows,
) -> FtResult<Value> {
    let w = &access.workspace;
    let ResultRows {
        outcomes,
        summary,
        pending,
        no_changes,
        attention,
        relations,
    } = rows;
    let (seq,) = if no_changes {
        rows!(
            tx,
            w,
            (i64,),
            "SELECT ledger_seq FROM workspaces WHERE id=$1"
        )
    } else {
        rows!(
            tx,
            w,
            (i64,),
            "UPDATE workspaces SET ledger_seq=ledger_seq+1 WHERE id=$1 AND ledger_seq<9223372036854775807 RETURNING CAST(ledger_seq AS BIGINT)"
        )
    }
    .pop()
    .ok_or_else(changed)?;
    let receipt = Uuid::new_v4().to_string();
    let (kind, hash, plan_id, context_kind, context_digest) = match plan {
        Some(p) => (
            "mutation",
            digest(&p.id, p.revision),
            Some(&p.id),
            Some("edit"),
            Some(sha256_hex(&p.context)),
        ),
        None => ("save_draft", direct::digest(command), None, None, None),
    };
    let status = if no_changes {
        "no_changes"
    } else {
        "completed"
    };
    let mut result = json!({"receipt_id":receipt,"operation_kind":kind,"committed":true,
        "created_at":LedgerTime::now().wire_text(),"status":status,"summary":summary,
        "projection_version":seq,"ledger_seq":seq.to_string()});
    if let Some(plan_id) = plan_id {
        result["plan_id"] = json!(plan_id);
        result["needs_attention_count"] = json!(attention);
        result["pending_item_count"] = json!(pending);
        result["retained_transaction_id"] = json!(command
            .merge()
            .and_then(|r| r.target_transaction_id.as_ref())
            .unwrap_or(&command.transaction_id));
    }
    one!(tx,"INSERT INTO cash_mutation_receipts(id,workspace_id,user_id,idempotency_key,request_digest,operation_kind,plan_id,
         context_kind,context_digest,result_summary,created_at) VALUES(?1,?2,?3,?4,?5,?6,?7,?8,?9,?10,CURRENT_TIMESTAMP)",
        "INSERT INTO cash_mutation_receipts(id,workspace_id,user_id,idempotency_key,request_digest,operation_kind,plan_id,
         context_kind,context_digest,result_summary,created_at) VALUES($1,$2,$3,$4,$5,$6,$7,$8,$9,$10::json,CURRENT_TIMESTAMP)",
        &receipt,w,&access.user_id,key,hash,kind,plan_id,context_kind,context_digest,result.to_string());
    for (transaction, outcome) in outcomes {
        one!(tx,"INSERT INTO cash_mutation_results(workspace_id,receipt_id,result_kind,item_ref,outcome,transaction_id)
          VALUES(?1,?2,'row',?3,?4,?3)",
         "INSERT INTO cash_mutation_results(workspace_id,receipt_id,result_kind,item_ref,outcome,transaction_id)
          VALUES($1,$2,'row',$3,$4,$3)",w,&receipt,&transaction,outcome);
    }
    for (id, state) in relations {
        one!(tx,"INSERT INTO cash_mutation_results(workspace_id,receipt_id,result_kind,item_ref,outcome,relation_id)
          VALUES(?1,?2,'relation',?3,?4,?3)",
          "INSERT INTO cash_mutation_results(workspace_id,receipt_id,result_kind,item_ref,outcome,relation_id)
          VALUES($1,$2,'relation',$3,$4,$3)",w,&receipt,id.to_string(),state);
    }
    Ok(result)
}

// 先释放被移除和改序项的序号，交换位置时也保留原支付项 ID、标签与来源。
async fn reserve_ordinals(
    tx: &mut WorkspaceTx,
    w: &str,
    tid: i64,
    parts: &[facts::Part],
) -> FtResult<()> {
    use std::collections::{BTreeMap, BTreeSet};
    let saved=rows!(tx,w,(i64,i64),"SELECT CAST(id AS BIGINT),CAST(ordinal AS BIGINT)
        FROM cash_transaction_components WHERE workspace_id=$1 AND cash_transaction_id=$2 ORDER BY id",tid);
    let target: BTreeMap<_, _> = parts
        .iter()
        .filter(|p| !p.component_id.is_empty())
        .map(|p| (p.component_id.as_str(), p.ordinal))
        .collect();
    let used: BTreeSet<_> = saved
        .iter()
        .map(|p| p.1)
        .chain(parts.iter().map(|p| p.ordinal))
        .collect();
    let mut available = (0..=i32::MAX as i64).rev().filter(|v| !used.contains(v));
    for (component, ordinal) in saved {
        let rows = if let Some(next) = target.get(component.to_string().as_str()) {
            if ordinal == *next {
                continue;
            }
            let free = available.next().ok_or_else(invalid)?;
            rows!(tx,w,(i64,),"UPDATE cash_transaction_components SET ordinal=$4 WHERE workspace_id=$1 AND cash_transaction_id=$2 AND id=$3 RETURNING CAST(id AS BIGINT)",tid,component,free)
        } else {
            rows!(tx,w,(i64,),"DELETE FROM cash_transaction_components WHERE workspace_id=$1 AND cash_transaction_id=$2 AND id=$3 RETURNING CAST(id AS BIGINT)",tid,component)
        };
        if rows.len() != 1 {
            return Err(changed());
        }
    }
    Ok(())
}
