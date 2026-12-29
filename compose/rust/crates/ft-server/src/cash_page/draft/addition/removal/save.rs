use super::*;
use write::one;

impl Part {
    async fn persist(&self, tx: &mut WorkspaceTx, w: &str) -> FtResult<String> {
        let id = if self.retain {
            self.old.clone()
        } else {
            Uuid::new_v4().to_string()
        };
        let f = &self.fields.values;
        let root = self.projection.root;
        let category = f["category_id"].as_str();
        let note = f["note"].as_str().ok_or_else(changed)?;
        let party = f["counterparty"].as_str().ok_or_else(changed)?;
        let account = f["counterparty_account"].as_str().ok_or_else(changed)?;
        let attrs = f["counterparty_account_attrs"].to_string();
        let flags = json!(self.fields.manual).to_string();
        if self.retain {
            one!(tx,"UPDATE cash_entries SET root_transaction_id=?1,revision=?2,category_id=?3,note=?4,counterparty=?5,
                counterparty_account=?6,counterparty_account_attrs=?7,manual_fields=?8,split_inherit=NULL
                WHERE workspace_id=?9 AND id=?10 AND identity_transaction_id=?11",
                "UPDATE cash_entries SET root_transaction_id=$1,revision=$2,category_id=$3,note=$4,counterparty=$5,
                counterparty_account=$6,counterparty_account_attrs=$7::json,manual_fields=$8::json,split_inherit=NULL
                WHERE workspace_id=$9 AND id=$10 AND identity_transaction_id=$11",
                root,self.revision,category,note,party,account,attrs,flags,w,&id,self.identity);
        } else {
            one!(tx,"INSERT INTO cash_entries(root_transaction_id,revision,category_id,note,counterparty,
                counterparty_account,counterparty_account_attrs,manual_fields,workspace_id,id,identity_transaction_id)
                VALUES (?1,?2,?3,?4,?5,?6,?7,?8,?9,?10,?11)",
                "INSERT INTO cash_entries(root_transaction_id,revision,category_id,note,counterparty,
                counterparty_account,counterparty_account_attrs,manual_fields,workspace_id,id,identity_transaction_id)
                VALUES ($1,$2,$3,$4,$5,$6,$7::json,$8::json,$9,$10,$11)",
                root,self.revision,category,note,party,account,attrs,flags,w,&id,self.identity);
        }
        Ok(id)
    }
}

impl Prepared {
    pub(in crate::cash_page::draft) async fn save(
        self,
        tx: &mut WorkspaceTx,
        access: &WorkspaceAccess,
        plan: &Plan,
        key: &str,
    ) -> FtResult<Value> {
        let w = &access.workspace;
        let mut relations = vec![];
        for link in &self.links {
            one!(tx,"UPDATE transaction_relations SET active=false,row_revision=row_revision+1,decision_source='manual',
                decided_by=?1,decided_at=CURRENT_TIMESTAMP,decision_reason='user_removed'
                WHERE workspace_id=?2 AND id=?3 AND active AND state='confirmed' AND row_revision=?4",
                "UPDATE transaction_relations SET active=false,row_revision=row_revision+1,decision_source='manual',
                decided_by=$1,decided_at=CURRENT_TIMESTAMP,decision_reason='user_removed'
                WHERE workspace_id=$2 AND id=$3 AND active AND state='confirmed' AND row_revision=$4",
                &access.user_id,w,link.id,link.revision);
            tx.execute(
                "UPDATE cash_relation_candidates SET validity='stale' WHERE workspace_id=$1 AND
                relation_id=CAST(CAST($2 AS TEXT) AS BIGINT) AND validity='valid'",
                &[w, &link.id.to_string()],
            )
            .await?;
            relations.push((link.id, "removed"));
        }
        for part in &self.parts {
            let id = part.persist(tx, w).await?;
            for member in &part.projection.members {
                let old = self.members.get(member).ok_or_else(changed)?;
                one!(tx,"UPDATE cash_entry_members SET entry_id=?1,standalone_values=?2,standalone_manual_fields=?3
                    WHERE workspace_id=?4 AND entry_id=?5 AND transaction_id=?6",
                    "UPDATE cash_entry_members SET entry_id=$1,standalone_values=$2::json,standalone_manual_fields=$3::json
                    WHERE workspace_id=$4 AND entry_id=$5 AND transaction_id=$6",
                    &id,json!(old.values).to_string(),json!(old.manual).to_string(),w,&part.old,member);
            }
        }
        let mut summary = self.preview.summary;
        summary["duplicate"] = json!(1);
        write::record(
            tx,
            access,
            &plan.command,
            Some(plan),
            key,
            write::ResultRows {
                outcomes: vec![(plan.command.transaction_id.clone(), "duplicate")],
                summary,
                pending: self
                    .parts
                    .iter()
                    .filter(|p| p.projection.attention > 0)
                    .count() as i64,
                no_changes: false,
                attention: self.attention,
                relations,
            },
        )
        .await
    }
}
