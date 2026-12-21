use super::*;

fn load(overrides: &[(&str, &str)]) -> FtResult<Arc<Assistant>> {
    Assistant::load(|key| {
        Ok(overrides
            .iter()
            .copied()
            .chain([
                (
                    "FT_ASSISTANT_COMPLETIONS_URL",
                    "https://example.invalid/chat",
                ),
                ("FT_ASSISTANT_MODEL", "test"),
                ("FT_ASSISTANT_API_KEY", "test-key"),
            ])
            .find(|(k, _)| k == &key)
            .map(|(_, v)| v.to_owned()))
    })?
    .ok_or_else(unavailable)
}

#[test]
fn invalid_configuration_fails_closed() {
    assert!(Assistant::load(|_| Ok(None)).unwrap().is_none());
    for url in [
        "http://host",
        "https://u@host",
        "https://host?a",
        "https://host#path",
        "https:///host",
    ] {
        assert!(load(&[("FT_ASSISTANT_COMPLETIONS_URL", url)]).is_err())
    }
    for field in [
        ("FT_ASSISTANT_MODEL", " "),
        ("FT_ASSISTANT_API_KEY", "bad\nvalue"),
        ("FT_ASSISTANT_ROUND_SIGNING_KEY", "short"),
        ("FT_ASSISTANT_CONTEXT_WINDOW_TOKENS", "131072"),
        ("FT_ASSISTANT_MAX_OUTPUT_TOKENS", "0"),
    ] {
        assert!(load(&[field]).is_err())
    }
    assert!(load(&[
        ("FT_ASSISTANT_CONTEXT_WINDOW_TOKENS", "8192"),
        ("FT_ASSISTANT_MAX_OUTPUT_TOKENS", "100")
    ])
    .is_err());
    let service = load(&[]).unwrap();
    assert!(service.policy["triggerTokens"].is_null());
    assert!(service.policy["retainTokens"].is_null());
}

#[test]
fn round_is_stable_across_midnight_and_scoped_to_the_question() {
    let service = load(&[]).unwrap();
    let time = "2026-03-01T15:59:58Z"
        .parse::<chrono::DateTime<chrono::Utc>>()
        .unwrap();
    let device = json!({"time_zone_id":"Asia/Shanghai","language_tag":"zh-CN","round_id":"1234567890abcdef"});
    let resolve = |d: &Value, u: &str, w: &str, q: &str, seconds| {
        context::resolve(
            &service.signing,
            d,
            u,
            w,
            Some(q),
            time + chrono::Duration::seconds(seconds),
        )
    };
    let initial = resolve(&device, "alice", "one", "hello", 0).unwrap();
    assert!(initial.0.contains("2026-03-01"));
    assert!(resolve(&device, "alice", "one", "hello", 10)
        .unwrap()
        .0
        .contains("2026-03-02"));
    let mut replay = device;
    replay["round_token"] = json!(initial.1);
    assert_eq!(
        initial,
        resolve(&replay, "alice", "one", "hello", 10).unwrap()
    );
    for (u, w, q, delta) in [
        ("bob", "one", "hello", 10),
        ("alice", "two", "hello", 10),
        ("alice", "one", "changed", 10),
        ("alice", "one", "hello", -1),
    ] {
        assert_eq!(
            resolve(&replay, u, w, q, delta).unwrap_err().code,
            "assistant_round_context_invalid"
        );
    }
    replay["time_zone_id"] = json!("UTC");
    assert!(resolve(&replay, "alice", "one", "hello", 10).is_err());
}

#[test]
fn tools_match_capability_and_script_requires_one_source() {
    for (cap, n) in [("", 6), (tools::V1, 9), (tools::V2, 9), (tools::V3, 3)] {
        assert_eq!(tools::catalog(cap).len(), n);
    }
    let catalog = tools::catalog(tools::V3);
    let valid = |name: &str, args: Value| {
        tools::call(&json!([{"id":"call","type":"function","function":{"name":name,"arguments":args.to_string()}}]),&catalog,false).is_ok()
    };
    assert!(valid("run_script", json!({"code":"return 1"})));
    assert!(valid(
        "run_script",
        json!({"skill_id":"ledger-record","resource":"draft.js","input":{}})
    ));
    for args in [
        json!({}),
        json!({"code":"test","skill_id":"x"}),
        json!({"code":"test","input":1}),
        json!({"resource":"x"}),
        json!({"code":"x","extra":true}),
    ] {
        assert!(!valid("run_script", args));
    }
    assert!(!valid("list_accounts", json!({})));
}

#[test]
fn compaction_has_no_tools_and_filters_retired_calls() {
    let service = load(&[]).unwrap();
    let mut body = json!({"purpose":"compaction","context_version":1,"capabilities":[tools::V3],"messages":[
        {"role":"assistant","content":"result:a:1","tool_calls":[{"id":"legacy","type":"function","function":{"name":"read_tool_result","arguments":"{}"}}]},
        {"role":"tool","tool_call_id":"legacy","content":"old text"},
        {"role":"user","content":"continue"}]});
    let request = request::prepare(&service, body.clone(), "u", "w").unwrap();
    assert!(request.compact);
    assert!(request.payload.get("tools").is_none());
    assert_eq!(
        request.payload["messages"][1],
        json!({"role":"assistant","content":"[earlier result]"})
    );
    assert_eq!(request.payload["messages"].as_array().unwrap().len(), 4);
    body["context"] = json!({});
    assert!(request::prepare(&service, body, "u", "w").is_err());
}
