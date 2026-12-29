use super::{replay, Replay};
use crate::{
    state::AppState,
    workspace_access::{WorkspaceAccess, WorkspaceTx},
};
use ft_core::{
    json::{canonical_digest, sha256_hex},
    FtError, FtResult,
};
use serde_json::{json, Value};

pub(crate) struct Batch<'a> {
    access: &'a WorkspaceAccess,
    key: &'a str,
    operation: &'static str,
    digest: String,
}

impl<'a> Batch<'a> {
    pub(crate) fn new(
        access: &'a WorkspaceAccess,
        key: &'a str,
        operation: &'static str,
        body: &Value,
    ) -> Self {
        Self {
            access,
            key,
            operation,
            digest: canonical_digest(body),
        }
    }

    pub(crate) fn workspace(&self) -> &str {
        &self.access.workspace
    }

    pub(crate) fn child<'b>(
        &'b self,
        key: &'b str,
        operation: &'static str,
        index: usize,
    ) -> Batch<'b> {
        Batch {
            access: self.access,
            key,
            operation,
            digest: sha256_hex(&format!("sync:{}:{index}", self.digest)),
        }
    }

    pub(crate) async fn begin(&self, state: &AppState) -> FtResult<(WorkspaceTx, Option<Value>)> {
        let mut tx = self.access.begin_write(state).await?;
        let saved = replay(
            &mut tx,
            &self.access.workspace,
            &self.access.user_id,
            self.key,
            Replay::Batch(self.operation, &self.digest),
        )
        .await?;
        Ok((tx, saved))
    }

    pub(crate) async fn finish(&self, mut tx: WorkspaceTx, mut summary: Value) -> FtResult<Value> {
        let w = &self.access.workspace;
        let seq = tx.advance(w).await?;
        summary["ledger_seq"] = json!(seq);
        let id = uuid::Uuid::new_v4().to_string();
        let statement = match tx {
            WorkspaceTx::Sqlite(_) => "INSERT INTO cash_mutation_receipts
              (id,workspace_id,user_id,idempotency_key,request_digest,operation_kind,context_kind,context_digest,result_summary,created_at)
              VALUES ($1,$2,$3,$4,$5,$6,'edit',$7,$8,CURRENT_TIMESTAMP)",
            WorkspaceTx::Postgres(_) => "INSERT INTO cash_mutation_receipts
              (id,workspace_id,user_id,idempotency_key,request_digest,operation_kind,context_kind,context_digest,result_summary,created_at)
              VALUES ($1,$2,$3,$4,$5,$6,'edit',$7,$8::json,CURRENT_TIMESTAMP)",
        };
        if tx
            .execute(
                statement,
                &[
                    &id,
                    w,
                    &self.access.user_id,
                    self.key,
                    &self.digest,
                    self.operation,
                    &sha256_hex(self.key),
                    &summary.to_string(),
                ],
            )
            .await?
            != 1
        {
            return Err(FtError::internal("storage_unavailable"));
        }
        tx.commit().await?;
        Ok(json!({"receipt_id":id,"result_summary":summary,"replayed":false}))
    }
}
