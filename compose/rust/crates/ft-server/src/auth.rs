//! 认证与会话：argon2id 口令、`sha256` 令牌摘要（D8）。

use argon2::Argon2;
use ft_contracts::auth::{
    CreatedWorkspace, Credentials, Role, SessionResponse, SessionState, UserSummary,
};
use ft_contracts::workspace::WorkspaceSummary;
use ft_core::error::{FtError, FtResult};
use ft_core::time::LedgerTime;
use ft_store::{Db, Row};
use password_hash::{PasswordHash, PasswordHasher, PasswordVerifier, SaltString};
use sha2::{Digest, Sha256};

use crate::{state::AppState, workspace_access::WorkspaceTx};

pub const MIN_PASSWORD_CODE_POINTS: usize = 12;
pub const MAX_PASSWORD_CODE_POINTS: usize = 256;

#[derive(Debug, Clone)]
pub struct Principal {
    pub user_id: String,
    pub email: String,
    pub workspace_id: Option<String>,
    pub role: Option<String>,
}

pub fn normalize_email(value: &str) -> FtResult<String> {
    let trimmed = value.trim();
    let lowered = trimmed.to_lowercase();
    if lowered.is_empty() || !lowered.contains('@') || lowered.chars().count() > 320 {
        return Err(FtError::bad_request("auth_invalid_email"));
    }
    Ok(lowered)
}

pub fn check_password(value: &str) -> FtResult<()> {
    let count = value.chars().count();
    if !(MIN_PASSWORD_CODE_POINTS..=MAX_PASSWORD_CODE_POINTS).contains(&count) {
        return Err(FtError::bad_request("auth_invalid_password"));
    }
    Ok(())
}

// 限制同时驻留的 Argon2 工作内存。请求取消后，许可仍由正在运行的任务持有。
async fn password_task<T: Send + 'static>(
    work: impl FnOnce() -> FtResult<T> + Send + 'static,
) -> FtResult<T> {
    static SLOTS: tokio::sync::Semaphore = tokio::sync::Semaphore::const_new(4);
    let permit = SLOTS
        .acquire()
        .await
        .map_err(|_| FtError::internal("auth_hash_failed"))?;
    crate::diagnostics::blocking(move || {
        let _permit = permit;
        work()
    })
    .await
    .map_err(|_| FtError::internal("auth_hash_failed"))?
}

fn hash_password(password: &str) -> FtResult<String> {
    // 盐取自 v4 UUID（122 位随机），避免再引入一个 RNG crate。
    let salt_bytes = *uuid::Uuid::new_v4().as_bytes();
    let salt =
        SaltString::encode_b64(&salt_bytes).map_err(|_| FtError::internal("auth_hash_failed"))?;
    Argon2::default()
        .hash_password(password.as_bytes(), &salt)
        .map(|hash| hash.to_string())
        .map_err(|_| FtError::internal("auth_hash_failed"))
}

fn verify_password(hash: &str, password: &str) -> bool {
    match PasswordHash::new(hash) {
        Ok(parsed) => Argon2::default()
            .verify_password(password.as_bytes(), &parsed)
            .is_ok(),
        Err(_) => false,
    }
}

/// 令牌：两个 v4 UUID 的十六进制拼接（244 位随机）。线上只出现一次，库里只存 SHA-256 摘要。
pub fn new_token() -> String {
    format!(
        "{}{}",
        uuid::Uuid::new_v4().simple(),
        uuid::Uuid::new_v4().simple()
    )
}

pub fn token_digest(token: &str) -> String {
    let mut hasher = Sha256::new();
    hasher.update(token.as_bytes());
    format!("{:x}", hasher.finalize())
}

pub fn bearer_token(headers: &axum::http::HeaderMap) -> Option<String> {
    let header = crate::single_header(headers, axum::http::header::AUTHORIZATION)?;
    let (scheme, value) = header.split_once(' ')?;
    if !scheme.eq_ignore_ascii_case("bearer") {
        return None;
    }
    let token = value.trim();
    if token.is_empty() || token.contains(' ') {
        return None;
    }
    Some(token.to_string())
}

