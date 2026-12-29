//! ft-cli：在线优先客户端。只做传输与呈现——不解析账单、不计算计划或写集。

mod accounts;
mod cash;
mod currency;
mod edits;
mod import;
mod import_confirmation;
mod maintenance;
mod session;
mod workspace;
use workspace::{InviteCommand, MemberCommand};

use std::path::PathBuf;

use clap::{Parser, Subcommand};
use ft_contracts::auth;
use serde::{Deserialize, Serialize};
use serde_json::Value;

#[derive(Parser, Debug)]
#[command(name = "ft", version, about = "财务账本客户端（在线优先）")]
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
    Cash(Box<CashCommand>),
    /// 管理收支分类
    Category(maintenance::Category),
    #[command(subcommand)]
    Import(ImportCommand),
    #[command(subcommand)]
    Account(AccountCommand),
    #[command(subcommand)]
    Investment(InvestmentCommand),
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
enum AssistantCommand {
    /// 助手上下文策略
    Policy,
}

#[derive(Subcommand, Debug)]
enum AuthCommand {
    Register(session::Login),
    Login(session::Login),
    Status,
    Logout,
    Session,
}

#[derive(Subcommand, Debug)]
enum WorkspaceCommand {
    List,
    Create {
        #[arg(long)]
        name: String,
    },
    Use {
        workspace_id: String,
    },
    Current,
    Rename {
        #[arg(long)]
        name: String,
        #[arg(long)]
        workspace: Option<String>,
    },
    Delete {
        #[arg(long)]
        confirm_name: String,
        #[arg(long)]
        workspace: Option<String>,
    },
    #[command(subcommand)]
    Member(MemberCommand),
    #[command(subcommand)]
    Invite(InviteCommand),
}

#[derive(Subcommand, Debug)]
enum LedgerCommand {
    Version,
    Pages {
        #[arg(long)]
        section: String,
        #[arg(long)]
        limit: Option<usize>,
        #[arg(long)]
        cursor: Option<String>,
        #[arg(long)]
        ledger_seq: Option<i64>,
    },
}

#[derive(Subcommand, Debug)]
enum CashCommand {
    /// 按筛选条件和时区查看收支
    List(cash::List),
    /// 按月和币种汇总全部符合条件的收支
    Summary(cash::Filters),
    /// 从 JSON 文件预览收支修改或关联操作
    Edit(edits::Edit),
    /// 查看尚未提交的修改
    Plan(edits::Plan),
    /// 根据流水 ID 查找可关联的流水
    Candidates(edits::Candidates),
    /// 提交已查看的指定版本
    Commit(edits::Commit),
    /// 给选中的收支设置或清除分类
    Categorize(maintenance::Categorize),
    /// 查看删除影响，追加 --confirm 确认删除所选收支
    Delete(maintenance::Delete),
    /// 新增一笔收入或支出
    Add(cash::Add),
    /// 在两个账户间转账，跨币种时提供到账金额
    Transfer(cash::Transfer),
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
    /// 列出所有现金、借入和借出账户
    List {
        #[arg(long)]
        workspace: Option<String>,
    },
    /// 查看账户和分币种余额
    Show {
        #[arg(value_parser = clap::value_parser!(i64).range(1..))]
        account_id: i64,
        #[arg(long)]
        workspace: Option<String>,
    },
}

