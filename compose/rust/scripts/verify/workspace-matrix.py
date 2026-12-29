"""在独立空库运行会话、成员和工作区删除测试。服务由调用方启动。"""
import collections
from concurrent.futures import ThreadPoolExecutor
import json
import hashlib
import os
import sqlite3
import subprocess
import sys
import time
import urllib.error
import urllib.parse
import urllib.request
import uuid

if not __debug__:
    raise RuntimeError("测试需要启用断言")
base, database = sys.argv[1:]
assert urllib.parse.urlsplit(base).hostname == "127.0.0.1"
pg = database == "pg"
if pg:
    if not os.environ.get("FT_TEST_POSTGRES_URL"):
        print("跳过 PostgreSQL，未设置 FT_TEST_POSTGRES_URL")
        sys.exit(0)
    url = os.environ["FT_TEST_POSTGRES_URL"]
    assert urllib.parse.urlsplit(url).path.endswith("_test")
else:
    db = sqlite3.connect("file:" + database + "?mode=rw", uri=True)
    db.execute("PRAGMA foreign_keys=ON")
samples = collections.defaultdict(list)


def sql(statement):
    if pg:
        return subprocess.run(["psql", "-XAtq", "-v", "ON_ERROR_STOP=1", url],
                              input=statement, text=True, check=True, capture_output=True).stdout.strip()
    if statement.startswith("SELECT"):
        return str(db.execute(statement).fetchone()[0])
    db.executescript(statement)


def call(label, method, path, token=None, body=None):
    headers = {"Content-Type": "application/json"}
    if token:
        headers["Authorization"] = "Bearer " + token
    request = urllib.request.Request(base + "/api/v1/auth/" + path,
                                     json.dumps(body).encode() if body else None, headers, method=method)
    start = time.monotonic()
    with urllib.request.urlopen(request, timeout=10) as response:
        result = json.load(response)
    if label is not None:
        samples[label].append((time.monotonic() - start) * 1000)
    return result


def read_during_change(token, path, change, *, lock="LOCK TABLE workspaces IN ACCESS EXCLUSIVE MODE"):
    with ThreadPoolExecutor(max_workers=1) as pool, subprocess.Popen(
            ["psql", "-XAtq", "-v", "ON_ERROR_STOP=1", url],
            stdin=subprocess.PIPE, stdout=subprocess.PIPE, text=True) as writer:
        writer.stdin.write(f"BEGIN; {lock}; SELECT 1;\n")
        writer.stdin.flush()
        assert writer.stdout.readline().strip() == "1"
        pending = pool.submit(call, None, "GET", path, token)
        try:
            for _ in range(100):
                if sql("""SELECT count(*) FROM pg_stat_activity WHERE datname=current_database()
                       AND wait_event_type='Lock' AND query LIKE '%workspaces %'""") != "0":
                    break
                time.sleep(0.02)
            else:
                raise AssertionError("未观察到工作区读取阻塞")
            change()
        finally:
            writer.communicate("ROLLBACK;\n", timeout=10)
        return pending.result(timeout=10)


def check_read_after_logout(credentials, wid, path):
    token = call(None, "POST", "login", body=credentials)["token"]
    call(None, "POST", f"workspaces/{wid}/select", token)
    try:
        read_during_change(token, path, lambda: call(None, "POST", "logout", token))
    except urllib.error.HTTPError as error:
        assert error.code in (401, 403)
        if path == "session":
            assert error.code == 401
        assert {"user", "members", "items", "workspace", "workspaces", "active_workspace_id"}.isdisjoint(json.load(error))
    else:
        raise AssertionError(f"退出后仍可读取 {path}")


def check_logout_after_snapshot(credentials):
    token = call(None, "POST", "login", body=credentials)["token"]
    # 只在临时测试库用视图暂停已取得快照的查询，普通表锁会在取得快照前阻塞。
    sql("""BEGIN;
        ALTER TABLE workspaces RENAME TO workspace_fixture;
        CREATE VIEW workspaces AS SELECT w.* FROM workspace_fixture w, pg_advisory_xact_lock(82351);
        COMMIT;""")
    try:
        read_during_change(token, "session", lambda: call(None, "POST", "logout", token),
                           lock="DO $$ BEGIN PERFORM pg_advisory_xact_lock(82351); END $$")
    except urllib.error.HTTPError as error:
        assert error.code == 401
        assert {"user", "workspaces", "active_workspace_id"}.isdisjoint(json.load(error))
    else:
        raise AssertionError("已退出的会话仍返回查询开始时的工作区")
    finally:
        sql("BEGIN; DROP VIEW workspaces; ALTER TABLE workspace_fixture RENAME TO workspaces; COMMIT;")


