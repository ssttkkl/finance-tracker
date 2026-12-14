#!/usr/bin/env python3
"""Rust CLI 冷进程性能测量：逐场景起新进程，取 p50/p95 与 RSS 高水位。

用法：cli-bench.py --server URL --cli 路径 --work 目录 [--warmups 5] [--samples 30] [--out report.json]

准备阶段用被测 CLI 自己完成：注册 → 建工作区 → 选工作区 → 建账户 → 导入 3 文件，
再留一个只上传不确认的批次给 `import status/mapping/review` 用。
"""

import argparse
import json
import os
import platform
import shutil
import statistics
import subprocess
import sys
import time
import urllib.request

HERE = os.path.dirname(os.path.abspath(__file__))
SCENARIOS = os.path.join(HERE, "cli-scenarios.json")
GEN = os.path.join(HERE, "..", "gate", "gen-fixtures.py")

DARWIN = platform.system() == "Darwin"


def run(cli, argv, state, server, expect=0):
    env = dict(os.environ)
    env["FT_CLI_STATE"] = state
    proc = subprocess.run(
        [cli, "--server", server] + argv,
        capture_output=True,
        text=True,
        env=env,
        timeout=600,
    )
    if expect is not None and proc.returncode != expect:
        raise SystemExit(
            "命令失败 %s\nstdout=%s\nstderr=%s" % (argv, proc.stdout[-800:], proc.stderr[-800:])
        )
    return proc


def timed(cli, argv, state, server):
    """跑一次并用 /usr/bin/time 取子进程 RSS 高水位。"""
    env = dict(os.environ)
    env["FT_CLI_STATE"] = state
    wrapper = ["/usr/bin/time", "-l" if DARWIN else "-v", cli, "--server", server] + argv
    started = time.perf_counter()
    proc = subprocess.run(wrapper, capture_output=True, text=True, env=env, timeout=600)
    elapsed = (time.perf_counter() - started) * 1000.0
    rss = 0
    for line in proc.stderr.splitlines():
        stripped = line.strip()
        if DARWIN and stripped.endswith("maximum resident set size"):
            rss = int(stripped.split()[0])
        elif not DARWIN and stripped.startswith("Maximum resident set size"):
            rss = int(stripped.split(":")[1].strip()) * 1024
    if proc.returncode != 0:
        raise SystemExit("计时运行失败 %s: %s" % (argv, proc.stderr[-500:]))
    return elapsed, rss


def http(method, url, body=None, headers=None):
    request = urllib.request.Request(url, data=body, method=method)
    request.add_header("accept", "application/json")
    for name, value in (headers or {}).items():
        request.add_header(name, value)
    try:
        with urllib.request.urlopen(request, timeout=120) as response:
            return response.status, json.loads(response.read() or b"null")
    except urllib.error.HTTPError as err:
        return err.code, err.read().decode("utf-8", "replace")


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--server", required=True)
    parser.add_argument("--cli", required=True)
    parser.add_argument("--work", required=True)
    parser.add_argument("--warmups", type=int, default=5)
    parser.add_argument("--samples", type=int, default=30)
    parser.add_argument("--out", default=None)
    args = parser.parse_args()

    server = args.server.rstrip("/")
    cli = os.path.abspath(args.cli)
    work = os.path.abspath(args.work)
    if os.path.isdir(work):
        shutil.rmtree(work)
    os.makedirs(work)
    state = os.path.join(work, "cli.json")
    fixtures = os.path.join(work, "fixtures")

    subprocess.run([sys.executable, GEN, fixtures, "3", "3000"], check=True, capture_output=True)
    files = sorted(os.path.join(fixtures, name) for name in os.listdir(fixtures))

    email = "bench-%d@example.com" % os.getpid()
    run(cli, ["auth", "register", "--email", email, "--password", "password-123456"], state, server)
    run(cli, ["workspace", "create", "--name", "Bench"], state, server)
    workspace_id = json.load(open(state))["active_workspace_id"]
    account = run(cli, ["account", "create", "--name", "零钱"], state, server)
    account_id = json.loads(account.stdout)["id"]

    for path in files[:3]:
        run(cli, ["import", "run", path, "--account-id", str(account_id)], state, server)

    token = json.load(open(state))["token"]
    auth = {"authorization": "Bearer " + token}
    status, batch = http("POST", server + "/api/v1/cash-import/batches", None, auth)
    if status != 200:
        raise SystemExit("建批次失败 %s %s" % (status, batch))
    with open(files[0], "rb") as handle:
        payload = handle.read()
    status, uploaded = http(
        "POST",
        server + "/api/v1/cash-import/batches/%s/files?filename=%s" % (batch["batch_id"], os.path.basename(files[0])),
        payload,
        dict(auth, **{"content-type": "application/octet-stream"}),
    )
    if status != 200:
        raise SystemExit("上传失败 %s %s" % (status, uploaded))

    scenarios = json.load(open(SCENARIOS, encoding="utf-8"))["scenarios"]
    report = {"server": server, "cli": cli, "warmups": args.warmups, "samples": args.samples, "rows": []}
    for scenario in scenarios:
        argv = [batch["batch_id"] if item == "${batch}" else item for item in scenario["argv"]]
        for _ in range(args.warmups):
            run(cli, argv, state, server)
        samples = [timed(cli, argv, state, server) for _ in range(args.samples)]
        times = sorted(sample[0] for sample in samples)
        rss = [sample[1] for sample in samples]
        p50 = statistics.median(times)
        p95 = times[min(len(times) - 1, int(round(0.95 * (len(times) - 1))))]
        row = {
            "id": scenario["id"],
            "budgetMs": scenario["budgetMs"],
            "maxRssBytes": scenario["maxRssBytes"],
            "replaces": scenario.get("replaces", []),
            "p50Ms": round(p50, 2),
            "p95Ms": round(p95, 2),
            "p95RssBytes": sorted(rss)[min(len(rss) - 1, int(round(0.95 * (len(rss) - 1))))],
            "maxRssBytesSeen": max(rss),
        }
        row["latencyOk"] = row["p95Ms"] <= scenario["budgetMs"]
        row["rssOk"] = row["p95RssBytes"] <= scenario["maxRssBytes"]
        report["rows"].append(row)
        print(
            "%-22s p50 %7.1fms p95 %7.1fms/%dms  rss %6.1fMB/%dMB  %s%s"
            % (
                row["id"],
                row["p50Ms"],
                row["p95Ms"],
                scenario["budgetMs"],
                row["p95RssBytes"] / 1048576.0,
                scenario["maxRssBytes"] // 1048576,
                "延迟超" if not row["latencyOk"] else "延迟过",
                " 内存超" if not row["rssOk"] else " 内存过",
            )
        )

    if args.out:
        with open(args.out, "w", encoding="utf-8") as handle:
            json.dump(report, handle, ensure_ascii=False, indent=1)
    failures = [row for row in report["rows"] if not (row["latencyOk"] and row["rssOk"])]
    print("场景 %d，超预算 %d" % (len(report["rows"]), len(failures)))
    return 1 if failures else 0


if __name__ == "__main__":
    sys.exit(main())
