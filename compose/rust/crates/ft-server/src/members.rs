//! 工作区成员与邀请：成员增删查、邀请签发与接受。

use crate::auth;
use ft_contracts::auth::{
    CreateInvitationRequest, CreatedInvitation, InvitationPreview, InvitationWorkspace, Member,
    RemovedMember, Role, SetMemberRole, UpdatedMember, WorkspaceDetails, WorkspaceMembers,
};
use ft_core::error::{FtError, FtResult};
use ft_core::json::sha256_hex;
use ft_core::time::LedgerTime;
use ft_store::Db;
use serde_json::{json, Value};

use crate::state::AppState;
use crate::workspace_access::{AdminWorkspace, WorkspaceAccess, WorkspaceTx};

fn member_role(role: &str) -> Option<Role> {
    if role == "admin" {
        Some(Role::Admin)
    } else {
        invite_role(role)
    }
}

fn invite_role(role: &str) -> Option<Role> {
    match role {
        "editor" => Some(Role::Editor),
        "viewer" => Some(Role::Viewer),
        _ => None,
    }
}

const MEMBERS: &str = "SELECT w.name, m.user_id, u.email, m.role, cast(m.created_at AS TEXT) AS created_at
    FROM workspace_memberships m JOIN users u ON u.id = m.user_id JOIN workspaces w ON w.id=m.workspace_id
    WHERE m.workspace_id = $1 ORDER BY m.created_at, m.user_id";

pub async fn list_members(
    state: &AppState,
    access: &WorkspaceAccess,
) -> FtResult<WorkspaceMembers> {
    let workspace = &access.workspace;
    let actor = &access.user_id;
    let result = match &state.db {
        Db::Sqlite(pool) => member_list(
            &sqlx::query(MEMBERS)
                .bind(workspace)
                .fetch_all(pool)
                .await
                .map_err(storage)?,
            workspace,
            actor,
        ),
        Db::Postgres(pool) => member_list(
            &sqlx::query(MEMBERS)
                .bind(workspace)
                .fetch_all(pool)
                .await
                .map_err(storage)?,
            workspace,
            actor,
        ),
    }?;
    // 成员查询可能在登录状态变化前就取得快照，不能用该快照判断请求是否仍有权限。
    let (check, _) = access.begin_read(state).await?;
    check.commit().await?;
    Ok(result)
}

async fn updated_members(
    tx: &mut WorkspaceTx,
    admin: &AdminWorkspace,
) -> FtResult<WorkspaceMembers> {
    match tx {
        WorkspaceTx::Sqlite(conn) => member_list(
            &sqlx::query(MEMBERS)
                .bind(&admin.workspace)
                .fetch_all(&mut **conn)
                .await
                .map_err(storage)?,
            &admin.workspace,
            &admin.user_id,
        ),
        WorkspaceTx::Postgres(conn) => member_list(
            &sqlx::query(MEMBERS)
                .bind(&admin.workspace)
                .fetch_all(&mut **conn)
                .await
                .map_err(storage)?,
            &admin.workspace,
            &admin.user_id,
        ),
    }
}

fn member_list<R>(rows: &[R], workspace: &str, actor: &str) -> FtResult<WorkspaceMembers>
where
    R: ft_store::Row,
    for<'a> String: sqlx::Decode<'a, R::Database> + sqlx::Type<R::Database>,
    for<'a> &'a str: sqlx::ColumnIndex<R>,
{
    let name = ft_store::rows::get_str(
        rows.first()
            .ok_or_else(|| FtError::forbidden("workspace_access_denied"))?,
        "name",
    )?;
    let members = rows
        .iter()
        .map(|row| {
            let user_id = ft_store::rows::get_str(row, "user_id")?;
            let role = member_role(&ft_store::rows::get_str(row, "role")?)
                .ok_or_else(|| FtError::internal("workspace_role_invalid"))?;
            Ok(Member {
                is_self: user_id == actor,
                user_id,
                role,
                email: ft_store::rows::get_str(row, "email")?,
                created_at: LedgerTime::parse_stored_text(&ft_store::rows::get_str(
                    row,
                    "created_at",
                )?)?
                .wire_text(),
            })
        })
        .collect::<FtResult<Vec<_>>>()?;
    if !members.iter().any(|m| m.is_self) {
        return Err(FtError::forbidden("workspace_access_denied"));
    }
    Ok(WorkspaceMembers {
        workspace: WorkspaceDetails {
            id: workspace.to_owned(),
            name,
        },
        items: members.clone(),
        members,
    })
}