def check_session_expiry(credentials):
    token = call(None, "POST", "login", body=credentials)["token"]
    digest = hashlib.sha256(token.encode()).hexdigest()
    try:
        if pg:
            assert sql(f"""UPDATE user_sessions SET expires_at=clock_timestamp()+interval '1 second'
                           WHERE token_digest='{digest}' RETURNING 1""") == "1"
            read_during_change(token, "session", lambda: time.sleep(1.1))
        else:
            sql(f"UPDATE user_sessions SET expires_at='2001-01-01T00:00:00' WHERE token_digest='{digest}'")
            call(None, "GET", "session", token)
    except urllib.error.HTTPError as error:
        response = json.load(error)
        assert error.code == 401 and response["error"]["code"] == "auth_session_invalid"
        assert {"user", "workspaces", "active_workspace_id"}.isdisjoint(response)
    else:
        raise AssertionError("已过期的会话仍可读取工作区")
    finally:
        call(None, "POST", "logout", token)


def check_session_roles(token, wid, user_id):
    member = f"workspace_id='{wid}' AND user_id='{user_id}'"
    def downgrade():
        assert sql(f"UPDATE workspace_memberships SET role='viewer' WHERE {member} RETURNING 1") == "1"
    def remove():
        assert sql(f"DELETE FROM workspace_memberships WHERE {member} RETURNING 1") == "1"

    current = read_during_change(token, "session", downgrade)
    assert current["active_workspace_id"] == wid
    assert current["workspaces"] == [{"id": wid, "name": "test", "role": "viewer"}]
    current = read_during_change(token, "session", remove)
    assert current.get("active_workspace_id") is None and current["workspaces"] == []


def check_ledger_read(credentials, wid):
    login = call(None, "POST", "login", body=credentials)
    token = login["token"]
    call(None, "POST", f"workspaces/{wid}/select", token)
    path = "/api/v1/ledger/pages?section=accounts"
    request = urllib.request.Request(base + path, headers={"Authorization": "Bearer " + token})

    def fetch():
        with urllib.request.urlopen(request, timeout=10) as response:
            return json.load(response)

    before = fetch()
    for logout in (False, True):
        with ThreadPoolExecutor(max_workers=1) as pool, subprocess.Popen(
                ["psql", "-XAtq", "-v", "ON_ERROR_STOP=1", url],
                stdin=subprocess.PIPE, stdout=subprocess.PIPE, text=True) as writer:
            writer.stdin.write("BEGIN; LOCK TABLE accounts IN ACCESS EXCLUSIVE MODE; SELECT 1;\n")
            writer.stdin.flush()
            assert writer.stdout.readline().strip() == "1"
            pending = pool.submit(fetch)
            try:
                for _ in range(100):
                    if sql("""SELECT count(*) FROM pg_stat_activity WHERE datname=current_database()
                              AND wait_event_type='Lock' AND query LIKE '%FROM accounts %'""") != "0":
                        break
                    time.sleep(0.02)
                else:
                    raise AssertionError("未观察到账户分页阻塞")
                if logout:
                    call(None, "POST", "logout", token)
                else:
                    writer.stdin.write(f"""UPDATE accounts SET name='renamed' WHERE workspace_id='{wid}' AND name='a1';
                                           UPDATE workspaces SET ledger_seq=ledger_seq+1 WHERE id='{wid}';""")
            finally:
                writer.communicate("COMMIT;\n", timeout=10)
            if not logout:
                assert pending.result(timeout=10) == before, "同一版本返回了并发写入的数据"
                after = fetch()
                assert after["ledger_seq"] == before["ledger_seq"] + 1
                assert any(account["name"] == "renamed" for account in after["items"])
                continue
            try:
                pending.result(timeout=10)
            except urllib.error.HTTPError as error:
                assert error.code in (401, 403)
            else:
                raise AssertionError("已登出的会话仍可读取账本页")


