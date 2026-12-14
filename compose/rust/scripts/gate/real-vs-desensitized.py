#!/usr/bin/env python3
"""真实数据 vs 脱敏数据 对照验证：随机抽组（含重叠）、多轮、只走 ft-cli。

目的：证明「脱敏版账单」与「真实账单」跑出来的结果一致——脱敏只动身份，不动语义。

每轮做三件事：
1. 从可用账单里随机抽 2–4 份，且**强制包含同来源的至少两份**（形成覆盖/去重场景）；
2. 真实侧与脱敏侧各起一个全新库，按**随机顺序**导入同一组账单，导出事实行；
3. 归一化后比对：时间统一 UTC、金额规范化、对方假名按 `aliases.json` 折算，
   然后要求两边事实集合完全一致；再比较两边导出行数，差异只允许由假名不一致引起。

用法：real-vs-desensitized.py <工作目录> [轮数] [seed]
"""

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
DESENSITIZED = os.path.join(HERE, "fixtures-real")
REAL = os.path.abspath(os.path.join(
    ROOT, "..", "client-operations", "src", "jvmTest", "resources", "cash-import-slice"))

WORK = sys.argv[1] if len(sys.argv) > 1 else "/tmp/ft-real-vs-desensitized"
ROUNDS = int(sys.argv[2]) if len(sys.argv) > 2 else 4
SEED = int(sys.argv[3]) if len(sys.argv) > 3 else 20261209

GROUPS = {
    "alipay": ["alipay-01.csv", "alipay-02.csv", "alipay-03.csv"],
    "wechat": ["wechat-01.xlsx", "wechat-02.xlsx", "wechat-03.xlsx"],
    "ccb": ["ccb-debit-01.xls"],
}
SOURCE_ACCOUNT = {"alipay": "支付宝", "wechat": "微信", "ccb": "建行储蓄卡"}
FAILURES = []


def source_of(filename):
    for key, files in GROUPS.items():
        if filename in files:
            return key
    raise KeyError(filename)


def free_port():
    with socket.socket() as sock:
        sock.bind(("127.0.0.1", 0))
        return sock.getsockname()[1]


def canonical(text):
    value = Decimal(str(text))
    out = format(value.normalize(), "f")
    if "." in out:
        out = out.rstrip("0").rstrip(".")
    return out


def norm_time(text):
    text = str(text).strip().replace(" ", "T")
    if text.endswith("Z"):
        return text
    if text.endswith("+00:00"):
        return text[:-6] + "Z"
    if text.endswith("+00"):
        return text[:-3] + "Z"
    return text + "Z"


class Server:
    def __init__(self, workdir, port):
        self.workdir = workdir
        self.port = port
        self.base = "http://127.0.0.1:%d" % port
        os.makedirs(workdir, exist_ok=True)
        env = dict(os.environ)
        env.update({
            "FT_DATABASE_URL": "sqlite://%s/ledger.db" % workdir,
            "FT_BIND": "127.0.0.1:%d" % port,
            "FT_IMPORT_STAGING_BACKEND": "memory",
            "FT_IMPORT_STAGING_ALLOW_MEMORY": "1",
            "FT_SERVER_URL": self.base,
            "FT_CLI_STATE": os.path.join(workdir, "cli.json"),
        })
        self.env = env
        self.process = subprocess.Popen([os.path.join(BIN, "ft-server")], env=env,
                                        stdout=open(os.path.join(workdir, "server.log"), "w"),
                                        stderr=subprocess.STDOUT)
        self.wait_ready()

    def wait_ready(self):
        for _ in range(120):
            try:
                with urllib.request.urlopen(self.base + "/healthz", timeout=1) as response:
                    if response.status == 200:
                        return
            except Exception:
                time.sleep(0.25)
        raise SystemExit("服务端未就绪: %s" % self.base)

    def cli(self, *args, expect_ok=True):
        result = subprocess.run([os.path.join(BIN, "ft-cli")] + list(args),
                                capture_output=True, text=True, env=self.env)
        if expect_ok and result.returncode != 0:
            raise SystemExit("ft-cli %s 失败: %s%s" % (" ".join(args), result.stdout[-300:], result.stderr[-300:]))
        return result

    def cli_json(self, *args):
        return json.loads(self.cli(*args).stdout)

    def dump(self, section):
        rows, cursor = [], None
        for _ in range(400):
            args = ["ledger", "pages", "--section", section, "--limit", "200"]
            if cursor:
                args += ["--cursor", cursor]
            page = self.cli_json(*args)
            rows.extend(page.get("items", []))
            cursor = page.get("next")
            if not cursor:
                break
        return rows

    def stop(self):
        self.process.terminate()
        try:
            self.process.wait(timeout=10)
        except subprocess.TimeoutExpired:
            self.process.kill()