pub(crate) fn map_workspace<R: Row>(row: &R) -> FtResult<WorkspaceSummary>
where
    for<'a> String: sqlx::Decode<'a, R::Database> + sqlx::Type<R::Database>,
    for<'a> &'a str: sqlx::ColumnIndex<R>,
{
    Ok(WorkspaceSummary {
        id: ft_store::rows::get_str(row, "id")?,
        name: ft_store::rows::get_str(row, "name")?,
        role: serde_json::from_value(serde_json::Value::String(ft_store::rows::get_str(
            row, "role",
        )?))
        .map_err(|_| FtError::internal("workspace_role_invalid"))?,
    })
}

pub(crate) const WORKSPACES: &str = "SELECT w.id, w.name, m.role FROM workspace_memberships m
    JOIN workspaces w ON w.id = m.workspace_id WHERE m.user_id = $1 ORDER BY m.created_at, w.id";

async fn workspaces_of(db: &Db, user_id: &str) -> FtResult<Vec<WorkspaceSummary>> {
    match db {
        Db::Sqlite(pool) => {
            let rows = sqlx::query(WORKSPACES)
                .bind(user_id)
                .fetch_all(pool)
                .await
                .map_err(storage)?;
            rows.iter().map(map_workspace).collect()
        }
        Db::Postgres(pool) => {
            let rows = sqlx::query(WORKSPACES)
                .bind(user_id)
                .fetch_all(pool)
                .await
                .map_err(storage)?;
            rows.iter().map(map_workspace).collect()
        }
    }
}

fn storage(_: sqlx::Error) -> FtError {
    FtError::new(503, "storage_unavailable")
}

pub async fn resolve_principal(db: &Db, token: &str) -> FtResult<Principal> {
    let digest = token_digest(token);
    const SQL: &str = "SELECT s.user_id AS user_id, u.email AS email, s.active_workspace_id, m.role FROM user_sessions s JOIN users u ON u.id = s.user_id LEFT JOIN workspace_memberships m ON m.user_id = s.user_id AND m.workspace_id = s.active_workspace_id WHERE s.token_digest = ?1 AND s.expires_at > ?2";
    const SQL_PG: &str = "SELECT s.user_id AS user_id, u.email AS email, s.active_workspace_id, m.role FROM user_sessions s JOIN users u ON u.id = s.user_id LEFT JOIN workspace_memberships m ON m.user_id = s.user_id AND m.workspace_id = s.active_workspace_id WHERE s.token_digest = $1 AND s.expires_at > $2::timestamptz";
    let (user_id, email, active, role) = match db {
        Db::Sqlite(pool) => {
            let row = sqlx::query(SQL)
                .bind(&digest)
                .bind(LedgerTime::now().sqlite_text())
                .fetch_optional(pool)
                .await
                .map_err(storage)?;
            decode_session_row(row.as_ref())?
        }
        Db::Postgres(pool) => {
            let row = sqlx::query(SQL_PG)
                .bind(&digest)
                .bind(LedgerTime::now().sqlite_text())
                .fetch_optional(pool)
                .await
                .map_err(storage)?;
            decode_session_row(row.as_ref())?
        }
    };
    Ok(Principal {
        user_id,
        email,
        workspace_id: active,
        role,
    })
}

fn decode_session_row<R: Row>(
    row: Option<&R>,
) -> FtResult<(String, String, Option<String>, Option<String>)>
where
    for<'a> String: sqlx::Decode<'a, R::Database> + sqlx::Type<R::Database>,
    for<'a> Option<String>: sqlx::Decode<'a, R::Database> + sqlx::Type<R::Database>,
    for<'a> &'a str: sqlx::ColumnIndex<R>,
{
    let Some(row) = row else {
        return Err(FtError::unauthorized("auth_session_invalid"));
    };
    Ok((
        ft_store::rows::get_str(row, "user_id")?,
        ft_store::rows::get_str(row, "email")?,
        ft_store::rows::get_opt_str(row, "active_workspace_id")?,
        ft_store::rows::get_opt_str(row, "role")?,
    ))
}

