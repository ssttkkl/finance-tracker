use crate::ApiError;
use axum::{
    extract::{MatchedPath, Request, State},
    http::HeaderName,
    middleware::Next,
    response::{IntoResponse, Response},
};
use ft_core::FtError;
use futures_util::FutureExt;
use serde_json::json;
use std::{
    backtrace::Backtrace,
    panic::AssertUnwindSafe,
    sync::{Arc, OnceLock},
    time::Instant,
};
use uuid::Uuid;

mod sentry;
pub const REQUEST_ID: HeaderName = HeaderName::from_static("x-request-id");

#[derive(Clone)]
pub struct Diagnostics {
    release: Option<String>,
    reporter: Option<sentry::Reporter>,
}

impl Diagnostics {
    pub fn from_env() -> Self {
        let release = ["FT_RELEASE", "RENDER_GIT_COMMIT"]
            .into_iter()
            .filter_map(|name| std::env::var(name).ok())
            .find(|s| s.len() == 40 && s.bytes().all(|b| b.is_ascii_hexdigit()));
        let reporter = std::env::var("FT_SENTRY_DSN")
            .ok()
            .and_then(|dsn| sentry::Reporter::start(&dsn));
        Self { release, reporter }
    }
}

pub async fn observe(State(config): State<Diagnostics>, request: Request, next: Next) -> Response {
    let start = Instant::now();
    let id = Uuid::new_v4().to_string();
    let route = request.extensions().get::<MatchedPath>().cloned();
    let route = route.as_ref().map_or("unknown", MatchedPath::as_str);
    let method = match request.method().as_str() {
        m @ ("GET" | "HEAD" | "POST" | "PATCH" | "PUT" | "DELETE" | "OPTIONS") => m.to_owned(),
        _ => "OTHER".into(),
    };
    let mut response = next.run(request).await;
    response
        .headers_mut()
        .insert(REQUEST_ID, id.parse().expect("UUID header"));
    let status = response.status().as_u16();
    let release = config.release.as_deref().unwrap_or("unknown");
    tracing::info!(request_id=%id, method, route, status, duration_ms=start.elapsed().as_millis() as u64, release, "http_request");
    if let Some(Failure(frames)) = response.extensions_mut().remove::<Failure>() {
        tracing::error!(request_id=%id, kind="panic", route, status, release, frames=%frames, "http_failure");
        if let Some(reporter) = config.reporter {
            reporter.send(json!({
                "event_id": Uuid::new_v4().simple().to_string(),
                "platform":"native", "level":"error", "message":"Rust HTTP handler panic",
                "release":config.release, "transaction":route,
                "tags":{"request_id":id, "status":status.to_string(), "kind":"panic"},
                "extra":{"frames":frames}
            }));
        }
    }
    response
}

#[derive(Clone)]
struct Failure(String);

tokio::task_local! {
    static PANIC_FRAMES: Arc<OnceLock<String>>;
}

// 在栈展开前采集，默认钩子会把异常原文写到标准错误。
pub fn install_panic_hook() {
    std::panic::set_hook(Box::new(|_| {
        if PANIC_FRAMES.try_with(|slot| slot.set(frames())).is_err() {
            eprintln!("unhandled panic outside HTTP handler");
        }
    }));
}

pub(crate) fn frames() -> String {
    Backtrace::force_capture()
        .to_string()
        .lines()
        .filter_map(|line| {
            let (index, symbol) = line.trim().split_once(": ")?;
            index.parse::<usize>().ok()?;
            if !symbol.starts_with("ft_") || symbol.contains(['/', '\\']) {
                return None;
            }
            Some(symbol.chars().take(160).collect::<String>())
        })
        .take(16)
        .collect::<Vec<_>>()
        .join(" | ")
}

// Tokio 的阻塞线程不继承任务局部变量。只有正在等结果的请求会接回该异常。
pub(crate) async fn blocking<T: Send + 'static>(
    work: impl FnOnce() -> T + Send + 'static,
) -> Result<T, tokio::task::JoinError> {
    let Ok(slot) = PANIC_FRAMES.try_with(Arc::clone) else {
        return tokio::task::spawn_blocking(work).await;
    };
    join(tokio::task::spawn_blocking(move || {
        PANIC_FRAMES.sync_scope(slot, work)
    }))
    .await
}

pub(crate) async fn run_task<T: Send + 'static>(
    work: impl std::future::Future<Output = T> + Send + 'static,
) -> Result<T, tokio::task::JoinError> {
    let Ok(slot) = PANIC_FRAMES.try_with(Arc::clone) else {
        return tokio::spawn(work).await;
    };
    join(tokio::spawn(PANIC_FRAMES.scope(slot, work))).await
}

async fn join<T>(task: tokio::task::JoinHandle<T>) -> Result<T, tokio::task::JoinError> {
    match task.await {
        Err(error) if error.is_panic() => std::panic::resume_unwind(error.into_panic()),
        result => result,
    }
}

pub async fn recover(request: Request, next: Next) -> Response {
    PANIC_FRAMES
        .scope(Default::default(), async {
            match AssertUnwindSafe(next.run(request)).catch_unwind().await {
                Ok(response) => response,
                Err(_) => {
                    let mut response =
                        ApiError(FtError::internal("internal_error")).into_response();
                    response.extensions_mut().insert(Failure(
                        PANIC_FRAMES.with(|slot| slot.get().cloned().unwrap_or_default()),
                    ));
                    response
                }
            }
        })
        .await
}

#[cfg(test)]
mod tests;