#[derive(clap::Args, Debug)]
struct ImportInput {
    #[arg(value_name = "FILE", conflicts_with = "preparation_id")]
    path: Option<PathBuf>,
    /// 复用 prepare 返回的 ID
    #[arg(long, value_parser = parse_import_id)]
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

fn parse_import_id(input: &str) -> Result<String, String> {
    if input.len() == 36 && uuid::Uuid::parse_str(input).is_ok() {
        Ok(input.into())
    } else {
        Err("导入 ID 无效".into())
    }
}

fn parse_account_mapping(input: &str) -> Result<(String, i64), String> {
    let (source, id) = input.split_once('=').ok_or("请使用 --map s1=12 指定账户")?;
    let id = id
        .parse::<i64>()
        .ok()
        .filter(|v| *v > 0)
        .ok_or("账户 ID 无效")?;
    Ok((source.to_owned(), id))
}

fn parse_relation_choice(value: &str) -> Result<ft_contracts::ImportRelationChoice, String> {
    let (id, action) = value
        .split_once('=')
        .filter(|(id, _)| !id.trim().is_empty())
        .ok_or("请使用 建议ID=accept、建议ID=defer 或 建议ID=ignore")?;
    let action = action
        .parse()
        .map_err(|_| "请选择 accept、defer 或 ignore")?;
    Ok(ft_contracts::ImportRelationChoice {
        suggestion_id: id.into(),
        action,
    })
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
        #[arg(long, conflicts_with_all = ["path", "preparation_id"], value_parser = parse_import_id)]
        batch_id: Option<String>,
        /// 接受、延后或忽略当前预览中的关联建议，可重复指定
        #[arg(long = "decide", requires = "batch_id", conflicts_with_all = ["account_id", "mappings"],
              value_name = "ID=accept|defer|ignore", value_parser = parse_relation_choice)]
        relation_choices: Vec<ft_contracts::ImportRelationChoice>,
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
        #[arg(value_parser = parse_import_id)]
        batch_id: String,
    },
    /// 查看所有来源行的处理结果，包括重复和冲突
    Processing {
        #[arg(value_parser = parse_import_id)]
        batch_id: String,
        #[arg(long, default_value_t = 200)]
        limit: usize,
        #[arg(long, default_value_t = 0)]
        after: usize,
    },
    /// 翻看确认后将保存的流水
    Review {
        #[arg(value_parser = parse_import_id)]
        batch_id: String,
        #[arg(long, default_value_t = 200)]
        limit: usize,
        #[arg(long, default_value_t = 0)]
        after: usize,
    },
    /// 按预览 ID 确认导入
    Confirm {
        #[arg(value_parser = parse_import_id)]
        batch_id: String,
        #[arg(long)]
        idempotency_key: Option<String>,
    },
}

#[derive(Debug, Default, Clone, PartialEq, Serialize, Deserialize)]
#[serde(deny_unknown_fields)]
struct State {
    // 三个键都要写入。退出后令牌和工作区为 null。
    #[serde(deserialize_with = "Option::deserialize")]
    server: Option<String>,
    #[serde(deserialize_with = "Option::deserialize")]
    token: Option<String>,
    #[serde(deserialize_with = "Option::deserialize")]
    active_workspace_id: Option<String>,
}

fn state_path() -> PathBuf {
    if let Ok(path) = std::env::var("FT_CLI_STATE") {
        return PathBuf::from(path);
    }
    let home = std::env::var("HOME").unwrap_or_else(|_| ".".to_string());
    PathBuf::from(home).join(".config/ft/cli.json")
}

fn load_state() -> Result<State, String> {
    let invalid = "state_read_failed 无法读取本机会话，请检查状态文件";
    let text = match std::fs::read_to_string(state_path()) {
        Ok(text) => text,
        Err(err) if err.kind() == std::io::ErrorKind::NotFound => return Ok(State::default()),
        Err(_) => return Err(invalid.into()),
    };
    if !text.trim_start().starts_with('{') {
        return Err(invalid.into());
    }
    let state: State = serde_json::from_str(&text).map_err(|_| invalid)?;
    if !state.server.as_deref().is_some_and(session::valid_server)
        || state
            .token
            .as_ref()
            .is_some_and(|token| token.trim().is_empty())
        || (state.token.is_none() && state.active_workspace_id.is_some())
    {
        return Err(invalid.into());
    }
    if let Some(id) = &state.active_workspace_id {
        workspace_header(id)?;
    }
    Ok(state)
}

