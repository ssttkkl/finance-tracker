//! 工具目录同时用于生成模型参数和检查模型输出。
use super::*;
pub(super) const V3: &str = "assistant-skills-v3";

pub(super) const INSTRUCTIONS: &str = " Use a listed skill when its description applies. If its instructions are missing from the visible history, call read_skill with that skill_id before using it, even if a summary mentions the skill. Read additional resources only as needed. The default response includes a resource manifest. You may run listed executable resources directly. Use a registered workflow script for common ledger tasks. Use ft-api before writing custom ledger code. Attach files only through send_file with a reference returned by a completed script.
Available skills:
- ledger-analysis-export: Use for ledger reports and file exports.
- ft-api: Use when writing read-only ledger scripts. Documents the ft API, its data and errors.
- ledger-record: Use to prepare one ledger record for the user to review and confirm.
- ledger-transactions: Use to find ledger transactions, inspect details, or look up accounts and categories.
- ledger-summary: Use to answer income and expense totals by period, category, account, or currency.";

pub(super) fn catalog() -> Vec<Value> {
    let mut tools = Vec::new();
    let mut add = |name: &str, description: &str, fields: &[&str], required: &[&str]| {
        let mut props = json!({});
        for field in fields {
            props[*field] = json!({"type":match *field{"input"=>"object",_=>"string"}});
        }
        let mut schema = json!({"type":"object","additionalProperties":false,"properties":props,"required":required});
        if name == "run_script" {
            schema["oneOf"] = json!([
                {"required":["code"],"not":{"anyOf":[{"required":["resource"]},{"required":["skill_id"]}]}},
                {"required":["skill_id","resource"],"not":{"required":["code"]}}
            ]);
        }
        tools.push(json!({"type":"function","function":{"name":name,"description":description,"parameters":schema}}));
    };
    add(
        "read_skill",
        "Read a built-in skill or one of its registered resources.",
        &["skill_id", "resource"],
        &["skill_id"],
    );
    add("run_script","Supply code or an executable skill resource to run on the device. Discover APIs and executable paths with read_skill.",&["code","input","skill_id","resource"],&[]);
    add(
        "send_file",
        "Attach a versioned file reference returned by a successful script.",
        &["file_ref"],
        &["file_ref"],
    );
    tools
}

pub(super) fn call<'a>(calls: &'a Value, catalog: &[Value]) -> FtResult<&'a str> {
    let [call] = calls.as_array().ok_or_else(invalid)?.as_slice() else {
        return Err(invalid());
    };
    request::keys(call, &["id", "type", "function"])?;
    let id = call["id"].as_str().ok_or_else(invalid)?;
    if call["type"] != "function" {
        return Err(invalid());
    }
    let f = &call["function"];
    request::keys(f, &["name", "arguments"])?;
    let name = f["name"].as_str().ok_or_else(invalid)?;
    let args = f["arguments"].as_str().ok_or_else(invalid)?;
    let tool = catalog
        .iter()
        .find(|t| t["function"]["name"] == name)
        .ok_or_else(invalid)?;
    let args: serde_json::Map<String, Value> = serde_json::from_str(args).map_err(|_| invalid())?;
    let schema = &tool["function"]["parameters"];
    if id.trim().is_empty()
        || !schema["required"]
            .as_array()
            .ok_or_else(invalid)?
            .iter()
            .all(|key| key.as_str().is_some_and(|key| args.contains_key(key)))
    {
        return Err(invalid());
    }
    if schema.get("oneOf").is_some()
        && !matches!(
            (
                args.contains_key("code"),
                args.contains_key("skill_id"),
                args.contains_key("resource")
            ),
            (true, false, false) | (false, true, true)
        )
    {
        return Err(invalid());
    }
    for (key, value) in args {
        let valid = match schema["properties"][&key]["type"].as_str() {
            Some("string") => value.is_string(),
            Some("object") => value.is_object(),
            _ => false,
        };
        if !valid {
            return Err(invalid());
        }
    }
    Ok(id)
}
