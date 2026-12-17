use super::*;
use std::{collections::BTreeMap, sync::Mutex, time::Duration};

fn marker(id: &str) -> String {
    format!("ed-{}", &sha256_hex(id)[..32])
}
type Plans = BTreeMap<String, (Arc<Plan>, usize)>;
#[derive(Clone, Default)]
pub(crate) struct Store(Arc<Mutex<Plans>>);
impl Store {
    fn plans(&self) -> std::sync::MutexGuard<'_, Plans> {
        self.0.lock().unwrap_or_else(|p| p.into_inner())
    }
    pub(crate) fn start_cleanup(&self, interval: Duration) -> tokio::task::JoinHandle<()> {
        let store = self.clone();
        tokio::spawn(async move {
            loop {
                tokio::time::sleep(interval).await;
                let now = LedgerTime::now().micros();
                store.plans().retain(|_, (p, _)| p.expires.micros() > now);
            }
        })
    }
    pub(super) fn remove(&self, id: &str) {
        self.plans().remove(id);
    }
    fn reserve(&self, plan: Arc<Plan>, bytes: usize) -> FtResult<()> {
        let mut plans = self.plans();
        if plans.len() >= 4096
            || plans.values().map(|(_, n)| *n).sum::<usize>() + bytes > 32 * 1024 * 1024
        {
            return Err(FtError::new(503, "plan_capacity_exceeded"));
        }
        plans.insert(plan.id.clone(), (plan, bytes));
        Ok(())
    }
}
pub(super) async fn publish(
    mut tx: WorkspaceTx,
    state: &AppState,
    access: &WorkspaceAccess,
    plan: Arc<Plan>,
    size: usize,
) -> FtResult<()> {
    let prev = plan.command.previous_plan_id.as_deref();
    if let Some(id) = prev {
        consume(&mut tx, access, id).await?;
    }
    let purge=match tx{
        WorkspaceTx::Sqlite(_)=>"DELETE FROM cash_mutation_plans WHERE workspace_id=$1 AND kind='edit' AND id LIKE 'ed-%' AND created_at<datetime('now','-1 hour')",
        WorkspaceTx::Postgres(_)=>"DELETE FROM cash_mutation_plans WHERE workspace_id=$1 AND kind='edit' AND id LIKE 'ed-%' AND created_at<CURRENT_TIMESTAMP-INTERVAL '1 hour'",
    };
    tx.execute(purge, &[&access.workspace]).await?;
    tx.execute("INSERT INTO cash_mutation_plans (workspace_id,id,user_id,kind,status,base_ledger_seq,plan,created_at,updated_at)
     SELECT id,$2,$3,'edit','open',ledger_seq,'{}',CURRENT_TIMESTAMP,CURRENT_TIMESTAMP FROM workspaces WHERE id=$1",
     &[&access.workspace,&marker(&plan.id),&access.user_id]).await?;
    // 先预留容量。只有同一事务中的标记提交后，其他请求才能使用该计划。
    let bytes = size
        + serde_json::to_vec(&(&plan.view, &plan.members, &plan.diffs))
            .map_err(|_| incomplete())?
            .len();
    state.drafts.reserve(plan.clone(), bytes)?;
    if let Err(error) = tx.commit().await {
        // 预览失败对账本没有写入。即使数据库已提交标记，丢弃正文也能阻止执行。
        state.drafts.remove(&plan.id);
        return Err(error);
    }
    if let Some(id) = prev {
        state.drafts.remove(id);
    }
    Ok(())
}

pub(super) async fn current(
    tx: &mut WorkspaceTx,
    state: &AppState,
    access: &WorkspaceAccess,
    id: &str,
) -> FtResult<Arc<Plan>> {
    if rows!(tx,&access.workspace,(String,),"SELECT id FROM cash_mutation_plans WHERE workspace_id=$1 AND user_id=$2 AND id=$3 AND kind='edit' AND status='open'",&access.user_id,marker(id)).is_empty(){
        return Err(changed())
    }
    let plan = state
        .drafts
        .plans()
        .get(id)
        .map(|(p, _)| p.clone())
        .ok_or_else(expired)?;
    if plan.expires.micros() <= LedgerTime::now().micros() {
        return Err(expired());
    }
    Ok(plan)
}
pub(super) async fn by_context(
    tx: &mut WorkspaceTx,
    state: &AppState,
    access: &WorkspaceAccess,
    key: &str,
) -> FtResult<Arc<Plan>> {
    let ids: Vec<_> = state
        .drafts
        .plans()
        .values()
        .filter(|(p, _)| p.context == key)
        .map(|(p, _)| p.id.clone())
        .collect();
    for id in ids {
        match current(tx, state, access, &id).await {
            Err(e) if e.status == 409 => continue,
            result => return result,
        }
    }
    Err(expired())
}
pub(super) async fn cancel(
    tx: &mut WorkspaceTx,
    access: &WorkspaceAccess,
    id: &str,
) -> FtResult<u64> {
    tx.execute("DELETE FROM cash_mutation_plans WHERE workspace_id=$1 AND user_id=$2 AND id=$3 AND kind='edit' AND status='open'",&[&access.workspace,&access.user_id,&marker(id)]).await
}
pub(super) async fn consume(
    tx: &mut WorkspaceTx,
    access: &WorkspaceAccess,
    id: &str,
) -> FtResult<()> {
    if cancel(tx, access, id).await? != 1 {
        return Err(changed());
    }
    Ok(())
}