pub async fn set_member_role(
    state: &AppState,
    admin: &AdminWorkspace,
    target: &str,
    request: SetMemberRole,
) -> FtResult<UpdatedMember> {
    let role = request.role.as_str();
    let granted =
        member_role(role).ok_or_else(|| FtError::bad_request("workspace_member_role_invalid"))?;
    let (mut tx, _) = admin.begin(state).await?;
    tx.ensure_admin_remains(admin, target, role).await?;
    let affected = tx
        .execute(
            "UPDATE workspace_memberships SET role = $1 WHERE workspace_id = $2 AND user_id = $3",
            &[role, &admin.workspace, target],
        )
        .await?;
    if affected == 0 {
        return Err(FtError::not_found("workspace_member_not_found"));
    }
    let WorkspaceMembers {
        workspace,
        members,
        items,
    } = updated_members(&mut tx, admin).await?;
    tx.commit().await?;
    Ok(UpdatedMember {
        workspace,
        members,
        items,
        user_id: target.to_owned(),
        role: granted,
    })
}

pub async fn add_member(
    state: &AppState,
    admin: &AdminWorkspace,
    email: &str,
    role: &str,
) -> FtResult<Value> {
    let workspace = &admin.workspace;
    if member_role(role).is_none() {
        return Err(FtError::bad_request("workspace_role_invalid"));
    }
    let email = email.trim().to_lowercase();
    let user_id = match &state.db {
        Db::Sqlite(pool) => {
            sqlx::query_scalar::<_, String>("SELECT id FROM users WHERE email = ?1")
                .bind(&email)
                .fetch_optional(pool)
                .await
                .map_err(storage)?
        }
        Db::Postgres(pool) => {
            sqlx::query_scalar::<_, String>("SELECT id FROM users WHERE email = $1")
                .bind(&email)
                .fetch_optional(pool)
                .await
                .map_err(storage)?
        }
    };
    let Some(user_id) = user_id else {
        return Err(FtError::not_found("user_not_found"));
    };
    let now = LedgerTime::now();
    let (mut tx, _) = admin.begin(state).await?;
    tx.ensure_admin_remains(admin, &user_id, role).await?;
    match &mut tx {
        WorkspaceTx::Sqlite(conn) => {
            sqlx::query("INSERT INTO workspace_memberships (workspace_id, user_id, role, created_at) VALUES (?1, ?2, ?3, ?4) ON CONFLICT (workspace_id, user_id) DO UPDATE SET role = excluded.role")
                .bind(workspace)
                .bind(&user_id)
                .bind(role)
                .bind(now.sqlite_text())
                .execute(&mut **conn)
                .await
                .map_err(storage)?;
        }
        WorkspaceTx::Postgres(conn) => {
            sqlx::query("INSERT INTO workspace_memberships (workspace_id, user_id, role, created_at) VALUES ($1, $2, $3, $4::timestamptz) ON CONFLICT (workspace_id, user_id) DO UPDATE SET role = excluded.role")
                .bind(workspace)
                .bind(&user_id)
                .bind(role)
                .bind(now.sqlite_text())
                .execute(&mut **conn)
                .await
                .map_err(storage)?;
        }
    }
    tx.commit().await?;
    Ok(json!({ "user_id": user_id, "email": email, "role": role }))
}

pub async fn remove_member(
    state: &AppState,
    admin: &AdminWorkspace,
    user_id: &str,
) -> FtResult<RemovedMember> {
    let workspace = &admin.workspace;
    if admin.user_id == user_id {
        return Err(FtError::conflict("workspace_self_removal"));
    }
    let (mut tx, _) = admin.begin(state).await?;
    let affected = tx
        .execute(
            "DELETE FROM workspace_memberships WHERE workspace_id = $1 AND user_id = $2",
            &[workspace, user_id],
        )
        .await?;
    if affected == 0 {
        return Err(FtError::not_found("workspace_member_not_found"));
    }
    tx.commit().await?;
    Ok(RemovedMember {
        removed: user_id.to_owned(),
        ok: true,
    })
}

