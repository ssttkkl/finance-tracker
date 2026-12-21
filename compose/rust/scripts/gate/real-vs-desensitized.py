#!/usr/bin/env python3
"""真实账单 vs 脱敏账单：14 份全量差分（**本机必跑，CI 不可跑**）。

原始语料不在仓库里（`~/.ft/bills/账单流水`），脱敏语料是 `scripts/gate/fixtures-full/`。
脚本做的是核心不变量：**脱敏前后导入结果必须一致**。audit 通过 ≠ 等价，两个都要。

每轮（默认 4 轮，每轮重新洗牌导入顺序）两侧各自起一个全新库，按**同一顺序**导入全部
14 份账单，然后逐字段比较：

1. 每份文件的解析行数与新增行数（跨文件重叠去重）；
2. 同文件重放：新键再导一次必须 0 新增；同键同批次重放必须返回同一张收据；
3. 事实多重集：脱敏侧按 `map.json` **反向折算回原始值**后，与真实侧逐字段全等
   （UTC 时间、金额、币种、收/支符号、record_type、record_subtype、来源、状态、粒度、来源标记）；
4. 关系：条数、种类、金额、方向（主/次角色）、状态，以及两端点折算后的事实；
5. `ledger_seq` 递增轨迹（每份文件确认后的值）与收据结构（`result_summary` 的键集与数值）。

折算方向说明：`map.json` 是「原始值 → 占位」，所以把**脱敏侧**的对方/备注/账号替换回原始值，
再与真实侧比较。凡是 `map.json` 里没有的值按恒等处理（如建行「摘要」这类没有脱敏的语义列）。

用法：
  real-vs-desensitized.py [工作目录] [轮数] [seed] [--pg]

  --pg 需要本机 FT_TEST_POSTGRES_URL 和 psql。只输出计数和差异类别。
"""

import argparse
import csv
import io
import glob
from pathlib import Path
import secrets
import tempfile
from contextlib import contextmanager
from urllib.parse import unquote, urlsplit
from fixture_mappings import map_cell, mapped_inputs
import json
import os
import random
import socket
import subprocess
import sys
import time
import urllib.request
from collections import Counter
from decimal import Decimal

HERE = os.path.dirname(os.path.abspath(__file__))
ROOT = os.path.abspath(os.path.join(HERE, "..", ".."))
BIN = os.path.join(ROOT, "target", "debug")
DESENSITIZED = os.path.join(HERE, "fixtures-full")
REAL = os.path.expanduser("~/.ft/bills/账单流水")
MAP_PATH = os.path.join(DESENSITIZED, "map.json")

SOURCES = {".csv": "alipay", ".xlsx": "wechat", ".xls": "ccb_debit"}
SOURCE_ACCOUNT = {"alipay": "支付宝", "wechat": "微信", "ccb_debit": "建行储蓄卡"}
FAILURES = []


# ---------- 基础工具 ----------
def free_port():
    with socket.socket() as sock:
        sock.bind(("127.0.0.1", 0))
        return sock.getsockname()[1]


def canonical(text):
    value = Decimal(str(text))
    out = format(value, "f")
    if "." in out:
        out = out.rstrip("0").rstrip(".")
    return out or "0"


def norm_time(text):
    text = str(text).strip().replace(" ", "T")
    if text.endswith("Z"):
        return text
    if text.endswith("+00:00"):
        return text[:-6] + "Z"
    if text.endswith("+00"):
        return text[:-3] + "Z"
    return text + "Z"


def files_in(directory):
    found = {}
    for path in sorted(glob.glob(os.path.join(directory, "*"))):
        extension = os.path.splitext(path)[1].lower()
        if extension in SOURCES:
            found[os.path.basename(path)] = SOURCES[extension]
    return found


