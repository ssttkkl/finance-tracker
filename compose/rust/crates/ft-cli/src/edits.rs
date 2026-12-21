mod input;
mod preview;
use crate::{
    cash::{
        exact_ids,
        record::{exact_record, Fields},
        terminal,
    },
    maintenance::{safe_code, Output},
    print_value,
};
use clap::Args;
use ft_contracts::cash_ledger::{CashCurrentRecord, CashRecordRequest, CASH_RECORD};
use serde::{Deserialize, Serialize};
use serde_json::{json, Value};
use std::{io::Read, path::PathBuf};

#[derive(Args, Debug)]
pub struct Edit {
    #[arg(long)]
    workspace: Option<String>,
    #[arg(long, value_name = "FILE")]
    input: PathBuf,
}
#[derive(Args, Debug)]
pub struct Plan {
    #[arg(long)]
    workspace: Option<String>,
    #[arg(value_name = "PLAN")]
    id: String,
}
#[derive(Args, Debug)]
pub struct Commit {
    #[command(flatten)]
    plan: Plan,
    #[arg(long,value_parser=clap::value_parser!(i64).range(1..i64::MAX))]
    review: i64,
}
#[derive(Args, Debug, Serialize)]
pub struct Candidates {
    #[serde(skip)]
    #[arg(value_parser=clap::value_parser!(i64).range(1..))]
    transaction_id: i64,
    #[serde(skip)]
    #[arg(long)]
    workspace: Option<String>,
    #[arg(long)]
    #[serde(rename = "query")]
    keyword: Option<String>,
    #[arg(long, default_value = "UTC")]
    #[serde(rename = "timezone_name")]
    timezone: String,
    #[arg(long)]
    kind: Option<String>,
    #[arg(long)]
    #[serde(rename = "account_id")]
    account: Option<String>,
    #[arg(long)]
    date_from: Option<String>,
    #[arg(long)]
    date_to: Option<String>,
    #[arg(long, allow_negative_numbers = true)]
    amount: Option<String>,
    #[arg(long)]
    cursor: Option<String>,
}

#[derive(Deserialize, Serialize)]
#[serde(deny_unknown_fields)]
struct Input {
    intent: String,
    transaction_id: String,
    expected_revision: i64,
    #[serde(default)]
    patch: serde_json::Map<String, Value>,
    entry_id: Option<String>,
    expected_entry_revision: Option<i64>,
    member_patches: Option<Vec<serde_json::Map<String, Value>>>,
    relation_choices: Option<Vec<serde_json::Map<String, Value>>>,
    issue_resolutions: Option<Vec<serde_json::Map<String, Value>>>,
    edit_context_id: Option<String>,
    previous_plan_id: Option<String>,
    expected_plan_revision: Option<i64>,
    relation_additions: Option<Vec<serde_json::Map<String, Value>>>,
    restore_note_token: Option<String>,
}

fn read_input(path: &PathBuf) -> Option<Input> {
    const LIMIT: u64 = 1024 * 1024;
    let file = std::fs::File::open(path).ok()?;
    if !file.metadata().ok()?.is_file() {
        return None;
    }
    let mut data = Vec::new();
    file.take(LIMIT + 1).read_to_end(&mut data).ok()?;
    if data.len() as u64 > LIMIT || data.iter().find(|b| !b.is_ascii_whitespace()) != Some(&b'{') {
        return None;
    }
    serde_json::from_slice::<input::Checked>(&data).ok()?;
    serde_json::from_slice(&data).ok()
}

fn valid_plan(id: &str) -> bool {
    id.strip_prefix("mp_")
        .and_then(|s| s.split_once('.'))
        .is_some_and(|(left, right)| {
            left.len() == 43
                && right.len() == 16
                && left
                    .bytes()
                    .chain(right.bytes())
                    .all(|b| b.is_ascii_alphanumeric() || matches!(b, b'_' | b'-'))
        })
}

