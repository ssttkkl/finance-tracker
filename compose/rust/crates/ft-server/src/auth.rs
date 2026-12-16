//! 认证与会话：argon2id 口令、`sha256` 令牌摘要（D8）。

use argon2::Argon2;
use password_hash::{PasswordHash, PasswordHasher, PasswordVerifier, SaltString};
use ft_contracts::auth::{LoginRequest, RegisterRequest, SessionResponse, SessionState, UserSummary};
use ft_contracts::workspace::WorkspaceSummary;
use ft_core::error::{FtError, FtResult};
use ft_core::time::LedgerTime;
use ft_store::{Db, Row};
use sha2::{Digest, Sha256};

use crate::state::AppState;

pub const MIN_PASSWORD_CODE_POINTS: usize = 12;
pub const MAX_PASSWORD_CODE_POINTS: usize = 256;
pub const ADMIN_EMAIL: &str = "admin@ssttkkl.fun";
pub const DEFAULT_WORKSPACE_ID: &str = "default";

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

pub fn hash_password(password: &str) -> FtResult<String> {
    // 盐取自 v4 UUID（122 位随机），避免再引入一个 RNG crate。
    let salt_bytes = *uuid::Uuid::new_v4().as_bytes();
    let salt = SaltString::encode_b64(&salt_bytes).map_err(|_| FtError::internal("auth_hash_failed"))?;
    Argon2::default()
        .hash_password(password.as_bytes(), &salt)
        .map(|hash| hash.to_string())
        .map_err(|_| FtError::internal("auth_hash_failed"))
}

pub fn verify_password(hash: &str, password: &str) -> bool {
    match PasswordHash::new(hash) {
        Ok(parsed) => Argon2::default().verify_password(password.as_bytes(), &parsed).is_ok(),
        Err(_) => false,
    }
}

/// 令牌：两个 v4 UUID 的十六进制拼接（244 位随机）。线上只出现一次，库里只存 SHA-256 摘要。
pub fn new_token() -> String {
    format!("{}{}", uuid::Uuid::new_v4().simple(), uuid::Uuid::new_v4().simple())
}

pub fn token_digest(token: &str) -> String {
    let mut hasher = Sha256::new();
    hasher.update(token.as_bytes());
    format!("{:x}", hasher.finalize())
}

pub fn bearer_token(headers: &axum::http::HeaderMap) -> Option<String> {
    let header = headers.get(axum::http::header::AUTHORIZATION)?.to_str().ok()?;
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
        role: ft_store::rows::get_str(row, "role")?,
    })
}

pub async fn workspaces_of(db: &Db, user_id: &str) -> FtResult<Vec<WorkspaceSummary>> {
    const SQL: &str = "SELECT w.id AS id, w.name AS name, m.role AS role FROM workspace_memberships m JOIN workspaces w ON w.id = m.workspace_id WHERE m.user_id = ?1 ORDER BY m.created_at, w.id";
    const SQL_PG: &str = "SELECT w.id AS id, w.name AS name, m.role AS role FROM workspace_memberships m JOIN workspaces w ON w.id = m.workspace_id WHERE m.user_id = $1 ORDER BY m.created_at, w.id";
    match db {
        Db::Sqlite(pool) => {
            let rows = sqlx::query(SQL).bind(user_id).fetch_all(pool).await.map_err(storage)?;
            rows.iter().map(map_workspace).collect()
        }
        Db::Postgres(pool) => {
            let rows = sqlx::query(SQL_PG).bind(user_id).fetch_all(pool).await.map_err(storage)?;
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
            let row = sqlx::query(SQL).bind(&digest).bind(LedgerTime::now().sqlite_text()).fetch_optional(pool).await.map_err(storage)?;
            decode_session_row(row.as_ref())?
        }
        Db::Postgres(pool) => {
            let row = sqlx::query(SQL_PG).bind(&digest).bind(LedgerTime::now().sqlite_text()).fetch_optional(pool).await.map_err(storage)?;
            decode_session_row(row.as_ref())?
        }
    };
    Ok(Principal { user_id, email, workspace_id: active, role })
}

fn decode_session_row<R: Row>(row: Option<&R>) -> FtResult<(String, String, Option<String>, Option<String>)>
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

