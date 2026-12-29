//! 将不同上游的输入和响应统一到 v3 的消息及工具合同。
use super::*;
use reqwest::{RequestBuilder, Url};

impl Assistant {
    pub(super) fn name(&self) -> &'static str {
        match self.protocol {
            Protocol::OpenAi => "openai",
            Protocol::Anthropic => "anthropic",
            Protocol::Gemini => "gemini",
        }
    }
    pub(super) fn url(&self, stream: bool, models: bool) -> Url {
        let mut url = self.endpoint.clone();
        if self.full {
            return url;
        }
        let base = url.path().trim_end_matches('/');
        let prefix = if self.protocol == Protocol::Anthropic && !base.ends_with("/v1") {
            format!("{base}/v1")
        } else {
            base.to_owned()
        };
        let path = if models {
            "models".to_owned()
        } else {
            match self.protocol {
                Protocol::OpenAi => "chat/completions".into(),
                Protocol::Anthropic => "messages".into(),
                Protocol::Gemini => format!(
                    "models/{}:{}",
                    self.model,
                    if stream {
                        "streamGenerateContent"
                    } else {
                        "generateContent"
                    }
                ),
            }
        };
        url.set_path(&format!("{prefix}/{path}"));
        if self.protocol == Protocol::Gemini {
            url.set_query(if models {
                Some("pageSize=1000")
            } else if stream {
                Some("alt=sse")
            } else {
                None
            });
        }
        url
    }
    pub(super) fn authorize(&self, request: RequestBuilder) -> RequestBuilder {
        match self.protocol {
            Protocol::OpenAi => request.bearer_auth(&self.key),
            Protocol::Anthropic => request
                .header("x-api-key", &self.key)
                .header("anthropic-version", "2023-06-01"),
            Protocol::Gemini => request.header("x-goog-api-key", &self.key),
        }
    }
}
impl Protocol {
    pub(super) fn payload(self, input: &Value, stream: bool) -> FtResult<Value> {
        if self == Self::OpenAi {
            return Ok(input.clone());
        }
        let anthropic = self == Self::Anthropic;
        let mut messages = Vec::new();
        let mut result = if anthropic {
            json!({"model":input["model"],"stream":stream,"max_tokens":input["max_tokens"].as_i64().unwrap_or(4096)})
        } else {
            json!({})
        };
        let mut last_name = None;
        for item in input["messages"].as_array().ok_or_else(invalid)? {
            let role = item["role"].as_str().ok_or_else(invalid)?;
            let text = &item["content"];
            if role == "system" {
                if anthropic {
                    result["system"] = text.clone()
                } else {
                    result["systemInstruction"] = json!({"parts":[{"text":text}]})
                }
                continue;
            }
            let mut parts = Vec::new();
            if role == "tool" {
                let name = last_name.take().ok_or_else(invalid)?;
                parts.push(if anthropic {
                    json!({"type":"tool_result","tool_use_id":item["tool_call_id"],"content":text})
                } else {
                    json!({"functionResponse":{"name":name,"response":{"result":text}}})
                });
            } else {
                if text.as_str().is_some_and(|v| !v.is_empty()) {
                    parts.push(if anthropic {
                        json!({"type":"text","text":text})
                    } else {
                        json!({"text":text})
                    })
                }
                if let Some(call) = item["tool_calls"].get(0) {
                    let function = &call["function"];
                    let name = function["name"].as_str().ok_or_else(invalid)?;
                    let args: Value =
                        serde_json::from_str(function["arguments"].as_str().ok_or_else(invalid)?)
                            .map_err(|_| invalid())?;
                    last_name = Some(name);
                    parts.push(if anthropic {
                        json!({"type":"tool_use","id":call["id"],"name":name,"input":args})
                    } else {
                        json!({"functionCall":{"name":name,"args":args}})
                    });
                }
            }
            messages.push(if anthropic {
                json!({"role":if role=="assistant"{"assistant"}else{"user"},"content":parts})
            } else {
                json!({"role":if role=="assistant"{"model"}else{"user"},"parts":parts})
            });
        }
        result[if anthropic { "messages" } else { "contents" }] = Value::Array(messages);
        if let Some(tools) = input["tools"].as_array() {
            let declarations:Vec<_>=tools.iter().map(|t|{
                let f=&t["function"];
                if anthropic{json!({"name":f["name"],"description":f["description"],"input_schema":f["parameters"]})}
                else{json!({"name":f["name"],"description":f["description"],"parameters":f["parameters"]})}
            }).collect();
            result["tools"] = if anthropic {
                Value::Array(declarations)
            } else {
                json!([{"functionDeclarations":declarations}])
            };
        }
        if !anthropic && !input["max_tokens"].is_null() {
            result["generationConfig"] = json!({"maxOutputTokens":input["max_tokens"]})
        }
        Ok(result)
    }
}
