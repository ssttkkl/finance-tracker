//! 两端共用预览名额。排队只保存请求和完成引用，分页数据仍由原批次提供。
use crate::{workspace_access::WorkspaceAccess, ApiError, AppState};
use axum::{
    extract::{Request, State},
    http::StatusCode,
    response::{IntoResponse, Response},
    Json,
};
use ft_contracts::{cash_ledger::OnlinePlanRef, ImportPage, PreviewJob};
use ft_core::{FtError, FtResult};
use std::{collections::HashMap, future::Future, sync::Arc, time::Duration};
use tokio::sync::{watch, Mutex, Semaphore};

pub(crate) enum Preview {
    Page(ImportPage),
    Plan(OnlinePlanRef),
}

#[derive(Clone)]
enum Ready {
    Batch(String),
    Plan(OnlinePlanRef),
}

struct Job {
    owner: WorkspaceAccess,
    result: watch::Receiver<Option<FtResult<Ready>>>,
}

#[derive(Clone)]
pub(crate) struct Queue {
    slots: Arc<Semaphore>,
    jobs: Arc<Mutex<HashMap<String, Job>>>,
}

impl Default for Queue {
    fn default() -> Self {
        Self {
            slots: Arc::new(Semaphore::new(4)),
            jobs: Default::default(),
        }
    }
}

fn pending(job_id: String) -> Response {
    (StatusCode::ACCEPTED, Json(PreviewJob { job_id })).into_response()
}

async fn revalidate(state: &AppState, access: &WorkspaceAccess) -> FtResult<()> {
    let (tx, _, writable) = access.begin_read_with_role(state).await?;
    tx.commit().await?;
    if !writable {
        return Err(FtError::forbidden("workspace_role_insufficient"));
    }
    Ok(())
}

pub(crate) async fn schedule<F, Work>(
    state: AppState,
    access: WorkspaceAccess,
    start: F,
) -> Result<Response, ApiError>
where
    F: FnOnce(AppState, WorkspaceAccess) -> Work + Send + 'static,
    Work: Future<Output = Result<Preview, ApiError>> + Send + 'static,
{
    let queue = state.previews.clone();
    if let Ok(_slot) = queue.slots.clone().try_acquire_owned() {
        let work = start(state.clone(), access.clone());
        let outcome = crate::diagnostics::run_task(async move {
            let _permit = _slot;
            work.await
        })
        .await
        .map_err(|_| FtError::internal("import_plan_failed"))?;
        revalidate(&state, &access).await?;
        return Ok(match outcome? {
            Preview::Page(page) => Json(page).into_response(),
            Preview::Plan(plan) => Json(plan).into_response(),
        });
    }
    let job_id = uuid::Uuid::new_v4().to_string();
    let (sender, result) = watch::channel(None);
    {
        let mut jobs = queue.jobs.lock().await;
        if jobs.len() >= 64
            || jobs
                .values()
                .filter(|j| j.owner.user_id == access.user_id)
                .count()
                >= 8
        {
            return Err(FtError::new(429, "import_preview_queue_full").into());
        }
        jobs.insert(
            job_id.clone(),
            Job {
                owner: access.clone(),
                result,
            },
        );
    }
    let id = job_id.clone();
    let ttl = Duration::from_secs(state.config.staging_ttl_seconds as u64);
    let worker = tokio::spawn(async move {
        let run = async {
            let _slot = tokio::time::timeout(ttl, queue.slots.acquire())
                .await
                .map_err(|_| FtError::new(410, "import_batch_expired"))?
                .map_err(|_| FtError::internal("import_plan_failed"))?;
            revalidate(&state, &access).await?;
            match start(state, access).await.map_err(|err| err.0)? {
                Preview::Page(page) => Ok(Ready::Batch(page.batch_id)),
                Preview::Plan(plan) => Ok(Ready::Plan(plan)),
            }
        };
        let _ = sender.send(Some(run.await));
    });
    let jobs = queue.jobs;
    tokio::spawn(async move {
        let _ = worker.await;
        tokio::time::sleep(Duration::from_secs(60)).await;
        jobs.lock().await.remove(&id);
    });
    Ok(pending(job_id))
}

pub(crate) async fn poll_preview(
    State(state): State<AppState>,
    access: WorkspaceAccess,
    request: Request,
) -> Result<Response, ApiError> {
    let bytes = axum::body::to_bytes(request.into_body(), 1024)
        .await
        .map_err(|_| FtError::new(413, "import_payload_invalid"))?;
    let PreviewJob { job_id } = super::files::object(&bytes)?;
    revalidate(&state, &access).await?;
    let outcome = read_job(&state, &access, job_id).await;
    revalidate(&state, &access).await?;
    outcome
}

async fn read_job(
    state: &AppState,
    access: &WorkspaceAccess,
    job_id: String,
) -> Result<Response, ApiError> {
    let ready = {
        let jobs = state.previews.jobs.lock().await;
        let job = jobs
            .get(&job_id)
            .filter(|j| j.owner.same_session(access))
            .ok_or_else(|| FtError::not_found("import_preview_job_not_found"))?;
        let closed = job.result.has_changed().is_err();
        let result = job.result.borrow().clone();
        match result {
            Some(outcome) => outcome?,
            None if closed => return Err(FtError::internal("import_plan_failed").into()),
            None => return Ok(pending(job_id)),
        }
    };
    let response = match ready {
        Ready::Batch(id) => {
            let page =
                super::review(state, &access.workspace, &access.user_id, &id, 0, 200).await?;
            Json(page).into_response()
        }
        Ready::Plan(plan) => {
            let batch =
                super::batch_for_write(state, &access.workspace, &access.user_id, &plan.plan_id)
                    .await?;
            match batch["status"].as_str() {
                Some("reviewed") => Json(plan).into_response(),
                Some("expired") => return Err(FtError::new(410, "import_batch_expired").into()),
                _ => return Err(FtError::conflict("plan_changed").into()),
            }
        }
    };
    Ok(response)
}