class ReverseMap:
    """`map.json`（原始值 → 占位）的逆表：占位 → 原始值。"""

    def __init__(self, path):
        with open(path, encoding="utf-8") as source:
            document = json.load(source)
        self.placeholder_to_original = {}
        self.original_to_placeholder = {}
        self.groups = {}
        for group, block in document.get("columns", {}).items():
            for item in block.get("entries", []):
                original, placeholder = item["original"], item["placeholder"]
                self.original_to_placeholder[original] = placeholder
                self.groups.setdefault(group, {})[placeholder] = original
                if placeholder in self.placeholder_to_original \
                        and self.placeholder_to_original[placeholder] != original:
                    raise SystemExit("map.json 有占位对应多个原值")
                self.placeholder_to_original[placeholder] = original

    def restore(self, value):
        """占位 → 原始值；不是占位就原样返回（并计入 identity 回退）。"""
        value = "" if value is None else str(value)
        return map_cell(value, self.placeholder_to_original)


# ---------- 数据库 ----------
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
            or address.query or address.fragment or "%" in address.path
            or not address.path.endswith("_test") or address.path.count("/") != 1):
        raise SystemExit("FT_TEST_POSTGRES_URL 必须指定本机专用 _test 库，不能附带连接参数")
    return address


def pg_query(url, sql):
    env = {k: v for k, v in os.environ.items() if not k.startswith("PG")}
    address = local_postgres(url)
    env.update(PGHOST=address.hostname, PGPORT=str(address.port or 5432), PGDATABASE=address.path[1:])
    if address.username:
        env["PGUSER"] = unquote(address.username)
    if address.password:
        env["PGPASSWORD"] = unquote(address.password)
    return query_rows(["psql", "-Xqt", "--csv", "-v", "ON_ERROR_STOP=1", "-c", sql], env)


@contextmanager
def temporary_database(dialect, directory):
    if dialect == "sqlite":
        yield Database(dialect, "sqlite://" + os.path.join(directory, "ledger.db"))
        return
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
        # 注意：`%` 只会作用于格式化字符串本身，替换进去的值不再被解释，
        # 所以这里用 `%s`（曾误写成 `%%s`，导致 PG 端 collect 直接抛 TypeError）。
        return "to_char(%s AT TIME ZONE 'UTC', 'YYYY-MM-DD\"T\"HH24:MI:SS\"Z\"')" % column


class Server:
    def __init__(self, database, workdir):
        self.database = database
        self.workdir = workdir
        self.port = free_port()
        self.base = "http://127.0.0.1:%d" % self.port
        os.makedirs(workdir, exist_ok=True)
        self.env = dict(os.environ)
        self.env.update({
            "FT_DATABASE_URL": database.url,
            "FT_BIND": "127.0.0.1:%d" % self.port,
            "FT_IMPORT_STAGING_BACKEND": "memory",
            "FT_IMPORT_STAGING_ALLOW_MEMORY": "1",
            "FT_SERVER_URL": self.base,
            "FT_CLI_STATE": os.path.join(workdir, "cli.json"),
        })
        self.process = subprocess.Popen(
            [os.path.join(BIN, "ft-server")], env=self.env,
            stdout=subprocess.DEVNULL, stderr=subprocess.STDOUT)
        try:
            self.wait_ready()
        except BaseException:
            self.stop()
            raise

    def wait_ready(self):
        for _ in range(160):
            try:
                with urllib.request.urlopen(self.base + "/healthz", timeout=1) as response:
                    if response.status == 200:
                        return
            except Exception:
                time.sleep(0.25)
        raise SystemExit("服务端未就绪")

    def cli(self, *args, expect_ok=True):
        result = subprocess.run([os.path.join(BIN, "ft-cli")] + list(args),
                                capture_output=True, text=True, env=self.env)
        if expect_ok and result.returncode != 0:
            raise SystemExit("ft-cli %s 失败，退出码 %d" % (" ".join(args[:2]), result.returncode))
        return result

    def cli_json(self, *args):
        result = self.cli(*args)
        try:
            return json.loads(result.stdout)
        except json.JSONDecodeError:
            raise SystemExit("ft-cli 输出不是 JSON") from None

    def stop(self):
        self.process.terminate()
        try:
            self.process.wait(timeout=10)
        except subprocess.TimeoutExpired:
            self.process.kill()
            self.process.wait()


def import_file(server, path, account_id, idempotency_key=None):
    args = ["import", "run", *mapped_inputs(server.cli_json, path, account_id)]
    if idempotency_key:
        args += ["--idempotency-key", idempotency_key]
    return server.cli_json(*args)