def reject_positional(action, values, token=None):
    try:
        call(None, "POST", action, token, values)
    except urllib.error.HTTPError as error:
        assert error.code == 400
    else:
        raise AssertionError(action)


def count(table, column, wid):
    return int(sql(f"SELECT count(*) FROM {table} WHERE {column}='{wid}'"))


if pg and not sql("SELECT current_database()").endswith("_test"):
    raise RuntimeError("PostgreSQL 必须使用专用 _test 库")
assert sql("SELECT count(*) FROM users") == "0", "仅使用专用空库"
sql("INSERT INTO workspaces(id,name,created_at) VALUES ('default','existing',CURRENT_TIMESTAMP)")
signup = {"email": "Admin@ssttkkl.fun", "password": "password-123456"}
credentials = [signup["email"], signup["password"]]
reject_positional("register", credentials)
assert sql("SELECT count(*) FROM users") == "0"
assert sql("SELECT count(*) FROM user_sessions") == "0"
registered = call(None, "POST", "register", body=signup)
assert registered["workspaces"] == [] and registered.get("active_workspace_id") is None
assert call(None, "GET", "session", registered["token"])["workspaces"] == []
assert count("workspace_memberships", "workspace_id", "default") == 0
reject_positional("login", credentials)
reject_positional("workspaces", ["Positional"], registered["token"])
assert sql("SELECT count(*) FROM workspaces") == "1"
assert sql("SELECT count(*) FROM user_sessions") == "1"
for action, email, status, code in [
    ("register", signup["email"].lower(), 409, "auth_email_unavailable"),
    ("login", signup["email"], 401, "invalid_credentials"),
    ("login", "unknown@example.invalid", 401, "invalid_credentials"),
]:
    try:
        call(None, "POST", action, body={"email": email, "password": "different-password"})
    except urllib.error.HTTPError as error:
        assert error.code == status and json.load(error)["error"]["code"] == code
    else:
        raise AssertionError(action)
assert sql("SELECT count(*) FROM user_sessions") == "1"

# 会话写入失败时，注册及邮箱占用必须一并回滚。
if pg:
    sql("""CREATE FUNCTION reject_session() RETURNS trigger LANGUAGE plpgsql AS $$
           BEGIN RAISE EXCEPTION 'session failure'; END $$;
           CREATE TRIGGER reject_session BEFORE INSERT ON user_sessions FOR EACH ROW EXECUTE FUNCTION reject_session();""")
else:
    sql("""CREATE TRIGGER reject_session BEFORE INSERT ON user_sessions
           BEGIN SELECT RAISE(ABORT,'session failure'); END;""")
try:
    call(None,"POST","register",body={"email":"guest@example.invalid","password":"password-123456"})
except urllib.error.HTTPError as error:
    assert error.code == 503
else:
    raise AssertionError("会话写入失败时注册成功")
sql("DROP TRIGGER reject_session ON user_sessions; DROP FUNCTION reject_session();" if pg else "DROP TRIGGER reject_session;")
assert sql("SELECT count(*) FROM users") == "1"

