use super::request::Input;
use super::*;
use axum::response::sse::{Event, Sse};
use std::{convert::Infallible, time::Duration};
use tokio::sync::mpsc;
use tokio_stream::wrappers::ReceiverStream;

const OVERFLOW: &str = "assistant_provider_context_overflow";
type Sender = mpsc::Sender<Result<Event, Infallible>>;

fn overflow(value: &Value) -> bool {
    let e = value.get("error").unwrap_or(value);
    let code = e["code"].as_str().unwrap_or_default().to_ascii_lowercase();
    let msg = e["message"]
        .as_str()
        .unwrap_or_default()
        .to_ascii_lowercase();
    matches!(
        code.as_str(),
        "context_length_exceeded" | "context_window_exceeded" | "max_context_length_exceeded"
    ) || [
        "this model's maximum context length is ",
        "maximum context length exceeded",
        "context window exceeded",
        "context length exceeded",
        "input token exceed the limit",
    ]
    .iter()
    .any(|s| msg.starts_with(s))
}

async fn read_json(mut response: reqwest::Response, limit: usize) -> FtResult<Value> {
    let mut bytes = Vec::new();
    while let Some(chunk) = response.chunk().await.map_err(|_| unavailable())? {
        if bytes.len() + chunk.len() > limit {
            return Err(unavailable());
        }
        bytes.extend_from_slice(&chunk);
    }
    serde_json::from_slice(&bytes).map_err(|_| unavailable())
}

async fn post(service: &Assistant, input: &Input, stream: bool) -> FtResult<reqwest::Response> {
    let response = service
        .http
        .post(service.endpoint.clone())
        .bearer_auth(&service.key)
        .timeout(Duration::from_secs(if stream { 60 } else { 45 }))
        .header(
            "Accept",
            if stream {
                "text/event-stream"
            } else {
                "application/json"
            },
        )
        .json(&input.payload)
        .send()
        .await
        .map_err(|_| unavailable())?;
    match response.status().as_u16() {
        200..=299 => Ok(response),
        400 | 413 | 422 => {
            if !overflow(&read_json(response, 16 * 1024).await?) {
                return Err(unavailable());
            }
            Err(FtError::bad_request(if input.compact {
                "assistant_context_too_large"
            } else {
                OVERFLOW
            }))
        }
        _ => Err(unavailable()),
    }
}

fn checked(input: &Input, mut message: Value, finish: &Value) -> FtResult<Value> {
    if message["role"] != "assistant" {
        return Err(unavailable());
    }
    let content = &message["content"];
    let text = content.as_str().filter(|t| !t.trim().is_empty());
    if input.compact {
        let summary = text
            .filter(|s| s.len() <= 24 * 1024)
            .ok_or_else(unavailable)?;
        if finish != "stop"
            || (!message["tool_calls"].is_null() && message["tool_calls"] != json!([]))
        {
            return Err(unavailable());
        }
        return Ok(json!({"summary":summary}));
    }
    if let Some(calls) = message.get("tool_calls") {
        if finish != "tool_calls" || !(content.is_string() || content.is_null()) {
            return Err(unavailable());
        }
        tools::call(
            calls,
            input.payload["tools"].as_array().ok_or_else(unavailable)?,
            false,
        )
        .map_err(|_| unavailable())?;
    } else if finish != "stop" || text.is_none() {
        return Err(unavailable());
    }
    message
        .as_object_mut()
        .ok_or_else(unavailable)?
        .retain(|key, _| matches!(key.as_str(), "role" | "content" | "tool_calls"));
    Ok(message)
}

pub(super) async fn complete(service: &Assistant, input: &Input) -> FtResult<Value> {
    let result = read_json(post(service, input, false).await?, LIMIT).await?;
    let [choice] = result["choices"]
        .as_array()
        .ok_or_else(unavailable)?
        .as_slice()
    else {
        return Err(unavailable());
    };
    checked(input, choice["message"].clone(), &choice["finish_reason"])
}

async fn send(tx: &Sender, kind: &str, value: Value) -> FtResult<()> {
    let event = Event::default()
        .json_data(json!({"type":kind,"value":value}))
        .map_err(|_| unavailable())?;
    tx.send(Ok(event)).await.map_err(|_| unavailable())
}

