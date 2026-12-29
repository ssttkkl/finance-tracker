mod preview;
use crate::{
    cash::{
        record::{exact_record, Fields},
        terminal,
    },
    maintenance::Output,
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
    #[command(flatten)]
    plan: PlanRef,
    /// 输出该预览项目的 JSON 详情，包含关联建议和备选流水
    #[arg(long, value_name = "ID", value_parser = clap::value_parser!(i64).range(1..))]
    item: Option<i64>,
}

#[derive(Args, Debug)]
struct PlanRef {
    #[arg(long)]
    workspace: Option<String>,
    #[arg(value_name = "PLAN")]
    id: String,
}
#[derive(Args, Debug)]
pub struct Commit {
    #[command(flatten)]
    plan: PlanRef,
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
    if data.len() as u64 > LIMIT {
        return None;
    }
    serde_json::from_value(ft_contracts::cash_ledger::command_object(&data)?).ok()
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
        let PlanRef { workspace, id } = args.plan;
        if !valid_plan(&id) {
            return self.fail(json!({"code":"invalid_parameter","parameter":"PLAN"}));
        }
        let url = format!("{}/api/v1/cash-mutations/plans/{id}", self.base);
        if let Some(item) = args.item {
            let detail = self
                .request(
                    workspace,
                    self.client.get(format!("{url}/items/{item}")),
                    false,
                )
                .await?;
            return self.show_item(detail, item);
        }
        let view = self.request(workspace, self.client.get(url), false).await?;
        self.show_plan(view, Some(&id))
    }
}

#[derive(Deserialize, Serialize)]
#[serde(deny_unknown_fields)]
struct EditReceipt {
    receipt_id: String,
    operation_kind: String,
    plan_id: String,
    committed: bool,
    created_at: String,
    status: String,
    summary: std::collections::BTreeMap<String, u64>,
    needs_attention_count: u64,
    pending_item_count: u64,
    #[serde(serialize_with = "version_text")]
    projection_version: i64,
    retained_transaction_id: String,
    ledger_seq: String,
}

fn version_text<S: serde::Serializer>(version: &i64, serializer: S) -> Result<S::Ok, S::Error> {
    serializer.collect_str(version)
}

impl EditReceipt {
    fn for_plan(value: Value, plan: &str) -> Option<Self> {
        let receipt: Self = serde_json::from_value(value).ok()?;
        (receipt.operation_kind == "mutation"
            && receipt.plan_id == plan
            && receipt.committed
            && !receipt.receipt_id.trim().is_empty()
            && matches!(receipt.status.as_str(), "completed" | "no_changes")
            && receipt.projection_version > 0
            && receipt.ledger_seq == receipt.projection_version.to_string()
            && !receipt.created_at.trim().is_empty()
            && receipt
                .retained_transaction_id
                .parse::<i64>()
                .is_ok_and(|id| id > 0))
        .then_some(receipt)
    }
}

impl Output<'_> {
    pub async fn commit(&self, args: Commit) -> Result<(), String> {
        let PlanRef { workspace, id } = args.plan;
        if !valid_plan(&id) {
            return self.fail(json!({"code":"invalid_parameter","parameter":"PLAN"}));
        }
        if workspace.is_some() && workspace != self.state.active_workspace_id {
            return self.fail(json!({"code":"workspace_conflict","status":409}));
        }
        let request = self
            .client
            .post(format!(
                "{}/api/v1/cash-mutations/plans/{id}/commit",
                self.base
            ))
            .json(&json!({"expected_plan_revision":args.review}));
        let (key, receipt) = self
            .submit_cash(request, |value| EditReceipt::for_plan(value, &id))
            .await?;
        if self.machine {
            print_value(&json!({"operation_id":key,"receipt":receipt}))
        } else {
            println!("已保存，收据 {}", terminal(&receipt.receipt_id));
            Ok(())
        }
    }
}