guest = call("register", "POST", "register", body={"email": "guest@example.invalid", "password": "password-123456"})
for i in range(22):
    if i == 2:
        samples.clear()
    body = {"email": f"admin{i}@example.invalid", "password": "password-123456"}
    user = call("register", "POST", "register", body=body)
    uid = str(uuid.UUID(user["user"]["id"]))
    token = call("login", "POST", "login", body=body)["token"]
    call("session", "GET", "session", token)
    workspace = call("create", "POST", "workspaces", token, {"name": "test"})
    wid = str(uuid.UUID(workspace["id"]))
    call("select", "POST", f"workspaces/{wid}/select", token)
    if i == 0:
        for method, target, invalid in [
            ("PUT", "workspace", {"name": "账"*256}),
            ("PUT", "workspace?workspace_id=other", {"name": "wrong"}),
            ("DELETE", "workspace?workspace_id=other", {"name": "test"}),
            ("DELETE", "workspace", {"name": " test "}),
            ("DELETE", "workspace", ["test"]),
        ]:
            try:
                call("invalid", method, target, token, invalid)
            except urllib.error.HTTPError as error:
                assert error.code in (400, 403, 409, 422)
            else:
                raise AssertionError(f"工作区接受了无效请求 {method} {target} {invalid}")
            assert sql(f"SELECT name FROM workspaces WHERE id='{wid}'") == "test"
    renamed = call("rename", "PUT", f"workspace?workspace_id={wid}", token, {"name": "  " + "账"*255 + "  "})
    assert renamed["id"] == renamed["active_workspace_id"] == wid and renamed["name"] == "账"*255
    assert renamed["workspaces"][0]["name"] == renamed["name"]
    call("restore", "PUT", "workspace", token, {"name": "test"})
    if i == 0:
        for endpoint in ("invitations", f"workspaces/{wid}/invitations"):
            for invalid in (["editor"], ["viewer", 60], {"role": "viewer", "ttl_seconds": None}):
                try:
                    call(None, "POST", endpoint, token, invalid)
                except urllib.error.HTTPError as error:
                    assert error.code == 422
                else:
                    raise AssertionError("无效的邀请请求签发了链接")
        assert count("workspace_invitations", "workspace_id", wid) == 0
    invitation = call("invite", "POST", "invitations", token, {"role": "viewer"})
    assert invitation["role"] == "viewer" and invitation["expires_in_days"] == 7
    assert invitation["id"] and invitation["expires_at"] and invitation["token"]
    path = "invitations/" + invitation["token"]
    if i == 0:
        sql(f"UPDATE workspace_invitations SET expires_at='2001-01-01T00:00:00' WHERE workspace_id='{wid}'")
        for method, target in [("GET", path), ("POST", path + "/accept")]:
            try:
                call("expired", method, target, guest["token"])
            except urllib.error.HTTPError as error:
                assert error.code == 410
            else:
                raise AssertionError("已过期邀请仍可使用")
        sql(f"UPDATE workspace_invitations SET expires_at='2099-01-01T00:00:00' WHERE workspace_id='{wid}'")
        check_session_expiry(body)
        if pg:
            check_logout_after_snapshot(body)
            for read_path in ("session", "members", f"workspaces/{wid}/members"):
                check_read_after_logout(body, wid, read_path)
            # 读会话时尚未过期，取得会话锁时已经过期。
            digest = hashlib.sha256(user["token"].encode()).hexdigest()
            with subprocess.Popen(["psql", "-XAtq", "-v", "ON_ERROR_STOP=1", url],
                                  stdin=subprocess.PIPE, stdout=subprocess.PIPE, text=True) as lock:
                lock.stdin.write(f"""BEGIN;
UPDATE user_sessions SET expires_at=clock_timestamp()+interval '1 second' WHERE token_digest='{digest}';
SELECT 'locked';
SELECT pg_sleep(2);
COMMIT;
""")
                lock.stdin.close()
                assert lock.stdout.readline().strip() == "locked"
                try:
                    call("expired", "POST", path + "/accept", user["token"])
                except urllib.error.HTTPError as error:
                    assert error.code == 401
                else:
                    raise AssertionError("等待锁期间到期的会话消费了邀请")
                assert lock.wait(timeout=5) == 0
    preview = call("preview", "GET", path)
    assert preview == {"workspace": {"name": "test"}, "role": "viewer", "valid": True}
    accepted = call("accept", "POST", path + "/accept", guest["token"])
    assert accepted["active_workspace_id"] == wid and accepted["user"] == guest["user"]
    assert accepted["workspaces"] == [{"id": wid, "name": "test", "role": "viewer"}]
    if i == 0:
        for method, target in [("GET", path), ("POST", path + "/accept")]:
            try:
                call(None, method, target, guest["token"])
            except urllib.error.HTTPError as error:
                assert error.code == 409 and json.load(error)["error"]["code"] == "invitation_already_accepted"
            else:
                raise AssertionError("已使用的邀请仍可使用")
    if i == 0:
        endpoint = f"workspaces/{wid}/members"
        target = guest["user"]["id"]
        for method, url_path, body_text, status in [
            ("POST", endpoint, json.dumps([guest["user"]["email"], "admin"]), 422),
            ("POST", endpoint, '{"email":"guest@example.invalid","role":"viewer","role":"admin"}', 422),
            ("PUT", f"members/{target}", '["admin"]', 400),
            ("PUT", f"members/{target}", '{"role":"viewer","role":"admin"}', 400),
        ]:
            request = urllib.request.Request(base + "/api/v1/auth/" + url_path,
                body_text.encode(), {"Authorization": "Bearer " + token, "Content-Type": "application/json"}, method=method)
            try:
                with urllib.request.urlopen(request, timeout=10):
                    raise AssertionError("无效的角色请求被接受")
            except urllib.error.HTTPError as error:
                assert error.code == status
            assert sql(f"SELECT role FROM workspace_memberships WHERE workspace_id='{wid}' AND user_id='{target}'") == "viewer"
    roster = call("members", "GET", "members", token)
    assert roster["workspace"] == {"id": wid, "name": "test"}
    assert set(roster) == {"workspace","members"}
    assert [m["user_id"] for m in roster["members"] if m["is_self"]] == [uid]
    target = guest["user"]["id"]
    path = f"members/{target}?workspace_id={wid}"
    changed = call("role", "PUT", path, token, {"role": "editor"})
    assert set(changed) == {"workspace","members","user_id","role"}
    assert changed["role"] == "editor" and changed["user_id"] == target
    assert [m["role"] for m in changed["members"] if m["user_id"] == target] == ["editor"]
    if i == 0 and pg:
        check_session_roles(guest["token"], wid, target)
        call(None, "POST", endpoint, token, {"email": guest["user"]["email"], "role": "editor"})
    assert call("remove", "DELETE", path, token) == {"ok": True, "removed": target}
    # 登录和接受邀请的两个会话都指向本工作区。
    sql(f"""BEGIN;
    WITH RECURSIVE ids(n) AS (SELECT 1 UNION ALL SELECT n+1 FROM ids WHERE n<998)
    INSERT INTO user_sessions(id,user_id,token_digest,active_workspace_id,created_at,expires_at)
    SELECT 's{i}-'||n,'{uid}','digest{i}-'||n,'{wid}',CURRENT_TIMESTAMP,'2099-01-01' FROM ids;
    WITH RECURSIVE ids(n) AS (SELECT 1 UNION ALL SELECT n+1 FROM ids WHERE n<50)
    INSERT INTO accounts(workspace_id,name,type,metadata_json,created_at,updated_at)
    SELECT '{wid}','a'||n,'cash','{{}}',CURRENT_TIMESTAMP,CURRENT_TIMESTAMP FROM ids;
    WITH RECURSIVE ids(n) AS (SELECT 1 UNION ALL SELECT n+1 FROM ids WHERE n<20)
    INSERT INTO cash_transactions(workspace_id,account_id,record_origin,amount,currency,occurred_at,created_at)
    SELECT '{wid}',a.id,'manual','10','CNY',CURRENT_TIMESTAMP,CURRENT_TIMESTAMP
    FROM accounts a CROSS JOIN ids WHERE a.workspace_id='{wid}';
    COMMIT;""")
    tables = [("user_sessions", "active_workspace_id"), ("accounts", "workspace_id"),
              ("cash_transactions", "workspace_id"), ("workspace_invitations", "workspace_id")]
    if i == 0:
        if pg:
            check_ledger_read(body, wid)
        # 让最后的工作区删除违反外键，前面的清理也必须回滚。
        sql(f"""CREATE TABLE deletion_guard (id varchar(64) REFERENCES workspaces(id) ON DELETE RESTRICT);
                INSERT INTO deletion_guard VALUES ('{wid}');""")
        try:
            call("blocked", "DELETE", "workspace", token, {"name": "test"})
        except urllib.error.HTTPError as error:
            assert error.code in (500, 503)
        else:
            raise AssertionError("外键限制未生效")
        assert [count(t, c, wid) for t, c in tables] == [1000, 50, 1000, 1]
        sql("DROP TABLE deletion_guard;")
    result = call("delete", "DELETE", "workspace", token, {"name": "test"})
    assert result["active_workspace_id"] is None and result["workspaces"] == []
    assert all(count(t, c, wid) == 0 for t, c in tables)

for name, values in samples.items():
    p95 = sorted(values)[(len(values) * 95 + 99) // 100 - 1]
    print(f"{name} n={len(values)} p95={p95:.2f} ms")
    budget = {"register": 1500, "login": 1500, "delete": 1000}.get(name, 250)
    assert len(values) == 20 and p95 <= budget, (name, p95, budget)