async fn session_transaction(state: &AppState) -> FtResult<WorkspaceTx> {
    Ok(match &state.db {
        Db::Sqlite(pool) => WorkspaceTx::Sqlite(pool.begin().await.map_err(storage)?),
        Db::Postgres(pool) => WorkspaceTx::Postgres(pool.begin().await.map_err(storage)?),
    })
}

async fn insert_session(
    state: &AppState,
    tx: &mut WorkspaceTx,
    user_id: &str,
    active_workspace: Option<&str>,
) -> FtResult<String> {
    let token = new_token();
    let now = LedgerTime::now();
    let expires =
        LedgerTime::from_micros(now.micros() + state.config.session_ttl_seconds * 1_000_000)?;
    let id = uuid::Uuid::new_v4().to_string();
    match tx {
        WorkspaceTx::Sqlite(db) => {
            sqlx::query("INSERT INTO user_sessions (id, user_id, token_digest, active_workspace_id, created_at, expires_at) VALUES (?1, ?2, ?3, ?4, ?5, ?6)")
                .bind(&id)
                .bind(user_id)
                .bind(token_digest(&token))
                .bind(active_workspace)
                .bind(now.sqlite_text())
                .bind(expires.sqlite_text())
                .execute(&mut **db)
                .await
                .map_err(storage)?;
        }
        WorkspaceTx::Postgres(db) => {
            sqlx::query("INSERT INTO user_sessions (id, user_id, token_digest, active_workspace_id, created_at, expires_at) VALUES ($1, $2, $3, $4, $5::timestamptz, $6::timestamptz)")
                .bind(&id)
                .bind(user_id)
                .bind(token_digest(&token))
                .bind(active_workspace)
                .bind(now.sqlite_text())
                .bind(expires.sqlite_text())
                .execute(&mut **db)
                .await
                .map_err(storage)?;
        }
    }
    Ok(token)
}

pub async fn register(state: &AppState, body: Credentials) -> FtResult<SessionResponse> {
    let email = normalize_email(&body.email)?;
    check_password(&body.password)?;
    let hash = password_task(move || hash_password(&body.password)).await?;
    let user_id = uuid::Uuid::new_v4().to_string();
    let now = LedgerTime::now().sqlite_text();

    let mut tx = session_transaction(state).await?;
    let sql = match &tx {
        WorkspaceTx::Sqlite(_) => "INSERT INTO users (id,email,password_hash,created_at) VALUES (?1,?2,?3,?4) ON CONFLICT(email) DO NOTHING",
        WorkspaceTx::Postgres(_) => "INSERT INTO users (id,email,password_hash,created_at) VALUES ($1,$2,$3,$4::timestamptz) ON CONFLICT(email) DO NOTHING",
    };
    if tx.execute(sql, &[&user_id, &email, &hash, &now]).await? == 0 {
        return Err(FtError::conflict("auth_email_unavailable"));
    }
    let token = insert_session(state, &mut tx, &user_id, None).await?;
    tx.commit().await?;
    Ok(SessionResponse {
        system_admin: state.config.is_admin(&user_id),
        token,
        user: UserSummary { id: user_id, email },
        active_workspace_id: None,
        workspaces: Vec::new(),
    })
}