async fn insert_session(
    state: &AppState,
    user_id: &str,
    active_workspace: Option<&str>,
) -> FtResult<String> {
    let token = new_token();
    let now = LedgerTime::now();
    let expires = LedgerTime::from_micros(now.micros() + state.config.session_ttl_seconds * 1_000_000)?;
    let id = uuid::Uuid::new_v4().to_string();
    match &state.db {
        Db::Sqlite(pool) => {
            sqlx::query("INSERT INTO user_sessions (id, user_id, token_digest, active_workspace_id, created_at, expires_at) VALUES (?1, ?2, ?3, ?4, ?5, ?6)")
                .bind(&id)
                .bind(user_id)
                .bind(token_digest(&token))
                .bind(active_workspace)
                .bind(now.sqlite_text())
                .bind(expires.sqlite_text())
                .execute(pool)
                .await
                .map_err(storage)?;
        }
        Db::Postgres(pool) => {
            sqlx::query("INSERT INTO user_sessions (id, user_id, token_digest, active_workspace_id, created_at, expires_at) VALUES ($1, $2, $3, $4, $5::timestamptz, $6::timestamptz)")
                .bind(&id)
                .bind(user_id)
                .bind(token_digest(&token))
                .bind(active_workspace)
                .bind(now.sqlite_text())
                .bind(expires.sqlite_text())
                .execute(pool)
                .await
                .map_err(storage)?;
        }
    }
    Ok(token)
}

pub async fn register(state: &AppState, body: RegisterRequest) -> FtResult<SessionResponse> {
    let email = normalize_email(&body.email)?;
    check_password(&body.password)?;
    let hash = hash_password(&body.password)?;
    let user_id = uuid::Uuid::new_v4().to_string();
    let now = LedgerTime::now().sqlite_text();

    match &state.db {
        Db::Sqlite(pool) => {
            let exists: i64 = sqlx::query_scalar("SELECT count(*) FROM users WHERE email = ?1")
                .bind(&email)
                .fetch_one(pool)
                .await
                .map_err(storage)?;
            if exists > 0 {
                return Err(FtError::conflict("auth_email_unavailable"));
            }
            sqlx::query("INSERT INTO users (id, email, password_hash, created_at) VALUES (?1, ?2, ?3, ?4)")
                .bind(&user_id)
                .bind(&email)
                .bind(&hash)
                .bind(&now)
                .execute(pool)
                .await
                .map_err(|error| {
                    if is_unique_violation(&error) {
                        FtError::conflict("auth_email_unavailable")
                    } else {
                        storage(error)
                    }
                })?;
        }
        Db::Postgres(pool) => {
            sqlx::query("INSERT INTO users (id, email, password_hash, created_at) VALUES ($1, $2, $3, $4::timestamptz)")
                .bind(&user_id)
                .bind(&email)
                .bind(&hash)
                .bind(&now)
                .execute(pool)
                .await
                .map_err(|error| {
                    if is_unique_violation(&error) {
                        FtError::conflict("auth_email_unavailable")
                    } else {
                        storage(error)
                    }
                })?;
        }
    }

    if email == ADMIN_EMAIL {
        join_default_workspace(state, &user_id).await?;
    }

    finish_session(state, user_id, email).await
}

async fn join_default_workspace(state: &AppState, user_id: &str) -> FtResult<()> {
    let now = LedgerTime::now().sqlite_text();
    match &state.db {
        Db::Sqlite(pool) => {
            let exists: i64 = sqlx::query_scalar("SELECT count(*) FROM workspaces WHERE id = ?1")
                .bind(DEFAULT_WORKSPACE_ID)
                .fetch_one(pool)
                .await
                .map_err(storage)?;
            if exists == 0 {
                return Ok(());
            }
            sqlx::query("INSERT INTO workspace_memberships (workspace_id, user_id, role, created_at) VALUES (?1, ?2, 'admin', ?3) ON CONFLICT DO NOTHING")
                .bind(DEFAULT_WORKSPACE_ID)
                .bind(user_id)
                .bind(&now)
                .execute(pool)
                .await
                .map_err(storage)?;
        }
        Db::Postgres(pool) => {
            let exists: i64 = sqlx::query_scalar("SELECT count(*) FROM workspaces WHERE id = $1")
                .bind(DEFAULT_WORKSPACE_ID)
                .fetch_one(pool)
                .await
                .map_err(storage)?;
            if exists == 0 {
                return Ok(());
            }
            sqlx::query("INSERT INTO workspace_memberships (workspace_id, user_id, role, created_at) VALUES ($1, $2, 'admin', $3::timestamptz) ON CONFLICT DO NOTHING")
                .bind(DEFAULT_WORKSPACE_ID)
                .bind(user_id)
                .bind(&now)
                .execute(pool)
                .await
                .map_err(storage)?;
        }
    }
    Ok(())
}

pub async fn login(state: &AppState, body: LoginRequest) -> FtResult<SessionResponse> {
    let email = normalize_email(&body.email)?;
    const SQL: &str = "SELECT id AS id, password_hash AS password_hash FROM users WHERE email = ?1";
    const SQL_PG: &str = "SELECT id AS id, password_hash AS password_hash FROM users WHERE email = $1";
    let found = match &state.db {
        Db::Sqlite(pool) => {
            let row = sqlx::query(SQL).bind(&email).fetch_optional(pool).await.map_err(storage)?;
            row.map(|row| {
                (
                    ft_store::rows::get_str(&row, "id"),
                    ft_store::rows::get_str(&row, "password_hash"),
                )
            })
        }
        Db::Postgres(pool) => {
            let row = sqlx::query(SQL_PG).bind(&email).fetch_optional(pool).await.map_err(storage)?;
            row.map(|row| {
                (
                    ft_store::rows::get_str(&row, "id"),
                    ft_store::rows::get_str(&row, "password_hash"),
                )
            })
        }
    };
    let Some((user_id, hash)) = found else {
        return Err(FtError::unauthorized("auth_invalid_credentials"));
    };
    let (user_id, hash) = (user_id?, hash?);
    if !verify_password(&hash, &body.password) {
        return Err(FtError::unauthorized("auth_invalid_credentials"));
    }
    finish_session(state, user_id, email).await
}