#[derive(Default)]
struct Answer {
    text: String,
    tool: bool,
    id: String,
    name: String,
    arguments: String,
    finish: Value,
}

fn fragment(v: &Value) -> FtResult<&str> {
    if v.is_null() {
        Ok("")
    } else {
        v.as_str().ok_or_else(unavailable)
    }
}

impl Answer {
    fn push<'a>(&mut self, frame: &'a Value) -> FtResult<&'a str> {
        if frame.get("error").is_some() {
            if self.text.is_empty() && !self.tool && self.finish.is_null() && overflow(frame) {
                return Err(FtError::bad_request(OVERFLOW));
            }
            return Err(unavailable());
        }
        let choices = frame["choices"].as_array().ok_or_else(unavailable)?;
        if choices.is_empty() {
            return Ok("");
        }
        let [choice] = choices.as_slice() else {
            return Err(unavailable());
        };
        let delta = &choice["delta"];
        if !self.finish.is_null()
            || !delta.is_object()
            || (!delta["role"].is_null() && delta["role"] != "assistant")
        {
            return Err(unavailable());
        }
        let text = fragment(&delta["content"])?;
        self.text.push_str(text);
        if !delta["tool_calls"].is_null() {
            let [call] = delta["tool_calls"]
                .as_array()
                .ok_or_else(unavailable)?
                .as_slice()
            else {
                return Err(unavailable());
            };
            if call["index"] != 0 || (!call["type"].is_null() && call["type"] != "function") {
                return Err(unavailable());
            }
            self.tool = true;
            self.id.push_str(fragment(&call["id"])?);
            self.name.push_str(fragment(&call["function"]["name"])?);
            self.arguments
                .push_str(fragment(&call["function"]["arguments"])?);
        }
        self.finish = choice["finish_reason"].clone();
        Ok(text)
    }

    fn finish(self, input: &Input) -> FtResult<Value> {
        let mut message = json!({"role":"assistant","content":self.text});
        if self.tool {
            message["tool_calls"] = json!([{"id":self.id,"type":"function","function":{"name":self.name,"arguments":self.arguments}}]);
        }
        checked(input, message, &self.finish)
    }
}

async fn read_stream(
    service: &Assistant,
    input: &mut Input,
    tx: &Sender,
    state: &AppState,
    access: &WorkspaceAccess,
) -> FtResult<Value> {
    input.payload["stream"] = json!(true);
    let mut response = post(service, input, true).await?;
    let mut answer = Answer::default();
    let mut line = Vec::new();
    let mut remaining = LIMIT;

    while let Some(chunk) = response.chunk().await.map_err(|_| unavailable())? {
        remaining = remaining.checked_sub(chunk.len()).ok_or_else(unavailable)?;
        let mut authorized = false;
        for part in chunk.split_inclusive(|&b| b == b'\n') {
            line.extend_from_slice(part);
            if !part.ends_with(b"\n") {
                continue;
            }
            let raw = std::str::from_utf8(&line).map_err(|_| unavailable())?;
            if let Some(payload) = raw.strip_prefix("data:") {
                if payload.trim() == "[DONE]" {
                    access.recheck_read(state).await?;
                    return answer.finish(input);
                }
                let frame = serde_json::from_str(payload).map_err(|_| unavailable())?;
                let text = answer.push(&frame)?;
                if !text.is_empty() {
                    if !authorized {
                        access.recheck_read(state).await?;
                        authorized = true;
                    }
                    send(tx, "text", json!(text)).await?;
                }
            }
            line.clear();
        }
    }
    Err(unavailable())
}

pub(super) fn stream(
    state: AppState,
    access: WorkspaceAccess,
    service: Arc<Assistant>,
    mut input: Input,
) -> Response {
    let (tx, rx) = mpsc::channel(8);
    tokio::spawn(async move {
        let result = tokio::select! {
            _=tx.closed()=>return,
            result=read_stream(&service,&mut input,&tx,&state,&access)=>result,
        };
        let _ = match result {
            Ok(message) => send(&tx, "complete", message).await,
            Err(error) => {
                send(
                    &tx,
                    "error",
                    json!(if error.code == OVERFLOW {
                        OVERFLOW
                    } else {
                        "assistant_unavailable"
                    }),
                )
                .await
            }
        };
    });
    Sse::new(ReceiverStream::new(rx)).into_response()
}
