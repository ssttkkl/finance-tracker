//! ft-cli：在线优先客户端。只做传输与呈现——不解析账单、不计算计划或写集。

mod maintenance;
mod currency;
mod cash;

use std::path::PathBuf;

use clap::{Parser, Subcommand};
use ft_contracts::auth;
use serde::{Deserialize, Serialize};
use serde_json::Value;

#[derive(Parser, Debug)]
#[command(name = "ft", about = "财务账本客户端（在线优先）")]
struct Cli {
    /// 服务端地址（默认取 FT_SERVER_URL，其次状态文件，最后 http://127.0.0.1:8080）
    #[arg(long, global = true, env = "FT_SERVER_URL")]
    server: Option<String>,
    /// 分类与收支维护命令以 JSON 输出，其他命令默认输出 JSON
    #[arg(long, global = true)]
    json: bool,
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
    /// 管理收支分类
    Category(maintenance::Category),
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
    /// 按筛选条件和时区查看收支
    List(cash::List),
    /// 按月和币种汇总全部符合条件的收支
    Summary(cash::Filters),
    /// 给选中的收支设置或清除分类
    Categorize(maintenance::Categorize),
    /// 查看删除影响，追加 --confirm 确认删除所选收支
    Delete(maintenance::Delete),
    /// 新增一笔收入或支出
    Add(cash::Add),
    /// 按流水 ID 读取当前流水
    Record(cash::Record),
    /// 查看单笔收支、组成流水和关联依据
    Show(cash::Show),
}

#[derive(Subcommand, Debug)]
enum AccountCommand {
    Create {
        #[arg(long)]
        name: String,
        #[arg(long = "type", default_value = "cash")]
        account_type: String,
        /// 支持的币种，可重复传入，省略时使用 CNY
        #[arg(long = "currency", value_name = "CODE", default_value = "CNY", value_parser = currency_code)]
        currencies: Vec<String>,
    },
    /// 为已有账户追加币种，保留已有币种
    AddCurrency {
        #[arg(value_parser = clap::value_parser!(i64).range(1..))]
        id: i64,
        #[arg(long, value_name = "CODE", value_parser = currency_code)]
        currency: String,
    },
    List {
        #[arg(long, default_value_t = 50)]
        limit: usize,
    },
}

#[derive(clap::Args, Debug)]
struct ImportInput {
    #[arg(value_name = "FILE", conflicts_with = "preparation_id")]
    path: Option<PathBuf>,
    /// 复用 prepare 返回的 ID
    #[arg(long, value_parser = parse_preparation_id)]
    preparation_id: Option<String>,
    /// 只有一个来源时指定入账账户
    #[arg(long, conflicts_with = "mappings")]
    account_id: Option<i64>,
    /// 指定来源引用和账户 ID，可重复传入
    #[arg(long = "map", value_name = "s1=12", value_parser = parse_account_mapping)]
    mappings: Vec<(String, i64)>,
}

fn currency_code(input: &str) -> Result<String, String> {
    let code = input.trim().to_ascii_uppercase();
    if code.len() == 3 && code.bytes().all(|b| b.is_ascii_uppercase()) {
        Ok(code)
    } else {
        Err("请填写三位币种代码，例如 CNY".into())
    }
}

fn parse_preparation_id(input: &str) -> Result<String, String> {
    if input.len() == 36 && input.bytes().all(|v| v.is_ascii_hexdigit() || v == b'-') {
        Ok(input.into())
    } else {
        Err("导入 ID 无效".into())
    }
}

fn parse_account_mapping(input: &str) -> Result<(String, i64), String> {
    let (source, id) = input.split_once('=').ok_or("请使用 --map s1=12 指定账户")?;
    let id = id.parse::<i64>().ok().filter(|v| *v > 0).ok_or("账户 ID 无效")?;
    Ok((source.to_owned(), id))
}

