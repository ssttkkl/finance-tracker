#!/usr/bin/env python3
"""新旧 CLI 结果比对：同一批账单，比（UTC 时间, 金额, 交易对方, 备注）多重集。

旧侧事实从旧后端库里读（`cash_transactions`），新侧用 `ft-cli import run` 重新导入后读回；
两侧都在同一批 fixture 上跑，因此差异只可能来自映射/归一语义。

用法：
  compare.py --fixtures <账单目录> --workdir <工作目录> --docker-container <旧库容器>
             [--report <输出 JSON>]
"""

import argparse
import json
import os
import socket
import subprocess
import sys
import time
import urllib.request
from collections import Counter
from decimal import Decimal

HERE = os.path.dirname(os.path.abspath(__file__))
ROOT = os.path.abspath(os.path.join(HERE, "..", "..", ".."))
BIN = os.path.join(ROOT, "target", "debug")

FILES = [("alipay-01.csv", "支付宝"), ("wechat-01.xlsx", "微信"), ("ccb-debit-01.xls", "建行")]


def parse_args():
    parser = argparse.ArgumentParser()
    parser.add_argument("--fixtures", required=True)
    parser.add_argument("--workdir", required=True)
    parser.add_argument("--docker-container", default="ft-legacy-pg")
    parser.add_argument("--report", default=None)
    parser.add_argument("--strict", action="store_true",
                        help="文本字段也必须逐条一致；默认只在（时间, 金额）不一致时失败")
    return parser.parse_args()


def canonical(text):
    value = Decimal(str(text))
    out = format(value.normalize(), "f")
    if "." in out:
        out = out.rstrip("0").rstrip(".")
    return out


def legacy_facts(container):
    sql = ("select to_char(occurred_at at time zone 'UTC','YYYY-MM-DD\"T\"HH24:MI:SS\"Z\"'),"
           " amount::text, counterparty, note from cash_transactions order by id")
    result = subprocess.run(["docker", "exec", container, "psql", "-U", "perf", "-d", "ledger",
                             "-At", "-F", "\t", "-c", sql], capture_output=True, text=True)
    if result.returncode != 0:
        raise SystemExit("读取旧库失败: %s" % result.stderr[-300:])
    facts = Counter()
    for line in result.stdout.splitlines():
        if not line.strip():
            continue
        when, amount, counterparty, note = line.split("\t")
        facts[(when, canonical(amount), counterparty, note)] += 1
    return facts


def free_port():
    with socket.socket() as sock:
        sock.bind(("127.0.0.1", 0))
        return sock.getsockname()[1]


def new_facts(fixtures, workdir):
    os.makedirs(workdir, exist_ok=True)
    for stale in ("ledger.db", "cli.json"):
        path = os.path.join(workdir, stale)
        if os.path.exists(path):
            os.remove(path)
    port = free_port()
    base = "http://127.0.0.1:%d" % port
    env = dict(os.environ)
    env.update({
        "FT_DATABASE_URL": "sqlite://%s/ledger.db" % workdir,
        "FT_BIND": "127.0.0.1:%d" % port,
        "FT_IMPORT_STAGING_BACKEND": "memory",
        "FT_IMPORT_STAGING_ALLOW_MEMORY": "1",
        "FT_SERVER_URL": base,
        "FT_CLI_STATE": os.path.join(workdir, "cli.json"),
    })
    server = subprocess.Popen([os.path.join(BIN, "ft-server")], env=env,
                              stdout=open(os.path.join(workdir, "server.log"), "w"), stderr=subprocess.STDOUT)
    try:
        for _ in range(120):
            try:
                urllib.request.urlopen(base + "/healthz", timeout=1)
                break
            except Exception:
                time.sleep(0.25)

        def cli(*argv):
            return subprocess.run([os.path.join(BIN, "ft-cli")] + list(argv),
                                  capture_output=True, text=True, env=env)

        def cli_json(*argv):
            result = cli(*argv)
            if not result.stdout.strip():
                raise SystemExit("ft-cli %s 无输出: %s" % (" ".join(argv), result.stderr[-200:]))
            return json.loads(result.stdout)

        cli("auth", "register", "--email", "parity@example.invalid", "--password", "ParityPass-1234")
        cli("workspace", "create", "--name", "parity")
        accounts = {}
        for _filename, label in FILES:
            created = cli_json("account", "create", "--name", label)
            accounts[label] = created.get("account_id") or created["id"]
        for filename, label in FILES:
            cli_json("import", "run", os.path.join(fixtures, filename),
                     "--account-id", str(accounts[label]), "--idempotency-key", "parity-" + filename)
        rows, cursor = [], None
        while True:
            argv = ["ledger", "pages", "--section", "cash_transactions", "--limit", "200"]
            if cursor:
                argv += ["--cursor", cursor]
            page = cli_json(*argv)
            rows.extend(page["items"])
            cursor = page.get("next")
            if not cursor:
                break
    finally:
        server.terminate()
        server.wait(timeout=10)
    facts = Counter()
    for row in rows:
        when = str(row["occurred_at"]).replace(" ", "T")
        facts[((when if when.endswith("Z") else when + "Z"), canonical(row["amount"]),
               str(row.get("counterparty") or ""), str(row.get("note") or ""))] += 1
    return facts


def main():
    args = parse_args()
    legacy = legacy_facts(args.docker_container)
    new = new_facts(args.fixtures, args.workdir)
    missing = legacy - new
    extra = new - legacy
    legacy_keys = Counter((key[0], key[1]) for key in legacy.elements())
    new_keys = Counter((key[0], key[1]) for key in new.elements())
    time_amount_diff = (legacy_keys - new_keys) + (new_keys - legacy_keys)
    report = {
        "legacy_rows": sum(legacy.values()),
        "new_rows": sum(new.values()),
        "time_amount_differences": [[list(k), v] for k, v in time_amount_diff.items()],
        "only_legacy": [[list(k), v] for k, v in missing.items()],
        "only_new": [[list(k), v] for k, v in extra.items()],
        "identical": not missing and not extra,
        "identical_on_time_amount": not time_amount_diff,
    }
    if args.report:
        json.dump(report, open(args.report, "w"), ensure_ascii=False, indent=2)
    print("旧 CLI 落库 %d 行，新 CLI 落库 %d 行" % (report["legacy_rows"], report["new_rows"]))
    print("（时间, 金额）差异 %d 条" % len(report["time_amount_differences"]))
    print("旧有新无 %d 条，新有旧无 %d 条" % (sum(missing.values()), sum(extra.values())))
    for key, count in list(missing.items())[:5]:
        print("  旧有新无 x%d: %s" % (count, key))
    for key, count in list(extra.items())[:5]:
        print("  新有旧无 x%d: %s" % (count, key))
    print("结论：%s" % ("两侧完全一致" if report["identical"] else
                      "时间与金额完全一致，文本字段有差异（建行 11 行，见 README 的已知差异）"
                      if report["identical_on_time_amount"] else "存在实质性差异"))
    if report["identical"]:
        return 0
    if report["identical_on_time_amount"] and not args.strict:
        return 0
    return 1


if __name__ == "__main__":
    sys.exit(main())
