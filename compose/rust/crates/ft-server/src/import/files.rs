use super::{context::render, staged_key, storage, Entry, Prepared};
use crate::{
    workspace_access::{WorkspaceAccess, WorkspaceTx},
    ApiResult, AppState,
};
use axum::{
    body::{Body, Bytes},
    extract::{FromRequest, Multipart, Path, Query, Request, State},
    http::HeaderMap,
    Json,
};
use ft_contracts::cash_ledger::{
    ClosedImport, ImportContextRequest, OnlineImportContext, RemoveImportFile,
};
use ft_core::{FtError, FtResult, LedgerTime};
use serde_json::{json, Value};
use sha2::{Digest, Sha256};
use std::{
    sync::Arc,
    time::{Duration, Instant},
};

#[derive(Clone, Copy, PartialEq, Eq, serde::Serialize, serde::Deserialize)]
pub(super) struct FileOrder {
    pub modified_at_ms: Option<u64>,
    pub selection_order: Option<u32>,
}

pub(super) struct File {
    pub order: FileOrder,
    pub reference: String,
    pub digest: String,
    pub issue: Option<&'static str>,
    pub document: ft_import::ParsedDocument,
}

impl File {
    pub fn handle(&self, session: &str) -> String {
        if let Some(issue) = self.issue {
            return ft_core::json::canonical_digest(&json!([
                session,
                self.reference,
                self.digest,
                issue
            ]));
        }
        Self::file_ref(session, &self.reference, &self.digest)
    }

    fn file_ref(session: &str, reference: &str, digest: &str) -> String {
        ft_core::json::canonical_digest(&json!([session, reference, digest]))
    }
}

fn invalid() -> FtError {
    FtError::bad_request("import_files_invalid")
}
fn expired() -> FtError {
    FtError::new(410, "import_batch_expired")
}
fn too_large() -> FtError {
    FtError::new(413, "import_file_too_large")
}

#[derive(serde::Deserialize)]
#[serde(deny_unknown_fields)]
struct Metadata {
    session_id: String,
    expected_session_revision: i64,
    client_file_ref: String,
    extension: String,
    modified_at_ms: Option<u64>,
    selection_order: Option<u32>,
    password: Option<String>,
    replacing_file_ref: Option<String>,
}

enum Change {
    Append(File),
    Reset(File, Option<String>),
    Replace(String, File),
    Remove(String),
}

async fn decode(
    input: &crate::worker::Input,
    max_rows: usize,
    name: String,
    password: Option<String>,
    bytes: Bytes,
    reference: String,
    order: FileOrder,
) -> FtResult<File> {
    if reference.is_empty()
        || reference.len() > 128
        || !reference
            .bytes()
            .all(|b| b.is_ascii_alphanumeric() || b"-_".contains(&b))
        || password
            .as_deref()
            .is_some_and(|p| p.chars().count() > 1024)
    {
        return Err(invalid());
    }
    use crate::worker::Kind;
    let parsed = match name
        .rsplit_once('.')
        .map(|(_, ext)| ext.to_ascii_lowercase())
        .as_deref()
    {
        Some("pdf") => Some(input.parse(Kind::Pdf, &bytes, password, max_rows).await?),
        Some("xlsx") => Some(input.parse(Kind::Xlsx, &bytes, None, max_rows).await?),
        Some("xls") => Some(input.parse(Kind::Xls, &bytes, None, max_rows).await?),
        Some("csv") => None,
        _ => return Err(FtError::bad_request("import_file_type_unsupported")),
    };
    crate::diagnostics::blocking(move || {
        let document = match parsed {
            Some(doc) => doc,
            None => ft_import::csv_source::parse_bytes(&bytes)?,
        };
        if document.source_type.is_none() {
            return Err(FtError::bad_request("import_channel_unrecognized"));
        }
        ft_import::funding::bank_owner(&document)?;
        super::staging::check_document(&document)?;
        Ok(File {
            reference,
            order,
            issue: None,
            document,
            digest: format!("{:x}", Sha256::digest(&bytes)),
        })
    })
    .await
    .map_err(|_| FtError::internal("import_parse_failed"))?
}

