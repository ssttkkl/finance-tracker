use super::*;
use serde_json::json;

#[derive(Subcommand, Debug)]
pub(super) enum MemberCommand {
    List {
        #[arg(long)]
        workspace: Option<String>,
    },
    SetRole {
        user_id: String,
        #[arg(long,value_parser=["admin","viewer","editor"])]
        role: String,
        #[arg(long)]
        workspace: Option<String>,
    },
    Remove {
        user_id: String,
        #[arg(long)]
        workspace: Option<String>,
    },
}

#[derive(Subcommand, Debug)]
pub(super) enum InviteCommand {
    Create {
        #[arg(long,value_parser=["viewer","editor"])]
        role: String,
        #[arg(long)]
        workspace: Option<String>,
    },
    Preview {
        token: String,
    },
    Accept {
        token: String,
    },
}

fn segment(base: &str, template: &str, field: &str, value: &str) -> Result<reqwest::Url, String> {
    if value.trim().is_empty() || matches!(value, "." | "..") {
        return Err("invalid_parameter".into());
    }
    let (prefix, suffix) = template.split_once(field).ok_or("protocol_error")?;
    let mut url = reqwest::Url::parse(&format!("{base}{prefix}")).map_err(|_| "protocol_error")?;
    url.path_segments_mut()
        .map_err(|_| "protocol_error")?
        .pop_if_empty()
        .push(value)
        .extend(suffix.split('/').filter(|s| !s.is_empty()));
    Ok(url)
}

fn scope<'a>(state: &'a State, expected: Option<String>) -> Result<&'a str, String> {
    let active = state
        .active_workspace_id
        .as_deref()
        .ok_or("workspace_not_selected")?;
    if expected.as_deref().is_some_and(|id| id != active) {
        return Err("workspace_conflict".into());
    }
    Ok(active)
}

fn members(active: &str, value: auth::WorkspaceMembers) -> Result<Value, String> {
    if value.workspace.id != active {
        return Err("workspace_conflict".into());
    }
    let mut ids = std::collections::HashSet::new();
    if value.workspace.name.trim().is_empty()
        || json!(value.members) != json!(value.items)
        || value.members.iter().filter(|m| m.is_self).count() != 1
        || value
            .members
            .iter()
            .any(|m| m.user_id.is_empty() || m.email.trim().is_empty() || !ids.insert(&m.user_id))
    {
        return Err("protocol_error".into());
    }
    let members: Vec<_> = value
        .members
        .iter()
        .map(|m| json!({"user_id":m.user_id, "email":m.email, "role":m.role, "is_self":m.is_self}))
        .collect();
    Ok(
        json!({"workspace":{"id":value.workspace.id,"name":value.workspace.name}, "members":members}),
    )
}

async fn scoped<I: Serialize, O: serde::de::DeserializeOwned>(
    client: &reqwest::Client,
    base: &str,
    token: &str,
    active: &str,
    operation: auth::Operation<I, O>,
    user_id: Option<&str>,
    body: Option<&I>,
) -> Result<O, String> {
    let mut url = match user_id {
        Some(id) => segment(base, operation.path, "{user_id}", id)?,
        None => reqwest::Url::parse(&format!("{base}{}", operation.path))
            .map_err(|_| "protocol_error")?,
    };
    url.query_pairs_mut().append_pair("workspace_id", active);
    identity_at(client, url, operation, body, Some(token)).await
}

