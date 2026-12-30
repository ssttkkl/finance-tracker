//! 业务请求只能使用当前会话仍有权访问的工作区。
use axum::extract::{FromRequestParts, Query};
use axum::http::{request::Parts, Method};
use ft_core::error::FtError;
use serde::Deserialize;

use crate::{auth, principal, ApiError, AppState};
use ft_contracts::auth::ImportPairing;
use ft_core::{error::FtResult, time::LedgerTime};
use ft_store::Db;

#[derive(Clone)]
pub(crate) struct WorkspaceAccess {
    pub workspace: String,
    pub user_id: String,
    role: String,
    digest: String,
    email: String,
}

#[derive(Deserialize)]
struct RequestedScope {
    workspace_id: Option<String>,
}

impl FromRequestParts<AppState> for WorkspaceAccess {
    type Rejection = ApiError;

    async fn from_request_parts(
        parts: &mut Parts,
        state: &AppState,
    ) -> Result<Self, Self::Rejection> {
        Self::extract(parts, state, false).await
    }
}

pub(crate) struct ReadWorkspace(pub WorkspaceAccess);

impl FromRequestParts<AppState> for ReadWorkspace {
    type Rejection = ApiError;
    async fn from_request_parts(
        parts: &mut Parts,
        state: &AppState,
    ) -> Result<Self, Self::Rejection> {
        let access = WorkspaceAccess::extract(parts, state, true).await?;
        if !parts
            .headers
            .contains_key(ft_contracts::workspace::WORKSPACE_HEADER)
        {
            return Err(FtError::forbidden("workspace_access_denied").into());
        }
        Ok(Self(access))
    }
}

impl WorkspaceAccess {
    pub(crate) fn same_session(&self, other: &Self) -> bool {
        self.workspace == other.workspace
            && self.user_id == other.user_id
            && self.digest == other.digest
    }

    async fn extract(
        parts: &mut Parts,
        state: &AppState,
        read_only: bool,
    ) -> Result<Self, ApiError> {
        let (token, actor) = principal(state, &parts.headers).await?;
        let workspace = actor
            .workspace_id
            .ok_or_else(|| FtError::conflict("workspace_not_selected"))?;
        let role = actor
            .role
            .ok_or_else(|| FtError::forbidden("workspace_access_denied"))?;
        let Query(requested) = Query::<RequestedScope>::try_from_uri(&parts.uri)
            .map_err(|_| FtError::bad_request("workspace_scope_invalid"))?;
        let mut values = parts
            .headers
            .get_all(ft_contracts::workspace::WORKSPACE_HEADER)
            .iter();
        if values
            .next()
            .is_some_and(|v| v.as_bytes() != workspace.as_bytes())
            || values.next().is_some()
            || requested
                .workspace_id
                .as_ref()
                .is_some_and(|id| id != &workspace)
        {
            return Err(FtError::forbidden("workspace_access_denied").into());
        }
        match role.as_str() {
            "admin" | "editor" => {}
            "viewer" if read_only || matches!(parts.method, Method::GET | Method::HEAD) => {}
            _ => return Err(FtError::forbidden("workspace_role_insufficient").into()),
        }
        Ok(Self {
            workspace,
            user_id: actor.user_id,
            email: actor.email,
            role,
            digest: auth::token_digest(&token),
        })
    }
}

pub(crate) struct PersonalWorkspace(WorkspaceAccess);

impl FromRequestParts<AppState> for PersonalWorkspace {
    type Rejection = ApiError;
    async fn from_request_parts(
        parts: &mut Parts,
        state: &AppState,
    ) -> Result<Self, Self::Rejection> {
        let access = WorkspaceAccess::extract(parts, state, true).await?;
        let Query(scope) = Query::<RequestedScope>::try_from_uri(&parts.uri)
            .map_err(|_| FtError::bad_request("workspace_scope_invalid"))?;
        if scope.workspace_id.is_none() {
            return Err(FtError::bad_request("workspace_scope_invalid").into());
        }
        Ok(Self(access))
    }
}
impl PersonalWorkspace {
    pub async fn get(&self, state: &AppState) -> FtResult<ImportPairing> {
        let (mut tx, _) = self.0.begin_read(state).await?;
        let preference = self.0.import_pairing(&mut tx).await?;
        tx.commit().await?;
        Ok(preference)
    }