#[derive(Deserialize)]
struct Page {
    items: Vec<CashCurrentRecord>,
    next_cursor: Option<String>,
}
// 先检查对象结构，输出仍从原始正文解码，避免账单中的长数字损失精度。
fn decode_page(raw: &str) -> Option<Page> {
    let shape: Value = serde_json::from_str(raw).ok()?;
    if shape.get("next_cursor").is_none()
        || !shape["items"].as_array()?.iter().all(|row| {
            row["component_choices"]
                .as_array()
                .is_some_and(|c| c.iter().all(Value::is_object))
        })
    {
        return None;
    }
    serde_json::from_str(raw).ok()
}
#[derive(Serialize)]
struct CandidatePage {
    items: Vec<Fields>,
    next_cursor: Option<String>,
}

impl Output<'_> {
    pub async fn candidates(&self, args: Candidates) -> Result<(), String> {
        let request = self
            .client
            .get(format!(
                "{}/api/v1/cash-records/{}/association-targets",
                self.base, args.transaction_id
            ))
            .query(&args);
        let raw: Box<serde_json::value::RawValue> =
            self.request(args.workspace, request, false).await?;
        let Some(page) = decode_page(raw.get()) else {
            return self.fail(json!({"code":"protocol_error"}));
        };
        let mut items = Vec::new();
        for row in &page.items {
            if row.transaction_id == args.transaction_id.to_string()
                || row.row_revision <= 0
                || row.transaction_id.parse::<i64>().is_err()
                || row.component_choices.is_empty()
            {
                return self.fail(json!({"code":"protocol_error"}));
            }
            items.push(exact_record(row, true).map_err(|_| "protocol_error")?);
        }
        if self.machine {
            print_value(&CandidatePage {
                items,
                next_cursor: page.next_cursor,
            })
        } else {
            for row in page.items {
                println!(
                    "{}  {}  {}",
                    row.transaction_id,
                    terminal(&row.state),
                    terminal(&row.confirmation_status)
                );
            }
            if let Some(next) = page.next_cursor {
                println!("下一页 {}", terminal(&next));
            }
            Ok(())
        }
    }

    pub async fn edit(&self, args: Edit) -> Result<(), String> {
        let Some(mut input) = read_input(&args.input) else {
            return self.fail(json!({"code":"invalid_parameter","parameter":"--input"}));
        };
        let bad = json!({"code":"import_input_invalid"});
        if !(1..i64::MAX).contains(&input.expected_revision)
            || input
                .expected_entry_revision
                .is_some_and(|r| !(1..i64::MAX).contains(&r))
            || input
                .expected_plan_revision
                .is_some_and(|r| !(1..i64::MAX).contains(&r))
            || (input.intent == "edit_entry"
                && (input.entry_id.is_none() || input.expected_entry_revision.is_none()))
            || !matches!(
                input.intent.as_str(),
                "edit_entry"
                    | "edit_record"
                    | "maintain_relations"
                    | "save_draft"
                    | "finalize_draft"
                    | "resolve_issue"
            )
        {
            return self.fail(bad);
        }
        if input.intent == "edit_record" {
            if input.entry_id.is_some() || input.expected_entry_revision.is_some() {
                return self.fail(bad);
            }
            let current: CashCurrentRecord = self
                .request(
                    args.workspace.clone(),
                    self.client
                        .post(format!("{}{}", self.base, CASH_RECORD.path))
                        .json(&CashRecordRequest {
                            transaction_id: input.transaction_id.clone(),
                        }),
                    false,
                )
                .await?;
            if current.transaction_id != input.transaction_id
                || current.row_revision != input.expected_revision
            {
                return self.fail(json!({"code":"record_changed","status":409}));
            }
            let Some(entry) = current.entry else {
                return self.fail(bad);
            };
            input.intent = "edit_entry".into();
            input.entry_id = Some(entry.entry_id);
            input.expected_entry_revision = Some(entry.revision);
        }
        let mut body = json!(input);
        body.as_object_mut().unwrap().retain(|_, v| !v.is_null());
        let view = self
            .request(
                args.workspace,
                self.client
                    .post(format!("{}/api/v1/cash-mutations/plans", self.base))
                    .json(&body),
                false,
            )
            .await?;
        self.show_plan(view, None)
    }

    pub async fn plan(&self, args: Plan) -> Result<(), String> {
        if !valid_plan(&args.id) {
            return self.fail(json!({"code":"invalid_parameter","parameter":"PLAN"}));
        }
        let view = self
            .request(
                args.workspace,
                self.client.get(format!(
                    "{}/api/v1/cash-mutations/plans/{}",
                    self.base, args.id
                )),
                false,
            )
            .await?;
        self.show_plan(view, Some(&args.id))
    }
}

