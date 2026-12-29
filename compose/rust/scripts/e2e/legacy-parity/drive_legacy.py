#!/usr/bin/env python3
"""驱动「改造前」的 Kotlin/JS CLI（ft）导入同一批账单，落库到旧后端。

只在做新旧对照时使用，不进 CI：需要 HEAD worktree 构建出来的旧后端与旧 CLI。

用法：
  drive_legacy.py --cli-dir <旧 CLI 的 npm 目录> --state-dir <状态目录> --key-file <主密钥文件>
                  --server <旧后端 URL> --fixtures <账单目录> --out <输出目录>
                  --accounts <account_id:account_revision,...>

输出：`<out>/legacy-facts.json`，每条 {occurred_at(UTC), amount, counterparty, note}。
"""

import argparse
import json
import os
import subprocess
import sys

FILES = [("alipay-01.csv", "支付宝"), ("wechat-01.xlsx", "微信"), ("ccb-debit-01.xls", "建行")]


def parse_args():
    parser = argparse.ArgumentParser()
    parser.add_argument("--cli-dir", required=True, help="旧 CLI 的 build/npm 目录")
    parser.add_argument("--state-dir", required=True)
    parser.add_argument("--key-file", required=True, help="32 字节 base64 主密钥文件（旧 CLI 要求）")
    parser.add_argument("--server", required=True)
    parser.add_argument("--fixtures", required=True)
    parser.add_argument("--out", required=True)
    parser.add_argument("--email", default="legacy@example.invalid")
    parser.add_argument("--password", default="LegacyPass-1234")
    return parser.parse_args()


def main():
    args = parse_args()
    os.makedirs(args.out, exist_ok=True)
    env = dict(os.environ)
    env["FT_CLI_STORAGE_KEY"] = open(args.key_file).read().strip()
    env["FT_CLI_STATE_DIR"] = args.state_dir
    env["FT_CLI_SERVER"] = args.server

    def ft(*argv, stdin=None):
        import time as _time
        _time.sleep(0.4)  # 旧 CLI 的本地状态写入比较重，步骤之间留一点间隔更稳
        return subprocess.run(["node", "bin/ft.cjs", "--json"] + list(argv),
                              capture_output=True, text=True, cwd=args.cli_dir, env=env, input=stdin)

    def ft_json(*argv):
        result = ft(*argv)
        try:
            payload = json.loads(result.stdout)
        except json.JSONDecodeError:
            payload = {"error": {"raw": (result.stdout + result.stderr)[-300:]}}
        if isinstance(payload, dict) and payload.get("error"):
            payload["error"]["stderr"] = result.stderr[-300:]
        return payload

    # 旧 CLI 只从 stdin 读口令（--password-stdin）
    ft("auth", "register", "--email", args.email, "--password-stdin", stdin=args.password + "\n")
    ft("auth", "login", "--email", args.email, "--password-stdin", stdin=args.password + "\n")
    ft("workspace", "create", "--name", "legacy-parity")

    # 旧 CLI 的账户需要显式创建；id/revision 由它自己返回，不接受外部注入
    accounts = {}
    for label in ("支付宝", "微信", "建行"):
        created = ft_json("account", "create", "--name", label, "--type", "cash", "--currency", "CNY")
        account = created.get("account") or {}
        if not account.get("account_id"):
            print("账户创建失败（%s）: %s" % (label, json.dumps(created, ensure_ascii=False)[:300]))
            raise SystemExit(1)
        accounts[label] = (str(account.get("account_id")), str(account.get("account_revision")))
    print("旧侧账户: %s" % json.dumps({k: list(v) for k, v in accounts.items()}, ensure_ascii=False))
    json.dump({k: list(v) for k, v in accounts.items()},
              open(os.path.join(args.out, "legacy-accounts.json"), "w"), ensure_ascii=False, indent=2)

    report = {"server": args.server, "imports": {}}
    for filename, source in FILES:
        account_id, account_revision = accounts[source]
        path = os.path.join(args.fixtures, filename)
        prepare = ft_json("import", "prepare", path)
        batch = prepare.get("batch_id")
        revision = prepare.get("revision") or prepare.get("session_revision")
        if not batch or not revision:
            report["imports"][filename] = {"error": prepare}
            continue
        for source_account in prepare.get("source_accounts", []):
            mapped = ft_json("import", "map", batch, "--revision", str(revision),
                             "--source-account", source_account["source_account_ref"],
                             "--account", account_id, "--account-revision", account_revision)
            next_revision = mapped.get("revision") or mapped.get("session_revision")
            if not next_revision:
                print("   map 失败（%s）: %s" % (source_account.get("display_name"),
                                               json.dumps(mapped, ensure_ascii=False)[:220]))
            revision = next_revision or revision
        review = ft_json("import", "review", batch)
        review_revision = review.get("review_revision") or review.get("session_revision")
        if not review_revision:
            print("   review 失败: %s" % json.dumps(review, ensure_ascii=False)[:220])
            report["imports"][filename] = {"error": review}
            continue
        confirm = ft_json("import", "confirm", batch, "--review", str(review_revision))
        report["imports"][filename] = {
            "batch_id": batch,
            "summary": review.get("summary"),
            "confirm_status": ((confirm.get("receipt") or {}).get("status") or confirm.get("status")),
        }
        print("%s: %s" % (filename, json.dumps(report["imports"][filename], ensure_ascii=False)))

    json.dump(report, open(os.path.join(args.out, "legacy-imports.json"), "w"), ensure_ascii=False, indent=2)
    return 0


if __name__ == "__main__":
    sys.exit(main())
