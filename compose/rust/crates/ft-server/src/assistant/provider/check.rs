use super::*;
async fn read(mut reply: reqwest::Response) -> FtResult<Vec<u8>> {
    let mut body = Vec::new();
    while let Some(chunk) = reply.chunk().await.map_err(|_| unavailable())? {
        if body.len() + chunk.len() > 65536 {
            return Err(unavailable());
        }
        body.extend_from_slice(&chunk);
    }
    Ok(body)
}

pub(crate) async fn self_check(
    state: &AppState,
    actor: &crate::admin::Operator,
    models: bool,
) -> FtResult<Value> {
    let service = Assistant::current(state)
        .await
        .map_err(|_| FtError::bad_request("system_setting_assistant_unavailable"))?;
    actor.recheck(state).await?;
    if models && service.full {
        return Ok(json!({"models":[],"message":"assistant_models_requires_base_address"}));
    }
    let endpoint = service.url(false, models);
    let start = std::time::Instant::now();
    let input = Input {
        payload: json!({"model":service.model,"messages":[{"role":"user","content":"Reply OK"}],"max_tokens":64}),
        compact: false,
        token: None,
    };
    let request = if models {
        service.http.get(endpoint.clone())
    } else {
        service
            .http
            .post(endpoint.clone())
            .json(&service.protocol.payload(&input.payload, false)?)
    };
    let mut status = None;
    let mut ok = false;
    let mut names = Vec::new();
    let message = match service
        .authorize(request)
        .timeout(Duration::from_secs(30))
        .send()
        .await
    {
        Err(e) => if e.is_timeout() {
            "timeout"
        } else if e.is_connect() {
            "connection_failed"
        } else {
            "network_error"
        }
        .to_owned(),
        Ok(reply) => {
            let code = reply.status();
            status = Some(code.as_u16());
            match read(reply).await {
                Err(_) => "response_unavailable".into(),
                Ok(body) if !code.is_success() => String::from_utf8_lossy(&body).into_owned(),
                Ok(body) => {
                    let data: Value = serde_json::from_slice(&body).unwrap_or_default();
                    if models {
                        let (list, label) = if service.protocol == Protocol::Gemini {
                            ("models", "name")
                        } else {
                            ("data", "id")
                        };
                        if let Some(rows) = data[list].as_array() {
                            names = rows
                                .iter()
                                .filter_map(|v| v[label].as_str()?.rsplit('/').next())
                                .filter(|s| !s.trim().is_empty() && !s.contains(&service.key))
                                .map(str::to_owned)
                                .collect();
                            names.sort();
                            names.dedup();
                            names.truncate(200);
                            String::new()
                        } else {
                            "assistant_models_invalid".into()
                        }
                    } else if let Ok(message) = response::decode(service.protocol, &input, &data) {
                        ok = true;
                        message["content"].as_str().unwrap_or_default().to_owned()
                    } else {
                        "invalid_response".into()
                    }
                }
            }
        }
    };
    actor.recheck(state).await?;
    let message: String = message
        .replace(&service.key, "[redacted]")
        .chars()
        .take(500)
        .collect();
    if models {
        Ok(json!({"models":names,"message":message}))
    } else {
        Ok(
            json!({"ok":ok,"protocol":service.name(),"model":service.model,"endpoint":endpoint.as_str(),
        "latency_ms":start.elapsed().as_millis(),"status":status,"message":message}),
        )
    }
}
