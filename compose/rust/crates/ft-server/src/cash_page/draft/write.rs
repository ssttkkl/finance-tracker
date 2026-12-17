use super::*;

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
    macro_rules! one {
        ($sqlite:literal,$postgres:literal,$($v:expr),+)=>{{
            let n=match tx {
                WorkspaceTx::Sqlite(db)=>sqlx::query($sqlite)$(.bind($v))+.execute(&mut **db).await.map(|r|r.rows_affected()),
                WorkspaceTx::Postgres(db)=>sqlx::query($postgres)$(.bind($v))+.execute(&mut **db).await.map(|r|r.rows_affected()),
            }.map_err(|_|FtError::new(503,"storage_unavailable"))?;
            if n!=1{return Err(changed())}
        }}
    }
    let pending = i64::from(p.pending());
    let outcomes = p.results(command);
    let summary = p.summary(command, false);
    if !command.edit_entry() {
        let t = &p.transaction;
        let state = if command.finalize() {
            "posted"
        } else {
            "draft"
        };
        one!("UPDATE cash_transactions SET note=?1,counterparty=?2,counterparty_account=?3,counterparty_account_attrs=?4,category_id=?5,
        state=?10,manual_overrides=?6,row_revision=row_revision+1 WHERE workspace_id=?7 AND id=?8 AND row_revision=?9 AND state='draft' AND deleted_at IS NULL",
        "UPDATE cash_transactions SET note=$1,counterparty=$2,counterparty_account=$3,counterparty_account_attrs=$4::json,category_id=$5,
        state=$10,manual_overrides=$6::json,row_revision=row_revision+1 WHERE workspace_id=$7 AND id=$8 AND row_revision=$9 AND state='draft' AND deleted_at IS NULL",
        &t.note,&t.party,&t.account,&t.attrs,&t.category,&p.overrides,w,tid,command.expected_revision,state);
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
        one!("UPDATE cash_transactions SET account_id=?1,amount=?2,currency=?3,occurred_at=?4,record_type=?5,record_subtype=?6,
          row_revision=row_revision+1 WHERE workspace_id=?7 AND id=?8 AND row_revision=?9 AND state='posted' AND record_origin=?10 AND deleted_at IS NULL",
        "UPDATE cash_transactions SET account_id=$1,amount=$2::numeric,currency=$3,occurred_at=$4::timestamptz,record_type=$5,record_subtype=$6,
          row_revision=row_revision+1 WHERE workspace_id=$7 AND id=$8 AND row_revision=$9 AND state='posted' AND record_origin=$10 AND deleted_at IS NULL",
        next.account,&next.amount,&next.currency,&occurred,&next.kind,&next.subtype,w,transaction,revision,origin);
    }
    if let Some(pair) = p.pair.as_ref().filter(|p| p.changed()) {
        for leg in pair.legs.iter().filter(|leg| leg.changed) {
            let v = &leg.values;
            one!("UPDATE cash_transaction_components SET account_id=?1,amount=?2,currency=?3 WHERE workspace_id=?4 AND cash_transaction_id=?5 AND id=?6 AND ordinal=0",
                 "UPDATE cash_transaction_components SET account_id=$1,amount=$2,currency=$3 WHERE workspace_id=$4 AND cash_transaction_id=$5 AND id=$6 AND ordinal=0",
                v.account,&v.amount,&v.currency,w,leg.id,leg.component);
        }
        one!("UPDATE transaction_relations SET row_revision=row_revision+1 WHERE workspace_id=?1 AND id=?2 AND row_revision=?3 AND active",
             "UPDATE transaction_relations SET row_revision=row_revision+1 WHERE workspace_id=$1 AND id=$2 AND row_revision=$3 AND active",
             w,pair.relation,pair.revision);
    }
    if !command.edit_entry() || p.financial.is_some() {
        for part in &p.parts {
            let account = part.account_id.as_deref().map(id).transpose()?;
            one!("UPDATE cash_transaction_components SET account_id=?1,amount=?2,currency=?3 WHERE workspace_id=?4 AND cash_transaction_id=?5 AND id=?6 AND ordinal=?7",
            "UPDATE cash_transaction_components SET account_id=$1,amount=$2,currency=$3 WHERE workspace_id=$4 AND cash_transaction_id=$5 AND id=$6 AND ordinal=$7",
            account,&part.amount,&part.currency,w,tid,id(&part.component_id)?,part.ordinal);
        }
        for (issue, revision) in p.resolved {
            one!("DELETE FROM cash_transaction_issues WHERE workspace_id=?1 AND transaction_id=?2 AND id=?3 AND revision=?4",
             "DELETE FROM cash_transaction_issues WHERE workspace_id=$1 AND transaction_id=$2 AND id=$3 AND revision=$4",
             w,tid,issue,revision);
        }
        if p.missing_amount {
            one!("INSERT INTO cash_transaction_issues(workspace_id,transaction_id,issue_key,code,field_path,origin,created_at,updated_at)
            VALUES(?1,?2,?3,'allocation_amount_missing','components','{}',CURRENT_TIMESTAMP,CURRENT_TIMESTAMP)",
             "INSERT INTO cash_transaction_issues(workspace_id,transaction_id,issue_key,code,field_path,origin,created_at,updated_at)
            VALUES($1,$2,$3,'allocation_amount_missing','components','{}',CURRENT_TIMESTAMP,CURRENT_TIMESTAMP)",
            w,tid,Uuid::new_v4().to_string());
        }
    }
    if p.write_entry {
        let e = &p.entry;
        one!("UPDATE cash_entries SET note=?1,counterparty=?2,counterparty_account=?3,counterparty_account_attrs=?4,category_id=?5,
         manual_fields=?6,revision=revision+1 WHERE workspace_id=?7 AND id=?8 AND revision=?9",
         "UPDATE cash_entries SET note=$1,counterparty=$2,counterparty_account=$3,counterparty_account_attrs=$4::json,category_id=$5,
         manual_fields=$6::json,revision=revision+1 WHERE workspace_id=$7 AND id=$8 AND revision=$9",
         &e.note,&e.party,&e.account,&e.attrs,&e.category,&p.flags,w,&p.entry_id,p.entry_rev);
        if let Some((standalone, standalone_flags)) = &p.standalone {
            one!("UPDATE cash_entry_members SET standalone_values=?1,standalone_manual_fields=?2 WHERE workspace_id=?3 AND entry_id=?4 AND transaction_id=?5",
        "UPDATE cash_entry_members SET standalone_values=$1::json,standalone_manual_fields=$2::json WHERE workspace_id=$3 AND entry_id=$4 AND transaction_id=$5",
        standalone,standalone_flags,w,&p.entry_id,tid);
        }
    }
    let (seq,) = if p.duplicate {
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
    let status = if p.duplicate {
        "no_changes"
    } else {
        "completed"
    };
    let mut result = json!({"receipt_id":receipt,"operation_kind":kind,"committed":true,
        "created_at":LedgerTime::now().wire_text(),"status":status,"summary":summary,
        "projection_version":seq,"ledger_seq":seq.to_string()});
    if let Some(plan_id) = plan_id {
        result["plan_id"] = json!(plan_id);
        let attention = outcomes
            .iter()
            .filter(|(id, _)| p.attention.contains(id))
            .count();
        result["needs_attention_count"] = json!(attention);
        result["pending_item_count"] = json!(pending);
        result["retained_transaction_id"] = json!(command.transaction_id);
    }
    one!("INSERT INTO cash_mutation_receipts(id,workspace_id,user_id,idempotency_key,request_digest,operation_kind,plan_id,
         context_kind,context_digest,result_summary,created_at) VALUES(?1,?2,?3,?4,?5,?6,?7,?8,?9,?10,CURRENT_TIMESTAMP)",
        "INSERT INTO cash_mutation_receipts(id,workspace_id,user_id,idempotency_key,request_digest,operation_kind,plan_id,
         context_kind,context_digest,result_summary,created_at) VALUES($1,$2,$3,$4,$5,$6,$7,$8,$9,$10::json,CURRENT_TIMESTAMP)",
        &receipt,w,&access.user_id,key,hash,kind,plan_id,context_kind,context_digest,result.to_string());
    for (transaction, outcome) in outcomes {
        one!("INSERT INTO cash_mutation_results(workspace_id,receipt_id,result_kind,item_ref,outcome,transaction_id)
          VALUES(?1,?2,'row',?3,?4,?3)",
         "INSERT INTO cash_mutation_results(workspace_id,receipt_id,result_kind,item_ref,outcome,transaction_id)
          VALUES($1,$2,'row',$3,$4,$3)",w,&receipt,&transaction,outcome);
    }
    Ok(result)
}
