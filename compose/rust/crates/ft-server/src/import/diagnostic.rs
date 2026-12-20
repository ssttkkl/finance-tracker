use super::{pages::refs, Entry};
use ft_core::{FtError, FtResult};
use ft_import::SourcePosition;
use serde_json::{json, Value};
use std::{backtrace::Backtrace, cell::RefCell, future::Future};

struct Trace {
    kind: String,
    frames: String,
}

tokio::task_local! {
    static FAILURE: RefCell<Option<Trace>>;
}

fn frames() -> String {
    let mut output = String::new();
    for line in Backtrace::force_capture()
        .to_string()
        .lines()
        .map(str::trim)
    {
        if let Some(location) = line.strip_prefix("at ") {
            if let Some((_, position)) = location.rsplit_once(".rs:") {
                if position.bytes().all(|b| b.is_ascii_digit() || b == b':') {
                    output.push(':');
                    output.push_str(position);
                }
            }
        } else if let Some((number, symbol)) = line.split_once(": ") {
            if number.parse::<usize>().is_ok() && !symbol.contains(['/', '\\']) {
                output.push('\n');
                output.push_str(symbol);
            }
        }
    }
    output
}

fn temporary(error: &sqlx::Error) -> bool {
    use sqlx::Error::*;
    match error {
        Io(_) | PoolTimedOut | PoolClosed => true,
        Database(db) => db.code().is_some_and(|code| {
            code.starts_with("08")
                || matches!(
                    code.as_ref(),
                    "40001" | "40P01" | "53300" | "57P01" | "57P02" | "57P03"
                )
                || code.len() < 5 && code.parse::<u32>().is_ok_and(|n| matches!(n & 255, 5 | 6))
        }),
        _ => false,
    }
}

// 只在当前导入请求中保留原始调用帧。错误正文和 SQL 参数不进入诊断。
pub(crate) fn storage(error: &sqlx::Error) -> Option<FtError> {
    FAILURE
        .try_with(|slot| {
            let kind = match error {
                sqlx::Error::Database(db) => format!("Database::{:?}", db.kind()),
                sqlx::Error::Io(io) => format!("Io::{:?}", io.kind()),
                sqlx::Error::PoolTimedOut => "PoolTimedOut".into(),
                sqlx::Error::PoolClosed => "PoolClosed".into(),
                _ => "sqlx::Error".into(),
            };
            slot.borrow_mut().replace(Trace {
                kind,
                frames: frames(),
            });
            if temporary(error) {
                FtError::new(503, "storage_unavailable")
            } else {
                FtError::internal("import_internal_error")
            }
        })
        .ok()
}

pub(super) async fn observe<T>(operation: impl Future<Output = FtResult<T>>) -> FtResult<T> {
    FAILURE
        .scope(RefCell::new(None), async {
            operation
                .await
                .map_err(|error| stage(error, "submit_revalidation"))
        })
        .await
}

pub(super) async fn preparing<T>(
    stage_name: &'static str,
    operation: impl Future<Output = crate::ApiResult<T>>,
) -> crate::ApiResult<T> {
    FAILURE
        .scope(RefCell::new(None), async {
            operation.await.map_err(|crate::ApiError(error)| {
                if error.status < 500 {
                    return crate::ApiError(error);
                }
                let mut error = stage(error, stage_name);
                if let Some(details) = error.details.as_mut().and_then(Value::as_object_mut) {
                    details.remove("commit_state");
                }
                crate::ApiError(error)
            })
        })
        .await
}

pub(super) fn conversion(error: FtError, file_ref: &str) -> FtError {
    attach(
        error,
        "row_conversion",
        "file",
        vec![json!({"file_ref":file_ref})],
        1,
    )
}

pub(super) fn unresolved(error: FtError) -> FtError {
    let mut failed = stage(error, "submit_revalidation");
    if failed.status >= 500 && FAILURE.try_with(|_| ()).is_ok() {
        if let Some(info) = failed.details.as_mut() {
            info["commit_state"] = json!("unknown");
        }
    }
    failed
}

pub(super) fn stage(error: FtError, stage: &'static str) -> FtError {
    attach(error, stage, "request", Vec::new(), 0)
}

