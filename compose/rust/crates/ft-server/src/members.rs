//! 工作区成员与邀请：成员增删查、邀请签发与接受。

use ft_core::error::{FtError, FtResult};
use ft_core::json::sha256_hex;
use ft_core::time::LedgerTime;
use ft_store::Db;
use serde_json::{json, Value};
use sha2::Digest;

use crate::state::AppState;

const ROLES: &[&str] = &["admin", "editor", "viewer"];
const INVITE_ROLES: &[&str] = &["editor", "viewer"];

async fn role_of(state: &AppState, workspace: &str, user_id: &str) -> FtResult<Option<String>> {
    match &state.db {
        Db::Sqlite(pool) => Ok(sqlx::query_scalar::<_, String>(
            "SELECT role FROM workspace_memberships WHERE workspace_id = ?1 AND user_id = ?2",
        )
        .bind(workspace)
        .bind(user_id)
        .fetch_optional(pool)
        .await
        .map_err(storage)?),
        Db::Postgres(pool) => Ok(sqlx::query_scalar::<_, String>(
            "SELECT role FROM workspace_memberships WHERE workspace_id = $1 AND user_id = $2",
        )
        .bind(workspace)
        .bind(user_id)
        .fetch_optional(pool)
        .await
        .map_err(storage)?),
    }
}

async fn require_admin(state: &AppState, workspace: &str, user_id: &str) -> FtResult<()> {
    match role_of(state, workspace, user_id).await? {
        Some(role) if role == "admin" => Ok(()),
        Some(_) => Err(FtError::forbidden("workspace_role_insufficient")),
        None => Err(FtError::not_found("workspace_not_found")),
    }
}

pub async fn list_members(state: &AppState, workspace: &str) -> FtResult<Value> {
    let items = match &state.db {
        Db::Sqlite(pool) => {
            let rows = sqlx::query(
                "SELECT m.user_id, u.email, m.role, m.created_at FROM workspace_memberships m JOIN users u ON u.id = m.user_id WHERE m.workspace_id = ?1 ORDER BY m.created_at, m.user_id",
            )
            .bind(workspace)
            .fetch_all(pool)
            .await
            .map_err(storage)?;
            rows.iter().map(decode_member).collect::<FtResult<Vec<Value>>>()?
        }
        Db::Postgres(pool) => {
            let rows = sqlx::query(
                "SELECT m.user_id, u.email, m.role, m.created_at::text AS created_at FROM workspace_memberships m JOIN users u ON u.id = m.user_id WHERE m.workspace_id = $1 ORDER BY m.created_at, m.user_id",
            )
            .bind(workspace)
            .fetch_all(pool)
            .await
            .map_err(storage)?;
            rows.iter().map(decode_member).collect::<FtResult<Vec<Value>>>()?
        }
    };
    Ok(json!({ "items": items }))
}

fn decode_member<R>(row: &R) -> FtResult<Value>
where
    R: ft_store::Row,
    for<'a> String: sqlx::Decode<'a, R::Database> + sqlx::Type<R::Database>,
    for<'a> &'a str: sqlx::ColumnIndex<R>,
{
    Ok(json!({
        "user_id": ft_store::rows::get_str(row, "user_id")?,
        "email": ft_store::rows::get_str(row, "email")?,
        "role": ft_store::rows::get_str(row, "role")?,
        "created_at": LedgerTime::parse_stored_text(&ft_store::rows::get_str(row, "created_at")?)?.wire_text(),
    }))
}