fn matches_plan(value: &Value, plan: &str) -> bool {
    value["operation_kind"] == "mutation"
        && value["plan_id"] == plan
        && value["committed"] == true
        && value["receipt_id"]
            .as_str()
            .is_some_and(|s| !s.trim().is_empty())
        && matches!(value["status"].as_str(), Some("completed" | "no_changes"))
        && value["projection_version"]
            .as_i64()
            .is_some_and(|n| n > 0 && value["ledger_seq"] == n.to_string())
        && value["summary"]
            .as_object()
            .is_some_and(|m| m.values().all(Value::is_i64))
        && value["created_at"]
            .as_str()
            .is_some_and(|s| !s.trim().is_empty())
        && value["needs_attention_count"].is_u64()
        && value["pending_item_count"].is_u64()
        && value["retained_transaction_id"]
            .as_str()
            .and_then(|v| v.parse::<i64>().ok())
            .is_some_and(|id| id > 0)
}

impl Output<'_> {
    pub async fn commit(&self, args: Commit) -> Result<(), String> {
        let Plan { workspace, id } = args.plan;
        if !valid_plan(&id) {
            return self.fail(json!({"code":"invalid_parameter","parameter":"PLAN"}));
        }
        let Some(token) = self.state.token.as_deref() else {
            return self.fail(json!({"code":"authentication_required"}));
        };
        if workspace.is_some() && workspace != self.state.active_workspace_id {
            return self.fail(json!({"code":"workspace_conflict","status":409}));
        }
        let key = uuid::Uuid::new_v4().to_string();
        let url = format!("{}/api/v1/cash-mutations", self.base);
        let response = self
            .client
            .post(format!("{url}/plans/{id}/commit"))
            .bearer_auth(token)
            .header("idempotency-key", &key)
            .json(&json!({"expected_plan_revision":args.review}))
            .send()
            .await;
        let mut receipt = match response {
            Ok(r) if r.status().is_success() => r.json::<Value>().await.ok(),
            Ok(r) if r.status().is_client_error() => {
                let status = r.status().as_u16();
                let body = r.json::<Value>().await.unwrap_or_default();
                if let Some(code) = body["error"]["code"].as_str().filter(|s| {
                    safe_code(s)
                        && *s != "result_unknown"
                        && body["commit_state"] != "unknown"
                        && body["error"]["commit_state"] != "unknown"
                }) {
                    return self.fail(json!({"code":code,"status":status,"operation_id":key}));
                }
                None
            }
            _ => None,
        }
        .filter(|v| matches_plan(v, &id));
        if receipt.is_none() {
            if let Ok(r) = self
                .client
                .get(format!("{url}/receipts/by-key/{key}"))
                .bearer_auth(token)
                .send()
                .await
            {
                if r.status().is_success() {
                    receipt = r.json().await.ok().filter(|v| matches_plan(v, &id));
                }
            }
        }
        let Some(mut receipt) = receipt else {
            if !self.machine {
                return Err(format!(
                    "写入结果未知，操作 ID 为 {key}。请先查看最新收支。"
                ));
            }
            return self.fail(
                json!({"code":"result_unknown","operation_id":key,"commit_state":"unknown"}),
            );
        };
        if self.machine {
            receipt.as_object_mut().unwrap().retain(|k, _| {
                matches!(
                    k.as_str(),
                    "receipt_id"
                        | "plan_id"
                        | "operation_kind"
                        | "committed"
                        | "created_at"
                        | "status"
                        | "summary"
                        | "needs_attention_count"
                        | "pending_item_count"
                        | "projection_version"
                        | "retained_transaction_id"
                        | "ledger_seq"
                )
            });
            receipt["legacy_by_account"] = json!({});
            for field in [
                "account_id",
                "account_revision",
                "account",
                "commit_outcome",
            ] {
                receipt[field] = Value::Null;
            }
            exact_ids(&mut receipt);
            print_value(&json!({"operation_id":key,"receipt":receipt}))
        } else {
            println!(
                "已保存，收据 {}",
                terminal(receipt["receipt_id"].as_str().unwrap_or_default())
            );
            Ok(())
        }
    }
}
