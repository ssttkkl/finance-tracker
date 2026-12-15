//! ft-cli：在线优先客户端。只做传输与呈现——不解析账单、不计算计划或写集。

use std::path::PathBuf;

use clap::{Parser, Subcommand};
use serde::{Deserialize, Serialize};
use serde_json::Value;

#[derive(Parser, Debug)]
#[command(name = "ft", about = "财务账本客户端（在线优先）")]
struct Cli {
    /// 服务端地址（默认取状态文件，其次 FT_SERVER_URL，最后 http://127.0.0.1:8080）
    #[arg(long, global = true, env = "FT_SERVER_URL")]
    server: Option<String>,
    #[command(subcommand)]
    command: Command,
}

#[derive(Subcommand, Debug)]
enum Command {
    #[command(subcommand)]
    Auth(AuthCommand),
    #[command(subcommand)]
    Workspace(WorkspaceCommand),
    #[command(subcommand)]
    Ledger(LedgerCommand),
    #[command(subcommand)]
    Cash(CashCommand),
    #[command(subcommand)]
    Import(ImportCommand),
    #[command(subcommand)]
    Account(AccountCommand),
    #[command(subcommand)]
    Investment(InvestmentCommand),
    #[command(subcommand)]
    Sync(SyncCommand),
    #[command(subcommand)]
    Assistant(AssistantCommand),
}

#[derive(Subcommand, Debug)]
enum InvestmentCommand {
    /// 上传投资事件 JSON（`{ "events": [...] }`）
    Import {
        path: PathBuf,
        #[arg(long)]
        idempotency_key: Option<String>,
    },
    /// 组合聚合视图
    Portfolio,
    /// 重新计算并返回组合视图（带 refreshed_at）
    Refresh,
    /// 投资事件列表
    Events,
}

#[derive(Subcommand, Debug)]
enum SyncCommand {
    /// 提交运营同步 JSON（`{ "operations": [...] }`）
    Run {
        path: PathBuf,
        #[arg(long)]
        idempotency_key: Option<String>,
    },
}

#[derive(Subcommand, Debug)]
enum AssistantCommand {
    /// 助手上下文策略
    Policy,
    /// 推理入口（未配置 `FT_ASSISTANT_BASE_URL` 时服务端返回 503）
    Infer,
}

