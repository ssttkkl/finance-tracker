use super::*;
use serde_json::json;
use std::io::{IsTerminal, Read, Write};

#[derive(clap::Args, Debug)]
pub(super) struct Login {
    #[arg(long)]
    email: String,
    /// 直接指定密码。自动化脚本建议使用 --password-stdin。
    #[arg(
        long,
        required_unless_present = "password_stdin",
        conflicts_with = "password_stdin"
    )]
    password: Option<String>,
    /// 从标准输入读取密码，不回显。
    #[arg(long)]
    password_stdin: bool,
}

impl Login {
    fn credentials(self) -> Result<auth::Credentials, String> {
        let password = if self.password_stdin {
            let stdin = std::io::stdin();
            if stdin.is_terminal() {
                return Err("missing_parameter --password-stdin".into());
            }
            let mut bytes = Vec::new();
            stdin
                .lock()
                .take(8193)
                .read_to_end(&mut bytes)
                .map_err(|_| "invalid_parameter --password-stdin")?;
            if bytes.len() > 8192 {
                return Err("invalid_parameter --password-stdin".into());
            }
            if bytes.last() == Some(&b'\n') {
                bytes.pop();
            }
            if bytes.last() == Some(&b'\r') {
                bytes.pop();
            }
            String::from_utf8(bytes).map_err(|_| "invalid_parameter --password-stdin")?
        } else {
            self.password.unwrap_or_default()
        };
        if password.is_empty() {
            return Err("missing_parameter --password-stdin".into());
        }
        Ok(auth::Credentials {
            email: self.email,
            password,
        })
    }
}

fn save_state(original: &State, state: &State) -> Result<(), String> {
    let path = state_path();
    let parent = path.parent().ok_or("state_write_failed")?;
    let tmp = parent.join(format!(".ft-{}.tmp", uuid::Uuid::new_v4()));
    let mut options = std::fs::OpenOptions::new();
    options.write(true).create_new(true);
    #[cfg(unix)]
    {
        use std::os::unix::fs::OpenOptionsExt;
        options.mode(0o600);
    }
    std::fs::create_dir_all(parent).map_err(|_| "state_write_failed")?;
    let mut lock_path = path.as_os_str().to_owned();
    lock_path.push(".lock");
    let lock = options
        .create_new(false)
        .create(true)
        .open(lock_path)
        .map_err(|_| "state_write_failed")?;
    lock.lock().map_err(|_| "state_write_failed")?;
    let current = load_state();
    if current.server != original.server
        || current.token != original.token
        || (state.token.is_some() && current.active_workspace_id != original.active_workspace_id)
    {
        return Err("session_changed".into());
    }
    let mut file = options
        .create_new(true)
        .open(&tmp)
        .map_err(|_| "state_write_failed")?;
    let result = (|| -> std::io::Result<()> {
        file.write_all(&serde_json::to_vec_pretty(state)?)?;
        file.sync_all()?;
        drop(file);
        std::fs::rename(&tmp, &path)
    })();
    result.map_err(|_| {
        let _ = std::fs::remove_file(tmp);
        "state_write_failed".to_owned()
    })
}

pub(super) fn check(session: &auth::SessionState) -> Result<(), String> {
    let mut ids = std::collections::HashSet::new();
    if session.user.id.trim().is_empty()
        || session.user.email.trim().is_empty()
        || session.workspaces.iter().any(|w| {
            w.id.trim().is_empty() || w.name.trim().is_empty() || !ids.insert(w.id.as_str())
        })
        || session
            .active_workspace_id
            .as_ref()
            .is_some_and(|id| !ids.contains(id.as_str()))
    {
        return Err("protocol_error".into());
    }
    Ok(())
}

pub(super) fn publish(state: &mut State, value: auth::SessionState) -> Result<Value, String> {
    publish_as(state, state.clone(), value)
}

fn publish_as(
    original: &State,
    mut next: State,
    value: auth::SessionState,
) -> Result<Value, String> {
    check(&value)?;
    next.active_workspace_id = value.active_workspace_id.clone();
    save_state(original, &next)?;
    Ok(
        json!({"user":{"email":value.user.email}, "active_workspace_id":value.active_workspace_id,
        "workspaces":value.workspaces}),
    )
}

pub(super) async fn authenticate(
    client: &reqwest::Client,
    base: &str,
    state: &mut State,
    action: AuthCommand,
) -> Result<Value, String> {
    let (operation, login) = match action {
        AuthCommand::Register(input) => (auth::REGISTER, input),
        AuthCommand::Login(input) => (auth::LOGIN, input),
        AuthCommand::Session | AuthCommand::Status => {
            let token = require_token(state)?;
            let value = identity(client, base, auth::SESSION, None, Some(&token)).await?;
            return publish(state, value);
        }
        AuthCommand::Logout => {
            let token = require_token(state)?;
            let result = identity(client, base, auth::LOGOUT, None, Some(&token)).await;
            save_state(
                state,
                &State {
                    server: state.server.clone(),
                    ..Default::default()
                },
            )?;
            if !result?.ok {
                return Err("protocol_error".into());
            }
            return Ok(json!({"ok":true}));
        }
    };
    let credentials = login.credentials()?;
    let response = identity(client, base, operation, Some(&credentials), None).await?;
    if response.token.trim().is_empty() {
        return Err("protocol_error".into());
    }
    publish_as(
        state,
        State {
            server: Some(base.into()),
            token: Some(response.token),
            ..Default::default()
        },
        auth::SessionState {
            user: response.user,
            workspaces: response.workspaces,
            active_workspace_id: response.active_workspace_id,
        },
    )
}

pub(super) fn output(result: Result<Value, String>, machine: bool) -> Result<(), String> {
    match result {
        Ok(value) => print_value(&value),
        Err(message) => {
            if machine {
                let mut parts = message.split_whitespace();
                let code = parts
                    .next()
                    .filter(|c| maintenance::safe_code(c))
                    .unwrap_or("request_failed");
                let mut error = json!({"code":code});
                if let Some(flag) = parts.next().filter(|s| s.starts_with("--")) {
                    error["parameter"] = json!(flag)
                }
                print_value(&json!({"error":error}))?;
            }
            Err(message)
        }
    }
}

pub(super) fn valid_server(base: &str) -> bool {
    let Ok(url) = reqwest::Url::parse(base) else {
        return false;
    };
    let Some(host) = url.host_str() else {
        return false;
    };
    if !url.username().is_empty()
        || url.password().is_some()
        || url.query().is_some()
        || url.fragment().is_some()
    {
        return false;
    }
    url.scheme() == "https"
        || (url.scheme() == "http"
            && (host == "localhost"
                || host
                    .trim_matches(['[', ']'])
                    .parse::<std::net::IpAddr>()
                    .is_ok_and(|ip| ip.is_loopback())))
}

#[test]
fn credentials_only_go_to_https_or_loopback() {
    for base in [
        "http://localhost:8080",
        "http://127.0.0.1:8080",
        "http://[::1]:8080",
        "https://example.invalid/path",
    ] {
        assert!(valid_server(base))
    }
    for base in [
        "http://example.invalid",
        "https://u:p@host",
        "https://host/path?password",
        "https://host#test",
        "ftp://localhost",
    ] {
        assert!(!valid_server(base))
    }
}
