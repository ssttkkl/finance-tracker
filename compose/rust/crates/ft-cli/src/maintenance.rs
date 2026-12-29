//! 收支维护命令沿用公开 JSON 字段。版本用十进制字符串，笔数保留数字。
use super::{cash::terminal, print_value, State};
use clap::{Args, Subcommand};
use reqwest::{Client, RequestBuilder};
use serde::{Deserialize, Serialize, Serializer};
use serde_json::{json, Value};

fn valid_id(value: &str) -> bool {
    !value.is_empty()
        && value.len() <= 64
        && value
            .bytes()
            .all(|b| b.is_ascii_alphanumeric() || matches!(b, b'-' | b'_' | b':'))
}

fn path_id(value: &str) -> Result<String, String> {
    if !valid_id(value) {
        return Err("分类 ID 无效".into());
    }
    Ok(value.into())
}

#[derive(Args, Debug)]
pub struct Category {
    /// 校验当前工作区
    #[arg(long, global = true)]
    workspace: Option<String>,
    #[command(subcommand)]
    action: CategoryCommand,
}

#[derive(Subcommand, Debug)]
enum CategoryCommand {
    /// 查看分类目录、完整路径和目录版本
    List,
    /// 新建一级分类或子分类
    Create {
        #[arg(long)]
        name: String,
        #[arg(long,value_parser=clap::value_parser!(i64).range(0..))]
        revision: i64,
        #[arg(long)]
        parent: Option<String>,
        #[arg(long)]
        description: Option<String>,
    },
    /// 修改名称、说明或上级。--root 移到一级
    Edit {
        #[arg(value_name="CATEGORY_ID",value_parser=path_id)]
        id: String,
        #[arg(long,value_parser=clap::value_parser!(i64).range(0..))]
        revision: i64,
        #[arg(long)]
        name: Option<String>,
        #[arg(long, conflicts_with = "root")]
        parent: Option<String>,
        #[arg(long)]
        root: bool,
        #[arg(long, conflicts_with = "clear_description")]
        description: Option<String>,
        #[arg(long)]
        clear_description: bool,
    },
    /// 在同级内调整顺序。before_target 需同时给出 --target
    Reorder {
        #[arg(value_name="CATEGORY_ID",value_parser=path_id)]
        id: String,
        #[arg(long,value_parser=clap::value_parser!(i64).range(0..))]
        revision: i64,
        #[arg(long,value_parser=["before","after","before_target","last"])]
        direction: String,
        #[arg(long, required_if_eq("direction", "before_target"))]
        target: Option<String>,
    },
    /// 查看删除影响和确认所需的版本、笔数
    Impact {
        #[arg(value_name="CATEGORY_ID",value_parser=path_id)]
        id: String,
    },
    /// 根据 impact 返回的目录版本、分类版本和直接使用笔数确认删除
    Delete {
        #[arg(value_name="CATEGORY_ID",value_parser=path_id)]
        id: String,
        #[arg(long,value_parser=clap::value_parser!(i64).range(0..))]
        revision: i64,
        #[arg(long,value_parser=clap::value_parser!(i64).range(1..))]
        category_revision: i64,
        #[arg(long,value_parser=clap::value_parser!(i32).range(0..))]
        usage: Option<i32>,
        #[arg(long, required = true)]
        confirm: bool,
    },
}

#[derive(Args, Debug)]
struct Selection {
    /// 一个或多个 cash-entry: 开头的收支 ID
    #[arg(num_args=0..,value_name="ID")]
    ids: Vec<String>,
    #[arg(long,value_parser=clap::value_parser!(i64).range(0..))]
    ledger_seq: i64,
    /// 校验当前工作区
    #[arg(long)]
    workspace: Option<String>,
}

#[derive(Args, Debug)]
pub struct Categorize {
    #[command(flatten)]
    selection: Selection,
    /// 设为指定分类，与 --clear 二选一
    #[arg(long)]
    category: Option<String>,
    /// 清除选中收支的分类
    #[arg(long)]
    clear: bool,
}

