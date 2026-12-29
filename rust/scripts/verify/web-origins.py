"""用同一组来源检查 Web 构建入口、服务端启动和实际的跨源响应头。"""
import http.client
import json
import os
from pathlib import Path
import runpy
import socket
import subprocess
import tempfile
import time

ROOT = Path(__file__).resolve().parents[2]
web = runpy.run_path(str(ROOT.parent / "compose/build-wasm-web.py"))
server = ROOT / "target/debug/ft-server"
valid = [
    "https://ledger.example", "https://[::1]:8443",
    "https://UPPER.example:443", "https://[2001:0db8::1]:443", "HTTP://LOCALHOST:8081", "http://localhost:8000",
    "http://127.0.0.1:8080", "http://10.0.0.1:80", "http://172.16.0.1:443",
    "http://172.31.255.254:65535", "http://192.168.1.111:8080",
]
invalid = [
    "http://8.8.8.8:8080", "http://172.15.0.1:8000", "http://172.32.0.1:8000",
    "http://10.0.0.1", "http://localhost.example:8080", "http://010.0.0.1:8000",
    "http://localhost:0", "http://192.168.1.1:080", "https://ledger.example:65536",
    "https://user:secret@ledger.example", "https://ledger.example/api", "https://ledger.example//",
    "https://ledger.example?q", "https://ledger.example#fragment", "https://ledger.example:0",
    "https://ledger.123", "https://0x7f000001", "https://ledger.0x123",
    "https://*.example", "https://ledger.example/%2e%2e", "https://bad..example",
    "http://localhoſt:8080", "http://LOCALHOST", "https://127.0.0.999", "https://-bad.example", "https://ledger.example:",
]

# 浏览器按标准形式发送来源，省略默认端口。
browser_origin = {
    "http://10.0.0.1:80": "http://10.0.0.1",
    "https://UPPER.example:443": "https://upper.example",
    "https://[2001:0db8::1]:443": "https://[2001:db8::1]",
    "HTTP://LOCALHOST:8081": "http://localhost:8081",
}


def check_cors(env, port, origins):
    with subprocess.Popen([server], env=dict(env, FT_WEB_ORIGIN=origins), stdout=subprocess.PIPE,
                          stderr=subprocess.STDOUT) as proc:
        try:
            for configured in valid + ["https://other.example"]:
                origin = browser_origin.get(configured, configured)
                for _ in range(100):
                    conn = http.client.HTTPConnection("127.0.0.1", port, timeout=3)
                    try:
                        conn.request("GET", "/healthz", headers={"Origin": origin})
                        response = conn.getresponse()
                        assert response.status == 200 and json.load(response) == {"status": "ok"}
                        expected = origin if origins and configured in valid else None
                        assert response.getheader("access-control-allow-origin") == expected, origin
                        break
                    except ConnectionRefusedError:
                        if proc.poll() is not None:
                            raise AssertionError("server exited before health check")
                        time.sleep(0.05)
                    finally:
                        conn.close()
                else:
                    raise AssertionError("server was not ready")
            for path in ("/readyz", "/health"):
                conn = http.client.HTTPConnection("127.0.0.1", port, timeout=5)
                try:
                    conn.request("GET", path)
                    response = conn.getresponse()
                    if path == "/readyz":
                        body = json.load(response)
                        assert response.status == 200 and body["status"] == "ready" and body["schema_version"]
                    else:
                        assert response.status >= 400, "Rust 服务仍提供旧的存活探测路径"
                finally:
                    conn.close()
        finally:
            proc.terminate()

with tempfile.TemporaryDirectory() as directory:
    with socket.socket() as sock:
        sock.bind(("127.0.0.1", 0))
        port = sock.getsockname()[1]
    db = Path(directory) / "db"
    env = {k: v for k, v in os.environ.items() if not k.startswith("FT_")}
    env.update(FT_BIND=f"127.0.0.1:{port}", FT_DATABASE_URL=f"sqlite://{db}?mode=rwc",
               FT_IMPORT_STAGING_BACKEND="memory", FT_IMPORT_STAGING_ALLOW_MEMORY="1")
    for origin in invalid:
        with subprocess.Popen([server], env=dict(env, FT_WEB_ORIGIN=valid[0]+","+origin),
                              stdout=subprocess.PIPE, stderr=subprocess.STDOUT) as proc:
            try:
                output, _ = proc.communicate(timeout=3)
            except subprocess.TimeoutExpired:
                proc.kill()
                raise AssertionError(f"invalid origin accepted at index {invalid.index(origin)}")
            assert proc.returncode and b"config_invalid_web_origin" in output
            assert origin.encode() not in output and b"secret" not in output and not db.exists()
        try:
            web["configure_web_api_origin"]({"FT_API_ORIGIN": origin})
        except web["BuildError"]:
            pass
        else:
            raise AssertionError(f"invalid build origin at index {invalid.index(origin)}")
    for origin in valid:
        assert web["configure_web_api_origin"]({"FT_API_ORIGIN": origin + "/"}) == origin
    check_cors(env, port, ", ".join(origin + "/" for origin in valid))
    check_cors(env, port, "")
print("Web origins OK")
