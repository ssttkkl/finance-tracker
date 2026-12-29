"""用两个真实注册的用户区分实例管理员和工作区管理员。"""
import concurrent.futures
import contextlib
import json
import os
from pathlib import Path
import secrets
import socket
import subprocess
import sys
import time
import urllib.error
import urllib.request

sys.path.insert(0, str(Path(__file__).resolve().parents[1] / "gate"))
from verification_db import isolated_environment, local_postgres


def request(base, path, token="", body=None, method=None, status=200):
    headers = {"Content-Type": "application/json"}
    if token:
        headers["Authorization"] = "Bearer " + token
    data = None if body is None else json.dumps(body).encode()
    req = urllib.request.Request(base + "/api/v1/" + path, data, headers, method=method)
    try:
        response = urllib.request.urlopen(req, timeout=10)
    except urllib.error.HTTPError as exc:
        response = exc
    with response:
        assert response.status == status, (path, response.status, status)
        return json.load(response)


@contextlib.contextmanager
def server(env, command=None):
    cmd = command or ["target/debug/ft-server"]
    with subprocess.Popen(cmd, env=env, stdout=subprocess.DEVNULL) as process:
        try:
            for _ in range(100):
                assert process.poll() is None, "服务启动失败"
                try:
                    with urllib.request.urlopen(env["FT_SERVER_URL"] + "/healthz", timeout=1):
                        break
                except OSError:
                    time.sleep(0.1)
            else:
                raise TimeoutError("服务未就绪")
            yield
        finally:
            process.terminate()


def main():
    work, url, port, *backend = sys.argv[1:]
    path = Path(work)
    if backend == ["pg"]:
        local_postgres(url)
    else:
        assert not backend and path.is_absolute() and url == f"sqlite://{work}/l.db"
    path.mkdir(mode=0o700)
    base = "http://127.0.0.1:" + port
    env = dict(isolated_environment(), FT_DATABASE_URL=url, FT_SERVER_URL=base, FT_BIND="127.0.0.1:" + port,
               FT_IMPORT_STAGING_BACKEND="memory", FT_IMPORT_STAGING_ALLOW_MEMORY="1")
    account = {"email": "instance@example.invalid", "password": "admin-testing-1234"}
    route = "admin/system-settings"
    with server(env):
        actor = request(base, "auth/register", body=account)
        assert not actor["system_admin"]
        token = actor["token"]
        request(base, route, status=401)
        request(base, route, token, status=403)
        user = request(base, "auth/register", body=dict(account, email="owner@example.invalid"))
        owner = request(base, "auth/workspaces", user["token"], {"name": "测试"})
        assert not owner["system_admin"] and owner["role"] == "admin"

    env.update(FT_ADMIN_USER_IDS=actor["user"]["id"], FT_CONFIG_SECRET=secrets.token_urlsafe(40))
    def put(key, rev, expected=200, **body):
        return request(base, route + "/assistant." + key, token, dict(body, expected_revision=rev), "PUT", expected)

    with server(env):
        assert request(base, "auth/session", token)["system_admin"]
        login = request(base, "auth/login", body=account)
        assert login["system_admin"]
        # 服务读到请求头后先鉴权。等退出登录完成，再交付正文。
        with socket.create_connection(("127.0.0.1", int(port)), timeout=5) as client:
            body = b'{"expected_revision":0,"value":"lost"}'
            client.sendall((f"PUT /api/v1/{route}/assistant.model HTTP/1.1\r\nHost: localhost\r\n"
                            f"Authorization: Bearer {login['token']}\r\nExpect: 100-continue\r\n"
                            f"Content-Type: application/json\r\nContent-Length: {len(body)}\r\n\r\n").encode())
            with client.makefile("rb") as reply:
                assert b" 100 " in reply.readline()
                assert reply.readline() == b"\r\n"
                request(base, "auth/logout", login["token"], method="POST")
                client.sendall(body)
                result = reply.readline()
                assert b" 401 " in result, result
        assert request(base, route, token)["secret_writable"]
        for method, endpoint in (("GET", route), ("PUT", route + "/assistant.model"),
                                 ("GET", "admin/assistant/models"), ("POST", "admin/assistant/test")):
            request(base, endpoint, user["token"], method=method, status=403)
        put("address", 0, 400, value="http://example.invalid")
        put("protocol", 0, 400, value="other")
        put("api_key", 0, 400, value="unprotected")
        put("other", 0, 400, value="unknown")
        put("context_window_tokens", 0, value="16384")
        put("max_output_tokens", 0, 400, value="16384")
        def race(revision):
            try:
                put("model", revision, value="model")
                return 200
            except AssertionError as error:
                if error.args[0] == (route + "/assistant.model", 409, 200):
                    return 409
                raise
        with concurrent.futures.ThreadPoolExecutor(2) as pool:
            for revision in (0, 1):
                assert sorted(pool.map(race, [revision, revision])) == [200, 409]
        secret = secrets.token_urlsafe(40)
        created = put("api_key", 0, secret=secret)
        assert created["secret_decryptable"] and secret not in json.dumps(created)
        cleared = put("api_key", 1, secret_action="clear")
        assert not cleared["secret_configured"] and cleared["revision"] == 2
        put("api_key", 2, secret=secret)
        put("api_key", 1, 409, secret_action="clear")
        assert secret not in json.dumps(request(base, route, token))
        assert request(base, "auth/workspaces", token, {"name": "运维"})["system_admin"]
    for key in ("", secrets.token_urlsafe(40)):
        with server(dict(env, FT_CONFIG_SECRET=key)):
            data = request(base, route, token)
            saved = next(s for s in data["settings"] if s["key"] == "assistant.api_key")
            assert data["secret_writable"] == bool(key) and not saved["secret_decryptable"]
            assert saved["secret_configured"] and saved["revision"] == 3
            request(base, "ledger-assistant/inference", token, status=503)
            if not key:
                put("api_key", 3, 400, secret=secret)
    print("实例管理权限、版本冲突、密钥清除与换钥通过")


if __name__ == "__main__":
    main()
