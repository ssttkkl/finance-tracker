"""使用独立测试库、本机 HTTPS 模型和临时 CLI 状态验证助手。"""
import concurrent.futures
import secrets
from admin import request, server
import http.server
import json
import os
from pathlib import Path
import ssl
import subprocess
import sys
import tempfile
import threading
import urllib.error
import urllib.request


class Model(http.server.BaseHTTPRequestHandler):
    def log_message(self, *args):
        pass

    def reply(self, payload, stream=False):
        self.send_response(200)
        self.send_header("Content-Type", "text/event-stream" if stream else "application/json")
        body = ("".join("data: " + json.dumps(frame) + "\n\n" for frame in payload)
                if stream else json.dumps(payload)).encode()
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)

    def do_GET(self):
        assert "/models" in self.path
        self.reply({"models": [{"name": "models/mock"}]} if self.headers.get("x-goog-api-key")
                   else {"data": [{"id": "mock"}]})

    def do_POST(self):
        request = json.loads(self.rfile.read(int(self.headers["Content-Length"])))
        self.server.requests.append(request)
        if self.headers.get("x-api-key"):
            assert self.headers["x-api-key"] == "mock-only" and self.headers["anthropic-version"]
            assert self.path == "/v1/messages"
            question = request["messages"][-1]["content"][0].get("text")
            if question == "tool":
                assert request["tools"][0]["input_schema"]
                block = {"type": "tool_use", "name": "read_skill", "id": "call1", "input": {"skill_id": "ledger-record"}}
                reason = "tool_use"
            else:
                block = {"type": "text", "text": "早上好"}
                reason = "end_turn"
            if not request["stream"]:
                return self.reply({"content": [block], "stop_reason": reason})
            frames = [{"type": "content_block_start", "content_block": dict(block, input={})}]
            if reason == "tool_use":
                for chunk in ('{"skill_id":', '"ledger-record"}'):
                    frames.append({"type": "content_block_delta", "delta": {"type": "input_json_delta", "partial_json": chunk}})
            return self.reply(frames + [{"type": "message_delta", "delta": {"stop_reason": reason}},
                                        {"type": "message_stop"}], True)
        if self.headers.get("x-goog-api-key"):
            assert self.headers["x-goog-api-key"] == "mock-only" and self.path.startswith("/models/mock:")
            part = request["contents"][-1]["parts"][0]
            if part.get("text") == "tool":
                assert request["tools"][0]["functionDeclarations"]
                answer = {"functionCall": {"name": "read_skill", "args": {"skill_id": "ledger-record"}}}
            else:
                answer = {"text": "早上好"}
            result = {"candidates": [{"content": {"parts": [answer]}, "finishReason": "STOP"}]}
            if self.path.endswith(":streamGenerateContent?alt=sse"):
                return self.reply([result], True)
            return self.reply(result)
        assert self.headers["Authorization"] == "Bearer mock-only" and self.path == "/chat/completions"
        question = request["messages"][-1]["content"]
        if question == "held":
            self.server.entered.set()
            assert self.server.release.wait(timeout=10)
        if question == "overflow":
            self.send_response(400)
            payload = b'{"error":{"code":"context_length_exceeded"}}'
            self.send_header("Content-Length", str(len(payload)))
            self.end_headers()
            self.wfile.write(payload)
            return
        self.send_response(200)
        stream = request.get("stream")
        self.send_header("Content-Type", "text/event-stream" if stream else "application/json")
        if not stream:
            msg = {"role": "assistant", "content": "早上好", "reasoning": "private"}
            payload = json.dumps({"choices": [{"message": msg, "finish_reason": "stop"}]}).encode()
            self.send_header("Content-Length", str(len(payload)))
        self.end_headers()
        if stream:
            def send(delta, finish=None):
                event = {"choices": [{"delta": delta, "finish_reason": finish}]}
                self.wfile.write(("data: " + json.dumps(event, ensure_ascii=False) + "\r\n\r\n").encode())
                self.wfile.flush()

            if question in ("tool", "invalid"):
                name = "read_skill" if question == "tool" else "create_transaction"
                send({"tool_calls": [{"index": 0, "id": "call1", "type": "function",
                                      "function": {"name": name, "arguments": '{"skill_id":'}}]})
                send({"tool_calls": [{"index": 0, "function": {"arguments": '"ledger-record"}'}}]}, "tool_calls")
            else:
                send({"content": "早"})
                send({"content": "上好"}, "stop")
            if question != "broken":
                self.wfile.write(b"data: [DONE]\n\n")
        else:
            self.wfile.write(payload)