#[derive(Args, Debug)]
pub struct Delete {
    #[command(flatten)]
    selection: Selection,
    /// 确认删除。不提供时只显示影响。
    #[arg(long)]
    confirm: bool,
}

#[derive(Deserialize, Serialize)]
struct DeletionImpact {
    projection_count: i32,
    transaction_count: i32,
    relation_group_count: i32,
}

#[derive(Deserialize, Serialize)]
struct DeletionResult {
    #[serde(flatten)]
    impact: DeletionImpact,
    deleted: bool,
    #[serde(serialize_with = "exact")]
    projection_version: i64,
}

fn exact<S: Serializer>(v: &i64, s: S) -> Result<S::Ok, S::Error> {
    s.collect_str(v)
}

#[derive(Deserialize, Serialize)]
struct Directory {
    #[serde(skip_serializing)]
    count: usize,
    #[serde(serialize_with = "exact")]
    revision: i64,
    items: Vec<Item>,
}
#[derive(Deserialize, Serialize)]
struct Item {
    id: String,
    #[serde(deserialize_with = "Option::deserialize")]
    parent_id: Option<String>,
    name: String,
    #[serde(deserialize_with = "Option::deserialize")]
    description: Option<String>,
    path: Vec<String>,
    depth: i32,
    sort_order: i32,
    #[serde(serialize_with = "exact")]
    revision: i64,
}
#[derive(Deserialize, Serialize)]
struct Impact {
    category_id: String,
    #[serde(serialize_with = "exact")]
    revision: i64,
    #[serde(serialize_with = "exact")]
    category_revision: i64,
    child_count: i32,
    direct_usage_count: i32,
}
#[derive(Deserialize, Serialize)]
struct Deleted {
    #[serde(skip_serializing)]
    deleted: String,
    category_id: String,
    cleared_transaction_count: i32,
    #[serde(serialize_with = "exact")]
    revision: i64,
}
#[derive(Deserialize, Serialize)]
struct Classified {
    #[serde(serialize_with = "exact")]
    projection_version: i64,
    projection_count: i32,
    updated_transaction_count: i32,
    #[serde(deserialize_with = "Option::deserialize")]
    category_id: Option<String>,
}

impl DeletionImpact {
    fn matches(&self, selected: usize) -> bool {
        usize::try_from(self.projection_count) == Ok(selected)
            && self.transaction_count >= self.projection_count
            && (0..=self.projection_count).contains(&self.relation_group_count)
    }
}

impl Item {
    fn valid(&self) -> bool {
        valid_id(&self.id)
            && !self.name.trim().is_empty()
            && self.path.last() == Some(&self.name)
            && usize::try_from(self.depth) == Ok(self.path.len())
            && self.parent_id.is_some() == (self.depth > 1)
    }

    fn matches(&self, command: &CategoryCommand) -> bool {
        if !self.valid() {
            return false;
        }
        let advanced = |revision: &i64| revision.checked_add(1) == Some(self.revision);
        let description =
            |text: &str| self.description.as_deref() == Some(text.trim()).filter(|s| !s.is_empty());
        match command {
            CategoryCommand::Create {
                name,
                revision,
                parent,
                description: input,
            } => {
                advanced(revision)
                    && self.name == name.trim()
                    && self.parent_id == *parent
                    && description(input.as_deref().unwrap_or_default())
            }
            CategoryCommand::Edit {
                id,
                revision,
                name,
                parent,
                root,
                description: input,
                clear_description,
            } => {
                advanced(revision)
                    && self.id == *id
                    && name.as_ref().is_none_or(|n| self.name == n.trim())
                    && (!*root && parent.is_none() || self.parent_id == *parent)
                    && (!*clear_description || self.description.is_none())
                    && input.as_deref().is_none_or(description)
            }
            CategoryCommand::Reorder { id, revision, .. } => advanced(revision) && self.id == *id,
            _ => false,
        }
    }
}