pub async fn login(state: &AppState, body: Credentials) -> FtResult<SessionResponse> {
    let email = normalize_email(&body.email)?;
    const SQL: &str = "SELECT id AS id, password_hash AS password_hash FROM users WHERE email = ?1";
    const SQL_PG: &str =
        "SELECT id AS id, password_hash AS password_hash FROM users WHERE email = $1";
    let found = match &state.db {
        Db::Sqlite(pool) => {
            let row = sqlx::query(SQL)
                .bind(&email)
                .fetch_optional(pool)
                .await
                .map_err(storage)?;
            row.map(|row| {
                (
                    ft_store::rows::get_str(&row, "id"),
                    ft_store::rows::get_str(&row, "password_hash"),
                )
            })
        }
        Db::Postgres(pool) => {
            let row = sqlx::query(SQL_PG)
                .bind(&email)
                .fetch_optional(pool)
                .await
                .map_err(storage)?;
            row.map(|row| {
                (
                    ft_store::rows::get_str(&row, "id"),
                    ft_store::rows::get_str(&row, "password_hash"),
                )
            })
        }
    };
    let Some((user_id, hash)) = found else {
        // 未知邮箱也执行一次相同成本的密码计算。
        password_task(move || hash_password(&body.password)).await?;
        return Err(FtError::unauthorized("invalid_credentials"));
    };
    let (user_id, hash) = (user_id?, hash?);
    if !password_task(move || Ok(verify_password(&hash, &body.password))).await? {
        return Err(FtError::unauthorized("invalid_credentials"));
    }
    finish_session(state, user_id, email).await
}

async fn finish_session(
    state: &AppState,
    user_id: String,
    email: String,
) -> FtResult<SessionResponse> {
    let workspaces = workspaces_of(&state.db, &user_id).await?;
    let active = workspaces.first().map(|item| item.id.clone());
    let mut tx = session_transaction(state).await?;
    let token = insert_session(state, &mut tx, &user_id, active.as_deref()).await?;
    tx.commit().await?;
    Ok(SessionResponse {
        system_admin: state.config.is_admin(&user_id),
        token,
        user: UserSummary { id: user_id, email },
        active_workspace_id: active,
        workspaces,
    })
}

pub async fn session_state(state: &AppState, token: &str) -> FtResult<SessionState> {
    let db = &state.db;
    // 同一次读取确定身份、当前工作区和角色。新用户可能还没有工作区。
    const SQL: &str = "SELECT s.user_id, u.email, s.active_workspace_id,
        w.id, w.name, m.role
        FROM user_sessions s JOIN users u ON u.id=s.user_id
        LEFT JOIN workspace_memberships m ON m.user_id=s.user_id
        LEFT JOIN workspaces w ON w.id=m.workspace_id
        WHERE s.token_digest=$1 ORDER BY m.created_at, w.id";
    let digest = token_digest(token);
    let session = match db {
        Db::Sqlite(pool) => session_from_rows(
            &state.config,
            &sqlx::query(SQL)
                .bind(&digest)
                .fetch_all(pool)
                .await
                .map_err(storage)?,
        ),
        Db::Postgres(pool) => session_from_rows(
            &state.config,
            &sqlx::query(SQL)
                .bind(&digest)
                .fetch_all(pool)
                .await
                .map_err(storage)?,
        ),
    }?;

    // 查询已取得快照后仍可能退出登录，必须从新快照读取原会话的有效期。
    const EXPIRY: &str = "SELECT CAST(expires_at AS TEXT) FROM user_sessions
        WHERE token_digest=$1 AND user_id=$2";
    let expires: String = match db {
        Db::Sqlite(pool) => {
            sqlx::query_scalar(EXPIRY)
                .bind(&digest)
                .bind(&session.user.id)
                .fetch_optional(pool)
                .await
        }
        Db::Postgres(pool) => {
            sqlx::query_scalar(EXPIRY)
                .bind(&digest)
                .bind(&session.user.id)
                .fetch_optional(pool)
                .await
        }
    }
    .map_err(storage)?
    .ok_or_else(|| FtError::unauthorized("auth_session_invalid"))?;
    if LedgerTime::parse_stored_text(&expires)?.micros() <= LedgerTime::now().micros() {
        return Err(FtError::unauthorized("auth_session_invalid"));
    }
    Ok(session)
}

