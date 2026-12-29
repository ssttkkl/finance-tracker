use crate::{
    cash::receipt::{receipt_request, rejection},
    import::Failure,
};
use reqwest::Client;
use serde_json::Value;

fn valid_confirmation(value: &Value, batch: &str) -> bool {
    ft_contracts::ImportReceipt::decode(value, batch)
        .is_some_and(|r| uuid::Uuid::parse_str(&r.receipt_id).is_ok())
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
    let receipt = match lookup {
        Ok(response) if response.status().is_success() => response.json::<Value>().await.ok(),
        _ => None,
    };
    if let Some(value) = receipt.filter(|value| valid_confirmation(value, batch)) {
        return Ok(value);
    }
    Err(Failure::Unknown {
        batch: batch.into(),
        operation: key,
    })
}