#[derive(Subcommand, Debug)]
enum AuthCommand {
    Register { #[arg(long)] email: String, #[arg(long)] password: String },
    Login { #[arg(long)] email: String, #[arg(long)] password: String },
    Logout,
    Session,
}

#[derive(Subcommand, Debug)]
enum WorkspaceCommand {
    List,
    Create { #[arg(long)] name: String },
    Use { workspace_id: String },
}

#[derive(Subcommand, Debug)]
enum LedgerCommand {
    Version,
    Pages {
        #[arg(long)] section: String,
        #[arg(long)] limit: Option<usize>,
        #[arg(long)] cursor: Option<String>,
        #[arg(long)] ledger_seq: Option<i64>,
    },
}

#[derive(Subcommand, Debug)]
enum CashCommand {
    Record {
        #[arg(long)] account_id: i64,
        #[arg(long, allow_hyphen_values = true)] amount: String,
        #[arg(long)] currency: String,
        #[arg(long)] occurred_at: String,
        #[arg(long = "type")] record_type: String,
        #[arg(long, default_value = "")] note: String,
        #[arg(long)] idempotency_key: Option<String>,
    },
}

#[derive(Subcommand, Debug)]
enum AccountCommand {
    Create {
        #[arg(long)]
        name: String,
        #[arg(long = "type", default_value = "cash")]
        account_type: String,
    },
    List {
        #[arg(long, default_value_t = 50)]
        limit: usize,
    },
}

#[derive(Subcommand, Debug)]
enum ImportCommand {
    /// 上传文件并预览，不入账
    Preview {
        path: PathBuf,
        #[arg(long)]
        account_id: Option<i64>,
    },
    /// 上传账单、预览并确认导入
    Run {
        path: PathBuf,
        /// 指定入账账户
        #[arg(long)]
        account_id: Option<i64>,
        #[arg(long)]
        idempotency_key: Option<String>,
    },
    Status {
        batch_id: String,
    },
    Mapping {
        batch_id: String,
    },
    Review {
        batch_id: String,
        #[arg(long, default_value_t = 200)]
        limit: usize,
        #[arg(long, default_value_t = 0)]
        after: usize,
    },
    /// 按预览 ID 确认导入
    Confirm {
        batch_id: String,
        #[arg(long)]
        idempotency_key: Option<String>,
    },
}

#[derive(Debug, Default, Serialize, Deserialize)]
struct State {
    #[serde(default)]
    server: Option<String>,
    #[serde(default)]
    token: Option<String>,
    #[serde(default)]
    active_workspace_id: Option<String>,
}

fn state_path() -> PathBuf {
    if let Ok(path) = std::env::var("FT_CLI_STATE") {
        return PathBuf::from(path);
    }
    let home = std::env::var("HOME").unwrap_or_else(|_| ".".to_string());
    PathBuf::from(home).join(".config/ft/cli.json")
}

fn load_state() -> State {
    std::fs::read_to_string(state_path())
        .ok()
        .and_then(|text| serde_json::from_str(&text).ok())
        .unwrap_or_default()
}

fn save_state(state: &State) -> Result<(), String> {
    let path = state_path();
    if let Some(parent) = path.parent() {
        std::fs::create_dir_all(parent).map_err(|error| error.to_string())?;
    }
    let text = serde_json::to_string_pretty(state).map_err(|error| error.to_string())?;
    std::fs::write(&path, text).map_err(|error| error.to_string())?;
    #[cfg(unix)]
    {
        use std::os::unix::fs::PermissionsExt;
        let _ = std::fs::set_permissions(&path, std::fs::Permissions::from_mode(0o600));
    }
    Ok(())
}

fn new_idempotency_key() -> String {
    // 两个 v4 UUID 拼接，避免为 CLI 引入 RNG 依赖。
    format!("{}{}", uuid_like(), uuid_like())
}

fn uuid_like() -> String {
    use std::time::{SystemTime, UNIX_EPOCH};
    let nanos = SystemTime::now().duration_since(UNIX_EPOCH).map(|d| d.as_nanos()).unwrap_or(0);
    let pid = std::process::id() as u128;
    let mix = nanos ^ (pid << 64);
    format!("{:032x}", mix)
}

#[tokio::main]
async fn main() {
    if let Err(message) = run().await {
        eprintln!("错误: {message}");
        std::process::exit(1);
    }
}

async fn run() -> Result<(), String> {
    let cli = Cli::parse();
    let mut state = load_state();
    let server = cli
        .server
        .clone()
        .or_else(|| state.server.clone())
        .unwrap_or_else(|| "http://127.0.0.1:8080".to_string());
    let base = server.trim_end_matches('/').to_string();
    let client = reqwest::Client::builder()
        .timeout(std::time::Duration::from_secs(60))
        .build()
        .map_err(|error| error.to_string())?;

    match cli.command {
        Command::Auth(AuthCommand::Register { email, password }) => {
            let body = serde_json::json!({ "email": email, "password": password });
            let value = send(client.post(format!("{base}/api/v1/auth/register")).json(&body), None).await?;
            state.server = Some(base.clone());
            state.token = value.get("token").and_then(Value::as_str).map(str::to_string);
            state.active_workspace_id = value
                .get("active_workspace_id")
                .and_then(Value::as_str)
                .map(str::to_string);
            save_state(&state)?;
            print_value(&value)?;
        }
        Command::Auth(AuthCommand::Login { email, password }) => {
            let body = serde_json::json!({ "email": email, "password": password });
            let value = send(client.post(format!("{base}/api/v1/auth/login")).json(&body), None).await?;
            state.server = Some(base.clone());
            state.token = value.get("token").and_then(Value::as_str).map(str::to_string);
            state.active_workspace_id = value
                .get("active_workspace_id")
                .and_then(Value::as_str)
                .map(str::to_string);
            save_state(&state)?;
            print_value(&value)?;
        }
        Command::Auth(AuthCommand::Logout) => {
            if let Some(token) = state.token.clone() {
                let _ = send(client.post(format!("{base}/api/v1/auth/logout")), Some(&token)).await;
            }
            state.token = None;
            state.active_workspace_id = None;
            save_state(&state)?;
            println!("{{\"ok\":true}}");
        }
        Command::Auth(AuthCommand::Session) => {
            let token = require_token(&state)?;
            let value = send(client.get(format!("{base}/api/v1/auth/session")), Some(&token)).await?;
            print_value(&value)?;
        }
        Command::Workspace(WorkspaceCommand::List) => {
            let token = require_token(&state)?;
            let value = send(client.get(format!("{base}/api/v1/auth/workspaces")), Some(&token)).await?;
            print_value(&value)?;
        }
        Command::Workspace(WorkspaceCommand::Create { name }) => {
            let token = require_token(&state)?;
            let value = send(
                client
                    .post(format!("{base}/api/v1/auth/workspaces"))
                    .json(&serde_json::json!({ "name": name })),
                Some(&token),
            )
            .await?;
            if let Some(id) = value.get("id").and_then(Value::as_str).map(str::to_string) {
                let selected = send(
                    client.post(format!("{base}/api/v1/auth/workspaces/{id}/select")),
                    Some(&token),
                )
                .await?;
                state.active_workspace_id = Some(id);
                save_state(&state)?;
                print_value(&selected)?;
                return Ok(());
            }
            print_value(&value)?;
        }
        Command::Workspace(WorkspaceCommand::Use { workspace_id }) => {
            let token = require_token(&state)?;
            let value = send(
                client.post(format!("{base}/api/v1/auth/workspaces/{workspace_id}/select")),
                Some(&token),
            )
            .await?;
            state.active_workspace_id = Some(workspace_id);
            save_state(&state)?;
            print_value(&value)?;
        }
        Command::Ledger(LedgerCommand::Version) => {
            let token = require_token(&state)?;
            let value = send(client.get(format!("{base}/api/v1/ledger/version")), Some(&token)).await?;
            print_value(&value)?;
        }
        Command::Ledger(LedgerCommand::Pages { section, limit, cursor, ledger_seq }) => {
            let token = require_token(&state)?;
            let mut request = client.get(format!("{base}/api/v1/ledger/pages")).query(&[("section", section)]);
            if let Some(limit) = limit {
                request = request.query(&[("limit", limit.to_string())]);
            }
            if let Some(cursor) = cursor {
                request = request.query(&[("cursor", cursor)]);
            }
            if let Some(ledger_seq) = ledger_seq {
                request = request.query(&[("ledger_seq", ledger_seq.to_string())]);
            }
            let value = send(request, Some(&token)).await?;
            print_value(&value)?;
        }
        Command::Cash(CashCommand::Record { account_id, amount, currency, occurred_at, record_type, note, idempotency_key }) => {
            let token = require_token(&state)?;
            let key = idempotency_key.unwrap_or_else(new_idempotency_key);
            let body = serde_json::json!({
                "account_id": account_id,
                "amount": amount,
                "currency": currency,
                "occurred_at": occurred_at,
                "record_type": record_type,
                "note": note,
            });
            let request = client
                .post(format!("{base}/api/v1/cash-records"))
                .header("idempotency-key", key)
                .json(&body);
            let value = send(request, Some(&token)).await?;
            print_value(&value)?;
        }
        Command::Account(AccountCommand::Create { name, account_type }) => {
            let token = require_token(&state)?;
            let value = send(
                client
                    .post(format!("{base}/api/v1/accounts"))
                    .json(&serde_json::json!({ "name": name, "account_type": account_type })),
                Some(&token),
            )
            .await?;
            print_value(&value)?;
        }
        Command::Account(AccountCommand::List { limit }) => {
            let token = require_token(&state)?;
            let value = send(
                client
                    .get(format!("{base}/api/v1/ledger/pages"))
                    .query(&[("section", "accounts".to_string()), ("limit", limit.to_string())]),
                Some(&token),
            )
            .await?;
            print_value(&value)?;
        }
        Command::Import(ImportCommand::Preview { path, account_id }) => {
            let token = require_token(&state)?;
            let (_, page) = preview_import(&client, &base, &token, path, account_id).await?;
            print_value(&page)?;
        }
        Command::Import(ImportCommand::Run { path, account_id, idempotency_key }) => {
            let token = require_token(&state)?;
            let (mut uploaded, page) = preview_import(&client, &base, &token, path, account_id).await?;
            let batch_id = &page.batch_id;
            let url = format!("{base}/api/v1/cash-import/batches/{batch_id}");
            let mapping = send(client.get(format!("{url}/mapping")), Some(&token)).await?;
            let status = send(client.get(&url), Some(&token)).await?;
            let receipt = confirm_import(&client, &base, &token, batch_id, idempotency_key).await?;
            uploaded["batch_id"] = Value::String(batch_id.clone());
            print_value(&serde_json::json!({
                "batch_id": batch_id,
                "upload": uploaded,
                "mapping": { "account_id": page.account_id, "pending": mapping["pending"] },
                "review_ledger_seq": status["preview_ledger_seq"],
                "review_total": page.total,
                "confirm": receipt,
            }))?;
        }
        Command::Investment(InvestmentCommand::Import { path, idempotency_key }) => {
            let token = require_token(&state)?;
            let key = idempotency_key.unwrap_or_else(new_idempotency_key);
            let body = std::fs::read_to_string(&path).map_err(|error| error.to_string())?;
            let value: Value = serde_json::from_str(&body)
                .map_err(|error| format!("无效 JSON（{}）: {error}", path.display()))?;
            let result = send(
                client
                    .post(format!("{base}/api/v1/investment-import"))
                    .header("idempotency-key", key)
                    .json(&value),
                Some(&token),
            )
            .await?;
            print_value(&result)?;
        }
        Command::Investment(InvestmentCommand::Portfolio) => {
            let token = require_token(&state)?;
            let value = send(client.get(format!("{base}/api/v1/investment-portfolio")), Some(&token)).await?;
            print_value(&value)?;
        }
        Command::Investment(InvestmentCommand::Refresh) => {
            let token = require_token(&state)?;
            let value = send(
                client.post(format!("{base}/api/v1/investment-portfolio/refresh")),
                Some(&token),
            )
            .await?;
            print_value(&value)?;
        }
        Command::Investment(InvestmentCommand::Events) => {
            let token = require_token(&state)?;
            let value = send(client.get(format!("{base}/api/v1/investment-events")), Some(&token)).await?;
            print_value(&value)?;
        }
        Command::Sync(SyncCommand::Run { path, idempotency_key }) => {
            let token = require_token(&state)?;
            let key = idempotency_key.unwrap_or_else(new_idempotency_key);
            let body = std::fs::read_to_string(&path).map_err(|error| error.to_string())?;
            let value: Value = serde_json::from_str(&body)
                .map_err(|error| format!("无效 JSON（{}）: {error}", path.display()))?;
            let result = send(
                client
                    .post(format!("{base}/api/v1/operations/sync"))
                    .header("idempotency-key", key)
                    .json(&value),
                Some(&token),
            )
            .await?;
            print_value(&result)?;
        }
        Command::Assistant(AssistantCommand::Policy) => {
            let token = require_token(&state)?;
            let value = send(
                client.get(format!("{base}/api/v1/ledger-assistant/inference")),
                Some(&token),
            )
            .await?;
            print_value(&value)?;
        }
        Command::Assistant(AssistantCommand::Infer) => {
            let token = require_token(&state)?;
            let value = send(
                client.post(format!("{base}/api/v1/ledger-assistant/inference")),
                Some(&token),
            )
            .await?;
            print_value(&value)?;
        }
        Command::Import(ImportCommand::Status { batch_id }) => {
            let token = require_token(&state)?;
            let value = send(
                client.get(format!("{base}/api/v1/cash-import/batches/{batch_id}")),
                Some(&token),
            )
            .await?;
            print_value(&value)?;
        }
        Command::Import(ImportCommand::Mapping { batch_id }) => {
            let token = require_token(&state)?;
            let value = send(
                client.get(format!("{base}/api/v1/cash-import/batches/{batch_id}/mapping")),
                Some(&token),
            )
            .await?;
            print_value(&value)?;
        }
        Command::Import(ImportCommand::Review { batch_id, limit, after }) => {
            let token = require_token(&state)?;
            let request = client
                .get(format!("{base}/api/v1/cash-import/batches/{batch_id}/review"))
                .query(&[("limit", limit.to_string()), ("after", after.to_string())]);
            let value = send(request, Some(&token)).await?;
            print_value(&value)?;
        }
        Command::Import(ImportCommand::Confirm { batch_id, idempotency_key }) => {
            let token = require_token(&state)?;
            let value = confirm_import(&client, &base, &token, &batch_id, idempotency_key).await?;
            print_value(&value)?;
        }
    }
    Ok(())
}

async fn preview_import(
    client: &reqwest::Client, base: &str, token: &str, path: PathBuf, account_id: Option<i64>,
) -> Result<(Value, ft_contracts::ImportPage), String> {
    let filename = path
        .file_name()
        .and_then(|name| name.to_str())
        .ok_or_else(|| format!("无效文件路径: {}", path.display()))?
        .to_string();
    let bytes = std::fs::read(&path).map_err(|error| format!("读取 {} 失败: {error}", path.display()))?;
    let batch = send(client.post(format!("{base}/api/v1/cash-import/batches")), Some(token)).await?;
    let batch_id = batch
        .get("batch_id")
        .and_then(Value::as_str)
        .ok_or_else(|| "服务端未返回 batch_id".to_string())?
        .to_string();
    let uploaded = send(
        client
            .post(format!("{base}/api/v1/cash-import/batches/{batch_id}/files"))
            .query(&[("filename", filename)])
            .header("content-type", "application/octet-stream")
            .body(bytes),
        Some(token),
    )
    .await?;
    let value = send(
        client.post(format!("{base}/api/v1/cash-import/batches/{batch_id}/preview"))
            .json(&ft_contracts::ImportPreview { account_id }),
        Some(token),
    ).await?;
    let page = serde_json::from_value(value).map_err(|e| e.to_string())?;
    Ok((uploaded, page))
}

async fn confirm_import(
    client: &reqwest::Client, base: &str, token: &str, batch_id: &str, key: Option<String>,
) -> Result<Value, String> {
    send(
        client.post(format!("{base}/api/v1/cash-import/batches/{batch_id}/confirm"))
            .header("idempotency-key", key.unwrap_or_else(new_idempotency_key))
            .json(&ft_contracts::ImportConfirm {}),
        Some(token),
    ).await
}

fn require_token(state: &State) -> Result<String, String> {
    state
        .token
        .clone()
        .ok_or_else(|| "尚未登录，先执行 ft auth login".to_string())
}

async fn send(request: reqwest::RequestBuilder, token: Option<&str>) -> Result<Value, String> {
    let request = match token {
        Some(token) => request.bearer_auth(token),
        None => request,
    };
    let response = request.send().await.map_err(|error| error.to_string())?;
    let batch = response.url().path().strip_prefix("/api/v1/cash-import/batches/")
        .and_then(|path| path.strip_suffix("/confirm")).map(str::to_owned);
    let status = response.status();
    let text = response.text().await.map_err(|error| error.to_string())?;
    let value: Value = serde_json::from_str(&text).unwrap_or_else(|_| Value::String(text.clone()));
    if !status.is_success() {
        let code = value
            .get("error")
            .and_then(|error| error.get("code"))
            .and_then(Value::as_str)
            .unwrap_or("request_failed");
        if code == "import_account_required" {
            return Err(format!("无法确定入账账户，请先用 --account-id 选择账户（{code}）"));
        }
        if batch.is_some() && code == "plan_changed" {
            return Err(format!("账单内容已发生变化，请重新预览后再导入（{code}，HTTP 409）\nft import preview FILE --account-id ID"));
        }
        if batch.is_some() && code == "ledger_version_mismatch" {
            return Err(format!("账本已发生变化，请重新预览后再导入（{code}，HTTP 409）\nft import preview FILE --account-id ID"));
        }
        return Err(format!("{code} (HTTP {})", status.as_u16()));
    }
    Ok(value)
}

fn print_value(value: &impl serde::Serialize) -> Result<(), String> {
    println!("{}", serde_json::to_string_pretty(value).map_err(|error| error.to_string())?);
    Ok(())
}