    pub async fn set(&self, state: &AppState, input: ImportPairing) -> FtResult<ImportPairing> {
        let a = &self.0;
        let (mut tx, _) = begin_write(
            state,
            &a.digest,
            &a.user_id,
            &a.workspace,
            WriteScope::Personal,
        )
        .await?;
        let mut current = a.import_pairing(&mut tx).await?;
        if current.revision != input.revision {
            return Err(FtError::conflict("workspace_conflict"));
        }
        if current.enabled != input.enabled {
            current.revision = current
                .revision
                .checked_add(1)
                .ok_or_else(|| FtError::internal("storage_unavailable"))?;
            current.enabled = input.enabled;
            const SQL: &str = "UPDATE workspace_memberships SET import_auto_pairing=$3, import_pairing_revision=$4
                               WHERE workspace_id=$1 AND user_id=$2 AND import_pairing_revision=$5";
            macro_rules! update {
                ($db:expr) => {
                    sqlx::query(SQL)
                        .bind(&a.workspace)
                        .bind(&a.user_id)
                        .bind(current.enabled)
                        .bind(current.revision)
                        .bind(input.revision)
                        .execute(&mut **$db)
                        .await
                        .map_err(storage)?
                        .rows_affected()
                };
            }
            let affected = match &mut tx {
                WorkspaceTx::Sqlite(db) => update!(db),
                WorkspaceTx::Postgres(db) => update!(db),
            };
            if affected != 1 {
                return Err(FtError::conflict("workspace_conflict"));
            }
        }
        tx.commit().await?;
        Ok(current)
    }
}

impl WorkspaceAccess {
    pub async fn import_pairing(&self, tx: &mut WorkspaceTx) -> FtResult<ImportPairing> {
        const SQL: &str =
            "SELECT import_auto_pairing, import_pairing_revision FROM workspace_memberships
                           WHERE workspace_id=$1 AND user_id=$2";
        macro_rules! load {
            ($db:expr) => {
                sqlx::query_as::<_, (bool, i64)>(SQL)
                    .bind(&self.workspace)
                    .bind(&self.user_id)
                    .fetch_optional(&mut **$db)
                    .await
                    .map_err(storage)?
            };
        }
        match tx {
            WorkspaceTx::Sqlite(db) => load!(db),
            WorkspaceTx::Postgres(db) => load!(db),
        }
        .map(|(enabled, revision)| ImportPairing { enabled, revision })
        .ok_or_else(|| FtError::forbidden("workspace_access_denied"))
    }
}
enum WriteScope {
    Admin,
    Editor,
    Personal,
}

pub(crate) struct AdminWorkspace {
    pub workspace: String,
    pub user_id: String,
    pub email: String,
    pub digest: String,
}

impl FromRequestParts<AppState> for AdminWorkspace {
    type Rejection = ApiError;

    async fn from_request_parts(
        parts: &mut Parts,
        state: &AppState,
    ) -> Result<Self, Self::Rejection> {
        let access = WorkspaceAccess::from_request_parts(parts, state).await?;
        if access.role != "admin" {
            return Err(FtError::forbidden("workspace_role_insufficient").into());
        }
        let axum::extract::Path(params) = axum::extract::Path::<
            std::collections::HashMap<String, String>,
        >::from_request_parts(parts, state)
        .await
        .map_err(|_| FtError::bad_request("workspace_scope_invalid"))?;
        if params
            .get("workspace_id")
            .is_some_and(|id| id != &access.workspace)
        {
            return Err(FtError::forbidden("workspace_access_denied").into());
        }
        Ok(Self {
            workspace: access.workspace,
            user_id: access.user_id,
            email: access.email,
            digest: access.digest,
        })
    }
}