# ---------- 一侧一轮的完整取证 ----------
def run_side(label, corpus, files, order, database, workdir, restore):
    """导入全部账单并导出事实/关系/收据；返回可比较的规范化结构。"""
    server = Server(database, workdir)
    try:
        server.cli("auth", "register", "--email", "%s@example.invalid" % label,
                   "--password", "Compare-1234")
        server.cli("workspace", "create", "--name", "对照-" + label)
        accounts = {}
        for source in ("alipay", "wechat", "ccb_debit"):
            created = server.cli_json("account", "create", "--name", SOURCE_ACCOUNT[source])
            accounts[source] = created.get("account_id") or created["id"]

        per_file = {}
        trajectory = []
        first_batch = None
        first_key = None
        for index, filename in enumerate(order):
            # 幂等键进 HTTP 头，必须是 ASCII：用序号，不用文件名。
            key = "cmp-%s-%02d" % (label, index)
            if first_key is None:
                first_key = key
            result = import_file(server, os.path.join(corpus, filename), accounts[files[filename]], key)
            per_file[filename] = {
                "parsed": result.get("upload", {}).get("row_count"),
                "inserted": result.get("confirm", {}).get("inserted"),
                "review_total": result.get("review_total"),
            }
            trajectory.append(result.get("confirm", {}).get("ledger_seq"))
            if first_batch is None:
                first_batch = result["batch_id"]
                first_receipt = result["confirm"]

        # 同键同批次重放：必须返回同一张收据（replayed=true，result_summary 与首次一致）。
        replay_same_key = server.cli_json("import", "confirm", str(first_batch),
                                         "--idempotency-key", str(first_key))
        # 新键再导同一份文件：身份去重生效，必须 0 新增。
        replay_new = import_file(server, os.path.join(corpus, order[0]), accounts[files[order[0]]],
                                 "replay-new-%s" % label)

        facts, entries, components, relations, receipts, ledger_seq = collect(database, restore)
    finally:
        server.stop()
    return {
        "per_file": per_file,
        "first_receipt": first_receipt,
        "trajectory": trajectory,
        "replay_new": replay_new.get("confirm", {}).get("inserted"),
        "replay_same_key": replay_same_key,
        "facts": facts,
        "entries": entries,
        "components": components,
        "relations": relations,
        "receipts": receipts,
        "ledger_seq": ledger_seq,
    }


def receipt_shape(summary):
    return (tuple(sorted(summary)), summary["inserted"], summary["entries"],
            summary["drafts"], summary["ledger_seq"])


def collect(database, restore):
    """从库里读事实/分录/组成/关系/收据；脱敏侧按 map.json 折算回原始值。"""
    facts = Counter()
    rows = database.query(
        "SELECT source_type, record_id, %s, amount, currency, counterparty, note, record_type, "
        "record_subtype, state, cash_granularity, coalesce(record_origin,'') FROM cash_transactions "
        "WHERE deleted_at IS NULL ORDER BY occurred_at, record_id" % database.when("occurred_at"))
    for line in rows:
        source_type, record_id, occurred_at, amount, currency, counterparty, note, record_type, \
            record_subtype, state, granularity, origin = line
        facts[(source_type, restore(counterparty), restore(note), norm_time(occurred_at),
               canonical(amount), currency, record_type, record_subtype, state, granularity,
               origin)] += 1

    entries = Counter()
    for line in database.query("SELECT note, counterparty FROM cash_entries ORDER BY 1"):
        note, counterparty = line
        entries[(restore(note), restore(counterparty))] += 1

    components = Counter()
    for line in database.query(
            "SELECT amount, currency, ordinal FROM cash_transaction_components ORDER BY cash_transaction_id, ordinal"):
        amount, currency, ordinal = line
        components[(canonical(amount) if amount else None, currency, ordinal)] += 1

    relations = Counter()
    for line in database.query(
        "SELECT r.kind, r.applied_amount, r.primary_role, r.secondary_role, r.state, r.active, "
        "%s, p.amount, p.counterparty, p.record_type, "
        "%s, s.amount, s.counterparty, s.record_type "
        "FROM transaction_relations r "
        "JOIN cash_transactions p ON p.id = r.primary_transaction_id "
        "JOIN cash_transactions s ON s.id = r.secondary_transaction_id "
        "ORDER BY r.kind, r.applied_amount" % (database.when("p.occurred_at"), database.when("s.occurred_at"))):
        (kind, applied, primary_role, secondary_role, state, active, p_time, p_amount, p_counterparty,
         p_type, s_time, s_amount, s_counterparty, s_type) = line
        relations[(kind, canonical(applied), primary_role, secondary_role, state, active,
                   norm_time(p_time), canonical(p_amount), restore(p_counterparty), p_type,
                   norm_time(s_time), canonical(s_amount), restore(s_counterparty), s_type)] += 1

    receipts = []
    for line in database.query(
            "SELECT operation_kind, result_summary FROM cash_mutation_receipts WHERE operation_kind='import_confirm' ORDER BY created_at, id"):
        kind, summary = line
        parsed = json.loads(summary)
        # batch_id / receipt_id 是随机制品，结构与计数必须一致，值不比。
        receipts.append((kind, receipt_shape(parsed)))

    ledger_seq = database.query("SELECT ledger_seq FROM workspaces ORDER BY id LIMIT 1")
    return facts, entries, components, relations, receipts, int(ledger_seq[0][0]) if ledger_seq else -1