#[derive(Subcommand, Debug)]
enum ImportCommand {
    /// 上传账单并列出需要选择的来源账户
    Prepare {
        #[arg(required = true, num_args = 1..=20)]
        files: Vec<PathBuf>,
    },
    /// 生成预览，不入账
    Preview {
        #[command(flatten)]
        input: ImportInput,
        /// 返回已生成的预览，改选账户后重新预览
        #[arg(long, conflicts_with_all = ["path", "preparation_id"], value_parser = parse_preparation_id)]
        batch_id: Option<String>,
    },
    /// 生成预览并直接入账
    Run {
        #[command(flatten)]
        input: ImportInput,
        #[arg(long)]
        idempotency_key: Option<String>,
    },
    /// 查询批次状态
    Status {
        batch_id: String,
    },
    /// 查看所有来源行的处理结果，包括重复和冲突
    Processing {
        batch_id: String,
        #[arg(long, default_value_t = 200)]
        limit: usize,
        #[arg(long, default_value_t = 0)]
        after: usize,
    },
    /// 翻看确认后将保存的流水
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
    let cli = Cli::try_parse().unwrap_or_else(|error| {
        if std::env::args_os().any(|arg| arg == "--json") {
            use clap::error::{ContextKind, ErrorKind};
            let error = if error.kind() == ErrorKind::MissingSubcommand {
                // 全局选项或环境变量可能让 Clap 省略命令组帮助。
                Cli::try_parse_from(std::env::args_os().chain(["--help".into()])).unwrap_err()
            } else {
                error
            };
            if matches!(error.kind(), ErrorKind::DisplayHelp | ErrorKind::DisplayHelpOnMissingArgumentOrSubcommand) {
                println!("{}", serde_json::json!({"help":error.to_string()}));
                std::process::exit(0);
            }
            let arg = error.get(ContextKind::InvalidArg).map(ToString::to_string);
            let prior = error.get(ContextKind::PriorArg).map(ToString::to_string);
            let code = match error.kind() {
                ErrorKind::MissingRequiredArgument => "missing_parameter",
                ErrorKind::InvalidValue if error.get(ContextKind::InvalidValue).is_some_and(|v| v.to_string().is_empty()) => "missing_parameter",
                ErrorKind::UnknownArgument => "unknown_option",
                ErrorKind::ArgumentConflict if arg.is_some() && arg == prior => "duplicate_option",
                ErrorKind::InvalidSubcommand => "unknown_command",
                _ => "invalid_parameter",
            };
            let mut detail = serde_json::json!({"code":code});
            if code != "unknown_option" && (error.kind() != ErrorKind::ArgumentConflict || code == "duplicate_option") {
                if let Some(name) = arg.as_deref().and_then(|s| s.split_whitespace().next()) {
                    if name.starts_with("--") {
                        detail["parameter"] = Value::String(name.to_owned());
                    } else if name == "<CATEGORY_ID>" {
                        detail["parameter"] = Value::String("CATEGORY_ID".into());
                    }
                }
            }
            println!("{}", serde_json::json!({"error":detail}));
            std::process::exit(2);
        }
        error.exit()
    });
    let mut state = load_state();
    let server = cli
        .server
        .clone()
        .or_else(|| state.server.clone())
        .unwrap_or_else(|| "http://127.0.0.1:8080".to_string());
    let base = server.trim_end_matches('/').to_string();
    let authenticating = matches!(&cli.command, Command::Auth(AuthCommand::Register { .. } | AuthCommand::Login { .. }));
    if !authenticating && state.token.is_some() && state.server.as_deref() != Some(base.as_str()) {
        if cli.json {
            print_value(&serde_json::json!({"error":{"code":"authentication_required"}}))?;
        }
        return Err("authentication_required 请先登录指定服务".into());
    }
    let mut headers = reqwest::header::HeaderMap::new();
    if !matches!(&cli.command, Command::Auth(_) | Command::Workspace(_)) {
        if let Some(workspace) = &state.active_workspace_id {
            headers.insert(ft_contracts::workspace::WORKSPACE_HEADER,
                workspace.parse().map_err(|_| "工作区 ID 无效")?);
        } else if state.token.is_some() {
            if cli.json {
                print_value(&serde_json::json!({"error":{"code":"workspace_not_selected"}}))?;
            }
            return Err("workspace_not_selected 请先用 ft workspace use 选择工作区".into());
        }
    }
    let client = reqwest::Client::builder()
        .default_headers(headers)
        .redirect(reqwest::redirect::Policy::none())
        .timeout(std::time::Duration::from_secs(60))
        .build()
        .map_err(|error| error.to_string())?;