impl Directory {
    fn valid(&self) -> bool {
        let paths: std::collections::HashMap<_, _> = self
            .items
            .iter()
            .map(|item| (&item.id, item.path.as_slice()))
            .collect();
        self.revision >= 0
            && self.count == self.items.len()
            && self.count == paths.len()
            && self.items.iter().all(|item| {
                item.valid()
                    && item.revision == self.revision
                    && item.parent_id.as_ref().is_none_or(|parent| {
                        paths.get(parent).copied() == item.path.split_last().map(|(_, path)| path)
                    })
            })
    }
}

pub(crate) async fn response_object(response: reqwest::Response) -> Option<Value> {
    let bytes = response.bytes().await.ok()?;
    ft_contracts::cash_ledger::command_object(&bytes)
}

pub(crate) fn rejection_code(status: reqwest::StatusCode, value: &Value) -> Option<&str> {
    if !status.is_client_error() || status == reqwest::StatusCode::REQUEST_TIMEOUT {
        return None;
    }
    let error = &value["error"];
    for field in [value, error, &error["details"]] {
        if ["ok", "committed"]
            .iter()
            .any(|key| field.get(*key).is_some_and(|v| v != false))
            || field
                .get("commit_state")
                .is_some_and(|s| s != "not_committed")
        {
            return None;
        }
    }
    error["code"]
        .as_str()
        .filter(|code| safe_code(code) && *code != "result_unknown")
}

pub(crate) fn safe_code(code: &str) -> bool {
    code.len() <= 80
        && code.as_bytes().first().is_some_and(u8::is_ascii_lowercase)
        && code
            .bytes()
            .all(|b| b.is_ascii_lowercase() || b.is_ascii_digit() || matches!(b, b'_' | b'.'))
}

pub struct Output<'a> {
    pub client: &'a Client,
    pub base: &'a str,
    pub state: &'a State,
    pub machine: bool,
}