pub async fn add_member(
    state: &AppState,
    workspace: &str,
    actor: &str,
    email: &str,
    role: &str,
) -> FtResult<Value> {
    require_admin(state, workspace, actor).await?;
    if !ROLES.contains(&role) {
        return Err(FtError::bad_request("workspace_role_invalid"));
    }
    let email = email.trim().to_lowercase();
    let user_id = match &state.db {
        Db::Sqlite(pool) => sqlx::query_scalar::<_, String>("SELECT id FROM users WHERE email = ?1")
            .bind(&email)
            .fetch_optional(pool)
            .await
            .map_err(storage)?,
        Db::Postgres(pool) => sqlx::query_scalar::<_, String>("SELECT id FROM users WHERE email = $1")
            .bind(&email)
            .fetch_optional(pool)
            .await
            .map_err(storage)?,
    };
    let Some(user_id) = user_id else {
        return Err(FtError::not_found("user_not_found"));
    };
    let now = LedgerTime::now();
    match &state.db {
        Db::Sqlite(pool) => {
            sqlx::query("INSERT INTO workspace_memberships (workspace_id, user_id, role, created_at) VALUES (?1, ?2, ?3, ?4) ON CONFLICT (workspace_id, user_id) DO UPDATE SET role = excluded.role")
                .bind(workspace)
                .bind(&user_id)
                .bind(role)
                .bind(now.sqlite_text())
                .execute(pool)
                .await
                .map_err(storage)?;
        }
        Db::Postgres(pool) => {
            sqlx::query("INSERT INTO workspace_memberships (workspace_id, user_id, role, created_at) VALUES ($1, $2, $3, $4::timestamptz) ON CONFLICT (workspace_id, user_id) DO UPDATE SET role = excluded.role")
                .bind(workspace)
                .bind(&user_id)
                .bind(role)
                .bind(now.sqlite_text())
                .execute(pool)
                .await
                .map_err(storage)?;
        }
    }
    Ok(json!({ "user_id": user_id, "email": email, "role": role }))
}

pub async fn remove_member(
    state: &AppState,
    workspace: &str,
    actor: &str,
    user_id: &str,
) -> FtResult<Value> {
    require_admin(state, workspace, actor).await?;
    if actor == user_id {
        return Err(FtError::conflict("workspace_self_removal"));
    }
    let affected = match &state.db {
        Db::Sqlite(pool) => sqlx::query("DELETE FROM workspace_memberships WHERE workspace_id = ?1 AND user_id = ?2")
            .bind(workspace)
            .bind(user_id)
            .execute(pool)
            .await
            .map_err(storage)?
            .rows_affected(),
        Db::Postgres(pool) => sqlx::query("DELETE FROM workspace_memberships WHERE workspace_id = $1 AND user_id = $2")
            .bind(workspace)
            .bind(user_id)
            .execute(pool)
            .await
            .map_err(storage)?
            .rows_affected(),
    };
    if affected == 0 {
        return Err(FtError::not_found("workspace_member_not_found"));
    }
    Ok(json!({ "removed": user_id }))
}

/// 邀请只回一次明文 token，库里存的是它的 SHA-256。
pub async fn create_invitation(
    state: &AppState,
    workspace: &str,
    actor: &str,
    role: &str,
    ttl_seconds: i64,
) -> FtResult<Value> {
    require_admin(state, workspace, actor).await?;
    if !INVITE_ROLES.contains(&role) {
        return Err(FtError::bad_request("workspace_invite_role_invalid"));
    }
    let ttl = ttl_seconds.clamp(60, 30 * 24 * 3600);
    let id = uuid::Uuid::new_v4().to_string();
    let token = format!("{}{}", uuid::Uuid::new_v4().simple(), uuid::Uuid::new_v4().simple());
    let digest = sha256_hex(&token);
    let now = LedgerTime::now();
    let expires = LedgerTime::from_micros(now.micros() + ttl * 1_000_000)?;
    let sqlite = "INSERT INTO workspace_invitations (id, workspace_id, role, token_digest, expires_at, created_by_user_id, created_at) VALUES (?1, ?2, ?3, ?4, ?5, ?6, ?7)";
    let postgres = "INSERT INTO workspace_invitations (id, workspace_id, role, token_digest, expires_at, created_by_user_id, created_at) VALUES ($1, $2, $3, $4, $5::timestamptz, $6, $7::timestamptz)";
    match &state.db {
        Db::Sqlite(pool) => {
            sqlx::query(sqlite)
                .bind(&id)
                .bind(workspace)
                .bind(role)
                .bind(&digest)
                .bind(expires.sqlite_text())
                .bind(actor)
                .bind(now.sqlite_text())
                .execute(pool)
                .await
                .map_err(storage)?;
        }
        Db::Postgres(pool) => {
            sqlx::query(postgres)
                .bind(&id)
                .bind(workspace)
                .bind(role)
                .bind(&digest)
                .bind(expires.sqlite_text())
                .bind(actor)
                .bind(now.sqlite_text())
                .execute(pool)
                .await
                .map_err(storage)?;
        }
    }
    Ok(json!({
        "id": id,
        "role": role,
        "token": token,
        "expires_at": expires.wire_text(),
    }))
}

