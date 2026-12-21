use crate::{maintenance::safe_code, print_value};
use reqwest::{Client, StatusCode};
use serde::Deserialize;
use serde_json::{json, Value};

#[derive(serde::Deserialize)]
#[serde(deny_unknown_fields)]
struct Confirmed {
    receipt_id: String,
    batch_id: String,
    inserted: u64,
    updated: u64,
    drafts: u64,
    ledger_seq: u64,
}

#[derive(serde::Deserialize)]
#[serde(deny_unknown_fields)]
struct Summary {
    batch_id: String,
    entries: u64,
    inserted: u64,
    updated: u64,
    drafts: u64,
    ledger_seq: u64,
}

#[derive(serde::Deserialize)]
#[serde(deny_unknown_fields)]
struct Replay {
    receipt_id: String,
    replayed: bool,
    result_summary: Summary,
}

#[derive(serde::Deserialize)]
#[serde(deny_unknown_fields)]
struct Lookup {
    receipt_id: String,
    request_digest: String,
    result_summary: Summary,
}

impl Summary {
    fn confirmed(self, receipt_id: String) -> Option<Confirmed> {
        (self.entries == self.inserted).then_some(Confirmed {
            receipt_id,
            batch_id: self.batch_id,
            inserted: self.inserted,
            updated: self.updated,
            drafts: self.drafts,
            ledger_seq: self.ledger_seq,
        })
    }
}

impl Confirmed {
    fn matches(&self, batch: &str) -> bool {
        uuid::Uuid::parse_str(&self.receipt_id).is_ok()
            && self.batch_id == batch
            && self.drafts <= self.inserted
    }
}

fn receipt_object(value: &Value) -> bool {
    value.is_object() && value.get("result_summary").is_none_or(Value::is_object)
}

fn valid_confirmation(value: &Value, batch: &str) -> bool {
    if !receipt_object(value) {
        return false;
    }
    if let Ok(first) = Confirmed::deserialize(value) {
        return first.matches(batch);
    }
    let Ok(replay) = Replay::deserialize(value) else {
        return false;
    };
    replay.replayed
        && replay
            .result_summary
            .confirmed(replay.receipt_id)
            .is_some_and(|r| r.matches(batch))
}

fn uncertain(value: &Value) -> bool {
    [value, &value["error"], &value["error"]["details"]]
        .iter()
        .any(|part| part["commit_state"] == "unknown")
}

fn rejected(status: StatusCode, code: &str) -> String {
    let subject = match code {
        "plan_changed" => "账单内容",
        "ledger_version_mismatch" => "账本",
        _ => return format!("{code} (HTTP {})", status.as_u16()),
    };
    format!("{subject}已发生变化，请重新预览后再导入（{code}，HTTP 409）\nft import prepare FILE...\nft import preview --preparation-id ID --map s1=12 --map s2=34")
}

pub(crate) async fn confirm_import(
    client: &Client,
    base: &str,
    token: &str,
    batch: &str,
    key: Option<String>,
) -> Result<Value, String> {
    crate::parse_preparation_id(batch)?;
    let key = key.unwrap_or_else(|| format!("import-confirm-{batch}"));
    if key.trim() != key
        || key.is_empty()
        || key.len() > 255
        || !key.bytes().all(|b| b.is_ascii_graphic() || b == b' ')
    {
        return Err("invalid_idempotency_key".into());
    }
    let result = client
        .post(format!("{base}/api/v1/cash-import/batches/{batch}/confirm"))
        .bearer_auth(token)
        .header("idempotency-key", &key)
        .json(&ft_contracts::ImportConfirm {})
        .send()
        .await;
    if let Ok(response) = result {
        let status = response.status();
        if let Ok(value) = response.json::<Value>().await {
            if status.is_success() && valid_confirmation(&value, batch) {
                return Ok(value);
            }
            if let Some(code) = value["error"]["code"].as_str().filter(|c| safe_code(c)) {
                if status.is_client_error()
                    && status != StatusCode::REQUEST_TIMEOUT
                    && !uncertain(&value)
                    && code != "result_unknown"
                {
                    return Err(rejected(status, code));
                }
            }
        }
    }

    // 请求已发出，只有同一用户、工作区与批次的原收据能证明提交结果。
    let lookup = client
        .get(format!("{base}/api/v1/cash-mutations/receipts/by-key"))
        .bearer_auth(token)
        .query(&[("key", &key)])
        .send()
        .await;
    if let Ok(response) = lookup {
        if response.status().is_success() {
            let saved = response
                .json::<Value>()
                .await
                .ok()
                .filter(receipt_object)
                .and_then(|value| Lookup::deserialize(value).ok());
            if let Some(saved) = saved {
                if let Some(result) = saved
                    .result_summary
                    .confirmed(saved.receipt_id)
                    .filter(|r| !saved.request_digest.is_empty() && r.matches(batch))
                {
                    return Ok(json!({
                        "receipt_id":result.receipt_id, "batch_id":result.batch_id,
                        "inserted":result.inserted, "updated":result.updated, "drafts":result.drafts, "ledger_seq":result.ledger_seq
                    }));
                }
            }
        }
    }
    print_value(&json!({"error": {
        "code":"result_unknown", "commit_state":"unknown",
        "batch_id":batch, "operation_id":key
    }}))?;
    Err("导入结果未知，请用原批次 ID 和操作键再次执行 ft import confirm".into())
}