#[derive(serde::Deserialize)]
#[serde(deny_unknown_fields)]
struct BatchUpload {
    filename: String,
    append: Option<String>,
    client_file_ref: Option<String>,
    // WorkspaceAccess 已检查工作区与当前会话一致。
    #[serde(rename = "workspace_id")]
    _workspace_id: Option<String>,
}

fn single_header<'a>(headers: &'a HeaderMap, name: &'static str) -> FtResult<Option<&'a str>> {
    let mut values = headers.get_all(name).iter();
    let first = values.next();
    if values.next().is_some() {
        return Err(invalid());
    }
    first.map(|v| v.to_str().map_err(|_| invalid())).transpose()
}

pub(super) fn pdf_password(headers: &HeaderMap) -> FtResult<Option<String>> {
    Ok(single_header(headers, "x-ft-pdf-password")?.map(str::to_owned))
}

pub(crate) async fn upload_file(
    State(state): State<AppState>,
    access: WorkspaceAccess,
    Path(batch): Path<String>,
    request: Request,
) -> ApiResult<Value> {
    let Query(query) = Query::<BatchUpload>::try_from_uri(request.uri()).map_err(|_| invalid())?;
    let append = match query.append.as_deref() {
        None | Some("false") => false,
        Some("true") => true,
        _ => return Err(FtError::bad_request("import_append_invalid").into()),
    };
    let password = pdf_password(request.headers())?;
    let modified_at_ms = single_header(request.headers(), "x-ft-modified-at-ms")?
        .map(|value| value.parse::<u64>().map_err(|_| invalid()))
        .transpose()?;
    let original =
        super::batch_for_write(&state, &access.workspace, &access.user_id, &batch).await?;
    let input = crate::worker::Input::reserve()?;
    let bytes = input
        .read(request.into_body(), state.config.max_upload_bytes as usize)
        .await?;
    let file = decode(
        &input,
        state.config.max_rows,
        query.filename,
        password,
        bytes,
        query
            .client_file_ref
            .unwrap_or_else(|| uuid::Uuid::new_v4().to_string()),
        FileOrder {
            modified_at_ms,
            selection_order: None,
        },
    )
    .await?;
    let warnings = file.document.warnings.clone();
    let (mut response, _) = modify(
        &state,
        &access,
        &batch,
        None,
        if append {
            Change::Append(file)
        } else {
            Change::Reset(file, original["staged_key"].as_str().map(str::to_owned))
        },
    )
    .await?;
    response["warnings"] = json!(warnings);
    Ok(Json(response))
}

fn scope(headers: &axum::http::HeaderMap) -> FtResult<()> {
    if !headers.contains_key("x-ft-workspace-id") {
        return Err(FtError::forbidden("workspace_access_denied"));
    }
    Ok(())
}

pub(crate) async fn upload_import_file(
    State(state): State<AppState>,
    access: WorkspaceAccess,
    request: Request,
) -> ApiResult<OnlineImportContext> {
    super::diagnostic::preparing(
        "file_read",
        upload_import_file_request(state, access, request),
    )
    .await
}

