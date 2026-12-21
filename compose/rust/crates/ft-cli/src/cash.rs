mod add;
pub(crate) mod receipt;
pub(crate) mod record;
mod show;
pub use add::{Add, Transfer};
pub use record::Record;
pub use show::Show;

use crate::{maintenance::Output, print_value};
use clap::Args;
use ft_contracts::cash_ledger::{CashPage, CASH_PAGE};
use serde_json::{json, Value};

#[derive(Args, Debug, serde::Serialize)]
pub struct Filters {
    /// 校验当前工作区
    #[arg(long)]
    #[serde(skip)]
    workspace: Option<String>,
    /// 按此时区筛选日期并按月汇总
    #[arg(long, default_value = "UTC")]
    #[serde(skip)]
    timezone: String,
    #[arg(long)]
    date_from: Option<String>,
    #[arg(long)]
    date_to: Option<String>,
    #[arg(long)]
    #[serde(rename = "account_id")]
    account: Option<String>,
    #[arg(long)]
    #[serde(rename = "category_id")]
    category: Option<String>,
    #[arg(long)]
    uncategorized: Option<String>,
    #[arg(long)]
    #[serde(rename = "counterparty")]
    keyword: Option<String>,
    #[arg(long)]
    currency: Option<String>,
    #[arg(long, allow_negative_numbers = true)]
    amount_min: Option<String>,
    #[arg(long, allow_negative_numbers = true)]
    amount_max: Option<String>,
    #[arg(long)]
    #[serde(rename = "economic_type")]
    r#type: Option<String>,
    #[arg(long)]
    business_label: Option<String>,
    #[arg(long)]
    composition: Option<String>,
    #[arg(long)]
    state: Option<String>,
    #[arg(long)]
    confirmation_status: Option<String>,
    #[arg(long)]
    hide_zero_amount: Option<String>,
}

#[derive(Args, Debug)]
pub struct List {
    #[command(flatten)]
    pub filters: Filters,
    #[command(flatten)]
    pub page: Position,
}
#[derive(Args, Debug)]
pub struct Position {
    /// 每页 1 至 50 笔
    #[arg(long, default_value_t = 20)]
    limit: i32,
    #[arg(long)]
    cursor: Option<String>,
    /// 从第几笔开始，首笔为 0
    #[arg(long)]
    start_index: Option<i32>,
    /// 按位置继续读取时，要求账本版本不变
    #[arg(long)]
    ledger_seq: Option<i64>,
}

// 保留原命令的十进制标识。账单原文中的同名字段不属于命令标识。
pub(crate) fn exact_ids(value: &mut Value) {
    match value {
        Value::Array(items) => items.iter_mut().for_each(exact_ids),
        Value::Object(fields) => {
            for (key, field) in fields {
                match key.as_str() {
                    "evidence" | "source_payload" => (),
                    "id"
                    | "account_id"
                    | "revision"
                    | "row_revision"
                    | "account_revision"
                    | "projection_version"
                    | "plan_revision"
                    | "session_revision"
                    | "category_revision"
                    | "expected_account_revision"
                        if field.is_i64() =>
                    {
                        *field = Value::String(field.to_string())
                    }
                    _ => exact_ids(field),
                }
            }
        }
        _ => (),
    }
}

pub(crate) fn terminal(value: &str) -> String {
    let mut text = String::new();
    for c in value.chars() {
        if c.is_control() || matches!(c, '\u{2028}' | '\u{2029}') {
            text.extend(c.escape_default());
        } else {
            text.push(c);
        }
    }
    text
}

impl Output<'_> {
    pub async fn read_cash(&self, filters: Filters, page: Option<Position>) -> Result<(), String> {
        let summary = page.is_none();
        let Position {
            limit,
            cursor,
            start_index,
            ledger_seq,
        } = page.unwrap_or(Position {
            limit: 1,
            cursor: None,
            start_index: None,
            ledger_seq: None,
        });
        if ledger_seq.is_some_and(|seq| seq < 0 || start_index.is_none()) {
            return self.fail(json!({"code":"invalid_cursor"}));
        }
        let body = json!({"timezone":filters.timezone,"filters":filters,"limit":limit,"cursor":cursor,"start_index":start_index,"expected_ledger_seq":ledger_seq});
        let request = self
            .client
            .post(format!("{}{}", self.base, CASH_PAGE.path))
            .json(&body);
        let mut result: CashPage = self.request(filters.workspace, request, false).await?;
        if ledger_seq.is_some_and(|seq| seq != result.projection_version) {
            return self.fail(json!({"code":"read_snapshot_changed"}));
        }
        if ledger_seq.is_some() {
            result.monthly_summaries.clear();
            result.month_positions.clear();
        }
        if !self.machine {
            if summary {
                for month in &result.monthly_summaries {
                    for amount in &month.currencies {
                        println!(
                            "{}  {}  收入 {}  支出 {}",
                            terminal(&month.month),
                            terminal(&amount.currency),
                            terminal(&amount.income),
                            terminal(&amount.expense)
                        );
                    }
                }
                if result.monthly_summaries.is_empty() {
                    println!("没有月度汇总。")
                }
            } else {
                for item in &result.items {
                    println!(
                        "{}  {}  {}  {}  {}",
                        terminal(&item.projection_id),
                        terminal(item.occurred_at.as_deref().unwrap_or("")),
                        terminal(item.amount.as_deref().unwrap_or("")),
                        terminal(item.currency.as_deref().unwrap_or("")),
                        terminal(&item.counterparty)
                    );
                }
                if result.items.is_empty() {
                    println!("没有收支。")
                }
            }
            return Ok(());
        }
        let mut out = json!({"workspace_id":self.state.active_workspace_id,"ledger_seq":result.projection_version.to_string()});
        if summary {
            out["filters"] = json!(result.filters);
            out["months"] = json!(result.monthly_summaries);
            out["pending_item_count"] = json!(result.pending_item_count);
        } else {
            let mut value = json!(result);
            if let Some(fields) = value.as_object_mut() {
                fields.remove("snapshot");
            }
            if let Some(items) = value["items"].as_array_mut() {
                for item in items.iter_mut().filter_map(Value::as_object_mut) {
                    item.remove("component_accounts");
                }
            }
            exact_ids(&mut value);
            out["page"] = value;
        }
        print_value(&out)
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn terminal_cannot_add_rows_or_send_control_sequences() {
        assert_eq!(terminal("店铺\n下一行\u{1b}[2J"), r"店铺\n下一行\u{1b}[2J");
    }
    #[test]
    fn identifier_conversion_does_not_rewrite_evidence() {
        let mut output = json!({"items":[{"id":9007199254740993_i64,"revision":2,"amount":"1.00",
            "evidence":{"id":34},"source_payload":{"id":56}}]});
        exact_ids(&mut output);
        assert_eq!(
            output["items"][0],
            json!({"id":"9007199254740993","revision":"2","amount":"1.00",
            "evidence":{"id":34},"source_payload":{"id":56}})
        );
    }
}
