use crate::maintenance::{safe_code, Output};
use reqwest::{Client, RequestBuilder, Response, StatusCode};
use serde_json::{json, Value};

// 只有明确拒绝才结束本次写入。任意一层的未知状态都优先于错误码。
pub(crate) fn rejection(status: StatusCode, body: &Value) -> Option<&str> {
    if !status.is_client_error() || status == StatusCode::REQUEST_TIMEOUT {
        return None;
    }
    let error = &body["error"];
    let code = error["code"]
        .as_str()
        .filter(|code| safe_code(code) && *code != "result_unknown")?;
    let mut explicit = false;
    for part in [body, error, &error["details"]] {
        if part.get("receipt_id").is_some() || part.get("committed").is_some_and(|v| v != false) {
            return None;
        }
        if let Some(state) = part.get("commit_state") {
            if state != "not_committed" {
                return None;
            }
            explicit = true;
        }
    }
    // 权限与版本校验发生在写入之前，其他拒绝必须由服务端明确给出未提交状态。
    let refused = matches!(
        (status.as_u16(), code),
        (401 | 403, _)
            | (
                409,
                "plan_changed"
                    | "ledger_version_mismatch"
                    | "record_changed"
                    | "issue_changed"
                    | "relation_context_changed"
            )
            | (410, "plan_expired" | "import_batch_expired")
    );
    (explicit || refused).then_some(code)
}

async fn read_response<T>(
    response: Result<Response, reqwest::Error>,
    decode: &impl Fn(Value) -> Option<T>,
) -> Result<Option<T>, Value> {
    let Ok(response) = response else {
        return Ok(None);
    };
    let status = response.status();
    let Ok(body) = response.json::<Value>().await else {
        return Ok(None);
    };
    if let Some(code) = rejection(status, &body) {
        return Err(json!({"code":code, "status":status.as_u16(), "commit_state":"not_committed"}));
    }
    if !status.is_success()
        || !body.is_object()
        || body.get("error").is_some()
        || body.get("commit_state").is_some()
    {
        return Ok(None);
    }
    Ok(decode(body))
}

pub(crate) fn receipt_request(
    client: &Client,
    base: &str,
    token: &str,
    key: &str,
) -> RequestBuilder {
    client
        .get(format!("{base}/api/v1/cash-mutations/receipts/by-key"))
        .bearer_auth(token)
        .query(&[("key", key)])
}

impl Output<'_> {
    pub(crate) async fn submit_cash<T>(
        &self,
        request: RequestBuilder,
        decode: impl Fn(Value) -> Option<T>,
    ) -> Result<(String, T), String> {
        let Some(token) = self.state.token.as_deref() else {
            return self.fail(json!({"code":"authentication_required"}));
        };
        let key = uuid::Uuid::new_v4().to_string();
        let response = request
            .bearer_auth(token)
            .header("idempotency-key", &key)
            .send()
            .await;
        match read_response(response, &decode).await {
            Ok(Some(receipt)) => return Ok((key, receipt)),
            Err(mut error) => {
                error["operation_id"] = json!(key);
                return self.fail(error);
            }
            Ok(None) => {}
        }

        // 查询被拒绝只说明读不到收据，不能证明第一次提交失败。
        let lookup = receipt_request(self.client, self.base, token, &key)
            .send()
            .await;
        if let Ok(Some(receipt)) = read_response(lookup, &decode).await {
            return Ok((key, receipt));
        }
        if !self.machine {
            return Err(format!(
                "写入结果未知，操作 ID 为 {key}。请先查看最新收支，避免重复记账。"
            ));
        }
        self.fail(json!({"code":"result_unknown","commit_state":"unknown","operation_id":key}))
    }
}

#[test]
fn rejection_requires_consistent_proof() {
    let status = StatusCode::CONFLICT;
    let mut body = json!({"error":{"code":"proxy_error"}});
    assert_eq!(rejection(status, &body), None);
    body["commit_state"] = json!("not_committed");
    assert_eq!(rejection(status, &body), Some("proxy_error"));
    assert_eq!(rejection(StatusCode::REQUEST_TIMEOUT, &body), None);
    for details in [
        json!({"receipt_id":"r"}),
        json!({"committed":true}),
        json!({"commit_state":"unknown"}),
    ] {
        body["error"]["details"] = details;
        assert_eq!(rejection(status, &body), None);
    }
}