async fn upload_import_file_request(
    state: AppState,
    access: WorkspaceAccess,
    request: Request,
) -> ApiResult<OnlineImportContext> {
    scope(request.headers())?;
    let (parts, body) = request.into_parts();
    let limit = state.config.max_upload_bytes as usize;
    let input = crate::worker::Input::reserve()?;
    let bytes = input.read(body, limit.saturating_add(32768)).await?;
    let mut form = Multipart::from_request(Request::from_parts(parts, Body::from(bytes)), &state)
        .await
        .map_err(|_| invalid())?;
    let mut meta = None;
    let mut content = None;
    while let Some(field) = form.next_field().await.map_err(|_| invalid())? {
        match field.name() {
            Some("metadata") if meta.is_none() => {
                let bytes = field.bytes().await.map_err(|_| invalid())?;
                if bytes.len() > 16384 {
                    return Err(invalid().into());
                }
                meta = Some(object::<Metadata>(&bytes)?);
            }
            Some("file") if content.is_none() => {
                let bytes = field.bytes().await.map_err(|_| invalid())?;
                if bytes.len() > limit {
                    return Err(too_large().into());
                }
                content = Some(bytes);
            }
            _ => return Err(invalid().into()),
        }
    }
    let meta = meta.ok_or_else(invalid)?;
    if !matches!(meta.extension.as_str(), "pdf" | "csv" | "xls" | "xlsx") {
        return Err(invalid().into());
    }
    let content = content.ok_or_else(invalid)?;
    let order = FileOrder {
        modified_at_ms: meta.modified_at_ms,
        selection_order: meta.selection_order,
    };
    if meta.replacing_file_ref.is_none() {
        let mut tx = access.begin_write(&state).await?;
        let current = lock(&mut tx, &access, &meta.session_id, true).await?;
        if meta.expected_session_revision < 1 || meta.expected_session_revision > current.revision {
            return Err(FtError::conflict("session_changed").into());
        }
        if let Some(key) = current.key.as_ref() {
            let old = state.staging.get(key).await?;
            if let Some(original) = old
                .data
                .files
                .iter()
                .find(|file| file.reference == meta.client_file_ref)
            {
                if original.order.modified_at_ms != order.modified_at_ms
                    || original.digest != format!("{:x}", Sha256::digest(&content))
                {
                    return Err(invalid().into());
                }
                let view = current.view(&mut tx, &access, Some(&old)).await?;
                tx.commit().await?;
                return Ok(Json(view));
            }
        }
        tx.commit().await?;
    }
    let file = decode(
        &input,
        state.config.max_rows,
        format!("upload.{}", meta.extension),
        meta.password,
        content.clone(),
        meta.client_file_ref.clone(),
        order,
    )
    .await
    .or_else(|error| {
        if error.status >= 500 {
            let digest = format!("{:x}", Sha256::digest(&content));
            let reference = File::file_ref(&meta.session_id, &meta.client_file_ref, &digest);
            return Err(super::diagnostic::conversion(error, &reference));
        }
        let issue = match error.code {
            "import_pdf_password_required" => "import_password_required",
            "import_pdf_password_invalid" => "import_password_invalid",
            "import_source_account_invalid" | "import_channel_unrecognized" => error.code,
            "import_parse_failed"
            | "import_pdf_invalid"
            | "import_pdf_unreadable"
            | "import_pdf_rows_empty" => "statement_unreadable",
            _ => return Err(error),
        };
        Ok(File {
            reference: meta.client_file_ref,
            order,
            digest: format!("{:x}", Sha256::digest(&content)),
            document: ft_import::ParsedDocument::default(),
            issue: Some(issue),
        })
    })?;
    let change = match meta.replacing_file_ref {
        Some(target) => Change::Replace(target, file),
        None => Change::Append(file),
    };
    let (_, view) = modify(
        &state,
        &access,
        &meta.session_id,
        Some(meta.expected_session_revision),
        change,
    )
    .await?;
    Ok(Json(view.ok_or_else(|| {
        FtError::internal("import_context_missing")
    })?))
}

// Serde 对具名结构体也接受按字段顺序传值的数组。导入合同只允许对象。
pub(crate) fn object<T: serde::de::DeserializeOwned>(bytes: &[u8]) -> FtResult<T> {
    if bytes.iter().find(|b| !b.is_ascii_whitespace()) != Some(&b'{') {
        return Err(invalid());
    }
    serde_json::from_slice(bytes).map_err(|_| invalid())
}

pub(super) async fn request_body<T: serde::de::DeserializeOwned>(request: Request) -> FtResult<T> {
    scope(request.headers())?;
    let body = axum::body::to_bytes(request.into_body(), 16384)
        .await
        .map_err(|_| too_large())?;
    object(&body)
}