    let maintenance = maintenance::Output { client: &client, base: &base, state: &state, machine: cli.json };
    match cli.command {
        Command::Category(args) => maintenance.category(args).await?,
        Command::Cash(CashCommand::List(args)) => maintenance.read_cash(args.filters, Some(args.page)).await?,
        Command::Cash(CashCommand::Summary(filters)) => maintenance.read_cash(filters, None).await?,
        Command::Cash(CashCommand::Categorize(args)) => maintenance.categorize(args).await?,
        Command::Cash(CashCommand::Delete(args)) => maintenance.delete(args).await?,
        Command::Auth(AuthCommand::Register { email, password }) => {
            let credentials = auth::Credentials { email, password };
            let session = identity(&client, &base, auth::REGISTER, Some(&credentials), None).await?;
            state.server = Some(base.clone());
            state.token = Some(session.token.clone());
            state.active_workspace_id = session.active_workspace_id.clone();
            save_state(&state)?;
            print_value(&session)?;
        }
        Command::Auth(AuthCommand::Login { email, password }) => {
            let credentials = auth::Credentials { email, password };
            let session = identity(&client, &base, auth::LOGIN, Some(&credentials), None).await?;
            state.server = Some(base.clone());
            state.token = Some(session.token.clone());
            state.active_workspace_id = session.active_workspace_id.clone();
            save_state(&state)?;
            print_value(&session)?;
        }
        Command::Auth(AuthCommand::Logout) => {
            if let Some(token) = state.token.clone() {
                let _ = identity(&client, &base, auth::LOGOUT, None, Some(&token)).await;
            }
            state.token = None;
            state.active_workspace_id = None;
            save_state(&state)?;
            println!("{{\"ok\":true}}");
        }
        Command::Auth(AuthCommand::Session) => {
            let token = require_token(&state)?;
            let value = identity(&client, &base, auth::SESSION, None, Some(&token)).await?;
            print_value(&value)?;
        }
        Command::Workspace(WorkspaceCommand::List) => {
            let token = require_token(&state)?;
            let value = send(client.get(format!("{base}/api/v1/auth/workspaces")), Some(&token)).await?;
            print_value(&value)?;
        }
        Command::Workspace(WorkspaceCommand::Create { name }) => {
            let token = require_token(&state)?;
            let request = auth::CreateWorkspaceRequest { name };
            let value = identity(&client, &base, auth::CREATE_WORKSPACE, Some(&request), Some(&token)).await?;
            let id = created_workspace_id(&value)?;
            state.active_workspace_id = Some(id.to_owned());
            save_state(&state)?;
            print_value(&serde_json::json!({"active_workspace_id": id}))?;
        }
        Command::Workspace(WorkspaceCommand::Use { workspace_id }) => {
            let token = require_token(&state)?;
            let url = workspace_selection_url(&base, &workspace_id)?;
            let value = identity_at(&client, url, auth::SELECT_WORKSPACE, None, Some(&token)).await?;
            if value.active_workspace_id.as_deref() != Some(&workspace_id)
                || value.workspaces.iter().filter(|w| w.id == workspace_id).count() != 1
            {
                return Err("protocol_error".into());
            }
            state.active_workspace_id = Some(workspace_id);
            save_state(&state)?;
            print_value(&serde_json::json!({"active_workspace_id": state.active_workspace_id}))?;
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
        Command::Cash(CashCommand::Add(args)) => maintenance.add_cash(args).await?,
        Command::Cash(CashCommand::Show(args)) => maintenance.show_cash(args).await?,
        Command::Cash(CashCommand::Record(args)) => maintenance.record(args).await?,
        Command::Account(AccountCommand::Create { name, account_type, currencies }) => {
            if currencies.len() > 100 { return Err("每个账户最多支持 100 个币种".into()); }
            let token = require_token(&state)?;
            let value = send(
                client
                    .post(format!("{base}/api/v1/accounts"))
                    .json(&serde_json::json!({ "name": name, "account_type": account_type, "currencies": currencies })),
                Some(&token),
            )
            .await?;
            print_value(&value)?;
        }
        Command::Account(AccountCommand::AddCurrency { id, currency }) => {
            let token = require_token(&state)?;
            print_value(&currency::append(&client, &base, &token, id, currency).await?)?;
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
        Command::Import(ImportCommand::Prepare { files }) => {
            let token = require_token(&state)?;
            let (id, _) = upload_files(&client, &base, &token, files).await?;
            let preparation = send(client.get(format!("{base}/api/v1/cash-import/batches/{id}/sources")), Some(&token)).await?;
            print_value(&preparation)?;
        }
        Command::Import(ImportCommand::Preview { input, batch_id }) => {
            let token = require_token(&state)?;
            let (_, page) = preview_import(&client, &base, &token, input, batch_id).await?;
            print_value(&page)?;
        }
        Command::Import(ImportCommand::Run { input, idempotency_key }) => {
            let token = require_token(&state)?;
            let (mut uploaded, page) = preview_import(&client, &base, &token, input, None).await?;
            let batch_id = &page.batch_id;
            let url = format!("{base}/api/v1/cash-import/batches/{batch_id}");
            let mapping = send(client.get(format!("{url}/mapping")), Some(&token)).await?;
            let status = send(client.get(&url), Some(&token)).await?;
            let receipt = confirm_import(&client, &base, &token, batch_id, idempotency_key).await?;
            uploaded["batch_id"] = Value::String(batch_id.clone());
            uploaded["row_count"] = status["row_count"].clone();
            print_value(&serde_json::json!({
                "batch_id": batch_id,
                "upload": uploaded,
                "mapping": { "account_id": page.account_id, "mappings": page.mappings, "pending": mapping["pending"] },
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
        Command::Import(ImportCommand::Processing { batch_id, limit, after }) => {
            let token = require_token(&state)?;
            let request = client
                .get(format!("{base}/api/v1/cash-import/batches/{batch_id}/processing"))
                .query(&[("limit", limit.to_string()), ("after", after.to_string())]);
            print_value(&send(request, Some(&token)).await?)?;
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

/// 文件名里写明的密码（工行导出常把密码放进文件名：`…密码013958.pdf`）。
fn password_from_filename(filename: &str) -> Option<String> {
    let index = filename.find("密码")?;
    let rest = &filename[index + "密码".len()..];
    let digits: String = rest.chars().take_while(|ch| ch.is_ascii_digit()).collect();
    if digits.is_empty() {
        None
    } else {
        Some(digits)
    }
}

#[cfg(test)]
mod workspace_tests {
    use super::*;

    #[test]
    fn array_response_cannot_activate_a_workspace() {
        let user = serde_json::json!({"email":"u@example.invalid","id":"u"});
        let list = serde_json::json!([{"id":"a","name":"家庭","role":"admin"}]);
        assert!(decode_identity::<auth::SessionState>(serde_json::json!([user,"a",list])).is_err());
        assert!(decode_identity::<auth::CreatedWorkspace>(serde_json::json!([user,"a",list,"a","家庭","admin"])).is_err());
        assert!(decode_identity::<auth::SessionState>(serde_json::json!({
            "user":user, "active_workspace_id":"a", "workspaces":[["a","家庭","admin"]]
        })).is_err());
    }

    #[test]
    fn selection_encodes_one_path_segment() {
        let url = workspace_selection_url("https://example.invalid/prefix", "a/b ?#").unwrap();
        assert_eq!(url.path(), "/prefix/api/v1/auth/workspaces/a%2Fb%20%3F%23/select");
    }

    #[test]
    fn created_workspace_must_match_the_active_membership() {
        let mut value: auth::CreatedWorkspace = serde_json::from_value(serde_json::json!({
            "user":{"email":"test@example.invalid","id":"u"},"active_workspace_id":"a",
            "workspaces":[{"id":"a","name":"家庭","role":"admin"}],
            "id":"a","name":"家庭","role":"admin"
        })).unwrap();
        assert_eq!(created_workspace_id(&value).unwrap(), "a");
        value.active_workspace_id = Some("b".into());
        assert!(created_workspace_id(&value).is_err());
        value.active_workspace_id = Some("a".into());
        value.workspaces[0].role = auth::Role::Viewer;
        assert!(created_workspace_id(&value).is_err());
    }
}

#[cfg(test)]
mod password_tests {
    use super::*;
    #[test]
    fn password_comes_from_filename() {
        assert_eq!(password_from_filename("工商银行历史明细（申请单号：1）密码013958.pdf").as_deref(), Some("013958"));
        assert_eq!(password_from_filename("202606130112316491068950-20260613_001密码349448.pdf").as_deref(), Some("349448"));
        assert_eq!(password_from_filename("微信支付账单流水文件.xlsx"), None);
    }
}

async fn upload_files(client: &reqwest::Client, base: &str, token: &str, paths: Vec<PathBuf>) -> Result<(String, Value), String> {
    let batch = send(client.post(format!("{base}/api/v1/cash-import/batches")), Some(token)).await?;
    let mut id = batch["batch_id"].as_str().ok_or("服务端未返回 batch_id")?.to_owned();
    let mut uploaded = Value::Null;
    for (index, path) in paths.iter().enumerate() {
        let filename = path.file_name().and_then(|name| name.to_str()).ok_or("无效文件路径")?;
        let bytes = std::fs::read(path).map_err(|_| "读取账单文件失败")?;
        let extension = path.extension().and_then(|v| v.to_str()).unwrap_or_default().to_ascii_lowercase();
        let upload_name = match extension.as_str() {
            "csv" | "pdf" | "xls" | "xlsx" => format!("upload.{extension}"),
            _ => "upload.unknown".to_owned(),
        };
        let mut request = client.post(format!("{base}/api/v1/cash-import/batches/{id}/files"))
            .query(&[("filename", upload_name.as_str()), ("append", if index > 0 {"true"} else {"false"})])
            .header("content-type", "application/octet-stream");
        if extension == "pdf" {
            if let Some(password) = password_from_filename(filename) {
                let mut value = reqwest::header::HeaderValue::from_str(&password).map_err(|_| "账单密码无效")?;
                value.set_sensitive(true);
                request = request.header("x-ft-pdf-password", value);
            }
        }
        uploaded = send(request.body(bytes), Some(token)).await?;
        id = uploaded["batch_id"].as_str().ok_or("文件上传后未返回批次 ID")?.to_owned();
    }
    Ok((id, uploaded))
}

async fn preview_import(
    client: &reqwest::Client, base: &str, token: &str, input: ImportInput, edit: Option<String>,
) -> Result<(Value, ft_contracts::ImportPage), String> {
    let reselect = edit.is_some();
    let (batch_id, uploaded) = match (input.path, input.preparation_id, edit) {
        (Some(path), None, None) => upload_files(client, base, token, vec![path]).await?,
        (None, Some(id), None) => (id, serde_json::json!({})),
        (None, None, Some(id)) => {
            if input.account_id.is_none() && input.mappings.is_empty() {
                return Err("请用 --map 或 --account-id 改选账户".into());
            }
            (id, serde_json::json!({}))
        }
        _ => return Err("请指定文件或 --preparation-id".into()),
    };
    let mut request = client.post(format!("{base}/api/v1/cash-import/batches/{batch_id}/preview"))
        .json(&ft_contracts::ImportPreview { reselect, account_id: input.account_id, mappings: input.mappings });
    let mut expected = None;
    let value = loop {
        let (status, value) = send_with_status(request, Some(token)).await?;
        if status != reqwest::StatusCode::ACCEPTED {
            break value;
        }
        let job: ft_contracts::PreviewJob = serde_json::from_value(value).map_err(|_| "import_preview_invalid")?;
        if uuid::Uuid::try_parse(&job.job_id).is_err()
            || expected.as_ref().is_some_and(|id| id != &job.job_id) {
            return Err("import_preview_invalid".into());
        }
        request = client.post(format!("{base}/api/v1/cash-import/preview-jobs")).json(&job);
        expected = Some(job.job_id);
        tokio::time::sleep(std::time::Duration::from_millis(250)).await;
    };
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

async fn identity<I: Serialize, O: serde::de::DeserializeOwned>(
    client: &reqwest::Client,
    base: &str,
    operation: auth::Operation<I, O>,
    input: Option<&I>,
    token: Option<&str>,
) -> Result<O, String> {
    identity_at(client, format!("{base}{}", operation.path), operation, input, token).await
}

fn created_workspace_id(value: &auth::CreatedWorkspace) -> Result<&str, String> {
    let mut matches = value.workspaces.iter().filter(|w| w.id == value.id);
    let workspace = matches.next().ok_or("protocol_error")?;
    if value.id.trim().is_empty() || matches.next().is_some()
        || value.active_workspace_id.as_deref() != Some(&value.id)
        || workspace.name != value.name
        || !matches!((&workspace.role, &value.role), (auth::Role::Admin, auth::Role::Admin))
    {
        return Err("protocol_error".into());
    }
    Ok(&value.id)
}

fn workspace_selection_url(base: &str, id: &str) -> Result<reqwest::Url, String> {
    let (prefix, suffix) = auth::SELECT_WORKSPACE.path.split_once("{workspace_id}").ok_or("protocol_error")?;
    let mut url = reqwest::Url::parse(&format!("{base}{prefix}")).map_err(|_| "protocol_error")?;
    url.path_segments_mut().map_err(|_| "protocol_error")?
        .pop_if_empty().push(id).extend(suffix.split('/').filter(|part| !part.is_empty()));
    Ok(url)
}

async fn identity_at<I: Serialize, O: serde::de::DeserializeOwned>(
    client: &reqwest::Client,
    url: impl reqwest::IntoUrl,
    operation: auth::Operation<I, O>,
    input: Option<&I>,
    token: Option<&str>,
) -> Result<O, String> {
    let method = reqwest::Method::from_bytes(operation.method.as_bytes()).map_err(|_| "protocol_error")?;
    let mut request = client.request(method, url);
    if let Some(body) = input {
        request = request.json(body);
    }
    decode_identity(send(request, token).await?)
}

fn decode_identity<O: serde::de::DeserializeOwned>(value: Value) -> Result<O, String> {
    if !value.is_object() || value.get("user").is_some_and(|user| !user.is_object())
        || value.get("workspaces").and_then(Value::as_array).is_some_and(|list| list.iter().any(|w| !w.is_object()))
    {
        return Err("protocol_error".into());
    }
    serde_json::from_value(value).map_err(|_| "protocol_error".into())
}

async fn send(request: reqwest::RequestBuilder, token: Option<&str>) -> Result<Value, String> {
    Ok(send_with_status(request, token).await?.1)
}

async fn send_with_status(request: reqwest::RequestBuilder, token: Option<&str>) -> Result<(reqwest::StatusCode, Value), String> {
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
            .filter(|code| maintenance::safe_code(code))
            .unwrap_or("request_failed");
        if code == "import_account_currency_required" {
            let details = &value["error"]["details"];
            let flag = if details.get("batch_id").is_some() { "--batch-id" } else { "--preparation-id" };
            print_value(details)?;
            return Err(format!("请先用 ft account add-currency ID --currency CODE 补齐账户币种，再用 {flag} 重试（{code}）"));
        }
        if code == "import_account_required" {
            print_value(&value["error"]["details"])?;
            return Err(format!("请用 --map 指定缺失的账户，单来源也可用 --account-id（{code}）"));
        }
        if batch.is_some() && code == "plan_changed" {
            return Err(format!("账单内容已发生变化，请重新预览后再导入（{code}，HTTP 409）\nft import prepare FILE...\nft import preview --preparation-id ID --map s1=12 --map s2=34"));
        }
        if batch.is_some() && code == "ledger_version_mismatch" {
            return Err(format!("账本已发生变化，请重新预览后再导入（{code}，HTTP 409）\nft import prepare FILE...\nft import preview --preparation-id ID --map s1=12 --map s2=34"));
        }
        return Err(format!("{code} (HTTP {})", status.as_u16()));
    }
    Ok((status, value))
}

fn print_value(value: &impl serde::Serialize) -> Result<(), String> {
    println!("{}", serde_json::to_string_pretty(value).map_err(|error| error.to_string())?);
    Ok(())
}
