use super::*;

fn load(overrides: &[(&str, &str)]) -> FtResult<Arc<Assistant>> {
    Assistant::load(&Runtime::new(None)?, |key| {
        Ok(overrides
            .iter()
            .copied()
            .chain([
                ("assistant.protocol", "openai"),
                ("assistant.address", "https://example.invalid/chat"),
                ("assistant.model", "test"),
                ("assistant.api_key", "test-key"),
            ])
            .find(|(k, _)| k == &key)
            .map(|(_, v)| v.to_owned()))
    })
}

#[test]
fn invalid_configuration_fails_closed() {
    assert!(Assistant::load(&Runtime::new(None).unwrap(), |_| Ok(None)).is_err());
    for url in [
        "http://host",
        "https://u@host",
        "https://host?a",
        "https://host#path",
        "https:///host",
    ] {
        assert!(load(&[("assistant.address", url)]).is_err())
    }
    for field in [
        ("assistant.model", " "),
        ("assistant.api_key", "bad\nvalue"),
        ("assistant.round_signing_key", "short"),
        ("assistant.max_output_tokens", "0"),
    ] {
        assert!(load(&[field]).is_err())
    }
}

#[test]
fn insufficient_budget_only_disables_compression() {
    for fields in [
        vec![("assistant.context_window_tokens", "16384")],
        vec![
            ("assistant.context_window_tokens", "16384"),
            ("assistant.max_output_tokens", "1024"),
        ],
    ] {
        let service = load(&fields).unwrap();
        assert!(service.policy["triggerTokens"].is_null());
        assert!(service.policy["retainTokens"].is_null());
    }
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
    let catalog = tools::catalog();
    assert_eq!(catalog.len(), 3);
    let valid = |name: &str, args: Value| {
        tools::call(&json!([{"id":"call","type":"function","function":{"name":name,"arguments":args.to_string()}}]),&catalog).is_ok()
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
fn rejects_old_protocols_and_unversioned_history() {
    let service = load(&[]).unwrap();
    let messages = json!([{"role":"user","content":"continue"}]);
    for body in [
        messages.clone(),
        json!({"capabilities":["assistant-skills-v1"],"messages":messages}),
        json!({"capabilities":["assistant-skills-v2"],"context_version":1,"messages":messages}),
        json!({"capabilities":[tools::V3,"assistant-skills-v2"],"context_version":1,"messages":messages}),
        json!({"capabilities":[tools::V3],"messages":messages}),
        json!({"capabilities":[tools::V3],"context_version":2,"messages":messages}),
    ] {
        assert!(request::prepare(&service, body, "u", "w").is_err());
    }
}

#[test]
fn history_only_accepts_current_tools_even_during_compaction() {
    let service = load(&[]).unwrap();
    for name in [
        "read_tool_result",
        "create_transaction",
        "list_accounts",
        "get_transaction",
    ] {
        let mut body = json!({"context_version":1,"capabilities":[tools::V3],"messages":[
            {"role":"assistant","content":null,"tool_calls":[{"id":"old","type":"function","function":{"name":name,"arguments":"{}"}}]},
            {"role":"tool","tool_call_id":"old","content":"data"},
            {"role":"user","content":"continue"}]});
        assert!(request::prepare(&service, body.clone(), "u", "w").is_err());
        body["purpose"] = json!("compaction");
        assert!(request::prepare(&service, body, "u", "w").is_err());
    }
}

#[test]
fn history_rejects_detached_results_and_incomplete_calls() {
    let service = load(&[]).unwrap();
    let call = json!({"role":"assistant","tool_calls":[{"id":"read","type":"function",
        "function":{"name":"read_skill","arguments":r#"{"skill_id":"ledger-summary"}"#}}]});
    let wrong = json!({"role":"tool","tool_call_id":"other","content":"result"});
    let next = json!({"role":"user","content":"continue"});
    for messages in [
        json!([wrong]),
        json!([call]),
        json!([call, wrong]),
        json!([call, next]),
    ] {
        let body = json!({"context_version":1,"capabilities":[tools::V3],"messages":messages});
        assert!(request::prepare(&service, body, "u", "w").is_err());
    }
}

#[test]
fn compaction_preserves_current_tools_and_does_not_offer_execution() {
    let service = load(&[]).unwrap();
    let mut body = json!({"purpose":"compaction","context_version":1,"capabilities":[tools::V3],"messages":[
        {"role":"assistant","content":"result:a:1","tool_calls":[{"id":"read","type":"function","function":{"name":"read_skill","arguments":r#"{"skill_id":"ledger-summary"}"#}}]},
        {"role":"tool","tool_call_id":"read","content":"summary"},
        {"role":"user","content":"continue"}]});
    let request = request::prepare(&service, body.clone(), "u", "w").unwrap();
    assert!(request.compact);
    assert!(request.payload.get("tools").is_none());
    let history = &request.payload["messages"];
    assert_eq!(history[1]["content"], "result:a:1");
    assert_eq!(history[1]["tool_calls"], body["messages"][0]["tool_calls"]);
    assert_eq!(history[2], body["messages"][1]);
    assert_eq!(history.as_array().unwrap().len(), 5);
    body["context"] = json!({});
    assert!(request::prepare(&service, body, "u", "w").is_err());
}