impl Output<'_> {
    pub(crate) fn fail<T>(&self, error: Value) -> Result<T, String> {
        if self.machine {
            print_value(&json!({"error":error}))?
        }
        if !self.machine {
            match error["code"].as_str() {
                Some("network_unavailable") => return Err("网络异常".into()),
                Some("result_unknown") => {
                    return Err("写入结果未知，请先查看最新数据再决定是否重试".into())
                }
                _ => {}
            }
        }
        Err(error["code"]
            .as_str()
            .unwrap_or("request_failed")
            .to_string())
    }

    fn uncertain<T>(&self, status: Option<u16>) -> Result<T, String> {
        let mut error = json!({"code":"result_unknown","commit_state":"unknown"});
        if let Some(status) = status {
            error["status"] = json!(status);
        }
        self.fail(error)
    }

    async fn submit<T: serde::de::DeserializeOwned + Serialize>(
        &self,
        scope: Option<String>,
        request: RequestBuilder,
        mutates: bool,
        valid: impl FnOnce(&T) -> bool,
        text: impl FnOnce(&T) -> String,
    ) -> Result<(), String> {
        let response = self.response(scope, request, mutates).await?;
        let value = response_object(response)
            .await
            .filter(|obj| {
                obj.get("error").is_none()
                    && obj.get("commit_state").is_none()
                    && ["ok", "committed"]
                        .iter()
                        .all(|key| obj.get(*key).is_none_or(|v| v == true))
                    && obj.get("items").is_none_or(|items| {
                        items
                            .as_array()
                            .is_some_and(|items| items.iter().all(Value::is_object))
                    })
            })
            .and_then(|obj| serde_json::from_value(obj).ok())
            .filter(valid);
        let Some(value) = value else {
            if mutates {
                return self.uncertain(None);
            }
            return self.fail(json!({"code":"protocol_error"}));
        };
        if self.machine {
            print_value(&value)
        } else {
            println!("{}", text(&value));
            Ok(())
        }
    }

    pub(crate) async fn request<T: serde::de::DeserializeOwned>(
        &self,
        scope: Option<String>,
        request: RequestBuilder,
    ) -> Result<T, String> {
        let response = self.response(scope, request, false).await?;
        match response.json().await {
            Ok(value) => Ok(value),
            Err(_) => self.fail(json!({"code":"protocol_error"})),
        }
    }

    async fn response(
        &self,
        scope: Option<String>,
        request: RequestBuilder,
        mutates: bool,
    ) -> Result<reqwest::Response, String> {
        let Some(token) = self.state.token.as_deref() else {
            return self.fail(json!({"code":"authentication_required"}));
        };
        if scope.is_some() && scope != self.state.active_workspace_id {
            return self.fail(json!({"code":"workspace_conflict","status":409}));
        }
        let request = request
            .bearer_auth(token)
            .build()
            .map_err(|_| "invalid_parameter")?;
        let Ok(response) = self.client.execute(request).await else {
            if mutates {
                return self.uncertain(None);
            }
            return self.fail(json!({"code":"network_unavailable"}));
        };
        let status = response.status();
        if status != reqwest::StatusCode::OK {
            if !mutates && status.is_success() {
                return self.fail(json!({"code":"protocol_error"}));
            }
            let body = response_object(response).await.unwrap_or_default();
            if mutates && rejection_code(status, &body).is_none() {
                return self.uncertain(Some(status.as_u16()));
            }
            let fallback = match status.as_u16() {
                401 => "authentication_required",
                403 => "workspace_forbidden",
                _ => "request_failed",
            };
            let code = body["error"]["code"]
                .as_str()
                .filter(|code| safe_code(code))
                .unwrap_or(fallback);
            let mut error = json!({"code":code,"status":status.as_u16()});
            if let Some(commit @ ("not_committed" | "unknown")) = body["commit_state"].as_str() {
                error["commit_state"] = json!(commit)
            }
            return self.fail(error);
        }
        Ok(response)
    }

    fn validate(&self, args: &Selection) -> Result<(), String> {
        let mut selected = std::collections::HashSet::new();
        if args.ids.is_empty()
            || args
                .ids
                .iter()
                .any(|id| id.trim().is_empty() || !selected.insert(id))
        {
            return self.fail(json!({"code":"invalid_selection"}));
        }
        Ok(())
    }

    pub async fn delete(&self, args: Delete) -> Result<(), String> {
        let selection = args.selection;
        self.validate(&selection)?;
        let selected = selection.ids.len();
        let url = format!("{}/api/v1/cash-projections", self.base);
        let mut body =
            json!({"projection_ids":selection.ids, "projection_version":selection.ledger_seq});
        if !args.confirm {
            let request = self.client.post(format!("{url}/delete-impact")).json(&body);
            return self
                .submit(
                    selection.workspace,
                    request,
                    false,
                    |r: &DeletionImpact| r.matches(selected),
                    |r| {
                        format!(
                        "将删除 {} 笔收支、{} 笔流水，涉及 {} 个关联组。加 --confirm 确认删除。",
                        r.projection_count, r.transaction_count, r.relation_group_count
                    )
                    },
                )
                .await;
        }
        body["confirmed"] = json!(true);
        self.submit(
            selection.workspace,
            self.client.delete(url).json(&body),
            true,
            |r: &DeletionResult| {
                r.deleted
                    && r.impact.matches(selected)
                    && selection.ledger_seq.checked_add(1) == Some(r.projection_version)
            },
            |r| {
                format!(
                    "已删除 {} 笔收支、{} 笔流水。",
                    r.impact.projection_count, r.impact.transaction_count
                )
            },
        )
        .await
    }

    pub async fn categorize(&self, args: Categorize) -> Result<(), String> {
        if args.category.is_some() == args.clear {
            return self.fail(json!({"code":"invalid_parameter","parameter":"--category"}));
        }
        self.validate(&args.selection)?;
        let url = format!("{}/api/v1/cash-projections/categories", self.base);
        let request = self.client.put(url).json(&json!({
            "projection_ids": args.selection.ids,
            "projection_version": args.selection.ledger_seq,
            "category_id": args.category
        }));
        let base = args.selection.ledger_seq;
        self.submit(
            args.selection.workspace,
            request,
            true,
            |r: &Classified| {
                r.category_id == args.category
                    && usize::try_from(r.projection_count) == Ok(args.selection.ids.len())
                    && r.updated_transaction_count >= r.projection_count
                    && (r.projection_version == base
                        || base.checked_add(1) == Some(r.projection_version))
            },
            |r| format!("已处理 {} 笔流水。", r.updated_transaction_count),
        )
        .await
    }

    pub async fn category(&self, args: Category) -> Result<(), String> {
        let url = format!("{}/api/v1/cash-categories", self.base);
        let client = self.client;
        let scope = args.workspace;
        let request = match &args.action {
            CategoryCommand::List => {
                return self
                    .submit(scope, client.get(url), false, Directory::valid, |r| {
                        let mut lines = vec![format!("目录版本 {}", r.revision)];
                        lines.extend(
                            r.items
                                .iter()
                                .map(|i| format!("{}  {}", i.id, terminal(&i.path.join(" / ")))),
                        );
                        lines.join("\n")
                    })
                    .await;
            }
            CategoryCommand::Create {
                name,
                revision,
                parent,
                description,
            } => client.post(url).json(&json!({
                "name": name, "expected_revision": revision,
                "parent_id": parent, "description": description.as_deref().unwrap_or_default()
            })),
            CategoryCommand::Edit {
                id,
                revision,
                name,
                parent,
                root,
                description,
                clear_description,
            } => {
                let mut patch = json!({"expected_revision": revision});
                if let Some(name) = name {
                    patch["name"] = json!(name)
                }
                if *root || parent.is_some() {
                    patch["parent_id"] = json!(parent)
                }
                if *clear_description || description.is_some() {
                    patch["description"] = json!(description.as_deref().unwrap_or_default())
                }
                if patch.as_object().is_some_and(|p| p.len() == 1) {
                    return self.fail(json!({"code":"missing_parameter","parameter":"--name"}));
                }
                client.patch(format!("{url}/{id}")).json(&patch)
            }
            CategoryCommand::Reorder {
                id,
                revision,
                direction,
                target,
            } => client.post(format!("{url}/{id}/reorder")).json(&json!({
                "expected_revision": revision, "direction": direction, "target_id": target
            })),
            CategoryCommand::Impact { id } => {
                let request = client.get(format!("{url}/{id}/deletion-impact"));
                return self
                    .submit(
                        scope,
                        request,
                        false,
                        |r: &Impact| {
                            r.category_id == *id
                                && r.revision >= 0
                                && r.category_revision > 0
                                && r.direct_usage_count >= 0
                                && r.child_count >= 0
                        },
                        |r| {
                            format!(
                                "涉及 {} 笔流水，{} 个子分类。目录版本 {}，分类版本 {}。",
                                r.direct_usage_count,
                                r.child_count,
                                r.revision,
                                r.category_revision
                            )
                        },
                    )
                    .await;
            }
            CategoryCommand::Delete {
                id,
                revision,
                category_revision,
                usage,
                confirm,
            } => {
                let Some(usage) = usage else {
                    return self.fail(json!({"code":"invalid_parameter","parameter":"--usage"}));
                };
                let request = client.delete(format!("{url}/{id}")).json(&json!({
                    "expected_revision": revision, "expected_category_revision": category_revision,
                    "expected_usage_count": usage, "confirmed": confirm
                }));
                return self
                    .submit(
                        scope,
                        request,
                        true,
                        |r: &Deleted| {
                            r.category_id == *id
                                && r.deleted == *id
                                && r.cleared_transaction_count == *usage
                                && revision.checked_add(1) == Some(r.revision)
                        },
                        |r| format!("已删除分类 {}。", r.category_id),
                    )
                    .await;
            }
        };
        self.submit(
            scope,
            request,
            true,
            |r: &Item| r.matches(&args.action),
            |r| format!("{}  {}", r.id, terminal(&r.name)),
        )
        .await
    }
}
