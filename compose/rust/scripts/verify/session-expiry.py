"""专用临时服务以 FT_SESSION_TTL_SECONDS=60 启动，检查真实到期行为和浏览器预检。"""
import json
import sys
import time
import urllib.error
import urllib.request

base = sys.argv[1].rstrip("/") + "/api/v1"
request = urllib.request.Request(base + "/auth/register", json.dumps({
    "email": "expiry@example.invalid", "password": "session-test-password"
}).encode(), {"Content-Type": "application/json"})
with urllib.request.urlopen(request, timeout=10) as response:
    token = json.load(response)["token"]
session = urllib.request.Request(base + "/auth/session", headers={"Authorization": "Bearer " + token})
with urllib.request.urlopen(session, timeout=10) as response:
    assert response.status == 200
time.sleep(61)
try:
    urllib.request.urlopen(session, timeout=10).close()
except urllib.error.HTTPError as error:
    assert error.code == 401 and json.load(error)["error"]["code"] == "auth_session_invalid"
else:
    raise AssertionError("过期会话仍然可用")
preflight = urllib.request.Request(base + "/accounts", method="OPTIONS", headers={
    "Origin": "http://localhost:8081",
    "Access-Control-Request-Method": "POST",
    "Access-Control-Request-Headers": "authorization,x-ft-workspace-id,x-ft-account-ids,x-ft-read-page-bundle,content-encoding"
})
with urllib.request.urlopen(preflight, timeout=10) as response:
    allowed = {h.strip().lower() for h in response.headers["Access-Control-Allow-Headers"].split(",")}
    assert set(preflight.get_header("Access-control-request-headers").split(",")) <= allowed
    assert response.headers["Access-Control-Allow-Origin"] == "http://localhost:8081"
print("会话过期与工作区预检通过")