fn new_idempotency_key() -> String {
    uuid::Uuid::new_v4().to_string()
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
            if matches!(
                error.kind(),
                ErrorKind::DisplayVersion
                    | ErrorKind::DisplayHelp
                    | ErrorKind::DisplayHelpOnMissingArgumentOrSubcommand
            ) {
                println!("{}", serde_json::json!({"help":error.to_string()}));
                std::process::exit(0);
            }
            let arg = error.get(ContextKind::InvalidArg).map(ToString::to_string);
            let prior = error.get(ContextKind::PriorArg).map(ToString::to_string);
            let code = match error.kind() {
                ErrorKind::MissingRequiredArgument => "missing_parameter",
                ErrorKind::InvalidValue
                    if error
                        .get(ContextKind::InvalidValue)
                        .is_some_and(|v| v.to_string().is_empty()) =>
                {
                    "missing_parameter"
                }
                ErrorKind::UnknownArgument => "unknown_option",
                ErrorKind::ArgumentConflict if arg.is_some() && arg == prior => "duplicate_option",
                ErrorKind::InvalidSubcommand => "unknown_command",
                _ => "invalid_parameter",
            };
            let mut detail = serde_json::json!({"code":code});
            if code != "unknown_option"
                && (error.kind() != ErrorKind::ArgumentConflict || code == "duplicate_option")
            {
                if let Some(name) = arg.as_deref().and_then(|s| s.split_whitespace().next()) {
                    if name.starts_with("--") {
                        detail["parameter"] = Value::String(name.to_owned());
                    } else if let Some((key, _)) =
                        name.strip_prefix('<').and_then(|s| s.split_once('>'))
                    {
                        if key.bytes().all(|b| b.is_ascii_uppercase() || b == b'_') {
                            detail["parameter"] = Value::String(key.into());
                        }
                    }
                }
            }
            println!("{}", serde_json::json!({"error":detail}));
            std::process::exit(2);
        }
        error.exit()
    });
    let mut state = match load_state() {
        Ok(state) => state,
        Err(reason) => return print_result(Err(reason), cli.json),
    };
    let server = cli
        .server
        .clone()
        .or_else(|| state.server.clone())
        .unwrap_or_else(|| "http://127.0.0.1:8080".to_string());
    let base = server.trim_end_matches('/').to_string();
    let client = match client_for(&cli.command, &state, &base) {
        Ok(client) => client,
        Err(reason) => return print_result(Err(reason), cli.json),
    };

    let maintenance = maintenance::Output {
        client: &client,
        base: &base,
        state: &state,
        machine: cli.json,
    };
    match cli.command {
        Command::Cash(action) => match *action {
            CashCommand::List(args) => maintenance.read_cash(args.filters, Some(args.page)).await?,
            CashCommand::Summary(filters) => maintenance.read_cash(filters, None).await?,
            CashCommand::Edit(args) => maintenance.edit(args).await?,
            CashCommand::Plan(args) => maintenance.plan(args).await?,
            CashCommand::Candidates(args) => maintenance.candidates(args).await?,
            CashCommand::Commit(args) => maintenance.commit(args).await?,
            CashCommand::Categorize(args) => maintenance.categorize(args).await?,
            CashCommand::Delete(args) => maintenance.delete(args).await?,
            CashCommand::Transfer(args) => maintenance.transfer(args).await?,
            CashCommand::Add(args) => maintenance.add_cash(args).await?,
            CashCommand::Show(args) => maintenance.show_cash(args).await?,
            CashCommand::Record(args) => maintenance.record(args).await?,
        },
        Command::Category(args) => maintenance.category(args).await?,
        Command::Auth(action) => print_result(
            session::authenticate(&client, &base, &mut state, action).await,
            cli.json,
        )?,
        Command::Workspace(action) => print_result(
            workspace::execute(&client, &base, &mut state, action).await,
            cli.json,
        )?,
        Command::Ledger(action) => {
            print_result(read_ledger(&client, &base, &state, action).await, cli.json)?;
        }
        Command::Account(AccountCommand::Create {
            name,
            account_type,
            currencies,
        }) => {
            maintenance
                .create_account(name, account_type, currencies)
                .await?;
        }
        Command::Account(AccountCommand::AddCurrency { id, currency }) => {
            maintenance.append_currency(id, currency).await?;
        }
        Command::Account(AccountCommand::List { workspace }) => {
            maintenance.account_list(workspace).await?
        }
        Command::Account(AccountCommand::Show {
            workspace,
            account_id,
        }) => maintenance.account_details(workspace, account_id).await?,
        Command::Import(action) => {
            import::execute(&client, &base, &state, action, cli.json).await?
        }
        Command::Investment(InvestmentCommand::Import {
            path,
            idempotency_key,
        }) => {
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
            let value = send(
                client.get(format!("{base}/api/v1/investment-portfolio")),
                Some(&token),
            )
            .await?;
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
            let value = send(
                client.get(format!("{base}/api/v1/investment-events")),
                Some(&token),
            )
            .await?;
            print_value(&value)?;
        }
        Command::Assistant(AssistantCommand::Policy) => {
            print_result(assistant_policy(&client, &base, &state).await, cli.json)?;
        }
    }
    Ok(())
}