fn location(entry: &Entry, session: &str, index: usize) -> Value {
    let (row, file) = refs(entry, session, index);
    let mut value = json!({"row_ref":row,"file_ref":file});
    let line = &entry.data.scan.lines[index];
    if let Some(origin) = entry.data.files[line.file].document.position {
        let (kind, offset) = match origin {
            SourcePosition::CsvRecord(n) => ("csv_record", n),
            SourcePosition::WorksheetRow(n) => ("worksheet_row", n),
        };
        value["position_kind"] = json!(kind);
        value["row_number"] = json!(entry.row(line).1.line + offset);
    }
    value
}

pub(super) fn row(error: FtError, entry: &Entry, session: &str, index: usize) -> FtError {
    attach(
        error,
        "row_write",
        "row",
        vec![location(entry, session, index)],
        1,
    )
}

pub(super) fn related(
    error: FtError,
    stage: &'static str,
    entry: &Entry,
    session: &str,
    indices: impl Iterator<Item = usize>,
) -> FtError {
    let mut total = 0;
    let mut locations = Vec::new();
    for index in indices {
        if total < 100 {
            locations.push(location(entry, session, index));
        }
        total += 1;
    }
    if total == 0 {
        return self::stage(error, stage);
    }
    attach(error, stage, "related", locations, total)
}

fn attach(
    mut error: FtError,
    stage: &str,
    scope: &str,
    locations: Vec<Value>,
    total: usize,
) -> FtError {
    if error.status < 500
        && !matches!(
            error.code,
            "plan_changed" | "ledger_version_mismatch" | "import_batch_expired"
        )
    {
        return error;
    }
    if FAILURE.try_with(|_| ()).is_err()
        || error
            .details
            .as_ref()
            .is_some_and(|v| v.get("diagnostic").is_some())
    {
        return error;
    }
    let id = uuid::Uuid::new_v4().simple().to_string();
    if error.status >= 500 {
        let trace = FAILURE.with(|slot| slot.take()).unwrap_or_else(|| Trace {
            kind: error.code.into(),
            frames: frames(),
        });
        let _ = std::panic::catch_unwind(
            || tracing::error!(error_id=%id, stage, kind=%trace.kind, frames=%trace.frames, "cash import"),
        );
    }
    let state = if stage == "database_commit" {
        "unknown"
    } else {
        "not_committed"
    };
    error.details = Some(json!({"commit_state":state,"diagnostic":{
        "error_id":id,"stage":stage,"scope":scope,"locations":locations,"total_locations":total
    }}));
    error
}

#[cfg(test)]
mod tests {
    use super::*;

    #[tokio::test]
    async fn conversion_keeps_only_the_file_and_never_reports_a_commit() {
        let failed: crate::ApiResult<()> = preparing("file_read", async {
            Err(conversion(FtError::internal("import_parse_failed"), "opaque").into())
        })
        .await;
        let info = failed.unwrap_err().0.details.unwrap();
        assert!(info.get("commit_state").is_none());
        assert_eq!(info["diagnostic"]["stage"], "row_conversion");
        assert_eq!(info["diagnostic"]["scope"], "file");
        assert_eq!(
            info["diagnostic"]["locations"],
            json!([{"file_ref":"opaque"}])
        );
    }

    #[tokio::test]
    async fn classification_and_diagnostics_are_local_to_the_operation() {
        let error = sqlx::Error::PoolTimedOut;
        assert!(storage(&error).is_none());
        let result: FtResult<()> = observe(async {
            let failure = storage(&error).unwrap();
            assert_eq!(failure.status, 503);
            let failure = stage(failure, "database_commit");
            let details = failure.details.clone();
            assert_eq!(stage(failure.clone(), "row_write").details, details);
            Err(failure)
        })
        .await;
        let info = result.unwrap_err().details.unwrap();
        assert_eq!(info["commit_state"], "unknown");
        assert_eq!(info["diagnostic"]["stage"], "database_commit");
        assert!(storage(&error).is_none());
        assert!(!temporary(&sqlx::Error::RowNotFound));
    }
}