pub(crate) async fn cancel_import(
    State(state): State<AppState>,
    access: WorkspaceAccess,
    request: Request,
) -> ApiResult<ClosedImport> {
    let input: ImportContextRequest = request_body(request).await?;
    let mut tx = access.begin_write(&state).await?;
    let session = lock_uncommitted(&mut tx, &access, &input.session_id, true).await?;
    let mut revision = session.revision;
    if session.status != "expired" {
        const SQL: &str = "UPDATE cash_import_batches SET status='expired',session_revision=session_revision+1,
            staged_key=NULL,source_type=NULL,row_count=0,preview_account_id=NULL,preview_ledger_seq=NULL
            WHERE session_id=$1 AND workspace_id=$2 AND user_id=$3 AND session_revision=$4 AND status!='committed'";
        macro_rules! close {
            ($db:expr) => {
                sqlx::query(SQL)
                    .bind(&session.session)
                    .bind(&access.workspace)
                    .bind(&access.user_id)
                    .bind(revision)
                    .execute(&mut **$db)
                    .await
                    .map_err(storage)?
                    .rows_affected()
            };
        }
        let changed = match &mut tx {
            WorkspaceTx::Sqlite(db) => close!(db),
            WorkspaceTx::Postgres(db) => close!(db),
        };
        if changed != 1 {
            return Err(FtError::conflict("session_changed").into());
        }
        revision += 1;
    }
    tx.commit().await?;
    if let Some(key) = session.key {
        state.staging.remove(&key).await;
    }
    Ok(Json(ClosedImport {
        session_id: session.session,
        session_revision: revision,
        state: "closed".to_string(),
    }))
}

pub(crate) async fn remove_import_file(
    State(state): State<AppState>,
    access: WorkspaceAccess,
    request: Request,
) -> ApiResult<OnlineImportContext> {
    super::diagnostic::preparing(
        "file_read",
        remove_import_file_request(state, access, request),
    )
    .await
}

async fn remove_import_file_request(
    state: AppState,
    access: WorkspaceAccess,
    request: Request,
) -> ApiResult<OnlineImportContext> {
    let input: RemoveImportFile = request_body(request).await?;
    let (_, view) = modify(
        &state,
        &access,
        &input.session_id,
        Some(input.expected_session_revision),
        Change::Remove(input.file_ref),
    )
    .await?;
    Ok(Json(view.ok_or_else(|| {
        FtError::internal("import_context_missing")
    })?))
}

struct Session {
    id: String,
    session: String,
    revision: i64,
    key: Option<String>,
    expires: LedgerTime,
    status: String,
}

impl Session {
    async fn view(
        &self,
        tx: &mut WorkspaceTx,
        access: &WorkspaceAccess,
        entry: Option<&Entry>,
    ) -> FtResult<OnlineImportContext> {
        render(
            tx,
            &access.workspace,
            self.session.clone(),
            self.revision,
            self.expires,
            (self.status == "reviewed").then(|| self.id.clone()),
            entry,
        )
        .await
    }
}

async fn lock(
    tx: &mut WorkspaceTx,
    access: &WorkspaceAccess,
    id: &str,
    by_session: bool,
) -> FtResult<Session> {
    let session = lock_uncommitted(tx, access, id, by_session).await?;
    if session.status == "expired" || session.expires <= LedgerTime::now() {
        return Err(expired());
    }
    Ok(session)
}