# ---------- 比较 ----------
def same_receipt(first, replay):
    summary = replay.get("result_summary") or {}
    return (replay.get("replayed") is True and bool(first.get("receipt_id"))
            and first["receipt_id"] == replay.get("receipt_id") and bool(first.get("batch_id"))
            and all(first.get(k) is not None and first[k] == summary.get(k)
                    for k in ("batch_id", "inserted", "drafts", "ledger_seq"))
            and summary.get("entries") == first["inserted"])


def compare_round(round_index, real, des, order):
    tag = "第 %d 轮" % round_index

    def fail(message):
        FAILURES.append("%s %s" % (tag, message))

    for index, filename in enumerate(order, 1):
        left, right = real["per_file"][filename], des["per_file"][filename]
        if left["parsed"] != right["parsed"]:
            fail("文件 %s 解析行数 %s / %s（真实/脱敏）" % (index, left["parsed"], right["parsed"]))
        if left["inserted"] != right["inserted"]:
            fail("文件 %s 新增行数 %s / %s（真实/脱敏）" % (index, left["inserted"], right["inserted"]))
        if left["review_total"] != right["review_total"]:
            fail("文件 %s 预览总数 %s / %s" % (index, left["review_total"], right["review_total"]))

    if sum(real["facts"].values()) != sum(des["facts"].values()):
        fail("跨文件去重后总行数 %d / %d" % (sum(real["facts"].values()), sum(des["facts"].values())))
    if real["facts"] != des["facts"]:
        fail("流水不同，真实侧多 %d 条，脱敏侧多 %d 条" % (
            sum((real["facts"] - des["facts"]).values()), sum((des["facts"] - real["facts"]).values())))
    if real["entries"] != des["entries"]:
        fail("分录多重集不等：%d / %d 条" % (sum(real["entries"].values()), sum(des["entries"].values())))
    if real["components"] != des["components"]:
        fail("组成项多重集不等：%d / %d 条" % (sum(real["components"].values()), sum(des["components"].values())))

    if sum(real["relations"].values()) != sum(des["relations"].values()):
        fail("关系条数 %d / %d" % (sum(real["relations"].values()), sum(des["relations"].values())))
    if real["relations"] != des["relations"]:
        fail("关联内容不同")

    if real["trajectory"] != des["trajectory"]:
        fail("ledger_seq 轨迹 %s / %s" % (real["trajectory"], des["trajectory"]))
    if real["ledger_seq"] != des["ledger_seq"]:
        fail("库内 ledger_seq %s / %s" % (real["ledger_seq"], des["ledger_seq"]))
    if real["replay_new"] != des["replay_new"]:
        fail("同文件新键重放新增 %s / %s" % (real["replay_new"], des["replay_new"]))
    if real["replay_new"] != 0:
        fail("同文件新键重放不是 0 新增：真实侧 %s" % real["replay_new"])
    if des["replay_new"] != 0:
        fail("同文件新键重放不是 0 新增：脱敏侧 %s" % des["replay_new"])

    if real["receipts"] != des["receipts"]:
        fail("收据结构或计数不同")
    for side, result in (("真实", real), ("脱敏", des)):
        if not same_receipt(result["first_receipt"], result["replay_same_key"]):
            fail("%s侧同键重放没有返回原收据" % side)


