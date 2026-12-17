use super::*;

pub(super) async fn apply(
    tx: &mut WorkspaceTx,
    access: &WorkspaceAccess,
    plan: &Plan,
    p: facts::Prepared,
    key: &str,
) -> FtResult<Value> {
    let w = &access.workspace;
    let tid = id(&plan.command.transaction_id)?;
    macro_rules! one {
        ($sqlite:literal,$postgres:literal,$($v:expr),+)=>{{
            let n=match tx {
                WorkspaceTx::Sqlite(db)=>sqlx::query($sqlite)$(.bind($v))+.execute(&mut **db).await.map(|r|r.rows_affected()),
                WorkspaceTx::Postgres(db)=>sqlx::query($postgres)$(.bind($v))+.execute(&mut **db).await.map(|r|r.rows_affected()),
            }.map_err(|_|FtError::new(503,"storage_unavailable"))?;
            if n!=1{return Err(changed())}
        }}
    }
    let t = &p.transaction;
    one!("UPDATE cash_transactions SET note=?1,counterparty=?2,counterparty_account=?3,counterparty_account_attrs=?4,category_id=?5,
        manual_overrides=?6,row_revision=row_revision+1 WHERE workspace_id=?7 AND id=?8 AND row_revision=?9 AND state='draft' AND deleted_at IS NULL",
        "UPDATE cash_transactions SET note=$1,counterparty=$2,counterparty_account=$3,counterparty_account_attrs=$4::json,category_id=$5,
        manual_overrides=$6::json,row_revision=row_revision+1 WHERE workspace_id=$7 AND id=$8 AND row_revision=$9 AND state='draft' AND deleted_at IS NULL",
        &t.note,&t.party,&t.account,&t.attrs,&t.category,&p.overrides,w,tid,plan.command.expected_revision);
    for part in &p.parts {
        let account = part.account_id.as_deref().map(id).transpose()?;
        one!("UPDATE cash_transaction_components SET account_id=?1,amount=?2,currency=?3 WHERE workspace_id=?4 AND cash_transaction_id=?5 AND id=?6 AND ordinal=?7",
            "UPDATE cash_transaction_components SET account_id=$1,amount=$2,currency=$3 WHERE workspace_id=$4 AND cash_transaction_id=$5 AND id=$6 AND ordinal=$7",
            account,&part.amount,&part.currency,w,tid,id(&part.component_id)?,part.ordinal);
    }
    let e = &p.entry;
    one!("UPDATE cash_entries SET note=?1,counterparty=?2,counterparty_account=?3,counterparty_account_attrs=?4,category_id=?5,
         manual_fields=?6,revision=revision+1 WHERE workspace_id=?7 AND id=?8 AND revision=?9",
         "UPDATE cash_entries SET note=$1,counterparty=$2,counterparty_account=$3,counterparty_account_attrs=$4::json,category_id=$5,
         manual_fields=$6::json,revision=revision+1 WHERE workspace_id=$7 AND id=$8 AND revision=$9",
         &e.note,&e.party,&e.account,&e.attrs,&e.category,&p.flags,w,&p.entry_id,p.entry_rev);
    one!("UPDATE cash_entry_members SET standalone_values=?1,standalone_manual_fields=?2 WHERE workspace_id=?3 AND entry_id=?4 AND transaction_id=?5",
        "UPDATE cash_entry_members SET standalone_values=$1::json,standalone_manual_fields=$2::json WHERE workspace_id=$3 AND entry_id=$4 AND transaction_id=$5",
        &p.standalone,&p.standalone_flags,w,&p.entry_id,tid);
    let (seq,)=rows!(tx,w,(i64,),"UPDATE workspaces SET ledger_seq=ledger_seq+1 WHERE id=$1 AND ledger_seq<9223372036854775807 RETURNING CAST(ledger_seq AS BIGINT)").pop().ok_or_else(changed)?;
    let receipt = Uuid::new_v4().to_string();
    let result = json!({"receipt_id":receipt,"plan_id":plan.id,"operation_kind":"mutation","committed":true,
        "created_at":LedgerTime::now().wire_text(),"status":"completed","summary":{"saved_draft":1},
        "needs_attention_count":1,"pending_item_count":1,"projection_version":seq,"ledger_seq":seq.to_string(),
        "retained_transaction_id":plan.command.transaction_id});
    one!("INSERT INTO cash_mutation_receipts(id,workspace_id,user_id,idempotency_key,request_digest,operation_kind,plan_id,
         context_kind,context_digest,result_summary,created_at) VALUES(?1,?2,?3,?4,?5,'mutation',?6,'edit',?7,?8,CURRENT_TIMESTAMP)",
        "INSERT INTO cash_mutation_receipts(id,workspace_id,user_id,idempotency_key,request_digest,operation_kind,plan_id,
         context_kind,context_digest,result_summary,created_at) VALUES($1,$2,$3,$4,$5,'mutation',$6,'edit',$7,$8::json,CURRENT_TIMESTAMP)",
        &receipt,w,&access.user_id,key,digest(&plan.id,plan.revision),&plan.id,sha256_hex(&plan.context),result.to_string());
    Ok(result)
}