pub(super) async fn execute(
    client: &reqwest::Client,
    base: &str,
    state: &mut State,
    command: WorkspaceCommand,
) -> Result<Value, String> {
    use WorkspaceCommand::*;
    if let Invite(InviteCommand::Preview { token }) = &command {
        let url = segment(
            base,
            auth::PREVIEW_INVITATION.path,
            "{invitation_token}",
            token,
        )?;
        let preview = identity_at(client, url, auth::PREVIEW_INVITATION, None, None).await?;
        if !preview.valid
            || preview.workspace.name.trim().is_empty()
            || matches!(preview.role, auth::Role::Admin)
        {
            return Err("protocol_error".into());
        }
        return Ok(json!(preview));
    }
    let token = require_token(state)?;
    let result = match command {
        List | Current => {
            let session = identity(client, base, auth::SESSION, None, Some(&token)).await?;
            if matches!(command, List) {
                return session::publish(state, session);
            }
            session::check(&session)?;
            let active = scope(state, None)?;
            if session.active_workspace_id.as_deref() != Some(active) {
                return Err("workspace_conflict".into());
            }
            let w = session
                .workspaces
                .iter()
                .find(|w| w.id == active)
                .ok_or("protocol_error")?;
            return Ok(json!(w));
        }
        Use { workspace_id } => {
            let url = workspace_selection_url(base, &workspace_id)?;
            let value =
                identity_at(client, url, auth::SELECT_WORKSPACE, None, Some(&token)).await?;
            if value.active_workspace_id.as_ref() != Some(&workspace_id) {
                return Err("protocol_error".into());
            }
            value
        }
        Create { name } => {
            let value = identity(
                client,
                base,
                auth::CREATE_WORKSPACE,
                Some(&auth::CreateWorkspaceRequest { name }),
                Some(&token),
            )
            .await?;
            created_workspace_id(&value)?;
            auth::SessionState {
                user: value.user,
                active_workspace_id: value.active_workspace_id,
                workspaces: value.workspaces,
            }
        }
        Rename { name, workspace } => {
            let id = scope(state, workspace)?;
            let request = auth::WorkspaceName { name };
            let value = scoped(
                client,
                base,
                &token,
                id,
                auth::RENAME_WORKSPACE,
                None,
                Some(&request),
            )
            .await?;
            if value.id != id
                || value.active_workspace_id.as_deref() != Some(id)
                || value.name != request.name.trim()
                || !value
                    .workspaces
                    .iter()
                    .any(|w| w.id == id && w.name == value.name)
            {
                return Err("protocol_error".into());
            }
            auth::SessionState {
                user: value.user,
                active_workspace_id: value.active_workspace_id,
                workspaces: value.workspaces,
            }
        }
        Delete {
            confirm_name,
            workspace,
        } => {
            let id = scope(state, workspace)?;
            let value = scoped(
                client,
                base,
                &token,
                id,
                auth::DELETE_WORKSPACE,
                None,
                Some(&auth::WorkspaceName { name: confirm_name }),
            )
            .await?;
            if value.deleted != id
                || value.workspaces.iter().any(|w| w.id == id)
                || (!value.workspaces.is_empty() && value.active_workspace_id.is_none())
            {
                return Err("protocol_error".into());
            }
            auth::SessionState {
                user: value.user,
                active_workspace_id: value.active_workspace_id,
                workspaces: value.workspaces,
            }
        }
        Member(MemberCommand::List { workspace }) => {
            let id = scope(state, workspace)?;
            return members(
                id,
                scoped(client, base, &token, id, auth::LIST_MEMBERS, None, None).await?,
            );
        }
        Member(MemberCommand::SetRole {
            user_id,
            role,
            workspace,
        }) => {
            let id = scope(state, workspace)?;
            let request = auth::SetMemberRole { role };
            let m = scoped(
                client,
                base,
                &token,
                id,
                auth::SET_MEMBER_ROLE,
                Some(&user_id),
                Some(&request),
            )
            .await?;
            if m.user_id != user_id
                || json!(m.role) != request.role
                || !m
                    .members
                    .iter()
                    .any(|m| m.user_id == user_id && json!(m.role) == request.role)
            {
                return Err("protocol_error".into());
            }
            return members(
                id,
                auth::WorkspaceMembers {
                    workspace: m.workspace,
                    members: m.members,
                    items: m.items,
                },
            );
        }
        Member(MemberCommand::Remove { user_id, workspace }) => {
            let id = scope(state, workspace)?;
            let removed = scoped(
                client,
                base,
                &token,
                id,
                auth::DELETE_MEMBER,
                Some(&user_id),
                None,
            )
            .await?;
            if !removed.ok || removed.removed != user_id {
                return Err("protocol_error".into());
            }
            return Ok(json!({"ok":true}));
        }
        Invite(InviteCommand::Create { role, workspace }) => {
            let id = scope(state, workspace)?;
            let request = auth::CreateInvitationRequest {
                role,
                ttl_seconds: 604800,
            };
            let invitation = scoped(
                client,
                base,
                &token,
                id,
                auth::CREATE_INVITATION,
                None,
                Some(&request),
            )
            .await?;
            if invitation.id.is_empty()
                || invitation.token.trim().is_empty()
                || json!(invitation.role) != request.role
                || invitation.expires_in_days != 7
            {
                return Err("protocol_error".into());
            }
            return Ok(
                json!({"role":invitation.role,"token":invitation.token,"expires_in_days":invitation.expires_in_days}),
            );
        }
        Invite(InviteCommand::Accept { token: invite }) => {
            let url = segment(base, auth::ACCEPT_INVITATION.path, "{token}", &invite)?;
            let value =
                identity_at(client, url, auth::ACCEPT_INVITATION, None, Some(&token)).await?;
            if value.active_workspace_id.is_none() {
                return Err("protocol_error".into());
            }
            value
        }
        Invite(InviteCommand::Preview { .. }) => unreachable!(),
    };
    session::publish(state, result)
}
