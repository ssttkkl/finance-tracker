#!/usr/bin/env python3
"""比较同一批合成账单重复导入不同空库的结果。"""
import argparse
import os
from pathlib import Path
import subprocess
import sys
import tempfile

from facts_digest import facts_digest
from verification_db import local_postgres, temporary_database
from verification_server import Server

SCALES = {"small": (3, 1000), "large": (19, 14424)}


def import_once(directory, dialect, files, expected, dump):
    directory.mkdir()
    with temporary_database(dialect, directory) as db:
        server = Server(db, directory)
        try:
            server.create_workspace("gate", "Gate")
            account = server.cli_json("account", "create", "--name", "零钱")
            for path in files:
                result = server.cli_json("import", "run", str(path), "--account-id", str(account["id"]),
                                         "--idempotency-key", "gate-" + path.stem)
                if not result["confirm"]["inserted"]:
                    raise SystemExit("文件没有新增流水 " + path.name)
        finally:
            server.stop()
        digest, counts = facts_digest(db, dump)
        if counts["transactions"] != expected or counts["imports"] != len(files):
            raise SystemExit(f"流水或导入收据数量不符 {counts}")
        return digest, counts


def compare(scale, root, pg, dump_dir):
    count, rows = SCALES[scale]
    fixtures = root / scale
    subprocess.run([sys.executable, Path(__file__).with_name("gen-fixtures.py"),
                    fixtures, str(count), str(rows)], check=True, stdout=subprocess.DEVNULL)
    files = sorted(fixtures.glob("*.csv"))
    if len(files) != count:
        raise SystemExit("合成文件数量不符")
    runs = ["sqlite", "sqlite"]
    if pg:
        runs.append("postgres")
    baseline = None
    for index, dialect in enumerate(runs):
        name = f"{scale}-{index}-{dialect}"
        dump = dump_dir / (name + ".json") if dump_dir else None
        digest, counts = import_once(root / name, dialect, files, rows, dump)
        print(name, digest, counts, flush=True)
        if baseline is not None and digest != baseline:
            raise SystemExit("入账结果不一致 " + name)
        baseline = digest


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("scale", choices=[*SCALES, "all"], nargs="?", default="all")
    parser.add_argument("--pg", action="store_true")
    parser.add_argument("--dump-dir", type=Path, help="保存每次的合成数据明细，目录必须是新目录")
    args = parser.parse_args()
    if args.pg:
        local_postgres(os.environ.get("FT_TEST_POSTGRES_URL", ""))
    if args.dump_dir:
        args.dump_dir.mkdir(mode=0o700)
    with tempfile.TemporaryDirectory(prefix="ft-write-set-") as directory:
        for scale in SCALES if args.scale == "all" else [args.scale]:
            compare(scale, Path(directory), args.pg, args.dump_dir)


if __name__ == "__main__":
    main()
