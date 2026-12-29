use ft_core::{json::canonical_digest, FtError, FtResult};
use serde_json::json;

pub(crate) fn invalid() -> FtError {
    FtError::bad_request("plan_page_invalid")
}

pub(crate) struct Window {
    pub(crate) start: usize,
    pub(crate) end: usize,
    pub(crate) next: Option<String>,
}

pub(crate) fn window(
    plan: &str,
    filter: &str,
    limit: i32,
    offset: Option<i32>,
    cursor: Option<&str>,
    count: usize,
) -> FtResult<Window> {
    if !(1..=200).contains(&limit) || cursor.is_some() && offset.is_some() {
        return Err(invalid());
    }
    let encode = |start: usize| {
        format!(
            "{}.{}",
            start,
            canonical_digest(&json!([plan, filter, start]))
        )
    };
    let start = if let Some(raw) = cursor {
        let next = raw
            .split_once('.')
            .and_then(|(n, _)| n.parse::<usize>().ok())
            .filter(|n| *n < count && encode(*n) == raw)
            .ok_or_else(|| FtError::bad_request("plan_cursor_invalid"))?;
        next
    } else {
        usize::try_from(offset.unwrap_or(0))
            .ok()
            .filter(|n| *n <= count)
            .ok_or_else(invalid)?
    };
    let end = (start + limit as usize).min(count);
    Ok(Window {
        start,
        end,
        next: (end < count).then(|| encode(end)),
    })
}
