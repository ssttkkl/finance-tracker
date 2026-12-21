use crate::{
    cash::receipt::{receipt_request, rejection},
    import::Failure,
};
use reqwest::Client;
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

pub(crate) async fn confirm_import(
    client: &Client,
    base: &str,
    token: &str,
    batch: &str,
    key: Option<String>,
) -> Result<Value, Failure> {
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
            if let Some(code) = rejection(status, &value) {
                return Err(Failure::rejected(code, &value["error"]["details"]));
            }
        }
    }

    // 请求已发出，只有同一用户、工作区与批次的原收据能证明提交结果。
    let lookup = receipt_request(client, base, token, &key).send().await;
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
    Err(Failure::Unknown {
        batch: batch.into(),
        operation: key,
    })
}
