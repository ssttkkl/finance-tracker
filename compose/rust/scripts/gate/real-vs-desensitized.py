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

  --pg：额外在一片临时 PostgreSQL 18 容器上把 SQLite 的全套断言再跑一遍（双端各一遍）。

产出：每轮每侧一行摘要；末尾「差分结论」。任何不等都会指出字段，并尽量定位到文件与行。
"""

import glob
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
PG_CONTAINER = "ft-diff-pg"
PG_PORT = 15498
PG_USER = "perf"
PG_PASSWORD = "perf"

FAILURES = []


# ---------- 基础工具 ----------
def free_port():
    with socket.socket() as sock:
        sock.bind(("127.0.0.1", 0))
        return sock.getsockname()[1]


def canonical(text):
    value = Decimal(str(text))
    out = format(value.normalize(), "f")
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
        document = json.load(open(path, encoding="utf-8"))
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
                    raise SystemExit("map.json 不是双射：占位 %r 对应多个原值" % placeholder)
                self.placeholder_to_original[placeholder] = original

    def restore(self, value):
        """占位 → 原始值；不是占位就原样返回（并计入 identity 回退）。"""
        value = "" if value is None else str(value)
        if value in self.placeholder_to_original:
            return self.placeholder_to_original[value]
        return value


# ---------- 数据库 ----------
def sqlite_query(database, sql):
    result = subprocess.run(["sqlite3", "-separator", "\x1f", database, sql],
                            capture_output=True, text=True)
    if result.returncode != 0:
        raise SystemExit("sqlite3 查询失败: %s\n%s" % (sql[:120], result.stderr[-400:]))
    return [line for line in result.stdout.splitlines() if line]


def pg_query(container, database, sql):
    result = subprocess.run(["docker", "exec", container, "psql", "-XqAt", "-F", "\x1f",
                             "-U", PG_USER, "-d", database, "-c", sql],
                            capture_output=True, text=True)
    if result.returncode != 0:
        raise SystemExit("psql 查询失败: %s\n%s" % (sql[:120], result.stderr[-400:]))
    return [line for line in result.stdout.splitlines() if line]


class Database:
    """一侧一轮的库：SQLite 是文件，PostgreSQL 是容器里的一次性库。"""

    def __init__(self, dialect, workdir, name):
        self.dialect = dialect
        self.workdir = workdir
        self.name = name
        os.makedirs(workdir, exist_ok=True)
        self.path = os.path.join(workdir, "ledger.db")
        if dialect == "sqlite":
            if os.path.exists(self.path):
                os.remove(self.path)
            self.url = "sqlite://" + self.path
        else:
            subprocess.run(["docker", "exec", PG_CONTAINER, "psql", "-XqAt", "-U", PG_USER,
                            "-d", "postgres", "-c",
                            "DROP DATABASE IF EXISTS %s" % name], capture_output=True, text=True)
            result = subprocess.run(["docker", "exec", PG_CONTAINER, "psql", "-XqAt", "-U", PG_USER,
                                     "-d", "postgres", "-c", "CREATE DATABASE %s" % name],
                                    capture_output=True, text=True)
            if result.returncode != 0:
                raise SystemExit("建库失败: %s" % result.stderr[-300:])
            self.url = "postgresql://%s:%s@127.0.0.1:%d/%s" % (
                PG_USER, PG_PASSWORD, PG_PORT, name)

    def query(self, sql):
        if self.dialect == "sqlite":
            return sqlite_query(self.path, sql)
        return pg_query(PG_CONTAINER, self.name, sql)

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
            stdout=open(os.path.join(workdir, "server.log"), "w"), stderr=subprocess.STDOUT)
        self.wait_ready()

    def wait_ready(self):
        for _ in range(160):
            try:
                with urllib.request.urlopen(self.base + "/healthz", timeout=1) as response:
                    if response.status == 200:
                        return
            except Exception:
                time.sleep(0.25)
        raise SystemExit("服务端未就绪: %s（见 %s/server.log）" % (self.base, self.workdir))

    def cli(self, *args, expect_ok=True):
        result = subprocess.run([os.path.join(BIN, "ft-cli")] + list(args),
                                capture_output=True, text=True, env=self.env)
        if expect_ok and result.returncode != 0:
            raise SystemExit("ft-cli %s 失败: %s%s" % (" ".join(args), result.stdout[-300:],
                                                      result.stderr[-300:]))
        return result

    def cli_json(self, *args):
        result = self.cli(*args)
        try:
            return json.loads(result.stdout)
        except json.JSONDecodeError:
            raise SystemExit("ft-cli %s 输出不是 JSON: %r" % (" ".join(args), result.stdout[-300:]))

    def stop(self):
        self.process.terminate()
        try:
            self.process.wait(timeout=10)
        except subprocess.TimeoutExpired:
            self.process.kill()


def import_file(server, path, account_id, idempotency_key=None):
    args = ["import", "run", path, "--account-id", str(account_id)]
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
        first_seq = None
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
                first_seq = result["review_ledger_seq"]
                first_batch = result.get("batch_id")

        # 同键同批次重放：必须返回同一张收据（replayed=true，result_summary 与首次一致）。
        replay_same_key = server.cli_json("import", "confirm", str(first_batch),
                                         "--ledger-seq", str(first_seq),
                                         "--account-id", str(accounts[files[order[0]]]),
                                         "--idempotency-key", str(first_key))
        # 新键再导同一份文件：身份去重生效，必须 0 新增。
        replay_new = import_file(server, os.path.join(corpus, order[0]), accounts[files[order[0]]],
                                 "replay-new-%s" % label)

        facts, entries, components, relations, receipts, ledger_seq = collect(database, restore)
    finally:
        server.stop()
    return {
        "per_file": per_file,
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


def collect(database, restore):
    """从库里读事实/分录/组成/关系/收据；脱敏侧按 map.json 折算回原始值。"""
    facts = Counter()
    rows = database.query(
        "SELECT source_type, record_id, %s, amount, currency, counterparty, note, record_type, "
        "record_subtype, state, cash_granularity, coalesce(record_origin,'') FROM cash_transactions "
        "WHERE deleted_at IS NULL ORDER BY occurred_at, record_id" % database.when("occurred_at"))
    for line in rows:
        source_type, record_id, occurred_at, amount, currency, counterparty, note, record_type, \
            record_subtype, state, granularity, origin = line.split("\x1f")
        facts[(source_type, restore(counterparty), restore(note), norm_time(occurred_at),
               canonical(amount), currency, record_type, record_subtype, state, granularity,
               origin)] += 1

    entries = Counter()
    for line in database.query("SELECT note, counterparty FROM cash_entries ORDER BY 1"):
        note, counterparty = line.split("\x1f")
        entries[(restore(note), restore(counterparty))] += 1

    components = Counter()
    for line in database.query(
            "SELECT amount, currency, ordinal FROM cash_transaction_components ORDER BY cash_transaction_id, ordinal"):
        amount, currency, ordinal = line.split("\x1f")
        components[(canonical(amount), currency, ordinal)] += 1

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
         p_type, s_time, s_amount, s_counterparty, s_type) = line.split("\x1f")
        relations[(kind, canonical(applied), primary_role, secondary_role, state, active,
                   norm_time(p_time), canonical(p_amount), restore(p_counterparty), p_type,
                   norm_time(s_time), canonical(s_amount), restore(s_counterparty), s_type)] += 1

    receipts = []
    for line in database.query(
            "SELECT operation_kind, result_summary FROM cash_mutation_receipts ORDER BY created_at, id"):
        kind, summary = line.split("\x1f")
        parsed = json.loads(summary)
        # batch_id / receipt_id 是随机制品，结构与计数必须一致，值不比。
        receipts.append((kind, tuple(sorted(parsed)), parsed.get("inserted"),
                         parsed.get("entries"), parsed.get("ledger_seq")))

    ledger_seq = database.query("SELECT ledger_seq FROM workspaces ORDER BY id LIMIT 1")
    return facts, entries, components, relations, receipts, int(ledger_seq[0]) if ledger_seq else -1


# ---------- 比较 ----------
def compare_round(round_index, real, des, order):
    tag = "第 %d 轮" % round_index

    def fail(message):
        FAILURES.append("%s %s" % (tag, message))

    for filename in order:
        left, right = real["per_file"][filename], des["per_file"][filename]
        if left["parsed"] != right["parsed"]:
            fail("%s 解析行数 %s / %s（真实/脱敏）" % (filename, left["parsed"], right["parsed"]))
        if left["inserted"] != right["inserted"]:
            fail("%s 新增行数 %s / %s（真实/脱敏）" % (filename, left["inserted"], right["inserted"]))
        if left["review_total"] != right["review_total"]:
            fail("%s 核对页总数 %s / %s" % (filename, left["review_total"], right["review_total"]))

    if sum(real["facts"].values()) != sum(des["facts"].values()):
        fail("跨文件去重后总行数 %d / %d" % (sum(real["facts"].values()), sum(des["facts"].values())))
    if real["facts"] != des["facts"]:
        missing = [key for key in real["facts"] if key not in des["facts"]]
        extra = [key for key in des["facts"] if key not in real["facts"]]
        counted = [(key, real["facts"][key], des["facts"].get(key, 0)) for key in real["facts"]
                   if des["facts"].get(key, 0) != real["facts"][key]]
        fail("事实多重集不等：真实独有 %d 条 / 脱敏独有 %d 条 / 计数不同的键 %d 个；例如 %s" % (
            len(missing), len(extra), len(counted),
            (missing[:1] or extra[:1] or [key for key, _l, _r in counted[:1]])))
    if real["entries"] != des["entries"]:
        fail("分录多重集不等：%d / %d 条" % (sum(real["entries"].values()), sum(des["entries"].values())))
    if real["components"] != des["components"]:
        fail("组成项多重集不等：%d / %d 条" % (sum(real["components"].values()), sum(des["components"].values())))

    if sum(real["relations"].values()) != sum(des["relations"].values()):
        fail("关系条数 %d / %d" % (sum(real["relations"].values()), sum(des["relations"].values())))
    if real["relations"] != des["relations"]:
        missing = [key for key in real["relations"] if key not in des["relations"]]
        extra = [key for key in des["relations"] if key not in real["relations"]]
        fail("关系组不等：真实独有 %d / 脱敏独有 %d；例如 %s" % (
            len(missing), len(extra), (missing[:1] or extra[:1])))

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
        fail("收据结构不等：%d / %d 张；真实 %s / 脱敏 %s" % (
            len(real["receipts"]), len(des["receipts"]),
            real["receipts"][:1], des["receipts"][:1]))

    def replay_shape(response):
        summary = response.get("result_summary") or {}
        return (response.get("replayed"), tuple(sorted(summary)),
                summary.get("inserted"), summary.get("entries"), summary.get("ledger_seq"))

    left, right = replay_shape(real["replay_same_key"]), replay_shape(des["replay_same_key"])
    if left != right:
        fail("同键重放收据不等：%s / %s" % (left, right))
    for side, response in (("真实", real["replay_same_key"]), ("脱敏", des["replay_same_key"])):
        if response.get("replayed") is not True:
            fail("同键重放未标记 replayed：%s 侧 %s" % (side, response.get("replayed")))
        summary = response.get("result_summary") or {}
        if summary.get("inserted") != real["per_file"][order[0]]["inserted"]:
            fail("同键重放返回的 inserted 与首次不同：%s 侧 %s / 首次 %s" % (
                side, summary.get("inserted"), real["per_file"][order[0]]["inserted"]))


def ensure_postgres():
    """起一片临时 PostgreSQL 18；用完停掉。"""
    subprocess.run(["docker", "rm", "-f", PG_CONTAINER], capture_output=True, text=True)
    started = subprocess.run(
        ["docker", "run", "-d", "--name", PG_CONTAINER,
         "-e", "POSTGRES_PASSWORD=%s" % PG_PASSWORD,
         "-e", "POSTGRES_USER=%s" % PG_USER,
         "-e", "POSTGRES_DB=postgres",
         "-p", "%d:5432" % PG_PORT, "postgres:18-alpine"],
        capture_output=True, text=True)
    if started.returncode != 0:
        raise SystemExit("起 PostgreSQL 容器失败: %s" % started.stderr[-400:])
    # `pg_isready` 会在 entrypoint 的临时实例上就先返回 OK，随后临时实例关停重启，
    # 首批连接会被 reset（实测过一次 503 storage_unavailable）。这里要求「连续两次真查询成功」。
    ready_streak = 0
    for _ in range(120):
        probe = subprocess.run(["docker", "exec", PG_CONTAINER, "psql", "-XqAt", "-U", PG_USER,
                                "-d", "postgres", "-c", "SELECT 1"], capture_output=True, text=True)
        if probe.returncode == 0 and probe.stdout.strip() == "1":
            ready_streak += 1
            if ready_streak >= 2:
                return
        else:
            ready_streak = 0
        time.sleep(1)
    raise SystemExit("PostgreSQL 容器未就绪")


def run_matrix(label, dialect, rounds, files, order_of, seed, base_work):
    """在一端上跑完全部轮次；返回失败数变化前的 FAILURES 起点。"""
    restore = ReverseMap(MAP_PATH).restore
    start = len(FAILURES)
    print("=== %s 端：%d 轮 ===" % (label, rounds))
    for round_index in range(1, rounds + 1):
        order = order_of(round_index)
        workdir = os.path.join(base_work, "%s-round%d" % (dialect, round_index))
        real_db = Database(dialect, os.path.join(workdir, "real"), "ftdiff_r%d_real" % round_index)
        des_db = Database(dialect, os.path.join(workdir, "des"), "ftdiff_r%d_des" % round_index)
        real = run_side("real%d" % round_index, REAL, files, order, real_db,
                        os.path.join(workdir, "real"), lambda value: "" if value is None else str(value))
        des = run_side("des%d" % round_index, DESENSITIZED, files, order, des_db,
                       os.path.join(workdir, "des"), restore)
        compare_round(round_index, real, des, order)
        print("第 %d 轮 顺序=%s → 真实 %d 行 / 脱敏 %d 行，关系 %d / %d，ledger_seq %d / %d 条收据 %d / %d" % (
            round_index, ",".join(name[:12] for name in order),
            sum(real["facts"].values()), sum(des["facts"].values()),
            sum(real["relations"].values()), sum(des["relations"].values()),
            real["ledger_seq"], des["ledger_seq"], len(real["receipts"]), len(des["receipts"])))
    return len(FAILURES) - start


def main():
    work = sys.argv[1] if len(sys.argv) > 1 and not sys.argv[1].startswith("-") else "/tmp/ft-real-vs-desensitized"
    rounds = int(sys.argv[2]) if len(sys.argv) > 2 else 4
    seed = int(sys.argv[3]) if len(sys.argv) > 3 else 20261214
    with_postgres = "--pg" in sys.argv

    if not os.path.isfile(MAP_PATH):
        raise SystemExit("缺少 %s：先跑 python3 scripts/gate/make-fixtures-full.py" % MAP_PATH)
    if not os.path.isdir(REAL):
        raise SystemExit("缺少原始账单目录 %s（本机必跑，CI 不可跑）" % REAL)
    if not os.access(os.path.join(BIN, "ft-server"), os.X_OK):
        raise SystemExit("缺少 target/debug/ft-server，先跑 cargo build")

    real_files = files_in(REAL)
    des_files = files_in(DESENSITIZED)
    if set(real_files) != set(des_files):
        raise SystemExit("两侧文件集不一致：真实独有 %s / 脱敏独有 %s" % (
            sorted(set(real_files) - set(des_files)), sorted(set(des_files) - set(real_files))))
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
        ensure_postgres()
        try:
            run_matrix("PostgreSQL", "postgres", rounds, files, order_of, seed, work)
        finally:
            subprocess.run(["docker", "rm", "-f", PG_CONTAINER], capture_output=True, text=True)

    if FAILURES:
        print("差分结论：存在差异 %d 处" % len(FAILURES))
        for item in FAILURES[:20]:
            print("  差异：" + item)
        return 1
    print("差分结论：脱敏前后导入结果完全一致（事实多重集 / 关系组 / 收据结构 / ledger_seq 轨迹）")
    return 0


if __name__ == "__main__":
    sys.exit(main())