async fn lock_uncommitted(
    tx: &mut WorkspaceTx,
    access: &WorkspaceAccess,
    id: &str,
    by_session: bool,
) -> FtResult<Session> {
    macro_rules! select {
        ($lock:literal) => {
            if by_session {
                concat!("SELECT id,session_id,session_revision,staged_key,CAST(expires_at AS TEXT),status
                    FROM cash_import_batches WHERE workspace_id=$1 AND user_id=$2 AND session_id=$3", $lock)
            } else {
                concat!("SELECT id,session_id,session_revision,staged_key,CAST(expires_at AS TEXT),status
                    FROM cash_import_batches WHERE workspace_id=$1 AND user_id=$2 AND id=$3", $lock)
            }
        }
    }
    type Row = (String, String, i64, Option<String>, String, String);
    macro_rules! fetch {
        ($db:expr,$sql:expr) => {
            sqlx::query_as::<_, Row>($sql)
                .bind(&access.workspace)
                .bind(&access.user_id)
                .bind(id)
                .fetch_optional(&mut **$db)
                .await
                .map_err(storage)?
        };
    }
    let (id, session, revision, key, expires, status) = match tx {
        WorkspaceTx::Sqlite(db) => fetch!(db, select!("")),
        WorkspaceTx::Postgres(db) => fetch!(db, select!(" FOR UPDATE")),
    }
    .ok_or_else(|| {
        if by_session {
            FtError::not_found("import_batch_not_found")
        } else {
            FtError::conflict("plan_changed")
        }
    })?;
    let expires = LedgerTime::parse_stored_text(&expires)?;
    if status == "committed" {
        return Err(FtError::conflict("import_batch_already_committed"));
    }
    Ok(Session {
        id,
        session,
        revision,
        key,
        expires,
        status,
    })
}

fn change_files(files: &mut Vec<Arc<File>>, session: &str, change: Change) -> FtResult<bool> {
    let index = |target: &str| {
        files
            .iter()
            .position(|f| f.handle(session) == target)
            .ok_or_else(|| FtError::not_found("import_file_not_found"))
    };
    match change {
        Change::Remove(target) => {
            let at = index(&target)?;
            files.remove(at);
        }
        Change::Replace(target, mut file) => {
            let at = index(&target)?;
            if files
                .iter()
                .enumerate()
                .any(|(i, original)| i != at && original.reference == file.reference)
            {
                return Err(invalid());
            }
            // 密码重试沿用文件在原会话中的选择位置。
            let original = &files[at];
            if file.reference == original.reference && file.digest == original.digest {
                file.order = original.order;
            } else {
                file.order.selection_order = original.order.selection_order;
            }
            files[at] = Arc::new(file);
        }
        Change::Reset(file, _) => {
            files.clear();
            files.push(Arc::new(file));
        }
        Change::Append(file) => {
            if let Some(original) = files
                .iter()
                .find(|original| original.reference == file.reference)
            {
                return if original.digest == file.digest
                    && original.order.modified_at_ms == file.order.modified_at_ms
                {
                    Ok(false)
                } else {
                    Err(invalid())
                };
            }
            if files.len() >= 20 {
                return Err(FtError::new(422, "import_files_too_many"));
            }
            files.push(Arc::new(file));
        }
    }
    Ok(true)
}

fn prepare(
    state: &AppState,
    files: Vec<Arc<File>>,
    previous: Option<&Entry>,
) -> FtResult<Prepared> {
    let rows = files.iter().map(|f| f.document.row_count()).sum::<usize>();
    if rows > state.config.max_rows {
        return Err(FtError::new(422, "import_rows_too_large"));
    }
    let mut remaining = state.config.max_upload_bytes;
    for row in files.iter().flat_map(|f| &f.document.rows) {
        remaining = remaining
            .checked_sub(row.original.json()?.len() as u64)
            .ok_or_else(too_large)?;
    }
    let ready: Vec<_> = (0..files.len())
        .filter(|&i| files[i].issue.is_none())
        .collect();
    let mut scan = ft_import::funding::scan_files(
        ready
            .iter()
            .map(|&i| (files[i].handle("source"), &files[i].document)),
        ready.len(),
    )?;
    // 扫描只处理可读文件，行引用始终指向原列表中的位置。
    for line in &mut scan.lines {
        line.file = ready[line.file];
    }
    let mut selections = std::collections::HashMap::new();
    if let Some(old) = previous {
        let prior: std::collections::HashMap<_, _> = old
            .data
            .scan
            .groups
            .iter()
            .enumerate()
            .filter_map(|(i, g)| {
                old.accounts
                    .get(i)
                    .or_else(|| old.data.selections.get(&g.key))
                    .map(|a| (&g.key, *a))
            })
            .collect();
        for group in &scan.groups {
            if let Some(account) = prior.get(&group.key) {
                selections.insert(group.key.clone(), *account);
            }
        }
    }
    Ok(Prepared {
        _staging_read: None,
        files,
        scan,
        selections,
    })
}

async fn modify(
    state: &AppState,
    access: &WorkspaceAccess,
    id: &str,
    expected: Option<i64>,
    change: Change,
) -> FtResult<(Value, Option<OnlineImportContext>)> {
    let mut tx = access.begin_write(state).await?;
    let session = lock(&mut tx, access, id, expected.is_some()).await?;
    if let Change::Reset(_, original) = &change {
        if original != &session.key {
            return Err(FtError::conflict("plan_changed"));
        }
    }
    if let Some(revision) = expected {
        if revision < 1
            || revision > session.revision
            || (revision != session.revision && !matches!(change, Change::Append(_)))
        {
            return Err(FtError::conflict("session_changed"));
        }
    }
    let old = match session.key.as_deref() {
        Some(key) => Some(state.staging.get(key).await?),
        None if session.status == "created" => None,
        None => return Err(expired()),
    };
    let mut files = old
        .as_ref()
        .map(|entry| entry.data.files.clone())
        .unwrap_or_default();
    let changed = change_files(&mut files, &session.session, change)?;
    let count = files.iter().map(|f| f.document.row_count()).sum::<usize>();
    let source = match files.as_slice() {
        [] => None,
        [one] => one.document.source_type.map(|s| s.as_str()),
        _ => Some("mixed"),
    };
    let status = if files.is_empty() {
        "created"
    } else {
        "uploaded"
    };
    let batch = if changed && session.status != "created" {
        uuid::Uuid::new_v4().to_string()
    } else {
        session.id.clone()
    };
    let response = json!({
        "batch_id":batch, "status":status, "source_type":source,
        "row_count":count, "expires_at":session.expires.wire_text()
    });
    if !changed {
        let view = if expected.is_some() {
            Some(session.view(&mut tx, access, old.as_ref()).await?)
        } else {
            None
        };
        tx.commit().await?;
        return Ok((response, view));
    }
    let data = prepare(state, files, old.as_ref())?;
    let started = Instant::now();
    let ttl = session.expires.micros() - LedgerTime::now().micros();
    if ttl <= 0 {
        return Err(expired());
    }
    let next = (!data.files.is_empty()).then(|| Entry {
        data: Arc::new(data),
        accounts: Vec::new(),
        online: None,
        plan: Arc::default(),
        expires_at: started + Duration::from_micros(ttl as u64),
        expires_micros: session.expires.micros(),
    });
    let view = if expected.is_some() {
        Some(
            render(
                &mut tx,
                &access.workspace,
                session.session,
                session.revision + 1,
                session.expires,
                None,
                next.as_ref(),
            )
            .await?,
        )
    } else {
        None
    };
    let pending = match next {
        Some(entry) => Some(state.staging.prepare(staged_key(&batch), entry).await?),
        None => None,
    };
    let key = pending.as_ref().map(|item| item.key.as_str());
    const SQL:&str="UPDATE cash_import_batches SET id=$1,session_revision=session_revision+1,source_type=$2,
        row_count=CAST($3 AS INTEGER),status=$4,staged_key=$5,preview_account_id=NULL,preview_ledger_seq=NULL
        WHERE id=$6 AND workspace_id=$7 AND user_id=$8 AND session_revision=$9";
    macro_rules! publish {
        ($db:expr) => {
            sqlx::query(SQL)
                .bind(&batch)
                .bind(source)
                .bind(count as i32)
                .bind(status)
                .bind(&key)
                .bind(&session.id)
                .bind(&access.workspace)
                .bind(&access.user_id)
                .bind(session.revision)
                .execute(&mut **$db)
                .await
                .map_err(storage)?
                .rows_affected()
        };
    }
    let updated = match &mut tx {
        WorkspaceTx::Sqlite(db) => publish!(db),
        WorkspaceTx::Postgres(db) => publish!(db),
    };
    if updated != 1 {
        return Err(FtError::conflict("session_changed"));
    }
    state
        .staging
        .publish(tx, pending, session.key.as_deref())
        .await?;
    Ok((response, view))
}