pub(crate) enum WorkspaceTx {
    Sqlite(sqlx::Transaction<'static, sqlx::Sqlite>),
    Postgres(sqlx::Transaction<'static, sqlx::Postgres>),
}

fn storage(error: sqlx::Error) -> FtError {
    crate::import::diagnostic::storage(&error)
        .unwrap_or_else(|| FtError::new(503, "storage_unavailable"))
}

impl AdminWorkspace {
    /// 请求体读取期间会话可能变化。取得写锁后检查原会话，直到管理操作提交。
    pub async fn begin(&self, state: &AppState) -> FtResult<(WorkspaceTx, String)> {
        begin_write(
            state,
            &self.digest,
            &self.user_id,
            &self.workspace,
            WriteScope::Admin,
        )
        .await
    }
}

impl WorkspaceAccess {
    /// 在原读事务结束后检查会话，避免等待期间已切换工作区仍返回旧快照。
    pub async fn recheck_read(&self, state: &AppState) -> FtResult<()> {
        let (check, _) = self.begin_read(state).await?;
        check.commit().await
    }

    /// 响应包含可编辑字段或可用操作时，不能沿用读取开始时已失效的权限。
    pub async fn recheck_editability(&self, state: &AppState, was_editable: bool) -> FtResult<()> {
        let (check, _, editable) = self.begin_read_with_role(state).await?;
        check.commit().await?;
        if editable != was_editable {
            return Err(FtError::conflict("workspace_conflict"));
        }
        Ok(())
    }

    pub async fn begin_read(&self, state: &AppState) -> FtResult<(WorkspaceTx, i64)> {
        let (tx, version, _) = self.begin_read_with_role(state).await?;
        Ok((tx, version))
    }

    pub async fn begin_read_with_role(
        &self,
        state: &AppState,
    ) -> FtResult<(WorkspaceTx, i64, bool)> {
        const SCOPE: &str = "SELECT CAST(w.ledger_seq AS BIGINT), CAST(s.expires_at AS TEXT), m.role
            FROM user_sessions s JOIN workspaces w ON w.id=s.active_workspace_id
            JOIN workspace_memberships m ON m.user_id=s.user_id AND m.workspace_id=w.id
            WHERE s.token_digest=$1 AND s.user_id=$2 AND w.id=$3 AND m.role IN ('viewer','editor','admin')";
        let mut tx = match &state.db {
            Db::Sqlite(pool) => WorkspaceTx::Sqlite(pool.begin().await.map_err(storage)?),
            Db::Postgres(pool) => {
                let mut tx = pool.begin().await.map_err(storage)?;
                sqlx::query("SET TRANSACTION ISOLATION LEVEL REPEATABLE READ READ ONLY")
                    .execute(&mut *tx)
                    .await
                    .map_err(storage)?;
                WorkspaceTx::Postgres(tx)
            }
        };
        macro_rules! scope {
            ($db:expr) => {
                sqlx::query_as::<_, (i64, String, String)>(SCOPE)
                    .bind(&self.digest)
                    .bind(&self.user_id)
                    .bind(&self.workspace)
                    .fetch_optional(&mut **$db)
                    .await
                    .map_err(storage)?
            };
        }
        let (version, expiry, role) = match &mut tx {
            WorkspaceTx::Sqlite(db) => scope!(db),
            WorkspaceTx::Postgres(db) => scope!(db),
        }
        .ok_or_else(|| FtError::forbidden("workspace_access_denied"))?;
        if LedgerTime::parse_stored_text(&expiry)?.micros() <= LedgerTime::now().micros() {
            return Err(FtError::unauthorized("auth_session_invalid"));
        }
        Ok((tx, version, matches!(role.as_str(), "admin" | "editor")))
    }

    pub async fn begin_write(&self, state: &AppState) -> FtResult<WorkspaceTx> {
        begin_write(
            state,
            &self.digest,
            &self.user_id,
            &self.workspace,
            WriteScope::Editor,
        )
        .await
        .map(|(tx, _)| tx)
    }
}

async fn begin_write(
    state: &AppState,
    digest: &str,
    user: &str,
    workspace: &str,
    scope: WriteScope,
) -> FtResult<(WorkspaceTx, String)> {
    let (tx, row) = match &state.db {
        Db::Sqlite(pool) => {
            let mut tx = pool.begin_with("BEGIN IMMEDIATE").await.map_err(storage)?;
            let row = sqlx::query_as::<_, (String,String)>(
                    "SELECT w.name, s.expires_at FROM user_sessions s
                     JOIN workspaces w ON w.id = s.active_workspace_id
                     JOIN workspace_memberships m ON m.workspace_id = w.id AND m.user_id = s.user_id
                     WHERE s.token_digest = $1 AND s.user_id = $2 AND w.id = $3 AND (m.role = 'admin' OR ($4 AND m.role = 'editor') OR ($5 AND m.role = 'viewer'))")
                    .bind(digest).bind(user).bind(workspace).bind(!matches!(scope,WriteScope::Admin)).bind(matches!(scope,WriteScope::Personal))
                    .fetch_optional(&mut *tx).await.map_err(storage)?;
            (WorkspaceTx::Sqlite(tx), row)
        }
        Db::Postgres(pool) => {
            let mut tx = pool.begin().await.map_err(storage)?;
            let row = sqlx::query_as::<_, (String, String)>(
                    "SELECT w.name, s.expires_at::text FROM user_sessions s
                     JOIN workspaces w ON w.id = s.active_workspace_id
                     JOIN workspace_memberships m ON m.workspace_id = w.id AND m.user_id = s.user_id
                     WHERE s.token_digest = $1 AND s.user_id = $2 AND w.id = $3 AND (m.role = 'admin' OR ($4 AND m.role = 'editor') OR ($5 AND m.role = 'viewer'))
                     FOR UPDATE OF w, s, m",
                )
                .bind(digest)
                .bind(user)
                .bind(workspace).bind(!matches!(scope,WriteScope::Admin)).bind(matches!(scope,WriteScope::Personal))
                .fetch_optional(&mut *tx)
                .await
                .map_err(storage)?;
            (WorkspaceTx::Postgres(tx), row)
        }
    };
    let (name, expiry) = row.ok_or_else(|| FtError::forbidden("workspace_access_denied"))?;
    if LedgerTime::parse_stored_text(&expiry)?.micros() <= LedgerTime::now().micros() {
        return Err(FtError::unauthorized("auth_session_invalid"));
    }
    Ok((tx, name))
}
impl WorkspaceTx {
    pub async fn execute(&mut self, sql: &'static str, values: &[&str]) -> FtResult<u64> {
        match self {
            Self::Sqlite(tx) => {
                let mut query = sqlx::query(sql);
                for value in values {
                    query = query.bind(*value);
                }
                Ok(query
                    .execute(&mut **tx)
                    .await
                    .map_err(storage)?
                    .rows_affected())
            }
            Self::Postgres(tx) => {
                let mut query = sqlx::query(sql);
                for value in values {
                    query = query.bind(*value);
                }
                Ok(query
                    .execute(&mut **tx)
                    .await
                    .map_err(storage)?
                    .rows_affected())
            }
        }
    }

    pub async fn begin(state: &AppState, existing: Option<&str>, token: &str) -> FtResult<Self> {
        match &state.db {
            Db::Sqlite(pool) => Ok(Self::Sqlite(
                pool.begin_with("BEGIN IMMEDIATE").await.map_err(storage)?,
            )),
            Db::Postgres(pool) => {
                let mut tx = pool.begin().await.map_err(storage)?;
                if let Some(id) = existing {
                    sqlx::query("SELECT id FROM workspaces WHERE id=$1 FOR UPDATE")
                        .bind(id)
                        .fetch_optional(&mut *tx)
                        .await
                        .map_err(storage)?
                        .ok_or_else(|| FtError::forbidden("workspace_access_denied"))?;
                }
                sqlx::query("SELECT id FROM user_sessions WHERE token_digest=$1 FOR UPDATE")
                    .bind(auth::token_digest(token))
                    .fetch_optional(&mut *tx)
                    .await
                    .map_err(storage)?
                    .ok_or_else(|| FtError::unauthorized("auth_session_invalid"))?;
                Ok(Self::Postgres(tx))
            }
        }
    }

    pub async fn join(
        &mut self,
        workspace: &str,
        user: &str,
        role: &str,
        now: &str,
    ) -> FtResult<()> {
        let sql = match self {
            Self::Sqlite(_) => "INSERT INTO workspace_memberships (workspace_id,user_id,role,created_at) VALUES ($1,$2,$3,$4) ON CONFLICT (workspace_id,user_id) DO NOTHING",
            Self::Postgres(_) => "INSERT INTO workspace_memberships (workspace_id,user_id,role,created_at) VALUES ($1,$2,$3,$4::timestamptz) ON CONFLICT (workspace_id,user_id) DO NOTHING",
        };
        self.execute(sql, &[workspace, user, role, now]).await?;
        Ok(())
    }

    pub async fn ensure_admin_remains(
        &mut self,
        admin: &AdminWorkspace,
        target: &str,
        role: &str,
    ) -> FtResult<()> {
        if role == "admin" || target != admin.user_id {
            return Ok(());
        }
        const SQL: &str =
            "SELECT COUNT(*) FROM workspace_memberships WHERE workspace_id=$1 AND role='admin'";
        let count: i64 = match self {
            Self::Sqlite(tx) => sqlx::query_scalar(SQL)
                .bind(&admin.workspace)
                .fetch_one(&mut **tx)
                .await
                .map_err(storage)?,
            Self::Postgres(tx) => sqlx::query_scalar(SQL)
                .bind(&admin.workspace)
                .fetch_one(&mut **tx)
                .await
                .map_err(storage)?,
        };
        if count <= 1 {
            return Err(FtError::conflict("last_admin"));
        }
        Ok(())
    }

    async fn workspaces(
        &mut self,
        user_id: &str,
    ) -> FtResult<Vec<ft_contracts::workspace::WorkspaceSummary>> {
        let workspaces = match self {
            Self::Sqlite(tx) => sqlx::query(auth::WORKSPACES)
                .bind(user_id)
                .fetch_all(&mut **tx)
                .await
                .map_err(storage)?
                .iter()
                .map(auth::map_workspace)
                .collect::<FtResult<Vec<_>>>()?,
            Self::Postgres(tx) => sqlx::query(auth::WORKSPACES)
                .bind(user_id)
                .fetch_all(&mut **tx)
                .await
                .map_err(storage)?
                .iter()
                .map(auth::map_workspace)
                .collect::<FtResult<Vec<_>>>()?,
        };
        Ok(workspaces)
    }

    pub async fn activate(
        &mut self,
        config: &crate::config::Config,
        token: &str,
        actor: &auth::Principal,
        workspace: &str,
    ) -> FtResult<ft_contracts::auth::SessionState> {
        let workspaces = self.workspaces(&actor.user_id).await?;
        if !workspaces.iter().any(|w| w.id == workspace) {
            return Err(FtError::forbidden("workspace_access_denied"));
        }
        let digest = auth::token_digest(token);
        let now = LedgerTime::now().sqlite_text();
        let sql = match self {
            Self::Sqlite(_) => "UPDATE user_sessions SET active_workspace_id=$1 WHERE token_digest=$2 AND user_id=$3 AND expires_at>$4",
            Self::Postgres(_) => "UPDATE user_sessions SET active_workspace_id=$1 WHERE token_digest=$2 AND user_id=$3 AND expires_at>$4::timestamptz",
        };
        if self
            .execute(sql, &[workspace, &digest, &actor.user_id, &now])
            .await?
            != 1
        {
            return Err(FtError::unauthorized("auth_session_invalid"));
        }
        Ok(ft_contracts::auth::SessionState {
            system_admin: config.is_admin(&actor.user_id),
            user: ft_contracts::auth::UserSummary {
                id: actor.user_id.clone(),
                email: actor.email.clone(),
            },
            active_workspace_id: Some(workspace.to_owned()),
            workspaces,
        })
    }

    pub async fn session(
        &mut self,
        config: &crate::config::Config,
        admin: &AdminWorkspace,
        deleted: bool,
    ) -> FtResult<ft_contracts::auth::SessionState> {
        let workspaces = self.workspaces(&admin.user_id).await?;
        let active = if deleted {
            let next = workspaces.first().map(|w| &w.id);
            if let Some(id) = next {
                self.execute(
                    "UPDATE user_sessions SET active_workspace_id = $1 WHERE token_digest = $2",
                    &[id, &admin.digest],
                )
                .await?;
            }
            next
        } else {
            Some(&admin.workspace)
        };
        Ok(ft_contracts::auth::SessionState {
            system_admin: config.is_admin(&admin.user_id),
            user: ft_contracts::auth::UserSummary {
                id: admin.user_id.clone(),
                email: admin.email.clone(),
            },
            active_workspace_id: active.cloned(),
            workspaces,
        })
    }

    pub(crate) async fn advance(&mut self, workspace: &str) -> FtResult<i64> {
        const QUERY: &str =
            "UPDATE workspaces SET ledger_seq=ledger_seq+1 WHERE id=$1 RETURNING ledger_seq";
        match self {
            Self::Sqlite(tx) => {
                sqlx::query_scalar(QUERY)
                    .bind(workspace)
                    .fetch_optional(&mut **tx)
                    .await
            }
            Self::Postgres(tx) => {
                sqlx::query_scalar(QUERY)
                    .bind(workspace)
                    .fetch_optional(&mut **tx)
                    .await
            }
        }
        .map_err(storage)?
        .ok_or_else(|| FtError::conflict("workspace_not_selected"))
    }

    pub async fn publish(mut self, workspace: &str) -> FtResult<()> {
        self.advance(workspace).await?;
        self.commit().await
    }

    pub async fn commit(self) -> FtResult<()> {
        match self {
            Self::Sqlite(tx) => tx.commit().await.map_err(storage),
            Self::Postgres(tx) => tx.commit().await.map_err(storage),
        }
    }
}
