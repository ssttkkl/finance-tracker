//! 收支维护命令沿用公开 JSON 字段。版本用十进制字符串，笔数保留数字。
use super::{print_value, State};
use clap::{Args, Subcommand};
use reqwest::{Client, RequestBuilder};
use serde::{Deserialize, Serialize, Serializer};
use serde_json::{json, Value};

fn path_id(value: &str) -> Result<String, String> {
    if value.is_empty()
        || value.len() > 64
        || !value
            .bytes()
            .all(|b| b.is_ascii_alphanumeric() || matches!(b, b'-' | b'_' | b':'))
    {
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
        text: impl FnOnce(&T) -> String,
    ) -> Result<(), String> {
        let value = self.request(scope, request, mutates).await?;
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
        mutates: bool,
    ) -> Result<T, String> {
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
        if mutates && (status.is_server_error() || status.is_redirection()) {
            return self.uncertain(Some(status.as_u16()));
        }
        if !status.is_success() {
            let body = response.json::<Value>().await.unwrap_or_default();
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
        let Ok(value) = response.json::<T>().await else {
            if mutates {
                return self.uncertain(None);
            }
            return self.fail(json!({"code":"protocol_error"}));
        };
        Ok(value)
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
        let url = format!("{}/api/v1/cash-projections", self.base);
        let mut body =
            json!({"projection_ids":selection.ids, "projection_version":selection.ledger_seq});
        if !args.confirm {
            let request = self.client.post(format!("{url}/delete-impact")).json(&body);
            return self
                .submit(selection.workspace, request, false, |r: &DeletionImpact| {
                    format!(
                        "将删除 {} 笔收支、{} 笔流水，涉及 {} 个关联组。加 --confirm 确认删除。",
                        r.projection_count, r.transaction_count, r.relation_group_count
                    )
                })
                .await;
        }
        body["confirmed"] = json!(true);
        self.submit(
            selection.workspace,
            self.client.delete(url).json(&body),
            true,
            |r: &DeletionResult| {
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
        self.submit(args.selection.workspace, request, true, |r: &Classified| {
            format!("已处理 {} 笔流水。", r.updated_transaction_count)
        })
        .await
    }

    pub async fn category(&self, args: Category) -> Result<(), String> {
        let url = format!("{}/api/v1/cash-categories", self.base);
        let client = self.client;
        let scope = args.workspace;
        let request = match args.action {
            CategoryCommand::List => {
                return self
                    .submit(scope, client.get(url), false, |r: &Directory| {
                        let mut lines = vec![format!("目录版本 {}", r.revision)];
                        lines.extend(
                            r.items
                                .iter()
                                .map(|i| format!("{}  {}", i.id, i.path.join(" / "))),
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
                "parent_id": parent, "description": description.unwrap_or_default()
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
                if root || parent.is_some() {
                    patch["parent_id"] = json!(parent)
                }
                if clear_description || description.is_some() {
                    patch["description"] = json!(description.unwrap_or_default())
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
                    .submit(scope, request, false, |r: &Impact| {
                        format!(
                            "涉及 {} 笔流水，{} 个子分类。目录版本 {}，分类版本 {}。",
                            r.direct_usage_count, r.child_count, r.revision, r.category_revision
                        )
                    })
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
                    .submit(scope, request, true, |r: &Deleted| {
                        format!("已删除分类 {}。", r.category_id)
                    })
                    .await;
            }
        };
        self.submit(scope, request, true, |r: &Item| {
            format!("{}  {}", r.id, r.name)
        })
        .await
    }
}
