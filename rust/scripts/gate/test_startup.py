"""通过真实启动入口检查版本边界。仅操作本次创建的临时库。"""
import argparse
from concurrent.futures import ThreadPoolExecutor
from contextlib import closing
import json
import os
import sqlite3
import subprocess
import tempfile
from unittest.mock import patch
from urllib.request import urlopen

from verification_db import Database, isolated_environment, pg_environment, temporary_database
from verification_server import BIN, Server, free_port


def execute(db, sql):
    if db.dialect == "postgres":
        db.query(sql)
    else:
        with closing(sqlite3.connect(db.url.removeprefix("sqlite://"))) as conn:
            conn.executescript(sql)


def versions(db):
    return db.query("SELECT version, applied_at FROM ft_schema_version")


def reject(db, render="true", error="storage_schema_mismatch", timeout=10):
    env = isolated_environment()
    env.update(FT_BIND=f"127.0.0.1:{free_port()}", FT_DATABASE_URL=db.url,
               FT_IMPORT_STAGING_BACKEND="memory", FT_IMPORT_STAGING_ALLOW_MEMORY="1")
    env.pop("RENDER", None)
    if render is not None:
        env["RENDER"] = render
    try:
        proc = subprocess.run([BIN / "ft-server"], env=env, capture_output=True, timeout=timeout)
    except subprocess.TimeoutExpired:
        raise AssertionError("不应开放端口的服务仍在运行") from None
    output = proc.stdout + proc.stderr
    assert proc.returncode and error.encode() in output, error
    assert db.url.encode() not in output and b"private-test-detail" not in output


def ready(db, work):
    server = Server(db, work)
    try:
        with urlopen(server.base + "/readyz", timeout=5) as res:
            assert json.load(res) == {"status": "ready", "schema_version": 9}
    finally:
        server.stop()


def snapshot(db):
    return [db.query("SELECT workspace_id, user_id, role, created_at FROM workspace_memberships")] + [
        db.query("SELECT * FROM " + table) for table in (
        "workspaces", "users", "accounts",
        "cash_transactions", "cash_mutation_receipts",
    )]


def check_lock_timeout(db):
    # 连接存活期间持有同一把锁，等服务自己的 10 秒锁超时先返回。
    with subprocess.Popen(["psql", "-XqAtw", "-v", "ON_ERROR_STOP=1"], env=pg_environment(db.url),
                          stdin=subprocess.PIPE, stdout=subprocess.PIPE, text=True) as holder:
        holder.stdin.write("SELECT pg_try_advisory_lock(hashtext('finance-tracker'), hashtext('schema'));\n")
        holder.stdin.flush()
        assert holder.stdout.readline().strip() == "t"
        reject(db, error="storage_schema_lock_failed", timeout=20)
    assert holder.returncode == 0


def settings_schema(db):
    return (
        db.query("SELECT column_name, data_type, is_nullable, character_maximum_length "
                 "FROM information_schema.columns WHERE table_schema='public' AND table_name='system_settings' "
                 "ORDER BY ordinal_position"),
        db.query("SELECT pg_get_constraintdef(oid) FROM pg_constraint "
                 "WHERE conrelid='public.system_settings'::regclass ORDER BY 1"),
    )