def exercise(env, state, model):
    def cli(*args):
        return json.loads(subprocess.check_output(["target/debug/ft-cli", "--json", *args], env=env))
    cli("auth", "login", "--email", "assistant@example.invalid", "--password", "test-password-12345")
    cli("workspace", "create", "--name", "测试")
    session = json.loads(state.read_text())
    def admin(path, data=None, method=None):
        return request(env["FT_SERVER_URL"], "admin/" + path, session["token"], data, method)

    def update(key, value, rev=0):
        field = "secret" if key == "api_key" else "value"
        admin("system-settings/assistant." + key, {"expected_revision": rev, field: value}, "PUT")

    update("model", "mock")
    update("api_key", "mock-only")
    update("address", f"https://localhost:{model.server_port}")
    update("context_window_tokens", "131072")
    update("max_output_tokens", "4096")
    policy = cli("assistant", "policy")
    assert policy == dict(version=1, skillCapability="assistant-skills-v3", maxHistoryBytes=491520,
                          triggerTokens=57344, retainTokens=20316), policy
    headers = {"Authorization": "Bearer " + session["token"], "Content-Type": "application/json",
               "X-FT-Workspace-ID": session["active_workspace_id"], "Origin": "http://localhost:8081"}
    context = {"language_tag": "zh-CN", "time_zone_id": "Asia/Shanghai", "round_id": "0123456789abcdef"}

    def ask(text, stream=False, expected=200, **overrides):
        data = dict(capabilities=["assistant-skills-v3"], context_version=1, context=context,
                    messages=[dict(role="user", content=text)])
        data.update(overrides)
        url = env["FT_SERVER_URL"] + "/api/v1/ledger-assistant/inference"
        request = urllib.request.Request(url, json.dumps(data).encode(), headers)
        if stream:
            request.add_header("Accept", "text/event-stream")
        try:
            response = urllib.request.urlopen(request, timeout=10)
        except urllib.error.HTTPError as exc:
            response = exc
        with response:
            assert response.status == expected, (response.status, response.read()[:120])
            if stream and expected == 200:
                assert "x-ft-assistant-round" in response.headers["Access-Control-Expose-Headers"].lower()
                return [json.loads(line[5:]) for line in response if line.startswith(b"data:")]
            if expected == 200 and "context" in data:
                token = response.headers["X-FT-Assistant-Round"]
                assert token and token == context.setdefault("round_token", token)
            return json.load(response)

    assert ask("hello") == {"role": "assistant", "content": "早上好"}
    prompt = model.requests[-1]
    assert "Asia/Shanghai" in prompt["messages"][0]["content"]
    assert prompt["max_tokens"] == 4096 and prompt["model"] == "mock"
    assert len(prompt["tools"]) == 3 and "round_token" not in str(prompt)
    assert ask("hello", True) == [dict(type="text", value="早"), dict(type="text", value="上好"),
                                   dict(type="complete", value=dict(role="assistant", content="早上好"))]
    ask("other", expected=400)
    context.pop("round_token")
    assert ask("tool", True)[0]["value"]["tool_calls"][0]["function"]["name"] == "read_skill"
    for question in ("broken", "invalid"):
        assert ask(question, True)[-1] == dict(type="error", value="assistant_unavailable")
    assert ask("overflow", True) == [dict(type="error", value="assistant_provider_context_overflow")]
    assert "assistant_provider_context_overflow" in str(ask("overflow", expected=400))
    before = len(model.requests)
    for version in ("assistant-skills-v1", "assistant-skills-v2"):
        ask("x", expected=400, capabilities=[version])
    ask("x", expected=400, capabilities=["assistant-skills-v2", "assistant-skills-v3"])
    ask("x", expected=400, context_version=2)
    ask("x", expected=400, messages=[dict(role="system", content="unsafe")])
    ask("x" * 524288, expected=413)
    headers["X-FT-Workspace-ID"] = "other"
    ask("x", expected=403)
    assert len(model.requests) == before
    headers["X-FT-Workspace-ID"] = session["active_workspace_id"]
    for index, protocol in enumerate(("openai", "anthropic", "gemini")):
        update("protocol", protocol, index)
        assert admin("assistant/test", {}, "POST")["ok"]
        models = admin("assistant/models")
        assert models["models"] == ["mock"], (protocol, models)
        if protocol == "openai":
            continue
        for stream in (False, True):
            context.pop("round_token", None)
            text = ask("hello", stream)
            assert (text[-1]["value"] if stream else text)["content"] == "早上好"
            context.pop("round_token", None)
            reply = ask("tool", stream)
            message = reply[-1]["value"] if stream else reply
            call = message["tool_calls"][0]
            assert call["function"]["name"] == "read_skill"
            assert json.loads(call["function"]["arguments"]) == {"skill_id": "ledger-record"}
            history = [dict(role="user", content="tool"), message,
                       dict(role="tool", tool_call_id=call["id"], content="result")]
            assert ask("tool", messages=history)["content"] == "早上好"
    update("protocol", "openai", 3)
    context.pop("round_token", None)
    model.entered = threading.Event()
    model.release = threading.Event()
    with concurrent.futures.ThreadPoolExecutor(1) as pool:
        held = pool.submit(ask, "held", True)
        assert model.entered.wait(timeout=5)
        try:
            cli("workspace", "create", "--name", "切换工作区")
        finally:
            model.release.set()
        frames = held.result()
        assert frames == [dict(type="error", value="assistant_unavailable")], frames


def main():
    with tempfile.TemporaryDirectory() as root:
        state = Path(root) / "state.json"
        bind = "127.0.0.1:" + sys.argv[1]
        env = {k: v for k, v in os.environ.items() if not k.startswith("FT_")}
        env.update(FT_BIND=bind, FT_SERVER_URL="http://" + bind, FT_CLI_STATE=str(state),
                   FT_IMPORT_STAGING_BACKEND="memory", FT_IMPORT_STAGING_ALLOW_MEMORY="1",
                   FT_WEB_ORIGIN="http://localhost:8081", FT_DATABASE_URL=f"sqlite://{root}/test.db?mode=rwc",
                   FT_CONFIG_SECRET=secrets.token_urlsafe(40))
        with server(env):
            account = request(env["FT_SERVER_URL"], "auth/register",
                              body=dict(email="assistant@example.invalid", password="test-password-12345"))
        env["FT_ADMIN_USER_IDS"] = account["user"]["id"]
        with http.server.HTTPServer(("127.0.0.1", 0), Model) as model:
            ctx = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
            ctx.load_cert_chain(sys.argv[2], sys.argv[3])
            model.socket = ctx.wrap_socket(model.socket, server_side=True)
            model.requests = []
            threading.Thread(target=model.serve_forever, daemon=True).start()
            try:
                with server(env):
                    exercise(env, state, model)
            finally:
                model.shutdown()
    print("assistant ok")


if __name__ == "__main__":
    main()