def compare_side(label, corpus, files, order, dialect, base_work, restore):
    with tempfile.TemporaryDirectory(dir=base_work, prefix="ft-diff-") as directory:
        with temporary_database(dialect, directory) as database:
            return run_side(label, corpus, files, order, database, directory, restore)


def run_matrix(label, dialect, rounds, files, order_of, seed, base_work):
    """在一端上跑完全部轮次；返回失败数变化前的 FAILURES 起点。"""
    restore = ReverseMap(MAP_PATH).restore
    start = len(FAILURES)
    print("=== %s 端：%d 轮 ===" % (label, rounds))
    for round_index in range(1, rounds + 1):
        order = order_of(round_index)
        real = compare_side("real%d" % round_index, REAL, files, order, dialect, base_work,
                            lambda value: "" if value is None else str(value))
        des = compare_side("des%d" % round_index, DESENSITIZED, files, order, dialect, base_work, restore)
        compare_round(round_index, real, des, order)
        print("第 %d 轮 真实 %d 行 / 脱敏 %d 行，关系 %d / %d，ledger_seq %d / %d 条收据 %d / %d" % (
            round_index,
            sum(real["facts"].values()), sum(des["facts"].values()),
            sum(real["relations"].values()), sum(des["relations"].values()),
            real["ledger_seq"], des["ledger_seq"], len(real["receipts"]), len(des["receipts"])))
    return len(FAILURES) - start


def arguments(argv):
    parser = argparse.ArgumentParser()
    parser.add_argument("work", nargs="?", type=Path, default=Path(tempfile.gettempdir()))
    parser.add_argument("rounds", nargs="?", type=int, default=4)
    parser.add_argument("seed", nargs="?", type=int, default=20261214)
    parser.add_argument("--pg", action="store_true")
    args = parser.parse_args(argv)
    args.work = args.work.resolve()
    if args.work.is_relative_to(Path(ROOT).resolve().parents[1]):
        raise SystemExit("请在仓库外选择临时目录")
    return args


def main():
    args = arguments(sys.argv[1:])
    work, rounds, seed, with_postgres = args.work, args.rounds, args.seed, args.pg
    if rounds < 1:
        raise SystemExit("轮数必须大于零")
    if with_postgres:
        local_postgres(os.environ.get("FT_TEST_POSTGRES_URL", ""))
    if work:
        os.makedirs(work, exist_ok=True)
    if not os.path.isfile(MAP_PATH):
        raise SystemExit("缺少 %s：先跑 python3 scripts/gate/make-fixtures-full.py" % MAP_PATH)
    if not os.path.isdir(REAL):
        raise SystemExit("缺少原始账单目录 %s（本机必跑，CI 不可跑）" % REAL)
    if not os.access(os.path.join(BIN, "ft-server"), os.X_OK):
        raise SystemExit("缺少 target/debug/ft-server，先跑 cargo build")

    real_files = files_in(REAL)
    des_files = files_in(DESENSITIZED)
    if len(real_files) != 14 or real_files != des_files:
        raise SystemExit("两侧需要同一组 14 份账单")
    files = real_files

    def order_of(round_index):
        rng = random.Random(seed + round_index)
        order = sorted(files)
        rng.shuffle(order)
        return order

    print("对照 %d 份账单 / %d 轮 / seed=%d / 数据库 %s" % (
        len(files), rounds, seed, "SQLite + PostgreSQL" if with_postgres else "SQLite"))
    run_matrix("SQLite", "sqlite", rounds, files, order_of, seed, work)
    if with_postgres:
        run_matrix("PostgreSQL", "postgres", rounds, files, order_of, seed, work)

    if FAILURES:
        print("差分结论：存在差异 %d 处" % len(FAILURES))
        for item in FAILURES[:20]:
            print("  差异：" + item)
        return 1
    print("差分结论：脱敏前后导入结果完全一致（事实多重集 / 关系组 / 收据结构 / ledger_seq 轨迹）")
    return 0


if __name__ == "__main__":
    sys.exit(main())
