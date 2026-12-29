"""验收脚本共用的只读查询和临时测试库。"""
from contextlib import contextmanager
import csv
import io
import os
import re
import secrets
import subprocess
import time
from urllib.parse import unquote, urlsplit


def query_rows(command, env=None):
    result = subprocess.run(command, env=env, capture_output=True)
    if result.returncode:
        raise SystemExit("%s 操作失败，请检查测试库连接和权限" % command[0])
    return list(csv.reader(io.StringIO(result.stdout.decode("utf-8"), newline="")))


def sqlite_query(database, sql):
    return query_rows(["sqlite3", "-readonly", "-csv", database, sql])


def local_postgres(url):
    address = urlsplit(url)
    if (address.scheme not in ("postgresql", "postgres")
            or address.hostname not in ("127.0.0.1", "::1", "localhost")
            or address.query or address.fragment
            or not re.fullmatch(r"/[a-zA-Z0-9_-]+_test", address.path)):
        raise SystemExit("FT_TEST_POSTGRES_URL 必须指定本机专用 _test 库，不能附带连接参数")
    return address


def isolated_environment():
    return {k: v for k, v in os.environ.items()
            if not k.startswith("PG") and k != "FT_TEST_POSTGRES_URL"}


def pg_environment(url):
    env = isolated_environment()
    address = local_postgres(url)
    env.update(PGHOST=address.hostname, PGPORT=str(address.port or 5432), PGDATABASE=address.path[1:])
    if address.username:
        env["PGUSER"] = unquote(address.username)
    if address.password:
        env["PGPASSWORD"] = unquote(address.password)
    return env


def pg_query(url, sql):
    return query_rows(["psql", "-Xqtw", "--csv", "-v", "ON_ERROR_STOP=1", "-c", sql], pg_environment(url))


@contextmanager
def temporary_database(dialect, directory, filename="ledger.db"):
    if dialect == "sqlite":
        path = os.path.join(directory, filename)
        if any(c in path for c in "%?#"):
            raise SystemExit("SQLite 验收路径不能包含 %、? 或 #")
        yield Database(dialect, "sqlite://" + path)
        return
    if dialect != "postgres":
        raise ValueError(dialect)
    control = local_postgres(os.environ.get("FT_TEST_POSTGRES_URL", ""))
    name = "ftdiff_" + secrets.token_hex(12) + "_test"
    pg_query(control.geturl(), "CREATE DATABASE " + name)
    try:
        yield Database(dialect, control._replace(path="/" + name).geturl())
    finally:
        for attempt in range(3):
            try:
                pg_query(control.geturl(), "DROP DATABASE " + name)
                break
            except (SystemExit, OSError):
                if attempt == 2:
                    raise SystemExit("请手动清理本次临时测试库 " + name) from None
                time.sleep(0.2)


class Database:
    def __init__(self, dialect, url):
        self.dialect = dialect
        self.url = url

    def query(self, sql):
        if self.dialect == "sqlite":
            return sqlite_query(self.url.removeprefix("sqlite://"), sql)
        return pg_query(self.url, sql)

    def when(self, column):
        if self.dialect == "sqlite":
            return "strftime('%%Y-%%m-%%dT%%H:%%M:%%SZ', %s)" % column
        return "to_char(%s AT TIME ZONE 'UTC', 'YYYY-MM-DD\"T\"HH24:MI:SS\"Z\"')" % column