async fn finish_session(state: &AppState, user_id: String, email: String) -> FtResult<SessionResponse> {
    let workspaces = workspaces_of(&state.db, &user_id).await?;
    let active = workspaces.first().map(|item| item.id.clone());
    let token = insert_session(state, &user_id, active.as_deref()).await?;
    Ok(SessionResponse {
        token,
        user: UserSummary { id: user_id, email },
        active_workspace_id: active,
        workspaces,
    })
}

pub async fn session_state(state: &AppState, principal: &Principal) -> FtResult<SessionState> {
    let workspaces = workspaces_of(&state.db, &principal.user_id).await?;
    let active = principal
        .workspace_id
        .clone()
        .filter(|id| workspaces.iter().any(|item| &item.id == id));
    Ok(SessionState {
        user: UserSummary { id: principal.user_id.clone(), email: principal.email.clone() },
        active_workspace_id: active,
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

pub async fn create_workspace(state: &AppState, principal: &Principal, name: &str) -> FtResult<WorkspaceSummary> {
    let name = name.trim();
    if name.is_empty() || name.chars().count() > 255 {
        return Err(FtError::bad_request("workspace_name_invalid"));
    }
    let id = uuid::Uuid::new_v4().to_string();
    let now = LedgerTime::now().sqlite_text();
    match &state.db {
        Db::Sqlite(pool) => {
            let mut tx = pool.begin().await.map_err(storage)?;
            sqlx::query("INSERT INTO workspaces (id, name, created_at) VALUES (?1, ?2, ?3)")
                .bind(&id)
                .bind(name)
                .bind(&now)
                .execute(&mut *tx)
                .await
                .map_err(storage)?;
            sqlx::query("INSERT INTO workspace_memberships (workspace_id, user_id, role, created_at) VALUES (?1, ?2, 'admin', ?3)")
                .bind(&id)
                .bind(&principal.user_id)
                .bind(&now)
                .execute(&mut *tx)
                .await
                .map_err(storage)?;
            tx.commit().await.map_err(storage)?;
        }
        Db::Postgres(pool) => {
            let mut tx = pool.begin().await.map_err(storage)?;
            sqlx::query("INSERT INTO workspaces (id, name, created_at) VALUES ($1, $2, $3::timestamptz)")
                .bind(&id)
                .bind(name)
                .bind(&now)
                .execute(&mut *tx)
                .await
                .map_err(storage)?;
            sqlx::query("INSERT INTO workspace_memberships (workspace_id, user_id, role, created_at) VALUES ($1, $2, 'admin', $3::timestamptz)")
                .bind(&id)
                .bind(&principal.user_id)
                .bind(&now)
                .execute(&mut *tx)
                .await
                .map_err(storage)?;
            tx.commit().await.map_err(storage)?;
        }
    }
    Ok(WorkspaceSummary { id, name: name.to_string(), role: "admin".to_string() })
}

pub async fn select_workspace(state: &AppState, token: &str, principal: &Principal, workspace: &str) -> FtResult<()> {
    let workspaces = workspaces_of(&state.db, &principal.user_id).await?;
    if !workspaces.iter().any(|item| item.id == workspace) {
        return Err(FtError::forbidden("workspace_access_denied"));
    }
    let digest = token_digest(token);
    match &state.db {
        Db::Sqlite(pool) => {
            sqlx::query("UPDATE user_sessions SET active_workspace_id = ?1 WHERE token_digest = ?2")
                .bind(workspace)
                .bind(&digest)
                .execute(pool)
                .await
                .map_err(storage)?;
        }
        Db::Postgres(pool) => {
            sqlx::query("UPDATE user_sessions SET active_workspace_id = $1 WHERE token_digest = $2")
                .bind(workspace)
                .bind(&digest)
                .execute(pool)
                .await
                .map_err(storage)?;
        }
    }
    Ok(())
}

fn is_unique_violation(error: &sqlx::Error) -> bool {
    match error {
        sqlx::Error::Database(db) => {
            let code = db.code().map(|code| code.to_string()).unwrap_or_default();
            // SQLite: SQLITE_CONSTRAINT_UNIQUE(2067)；PostgreSQL: 23505
            code == "2067" || code == "1555" || code == "23505"
        }
        _ => false,
    }
}