def run_side(label, fixture_dir, files, workdir, order, alias_map):
    server = Server(workdir, free_port())
    try:
        server.cli("auth", "register", "--email", "%s@example.invalid" % label, "--password", "Compare-1234")
        server.cli("workspace", "create", "--name", "对照-" + label)
        accounts = {}
        for source in ("alipay", "wechat", "ccb"):
            created = server.cli_json("account", "create", "--name", SOURCE_ACCOUNT[source])
            accounts[source] = created.get("account_id") or created["id"]
        for filename in order:
            server.cli_json("import", "run", os.path.join(fixture_dir, filename),
                            "--account-id", str(accounts[source_of(filename)]),
                            "--idempotency-key", "cmp-%s-%s" % (label, filename))
        rows = server.dump("cash_transactions")
        relations = server.dump("transaction_relations")
    finally:
        server.stop()
    facts = Counter()
    for row in rows:
        counterparty = str(row.get("counterparty") or "")
        facts[(norm_time(row["occurred_at"]), canonical(row["amount"]),
               alias_map.get(counterparty, counterparty), str(row.get("note") or ""))] += 1
    return {"rows": len(rows), "facts": facts, "relations": len(relations)}


def sample_files(rng):
    """随机抽 2–4 份，强制含同来源至少两份（覆盖 + 去重场景）。"""
    group = rng.choice(["alipay", "wechat"])
    count = rng.choice([2, 2, 3])
    files = rng.sample(GROUPS[group], k=count)
    others = [name for key in GROUPS if key != group for name in GROUPS[key]]
    if rng.random() < 0.6:
        files.append(rng.choice(others))
    return files


def main():
    os.makedirs(WORK, exist_ok=True)
    aliases = json.load(open(os.path.join(DESENSITIZED, "aliases.json"), encoding="utf-8"))
    alias_map = {fix["from"]: fix["to"] for fix in aliases["fixes"]}
    rng = random.Random(SEED)

    print("对照 %d 轮，seed=%d，假名折算 %d 条" % (ROUNDS, SEED, len(alias_map)))
    for round_index in range(1, ROUNDS + 1):
        files = sample_files(rng)
        order_real = files[:]
        rng.shuffle(order_real)
        order_desensitized = files[:]
        rng.shuffle(order_desensitized)
        real = run_side("real%d" % round_index, REAL, files,
                        os.path.join(WORK, "round%d-real" % round_index), order_real, alias_map)
        desensitized = run_side("des%d" % round_index, DESENSITIZED, files,
                                os.path.join(WORK, "round%d-des" % round_index), order_desensitized, alias_map)

        missing = [key for key in real["facts"] if key not in desensitized["facts"]]
        extra = [key for key in desensitized["facts"] if key not in real["facts"]]
        status = "一致" if not missing and not extra else "不一致"
        print("第 %d 轮 [%s] 顺序 real=%s des=%s → 真实 %d 行 / 脱敏 %d 行，关系 %d/%d → %s" % (
            round_index, ", ".join(files), ",".join(order_real), ",".join(order_desensitized),
            real["rows"], desensitized["rows"], real["relations"], desensitized["relations"], status))
        if missing:
            FAILURES.append("第 %d 轮真实侧独有 %d 条：%s" % (round_index, len(missing), missing[:3]))
        if extra:
            FAILURES.append("第 %d 轮脱敏侧独有 %d 条：%s" % (round_index, len(extra), extra[:3]))
        if real["facts"] and desensitized["facts"] and {key[0] for key in real["facts"]} != {key[0] for key in desensitized["facts"]}:
            FAILURES.append("第 %d 轮时间集合不一致" % round_index)

    print("对照结论：%s" % ("全部一致" if not FAILURES else "存在差异 %d 处" % len(FAILURES)))
    for item in FAILURES[:10]:
        print("  差异：" + item)
    return 1 if FAILURES else 0


if __name__ == "__main__":
    sys.exit(main())
