"""使用独立测试库、本机 HTTPS 模型和临时 CLI 状态验证助手。"""
import concurrent.futures
import http.server
import json
import os
from pathlib import Path
import ssl
import subprocess
import sys
import tempfile
import threading
import time
import urllib.error
import urllib.request


class Model(http.server.BaseHTTPRequestHandler):
    def log_message(self, *args):
        pass

    def do_POST(self):
        assert self.headers["Authorization"] == "Bearer mock-only"
        request = json.loads(self.rfile.read(int(self.headers["Content-Length"])))
        self.server.requests.append(request)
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
    cli("auth", "register", "--email", "assistant@example.invalid", "--password", "test-password-12345")
    cli("workspace", "create", "--name", "测试")
    session = json.loads(state.read_text())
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
                   FT_ASSISTANT_MODEL="mock")
        server = ["target/debug/ft-server"]
        with subprocess.Popen(server, env=env, stdout=subprocess.DEVNULL) as process:
            try:
                assert process.wait(timeout=2) != 0
            finally:
                process.terminate()
        with http.server.HTTPServer(("127.0.0.1", 0), Model) as model:
            ctx = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
            ctx.load_cert_chain(sys.argv[2], sys.argv[3])
            model.socket = ctx.wrap_socket(model.socket, server_side=True)
            model.requests = []
            threading.Thread(target=model.serve_forever, daemon=True).start()
            env.update(FT_ASSISTANT_API_KEY="mock-only", FT_ASSISTANT_CONTEXT_WINDOW_TOKENS="131072",
                       FT_ASSISTANT_MAX_OUTPUT_TOKENS="4096",
                       FT_ASSISTANT_COMPLETIONS_URL=f"https://localhost:{model.server_port}/completions")
            with subprocess.Popen(server, env=env, stdout=subprocess.DEVNULL) as process:
                try:
                    time.sleep(1)
                    assert process.poll() is None
                    exercise(env, state, model)
                finally:
                    process.terminate()
                    model.shutdown()
    print("assistant ok")


if __name__ == "__main__":
    main()
