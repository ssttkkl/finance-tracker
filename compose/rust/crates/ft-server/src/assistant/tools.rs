//! 工具目录同时用于生成模型参数和检查模型输出。
use super::*;
pub(super) const V1: &str = "assistant-skills-v1";
pub(super) const V2: &str = "assistant-skills-v2";
pub(super) const V3: &str = "assistant-skills-v3";
pub(super) const RETIRED: &str = "read_tool_result";

pub(super) fn instructions(cap: &str) -> String {
    let count = match cap {
        V1 => 1,
        V2 => 2,
        V3 => 5,
        _ => return String::new(),
    };
    let mut text=String::from(" Use a listed skill when its description applies. If its instructions are missing from the visible history, call read_skill with that skill_id before using it, even if a summary mentions the skill. Read additional resources only as needed.");
    if cap != V1 {
        text.push_str(" The default response includes a resource manifest. You may run listed executable resources directly.")
    }
    if cap == V3 {
        text.push_str(" Use a registered workflow script for common ledger tasks. Use ft-api before writing custom ledger code.")
    }
    text.push_str(" Attach files only through send_file with a reference returned by a completed script.\nAvailable skills:\n");
    text.push_str(&[
        "- ledger-analysis-export: Use for ledger reports and file exports.",
        "- ft-api: Use when writing read-only ledger scripts. Documents the ft API, its data and errors.",
        "- ledger-record: Use to prepare one ledger record for the user to review and confirm.",
        "- ledger-transactions: Use to find ledger transactions, inspect details, or look up accounts and categories.",
        "- ledger-summary: Use to answer income and expense totals by period, category, account, or currency.",
    ][..count].join("\n"));
    text
}

pub(super) fn catalog(cap: &str) -> Vec<Value> {
    let mut tools = Vec::new();
    let mut add = |name: &str, description: &str, fields: &[&str], required: &[&str]| {
        let mut props = json!({});
        for field in fields {
            props[*field] =
                json!({"type":match *field{"input"=>"object","limit"=>"integer",_=>"string"}});
        }
        let mut schema = json!({"type":"object","additionalProperties":false,"properties":props,"required":required});
        if name == "run_script" && cap != V1 {
            schema["oneOf"] = json!([
                {"required":["code"],"not":{"anyOf":[{"required":["resource"]},{"required":["skill_id"]}]}},
                {"required":["skill_id","resource"],"not":{"required":["code"]}}
            ]);
        }
        tools.push(json!({"type":"function","function":{"name":name,"description":description,"parameters":schema}}));
    };
    if cap != V3 {
        let mut query = vec![
            "date_from",
            "date_to",
            "account_id",
            "counterparty",
            "category_id",
            "currency",
            "amount_min",
            "amount_max",
            "economic_type",
            "time_zone_id",
        ];
        add(
            "list_accounts",
            "List workspace cash, loan and lend accounts.",
            &[],
            &[],
        );
        add("list_categories", "List workspace categories.", &[], &[]);
        add(
            "summarize_transactions",
            "Summarize matching transactions by month and currency.",
            &query,
            &[],
        );
        query.extend(["cursor", "limit"]);
        add(
            "list_transactions",
            "Read one transaction page. Use the returned cursor for more.",
            &query,
            &[],
        );
        add(
            "get_transaction",
            "Read a transaction and its constituent records.",
            &["projection_id"],
            &["projection_id"],
        );
        let fields = [
            "account_id",
            "amount",
            "currency",
            "occurred_at",
            "record_type",
            "record_subtype",
            "counterparty",
            "note",
            "category_id",
        ];
        add("create_transaction","Present a draft for user confirmation. Use a nonnegative exact decimal string, an ISO-8601 timestamp with offset and consumption or income for record_type.",&fields,&fields[..5]);
    }
    if !cap.is_empty() {
        add(
            "read_skill",
            "Read a built-in skill or one of its registered resources.",
            &["skill_id", "resource"],
            &["skill_id"],
        );
        if cap == V1 {
            add(
                "run_script",
                "Run a JavaScript function body on the device with read-only ledger access.",
                &["code", "input"],
                &["code"],
            );
        } else {
            add("run_script","Supply code or an executable skill resource to run on the device. Discover APIs and executable paths with read_skill.",&["code","input","skill_id","resource"],&[]);
        }
        add(
            "send_file",
            "Attach a versioned file reference returned by a successful script.",
            &["file_ref"],
            &["file_ref"],
        );
    }
    tools
}

pub(super) fn call<'a>(calls: &'a Value, catalog: &[Value], history: bool) -> FtResult<&'a str> {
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
    if history && name == RETIRED {
        return Ok(name);
    }
    let tool = catalog
        .iter()
        .find(|t| t["function"]["name"] == name)
        .ok_or_else(invalid)?;
    if !history {
        let args: serde_json::Map<String, Value> =
            serde_json::from_str(args).map_err(|_| invalid())?;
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
                Some("integer") => value.as_i64().is_some_and(|n| i32::try_from(n).is_ok()),
                Some("object") => value.is_object(),
                _ => false,
            };
            if !valid {
                return Err(invalid());
            }
        }
    }
    Ok(name)
}