pub async fn accept_invitation(state: &AppState, user_id: &str, token: &str) -> FtResult<Value> {
    let digest = {
        let mut hasher = sha2::Sha256::new();
        hasher.update(token.as_bytes());
        format!("{:x}", hasher.finalize())
    };
    let found = match &state.db {
        Db::Sqlite(pool) => {
            let row = sqlx::query("SELECT id, workspace_id, role, expires_at, accepted_at FROM workspace_invitations WHERE token_digest = ?1")
                .bind(&digest)
                .fetch_optional(pool)
                .await
                .map_err(storage)?;
            match row {
                Some(row) => Some((
                    ft_store::rows::get_str(&row, "id")?,
                    ft_store::rows::get_str(&row, "workspace_id")?,
                    ft_store::rows::get_str(&row, "role")?,
                    ft_store::rows::get_str(&row, "expires_at")?,
                    ft_store::rows::get_opt_str(&row, "accepted_at")?,
                )),
                None => None,
            }
        }
        Db::Postgres(pool) => {
            let row = sqlx::query("SELECT id, workspace_id, role, expires_at::text AS expires_at, accepted_at::text AS accepted_at FROM workspace_invitations WHERE token_digest = $1")
                .bind(&digest)
                .fetch_optional(pool)
                .await
                .map_err(storage)?;
            match row {
                Some(row) => Some((
                    ft_store::rows::get_str(&row, "id")?,
                    ft_store::rows::get_str(&row, "workspace_id")?,
                    ft_store::rows::get_str(&row, "role")?,
                    ft_store::rows::get_str(&row, "expires_at")?,
                    ft_store::rows::get_opt_str(&row, "accepted_at")?,
                )),
                None => None,
            }
        }
    };
    let Some((invitation_id, workspace, role, expires_at, accepted_at)) = found else {
        return Err(FtError::not_found("invitation_not_found"));
    };
    let expires_at = LedgerTime::parse_stored_text(&expires_at)?;
    if accepted_at.is_some() {
        return Err(FtError::conflict("invitation_already_accepted"));
    }
    if expires_at.micros() < LedgerTime::now().micros() {
        return Err(FtError::new(410, "invitation_expired"));
    }
    let now = LedgerTime::now();
    match &state.db {
        Db::Sqlite(pool) => {
            sqlx::query("INSERT INTO workspace_memberships (workspace_id, user_id, role, created_at) VALUES (?1, ?2, ?3, ?4) ON CONFLICT (workspace_id, user_id) DO UPDATE SET role = excluded.role")
                .bind(&workspace)
                .bind(user_id)
                .bind(&role)
                .bind(now.sqlite_text())
                .execute(pool)
                .await
                .map_err(storage)?;
            sqlx::query("UPDATE workspace_invitations SET accepted_at = ?1 WHERE id = ?2")
                .bind(now.sqlite_text())
                .bind(&invitation_id)
                .execute(pool)
                .await
                .map_err(storage)?;
        }
        Db::Postgres(pool) => {
            sqlx::query("INSERT INTO workspace_memberships (workspace_id, user_id, role, created_at) VALUES ($1, $2, $3, $4::timestamptz) ON CONFLICT (workspace_id, user_id) DO UPDATE SET role = excluded.role")
                .bind(&workspace)
                .bind(user_id)
                .bind(&role)
                .bind(now.sqlite_text())
                .execute(pool)
                .await
                .map_err(storage)?;
            sqlx::query("UPDATE workspace_invitations SET accepted_at = $1::timestamptz WHERE id = $2")
                .bind(now.sqlite_text())
                .bind(&invitation_id)
                .execute(pool)
                .await
                .map_err(storage)?;
        }
    }
    Ok(json!({ "workspace_id": workspace, "role": role, "accepted": true }))
}

fn storage(error: sqlx::Error) -> FtError {
    crate::cash::storage(error)
}
