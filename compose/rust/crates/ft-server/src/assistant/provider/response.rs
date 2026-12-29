use super::*;

impl Answer {
    fn call(&mut self, id: &Value, name: &Value, arguments: Option<&Value>) -> FtResult<()> {
        if self.tool {
            return Err(unavailable());
        }
        self.tool = true;
        self.id = id
            .as_str()
            .map(str::to_owned)
            .unwrap_or_else(|| format!("call_{}", uuid::Uuid::new_v4().simple()));
        self.name = name.as_str().ok_or_else(unavailable)?.to_owned();
        if let Some(args) = arguments {
            if !args.is_object() {
                return Err(unavailable());
            }
            self.arguments = args.to_string()
        }
        Ok(())
    }

    fn anthropic_block(&mut self, block: &Value, partial: bool) -> FtResult<()> {
        match block["type"].as_str() {
            Some("text") => self
                .text
                .push_str(block["text"].as_str().ok_or_else(unavailable)?),
            Some("tool_use") if block["id"].is_string() => self.call(
                &block["id"],
                &block["name"],
                (!partial).then_some(&block["input"]),
            )?,
            _ => return Err(unavailable()),
        }
        Ok(())
    }

    fn anthropic_end(&mut self, reason: &Value) -> FtResult<()> {
        self.finish = match reason.as_str() {
            Some("tool_use") if self.tool => json!("tool_calls"),
            Some("end_turn" | "stop_sequence") if !self.tool => json!("stop"),
            _ => return Err(unavailable()),
        };
        Ok(())
    }

    fn gemini(&mut self, frame: &Value) -> FtResult<()> {
        let [candidate] = frame["candidates"]
            .as_array()
            .ok_or_else(unavailable)?
            .as_slice()
        else {
            return Err(unavailable());
        };
        if let Some(parts) = candidate["content"]["parts"].as_array() {
            for part in parts {
                if part["thought"] == true {
                    continue;
                }
                if let Some(call) = part.get("functionCall") {
                    self.call(&call["id"], &call["name"], Some(&call["args"]))?;
                } else {
                    self.text
                        .push_str(part["text"].as_str().ok_or_else(unavailable)?);
                }
            }
        }
        if let Some(reason) = candidate.get("finishReason") {
            if reason != "STOP" {
                return Err(unavailable());
            }
            self.finish = json!(if self.tool { "tool_calls" } else { "stop" });
        }
        Ok(())
    }

    // 仅接收到各协议声明的结束事件才允许交付工具调用。
    pub(super) fn frame(&mut self, protocol: Protocol, frame: &Value) -> FtResult<bool> {
        if frame.get("error").is_some() {
            return Err(if self.text.is_empty() && !self.tool && overflow(frame) {
                FtError::bad_request(OVERFLOW)
            } else {
                unavailable()
            });
        }
        match protocol {
            Protocol::OpenAi => {
                self.push(frame)?;
            }
            Protocol::Gemini => {
                self.gemini(frame)?;
                return Ok(!self.finish.is_null());
            }
            Protocol::Anthropic => match frame["type"].as_str() {
                Some("message_stop") => return Ok(!self.finish.is_null()),
                _ if !self.finish.is_null() => return Err(unavailable()),
                Some("message_start" | "content_block_stop" | "ping") => {}
                Some("content_block_start") => {
                    self.anthropic_block(&frame["content_block"], true)?
                }
                Some("content_block_delta") => {
                    let d = &frame["delta"];
                    match d["type"].as_str() {
                        Some("text_delta") => self
                            .text
                            .push_str(d["text"].as_str().ok_or_else(unavailable)?),
                        Some("input_json_delta") if self.tool => self
                            .arguments
                            .push_str(d["partial_json"].as_str().ok_or_else(unavailable)?),
                        _ => return Err(unavailable()),
                    }
                }
                Some("message_delta") => self.anthropic_end(&frame["delta"]["stop_reason"])?,
                _ => return Err(unavailable()),
            },
        }
        Ok(false)
    }
}

pub(super) fn decode(protocol: Protocol, input: &Input, result: &Value) -> FtResult<Value> {
    let mut answer = Answer::default();
    match protocol {
        Protocol::OpenAi => {
            let [choice] = result["choices"]
                .as_array()
                .ok_or_else(unavailable)?
                .as_slice()
            else {
                return Err(unavailable());
            };
            return checked(input, choice["message"].clone(), &choice["finish_reason"]);
        }
        Protocol::Gemini => answer.gemini(result)?,
        Protocol::Anthropic => {
            for block in result["content"].as_array().ok_or_else(unavailable)? {
                answer.anthropic_block(block, false)?;
            }
            answer.anthropic_end(&result["stop_reason"])?;
        }
    }
    answer.finish(input)
}
