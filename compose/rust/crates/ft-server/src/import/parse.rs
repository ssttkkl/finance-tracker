//! 独立解析只返回有效行。原文、卡号和来源身份留在解析进程与导入暂存的内部合同中。
use crate::{
    worker::{Input, Kind},
    workspace_access::WorkspaceAccess,
    ApiResult, AppState,
};
use axum::{
    body::Body,
    extract::{Query, State},
    http::HeaderMap,
    Json,
};
use ft_core::{FtError, FtResult};
use serde::{Deserialize, Serialize};

#[derive(Deserialize)]
pub(crate) struct WorkbookQuery {
    kind: Option<String>,
}

#[derive(Serialize)]
pub(crate) struct Statement {
    source_type: &'static str,
    row_count: usize,
    rows: Vec<Row>,
    warnings: Vec<String>,
}

#[derive(Serialize)]
struct Row {
    occurred_at: String,
    amount: String,
    currency: String,
    counterparty: String,
    note: String,
    record_type: String,
    category: String,
}

pub(crate) async fn parse_workbook(
    State(state): State<AppState>,
    _access: WorkspaceAccess,
    Query(query): Query<WorkbookQuery>,
    body: Body,
) -> ApiResult<Statement> {
    let kind = match query.kind.as_deref() {
        Some("xlsx") | None => Kind::Xlsx,
        Some("xls") => Kind::Xls,
        _ => return Err(FtError::bad_request("import_file_type_unsupported").into()),
    };
    parse(&state, kind, None, body).await
}

pub(crate) async fn parse_pdf(
    State(state): State<AppState>,
    _access: WorkspaceAccess,
    headers: HeaderMap,
    body: Body,
) -> ApiResult<Statement> {
    parse(&state, Kind::Pdf, pdf_password(&headers)?, body).await
}

pub(crate) fn pdf_password(headers: &HeaderMap) -> FtResult<Option<String>> {
    headers
        .get("x-ft-pdf-password")
        .map(|value| {
            value
                .to_str()
                .map(str::to_owned)
                .map_err(|_| FtError::bad_request("import_files_invalid"))
        })
        .transpose()
}

async fn parse(
    state: &AppState,
    kind: Kind,
    password: Option<String>,
    body: Body,
) -> ApiResult<Statement> {
    let input = Input::reserve()?;
    let bytes = input
        .read(body, state.config.max_upload_bytes as usize)
        .await?;
    let doc = input
        .parse(kind, &bytes, password, state.config.max_rows)
        .await?;
    let source = doc
        .source_type
        .ok_or_else(|| FtError::bad_request("import_channel_unrecognized"))?;
    let mut warnings = doc.warnings;
    let mut rows = Vec::new();
    for row in doc.rows {
        if let Some(issue) = row.issue {
            warnings.push(format!("{}:{}", issue.code(), row.source_line(doc.position)));
            continue;
        }
        rows.push(Row {
            occurred_at: row.occurred_at,
            amount: row.amount,
            currency: row.currency,
            counterparty: row.counterparty,
            note: row.note,
            record_type: row.record_type,
            category: row.category,
        });
    }
    Ok(Json(Statement {
        source_type: source.as_str(),
        row_count: rows.len(),
        rows,
        warnings,
    }))
}