def check(db, work):
    if db.dialect == "postgres":
        # 模拟登录角色默认在另一 schema 建表，只有 public 是服务的目标。
        execute(db, "CREATE SCHEMA shadow")
        execute(db, "ALTER DATABASE " + db.url.rsplit("/", 1)[1] + " SET search_path TO shadow,public")
    server = Server(db, work)
    try:
        server.create_workspace("migration", "升级测试")
        account = server.cli_json("account", "create", "--name", "现金")
        server.cli("cash", "add", "--account", str(account["id"]), "--amount=-0.10",
                   "--currency", "CNY", "--type", "consumption", "--occurred-at", "2026-01-01T00:00:00Z")
    finally:
        server.stop()
    if db.dialect == "postgres":
        assert db.query("SELECT count(*) FROM pg_tables WHERE schemaname='shadow'") == [["0"]]
        original_settings = settings_schema(db)
        tls = Database("postgres", db.url + "?sslmode=require")
        if db.query("SHOW ssl") == [["on"]]:
            ready(tls, work)
        else:
            reject(tls, error="storage_unavailable")
    facts = snapshot(db)
    assert all(facts)
    if db.dialect == "postgres":
        execute(db, "ALTER TABLE workspace_memberships DROP COLUMN import_pairing_revision, DROP COLUMN import_auto_pairing; UPDATE ft_schema_version SET version=8")
        ready(db, work)
        assert db.query("SELECT import_auto_pairing, import_pairing_revision FROM workspace_memberships") == [["t", "1"]]
        assert snapshot(db) == facts
        execute(db, "ALTER TABLE workspace_memberships DROP COLUMN import_pairing_revision, DROP COLUMN import_auto_pairing")
    execute(db, "DROP TABLE system_settings; UPDATE ft_schema_version SET version=7")
    before = versions(db)
    for flag in (None, "false", "1", "TRUE"):
        reject(db, flag)
    assert versions(db) == before
    if db.dialect == "sqlite":
        reject(db)
        assert versions(db) == before and snapshot(db) == facts
        execute(db, "INSERT INTO ft_schema_version SELECT * FROM ft_schema_version; "
                    "UPDATE ft_schema_version SET version=9")
        reject(db)
        return

    check_lock_timeout(db)
    assert versions(db) == before
    execute(db, "ALTER TABLE public.cash_mutation_plans RENAME TO saved_plans")
    reject(db, error="storage_schema_migration_failed")
    execute(db, "CREATE VIEW public.cash_mutation_plans AS SELECT * FROM public.saved_plans")
    reject(db, error="storage_schema_migration_failed")
    execute(db, "DROP VIEW public.cash_mutation_plans; ALTER TABLE public.saved_plans RENAME TO cash_mutation_plans")
    assert versions(db) == before
    # 在 DDL 之后令版本写入失败，验证整个事务回滚。
    execute(db, 'ALTER TABLE ft_schema_version ADD CONSTRAINT "private-test-detail" CHECK (version = 7)')
    reject(db, error="storage_schema_migration_failed")
    assert versions(db) == before and snapshot(db) == facts
    assert db.query("SELECT to_regclass('public.system_settings') IS NULL") == [["t"]]
    execute(db, 'ALTER TABLE ft_schema_version DROP CONSTRAINT "private-test-detail"')
    with ThreadPoolExecutor(max_workers=2) as pool:
        list(pool.map(lambda _: ready(db, work), range(2)))
    after = versions(db)
    assert len(after) == 1 and after[0][0] == "9"
    assert settings_schema(db) == original_settings
    assert db.query("SELECT * FROM public.system_settings") == []
    assert db.query("SELECT count(*) FROM pg_tables WHERE schemaname='shadow'") == [["0"]]
    ready(db, work)
    assert versions(db) == after and snapshot(db) == facts
    execute(db, "INSERT INTO ft_schema_version SELECT * FROM ft_schema_version")
    reject(db)
    assert versions(db) == after * 2
    execute(db, "DELETE FROM ft_schema_version")
    reject(db)
    for version in (6, 10):
        execute(db, f"INSERT INTO ft_schema_version VALUES ({version},now())")
        reject(db)
        assert versions(db)[0][0] == str(version)
        execute(db, "DELETE FROM ft_schema_version")
    execute(db, "DROP TABLE public.ft_schema_version")
    reject(db)
    assert snapshot(db) == facts


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("--pg", action="store_true")
    args = parser.parse_args()
    with patch.dict(os.environ, RENDER="true"):
        for dialect in (["sqlite", "postgres"] if args.pg else ["sqlite"]):
            with tempfile.TemporaryDirectory() as work, temporary_database(dialect, work) as database:
                check(database, work)
                print(f"startup: {dialect} ok")
