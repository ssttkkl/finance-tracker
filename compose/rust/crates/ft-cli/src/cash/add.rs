use super::{terminal, Output};
use crate::{maintenance::safe_code, print_value};
use clap::Args;
use ft_contracts::cash_ledger::{
    CashCatalog, CashCreationReceipt, ManualCashCommand, CASH_CATALOG,
};
use serde_json::{json, Value};

#[derive(Args, Debug)]
pub struct Add {
    #[arg(long)]
    workspace: Option<String>,
    #[arg(long)]
    account: String,
    #[arg(long, allow_negative_numbers = true)]
    amount: String,
    #[arg(long)]
    currency: String,
    #[arg(long)]
    occurred_at: String,
    #[arg(long = "type")]
    record_type: String,
    #[arg(long)]
    subtype: Option<String>,
    #[arg(long)]
    counterparty: Option<String>,
    #[arg(long)]
    note: Option<String>,
    #[arg(long)]
    category: Option<String>,
}

fn valid(receipt: &CashCreationReceipt) -> bool {
    if receipt.operation_kind != "cash_create_manual"
        || !receipt.committed
        || receipt.receipt_id.trim().is_empty()
        || receipt.ledger_seq.parse::<u64>().is_err()
        || receipt.created_at.trim().is_empty()
    {
        return false;
    }
    match receipt.status.as_str() {
        "success" => {
            let retained = receipt
                .retained_transaction_id
                .as_ref()
                .is_some_and(|s| s.parse::<i64>().is_ok_and(|id| id > 0));
            retained
                && receipt
                    .commit_outcome
                    .as_ref()
                    .is_none_or(|o| o.has_business_writes && !o.has_new_failures)
        }
        "failed" => {
            let Some(outcome) = &receipt.commit_outcome else {
                return false;
            };
            let reason = matches!(outcome.reason_codes.as_slice(),[r] if r=="account_changed"||r=="row_save_failed");
            receipt.retained_transaction_id.is_none()
                && !outcome.has_business_writes
                && outcome.has_new_failures
                && reason
        }
        _ => false,
    }
}

impl Output<'_> {
    pub async fn add_cash(&self, args: Add) -> Result<(), String> {
        let catalog: CashCatalog = self
            .request(
                args.workspace,
                self.client
                    .get(format!("{}{}", self.base, CASH_CATALOG.path)),
                false,
            )
            .await?;
        let Some(account) = catalog
            .accounts
            .into_iter()
            .find(|a| a.id.to_string() == args.account && a.active)
        else {
            return self.fail(json!({"code":"account_not_available"}));
        };
        let input = ManualCashCommand {
            account_name: account.name,
            amount: args.amount,
            currency: args.currency,
            occurred_at: args.occurred_at,
            record_type: args.record_type,
            record_subtype: args.subtype,
            counterparty: args.counterparty,
            counterparty_account: None,
            counterparty_account_attrs: None,
            note: args.note,
            category_id: args.category,
        };
        let mut body = json!(input);
        // 未提交的字段不能记为人工清空。
        if let Some(fields) = body.as_object_mut() {
            fields.retain(|_, v| !v.is_null())
        }
        let id = uuid::Uuid::new_v4().to_string();
        let token = self
            .state
            .token
            .as_deref()
            .ok_or("authentication_required")?;
        let response = self
            .client
            .post(format!("{}/api/v1/cash-records/commands", self.base))
            .bearer_auth(token)
            .header("x-ft-account-ids", account.id.to_string())
            .header("idempotency-key", &id)
            .json(&body)
            .send()
            .await;
        let receipt = match response {
            Ok(r) if r.status().is_success() => {
                r.json::<CashCreationReceipt>().await.ok().filter(valid)
            }
            Ok(r) if r.status().is_client_error() => {
                let status = r.status().as_u16();
                let error = r.json::<Value>().await.unwrap_or_default();
                if error["commit_state"] == "not_committed" || matches!(status, 401 | 403) {
                    let code = error["error"]["code"]
                        .as_str()
                        .filter(|s| safe_code(s))
                        .unwrap_or("request_failed");
                    return self.fail(json!({"code":code,"status":status,"commit_state":"not_committed","operation_id":id}));
                }
                None
            }
            _ => None,
        };
        let receipt = match receipt {
            Some(receipt) => Some(receipt),
            None => self.lookup_creation(token, &id).await,
        };
        let Some(receipt) = receipt else {
            if !self.machine {
                return Err(format!(
                    "写入结果未知，操作 ID 为 {id}。请先查看收支列表，避免重复记账。"
                ));
            }
            return self
                .fail(json!({"code":"result_unknown","commit_state":"unknown","operation_id":id}));
        };
        if receipt.status == "failed" {
            let code = match receipt
                .commit_outcome
                .as_ref()
                .and_then(|o| o.reason_codes.first())
                .map(String::as_str)
            {
                Some("account_changed") => "account_changed",
                _ => "invalid_record",
            };
            return self.fail(
                json!({"code":code,"status":409,"commit_state":"not_committed","operation_id":id}),
            );
        }
        if self.machine {
            let mut value = json!(receipt);
            for field in [
                "plan_id",
                "needs_attention_count",
                "pending_item_count",
                "projection_version",
                "account_id",
                "account_revision",
                "account",
            ] {
                value[field] = Value::Null;
            }
            value["summary"] = json!({});
            value["legacy_by_account"] = json!({});
            print_value(&json!({"operation_id":id,"receipt":value}))
        } else {
            println!("记账成功，收据 {}", terminal(&receipt.receipt_id));
            Ok(())
        }
    }

    async fn lookup_creation(&self, token: &str, id: &str) -> Option<CashCreationReceipt> {
        let response = self
            .client
            .get(format!(
                "{}/api/v1/cash-mutations/receipts/by-key/{id}",
                self.base
            ))
            .bearer_auth(token)
            .send()
            .await
            .ok()?;
        if !response.status().is_success() {
            return None;
        }
        response.json().await.ok().filter(valid)
    }
}