/// 邀请只回一次明文 token，库里存的是它的 SHA-256。
pub async fn create_invitation(
    state: &AppState,
    admin: &AdminWorkspace,
    request: CreateInvitationRequest,
) -> FtResult<CreatedInvitation> {
    let workspace = &admin.workspace;
    let role = request.role.as_str();
    let granted =
        invite_role(role).ok_or_else(|| FtError::bad_request("workspace_invite_role_invalid"))?;
    let ttl = request.ttl_seconds.clamp(60, 30 * 24 * 3600);
    let id = uuid::Uuid::new_v4().to_string();
    let token = format!(
        "{}{}",
        uuid::Uuid::new_v4().simple(),
        uuid::Uuid::new_v4().simple()
    );
    let digest = sha256_hex(&token);
    let now = LedgerTime::now();
    let expires = LedgerTime::from_micros(now.micros() + ttl * 1_000_000)?;
    let sqlite = "INSERT INTO workspace_invitations (id, workspace_id, role, token_digest, expires_at, created_by_user_id, created_at) VALUES (?1, ?2, ?3, ?4, ?5, ?6, ?7)";
    let postgres = "INSERT INTO workspace_invitations (id, workspace_id, role, token_digest, expires_at, created_by_user_id, created_at) VALUES ($1, $2, $3, $4, $5::timestamptz, $6, $7::timestamptz)";
    let (mut tx, _) = admin.begin(state).await?;
    match &mut tx {
        WorkspaceTx::Sqlite(conn) => {
            sqlx::query(sqlite)
                .bind(&id)
                .bind(workspace)
                .bind(role)
                .bind(&digest)
                .bind(expires.sqlite_text())
                .bind(&admin.user_id)
                .bind(now.sqlite_text())
                .execute(&mut **conn)
                .await
                .map_err(storage)?;
        }
        WorkspaceTx::Postgres(conn) => {
            sqlx::query(postgres)
                .bind(&id)
                .bind(workspace)
                .bind(role)
                .bind(&digest)
                .bind(expires.sqlite_text())
                .bind(&admin.user_id)
                .bind(now.sqlite_text())
                .execute(&mut **conn)
                .await
                .map_err(storage)?;
        }
    }
    tx.commit().await?;
    Ok(CreatedInvitation {
        id,
        role: granted,
        token,
        expires_at: expires.wire_text(),
        expires_in_days: ((ttl + 86399) / 86400) as i32,
    })
}

struct Invitation {
    expiry: LedgerTime,
    workspace: String,
    name: String,
    role: String,
    digest: String,
}

async fn invitation(state: &AppState, token: &str) -> FtResult<Invitation> {
    let digest = sha256_hex(token);
    const SQL: &str = "SELECT w.id,w.name,i.role,cast(i.expires_at AS TEXT),cast(i.accepted_at AS TEXT)
        FROM workspace_invitations i JOIN workspaces w ON w.id=i.workspace_id WHERE i.token_digest=$1";
    type InviteRow = (String, String, String, String, Option<String>);
    let row: Option<InviteRow> = match &state.db {
        Db::Sqlite(pool) => sqlx::query_as(SQL)
            .bind(&digest)
            .fetch_optional(pool)
            .await
            .map_err(storage)?,
        Db::Postgres(pool) => sqlx::query_as(SQL)
            .bind(&digest)
            .fetch_optional(pool)
            .await
            .map_err(storage)?,
    };
    let (workspace, name, role, expiry, accepted) =
        row.ok_or_else(|| FtError::not_found("invitation_not_found"))?;
    if accepted.is_some() {
        return Err(FtError::conflict("invitation_already_accepted"));
    }
    let expiry = LedgerTime::parse_stored_text(&expiry)?;
    if expiry.micros() <= LedgerTime::now().micros() {
        return Err(FtError::new(410, "invitation_expired"));
    }
    Ok(Invitation {
        expiry,
        workspace,
        name,
        role,
        digest,
    })
}

pub async fn invitation_preview(state: &AppState, token: &str) -> FtResult<InvitationPreview> {
    let invite = invitation(state, token).await?;
    let role =
        invite_role(&invite.role).ok_or_else(|| FtError::internal("workspace_role_invalid"))?;
    Ok(InvitationPreview {
        workspace: InvitationWorkspace { name: invite.name },
        role,
        valid: true,
    })
}

pub async fn accept_invitation(
    state: &AppState,
    actor: &auth::Principal,
    session_token: &str,
    token: &str,
) -> FtResult<ft_contracts::auth::SessionState> {
    let invite = invitation(state, token).await?;
    let mut tx = WorkspaceTx::begin(state, Some(&invite.workspace), session_token).await?;
    let now = LedgerTime::now();
    if invite.expiry.micros() <= now.micros() {
        return Err(FtError::new(410, "invitation_expired"));
    }
    let now = now.sqlite_text();
    let sql = match tx {
        WorkspaceTx::Sqlite(_) => "UPDATE workspace_invitations SET accepted_at=$1 WHERE token_digest=$2 AND workspace_id=$3 AND accepted_at IS NULL AND expires_at>$1",
        WorkspaceTx::Postgres(_) => "UPDATE workspace_invitations SET accepted_at=$1::timestamptz WHERE token_digest=$2 AND workspace_id=$3 AND accepted_at IS NULL AND expires_at>$1::timestamptz",
    };
    if tx
        .execute(sql, &[&now, &invite.digest, &invite.workspace])
        .await?
        != 1
    {
        return Err(FtError::conflict("invitation_already_accepted"));
    }
    tx.join(&invite.workspace, &actor.user_id, &invite.role, &now)
        .await?;
    let session = tx.activate(session_token, actor, &invite.workspace).await?;
    tx.commit().await?;
    Ok(session)
}

fn storage(error: sqlx::Error) -> FtError {
    crate::cash::storage(error)
}