fn workspace_header(id: &str) -> Result<reqwest::header::HeaderValue, String> {
    let invalid = "workspace_id_invalid 工作区 ID 无效";
    if id.is_empty() || id.trim() != id {
        return Err(invalid.into());
    }
    id.parse().map_err(|_| invalid.into())
}

fn client_for(command: &Command, state: &State, base: &str) -> Result<reqwest::Client, String> {
    if !session::valid_server(base) {
        return Err("invalid_parameter --server".into());
    }
    let anonymous = matches!(
        command,
        Command::Auth(AuthCommand::Register(_) | AuthCommand::Login(_))
            | Command::Workspace(WorkspaceCommand::Invite(InviteCommand::Preview { .. }))
    );
    if !anonymous && state.token.is_some() && state.server.as_deref() != Some(base) {
        return Err("authentication_required 请先登录指定服务".into());
    }
    let mut headers = reqwest::header::HeaderMap::new();
    if !matches!(command, Command::Auth(_) | Command::Workspace(_)) && state.token.is_some() {
        let id = state
            .active_workspace_id
            .as_deref()
            .ok_or("workspace_not_selected 请先用 ft workspace use 选择工作区")?;
        headers.insert(
            ft_contracts::workspace::WORKSPACE_HEADER,
            workspace_header(id)?,
        );
    }
    reqwest::Client::builder()
        .default_headers(headers)
        .redirect(reqwest::redirect::Policy::none())
        .timeout(std::time::Duration::from_secs(60))
        .build()
        .map_err(|_| "client_init_failed".into())
}

async fn assistant_policy(
    client: &reqwest::Client,
    base: &str,
    state: &State,
) -> Result<Value, String> {
    let token = require_token(state)?;
    send(
        client.get(format!("{base}/api/v1/ledger-assistant/inference")),
        Some(&token),
    )
    .await
}

async fn read_ledger(
    client: &reqwest::Client,
    base: &str,
    state: &State,
    action: LedgerCommand,
) -> Result<Value, String> {
    let token = require_token(state)?;
    let request = match action {
        LedgerCommand::Version => client.get(format!("{base}/api/v1/ledger/version")),
        LedgerCommand::Pages {
            section,
            limit,
            cursor,
            ledger_seq,
        } => client.get(format!("{base}/api/v1/ledger/pages")).query(
            &ft_contracts::ledger::PageQuery {
                section,
                limit,
                cursor,
                ledger_seq,
            },
        ),
    };
    send(request, Some(&token)).await
}

