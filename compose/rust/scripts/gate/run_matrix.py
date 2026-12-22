"""在独立空库上执行同一组 SQLite 和 PostgreSQL 验收。"""
import argparse
import os
from pathlib import Path
import socket
import subprocess
import sys
import tempfile

from verification_db import isolated_environment, local_postgres, temporary_database

SCRIPTS = Path(__file__).resolve().parents[1]
SUITES = (
    "cat", "inv", "rel", "mb", "fin", "chain", "legacy", "upload-limits",
    "fault", "real-slice", "full-bills", "cli-e2e",
)
COMMANDS = [SCRIPTS / "verify" / (name + ".sh") for name in SUITES] + [SCRIPTS / "corpus/run-corpus.sh"]


def run(work, postgres):
    if postgres:
        local_postgres(os.environ.get("FT_TEST_POSTGRES_URL", ""))
    failed = []
    for dialect in (["sqlite", "postgres"] if postgres else ["sqlite"]):
        for script in COMMANDS:
            case = f"{script.stem}-{dialect}"
            directory = work / case
            print(f"=== {case} ===", flush=True)
            with temporary_database(dialect, directory, "l.db") as db:
                with socket.socket() as sock:
                    sock.bind(("127.0.0.1", 0))
                    port = str(sock.getsockname()[1])
                command = [script, directory, db.url, port]
                if dialect == "postgres":
                    command.append("pg")
                if subprocess.call(command, env=isolated_environment()):
                    failed.append(case)
    if failed:
        print("未通过的测试组", ", ".join(failed), file=sys.stderr)
        return 1
    return 0


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--pg", action="store_true", help="同时运行指定本机 PostgreSQL 测试库")
    args = parser.parse_args()
    parent = Path(os.environ.get("VERIFY_WORK_DIR") or tempfile.gettempdir()).resolve()
    parent.mkdir(parents=True, exist_ok=True)
    work = Path(tempfile.mkdtemp(prefix="ft-verify-", dir=parent))
    print("验收目录", work, flush=True)
    sys.exit(run(work, args.pg))