fn session_from_rows<R: Row>(config: &crate::config::Config, rows: &[R]) -> FtResult<SessionState>
where
    for<'a> String: sqlx::Decode<'a, R::Database> + sqlx::Type<R::Database>,
    for<'a> Option<String>: sqlx::Decode<'a, R::Database> + sqlx::Type<R::Database>,
    for<'a> &'a str: sqlx::ColumnIndex<R>,
{
    use ft_store::rows::{get_opt_str, get_str};
    let first = rows
        .first()
        .ok_or_else(|| FtError::unauthorized("auth_session_invalid"))?;
    let mut workspaces = Vec::with_capacity(rows.len());
    for row in rows {
        if get_opt_str(row, "id")?.is_some() {
            workspaces.push(map_workspace(row)?);
        }
    }
    let active_workspace_id = get_opt_str(first, "active_workspace_id")?
        .filter(|id| workspaces.iter().any(|item| &item.id == id));
    let id = get_str(first, "user_id")?;
    Ok(SessionState {
        system_admin: config.is_admin(&id),
        user: UserSummary {
            id,
            email: get_str(first, "email")?,
        },
        active_workspace_id,
        workspaces,
    })
}

pub async fn logout(state: &AppState, token: &str) -> FtResult<()> {
    let digest = token_digest(token);
    match &state.db {
        Db::Sqlite(pool) => {
            sqlx::query("DELETE FROM user_sessions WHERE token_digest = ?1")
                .bind(&digest)
                .execute(pool)
                .await
                .map_err(storage)?;
        }
        Db::Postgres(pool) => {
            sqlx::query("DELETE FROM user_sessions WHERE token_digest = $1")
                .bind(&digest)
                .execute(pool)
                .await
                .map_err(storage)?;
        }
    }
    Ok(())
}

pub(crate) fn workspace_name(name: &str) -> FtResult<&str> {
    let name = name.trim();
    if name.is_empty() || name.chars().count() > 255 {
        return Err(FtError::bad_request("workspace_name_invalid"));
    }
    Ok(name)
}

pub async fn create_workspace(
    state: &AppState,
    token: &str,
    principal: &Principal,
    name: &str,
) -> FtResult<CreatedWorkspace> {
    let name = workspace_name(name)?;
    let id = uuid::Uuid::new_v4().to_string();
    let mut tx = crate::workspace_access::WorkspaceTx::begin(state, None, token).await?;
    let now = LedgerTime::now().sqlite_text();
    let sql = match tx {
        crate::workspace_access::WorkspaceTx::Sqlite(_) => {
            "INSERT INTO workspaces (id, name, created_at) VALUES ($1, $2, $3)"
        }
        crate::workspace_access::WorkspaceTx::Postgres(_) => {
            "INSERT INTO workspaces (id, name, created_at) VALUES ($1, $2, $3::timestamptz)"
        }
    };
    tx.execute(sql, &[&id, name, &now]).await?;
    tx.join(&id, &principal.user_id, "admin", &now).await?;
    let SessionState {
        user,
        system_admin,
        active_workspace_id,
        workspaces,
    } = tx.activate(&state.config, token, principal, &id).await?;
    tx.commit().await?;
    Ok(CreatedWorkspace {
        id,
        name: name.to_owned(),
        role: Role::Admin,
        user,
        system_admin,
        active_workspace_id,
        workspaces,
    })
}

pub async fn select_workspace(
    state: &AppState,
    token: &str,
    principal: &Principal,
    workspace: &str,
) -> FtResult<SessionState> {
    let mut tx = crate::workspace_access::WorkspaceTx::begin(state, Some(workspace), token).await?;
    let session = tx
        .activate(&state.config, token, principal, workspace)
        .await?;
    tx.commit().await?;
    Ok(session)
}