fn require_token(state: &State) -> Result<String, String> {
    state
        .token
        .clone()
        .ok_or_else(|| "authentication_required 请先执行 ft auth login".to_string())
}

async fn identity<I: Serialize, O: serde::de::DeserializeOwned>(
    client: &reqwest::Client,
    base: &str,
    operation: auth::Operation<I, O>,
    input: Option<&I>,
    token: Option<&str>,
) -> Result<O, String> {
    identity_at(
        client,
        format!("{base}{}", operation.path),
        operation,
        input,
        token,
    )
    .await
}

fn created_workspace_id(value: &auth::CreatedWorkspace) -> Result<&str, String> {
    let mut matches = value.workspaces.iter().filter(|w| w.id == value.id);
    let workspace = matches.next().ok_or("protocol_error")?;
    if value.id.trim().is_empty()
        || matches.next().is_some()
        || value.active_workspace_id.as_deref() != Some(&value.id)
        || workspace.name != value.name
        || !matches!(
            (&workspace.role, &value.role),
            (auth::Role::Admin, auth::Role::Admin)
        )
    {
        return Err("protocol_error".into());
    }
    Ok(&value.id)
}

fn workspace_selection_url(base: &str, id: &str) -> Result<reqwest::Url, String> {
    workspace::segment(base, auth::SELECT_WORKSPACE.path, "{workspace_id}", id)
}

async fn identity_at<I: Serialize, O: serde::de::DeserializeOwned>(
    client: &reqwest::Client,
    url: impl reqwest::IntoUrl,
    operation: auth::Operation<I, O>,
    input: Option<&I>,
    token: Option<&str>,
) -> Result<O, String> {
    let request = identity_request(client, url, operation, input)?;
    decode_identity(send(request, token).await?)
}

fn identity_request<I: Serialize, O>(
    client: &reqwest::Client,
    url: impl reqwest::IntoUrl,
    operation: auth::Operation<I, O>,
    input: Option<&I>,
) -> Result<reqwest::RequestBuilder, String> {
    let method =
        reqwest::Method::from_bytes(operation.method.as_bytes()).map_err(|_| "protocol_error")?;
    let mut request = client.request(method, url);
    if let Some(body) = input {
        request = request.json(body);
    }
    Ok(request)
}

fn decode_identity<O: serde::de::DeserializeOwned>(value: Value) -> Result<O, String> {
    if !value.is_object()
        || value.get("error").is_some()
        || value.get("commit_state").is_some()
        || value.get("ok").is_some_and(|ok| ok != true)
        || ["user", "workspace"]
            .iter()
            .any(|k| value.get(*k).is_some_and(|v| !v.is_object()))
        || ["workspaces", "members"].iter().any(|k| {
            value.get(*k).is_some_and(|v| {
                v.as_array()
                    .is_none_or(|list| list.iter().any(|w| !w.is_object()))
            })
        })
    {
        return Err("protocol_error".into());
    }
    serde_json::from_value(value).map_err(|_| "protocol_error".into())
}

async fn send(request: reqwest::RequestBuilder, token: Option<&str>) -> Result<Value, String> {
    let (status, value) = send_with_status(request, token).await.map_err(|code| {
        if code == "network_unavailable" {
            "network_unavailable 网络异常"
        } else {
            code
        }
    })?;
    if !status.is_success() {
        return Err(format!("{} (HTTP {})", error_code(&value), status.as_u16()));
    }
    Ok(value)
}

fn error_code(value: &Value) -> &str {
    value["error"]["code"]
        .as_str()
        .filter(|code| maintenance::safe_code(code))
        .unwrap_or("request_failed")
}

async fn send_with_status(
    request: reqwest::RequestBuilder,
    token: Option<&str>,
) -> Result<(reqwest::StatusCode, Value), &'static str> {
    exchange(request, token).await.map_err(|err| {
        if err.is_decode() {
            "protocol_error"
        } else {
            "network_unavailable"
        }
    })
}

async fn exchange(
    request: reqwest::RequestBuilder,
    token: Option<&str>,
) -> Result<(reqwest::StatusCode, Value), reqwest::Error> {
    let request = match token {
        Some(token) => request.bearer_auth(token),
        None => request,
    };
    let response = request.send().await?;
    let status = response.status();
    let value = match response.json::<Value>().await {
        Ok(value) => value,
        Err(err) if status.is_success() => return Err(err),
        Err(_) => Value::Null,
    };
    Ok((status, value))
}

fn print_result(result: Result<Value, String>, machine: bool) -> Result<(), String> {
    match result {
        Ok(value) => print_value(&value),
        Err(message) => {
            if machine {
                let mut parts = message.split_whitespace();
                let code = parts
                    .next()
                    .filter(|c| maintenance::safe_code(c))
                    .unwrap_or("request_failed");
                let mut error = serde_json::json!({"code":code});
                if code == "result_unknown" {
                    error["commit_state"] = serde_json::json!("unknown");
                }
                if let Some(flag) = parts.next().filter(|s| s.starts_with("--")) {
                    error["parameter"] = serde_json::json!(flag)
                }
                print_value(&serde_json::json!({"error":error}))?;
            }
            Err(message)
        }
    }
}

fn print_value(value: &impl serde::Serialize) -> Result<(), String> {
    println!(
        "{}",
        serde_json::to_string_pretty(value).map_err(|error| error.to_string())?
    );
    Ok(())
}

#[cfg(test)]
mod workspace_tests {
    use super::*;

    #[test]
    fn identity_rejects_positional_members_and_workspaces() {
        for value in [
            serde_json::json!({"workspace":["a","家庭"]}),
            serde_json::json!({"members":[["uid","mail","viewer",true,"date"]]}),
        ] {
            assert!(decode_identity::<Value>(value).is_err());
        }
    }

    #[test]
    fn array_response_cannot_activate_a_workspace() {
        let user = serde_json::json!({"email":"u@example.invalid","id":"u"});
        let list = serde_json::json!([{"id":"a","name":"家庭","role":"admin"}]);
        assert!(
            decode_identity::<auth::SessionState>(serde_json::json!([user, "a", list])).is_err()
        );
        assert!(
            decode_identity::<auth::CreatedWorkspace>(serde_json::json!([
                user, "a", list, "a", "家庭", "admin"
            ]))
            .is_err()
        );
        assert!(decode_identity::<auth::SessionState>(serde_json::json!({
            "user":user, "active_workspace_id":"a", "workspaces":[["a","家庭","admin"]]
        }))
        .is_err());
    }

    #[test]
    fn selection_encodes_one_path_segment() {
        for id in ["", ".", ".."] {
            assert!(workspace_selection_url("https://example.invalid", id).is_err());
        }
        let url = workspace_selection_url("https://example.invalid/prefix", "a/b ?#").unwrap();
        assert_eq!(
            url.path(),
            "/prefix/api/v1/auth/workspaces/a%2Fb%20%3F%23/select"
        );
    }

    #[test]
    fn created_workspace_must_match_the_active_membership() {
        let mut value: auth::CreatedWorkspace = serde_json::from_value(serde_json::json!({
            "user":{"email":"test@example.invalid","id":"u"},"active_workspace_id":"a",
            "workspaces":[{"id":"a","name":"家庭","role":"admin"}],
            "id":"a","name":"家庭","role":"admin"
        }))
        .unwrap();
        assert_eq!(created_workspace_id(&value).unwrap(), "a");
        value.active_workspace_id = Some("b".into());
        assert!(created_workspace_id(&value).is_err());
        value.active_workspace_id = Some("a".into());
        value.workspaces[0].role = auth::Role::Viewer;
        assert!(created_workspace_id(&value).is_err());
    }
}
