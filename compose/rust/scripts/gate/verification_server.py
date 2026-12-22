"""在独立测试库上启动本地 Rust 服务并通过 CLI 操作。"""
import json
import os
from pathlib import Path
import socket
import subprocess
import time
import urllib.request

from verification_db import isolated_environment

ROOT = Path(__file__).resolve().parents[2]
BIN = ROOT / "target/debug"


def free_port():
    with socket.socket() as sock:
        sock.bind(("127.0.0.1", 0))
        return sock.getsockname()[1]


class Server:
    def __init__(self, database, workdir):
        self.database = database
        self.workdir = workdir
        self.port = free_port()
        self.base = "http://127.0.0.1:%d" % self.port
        os.makedirs(workdir, exist_ok=True)
        self.env = isolated_environment()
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
            if self.process.poll() is not None:
                raise SystemExit("测试服务启动失败")
            try:
                with urllib.request.urlopen(self.base + "/healthz", timeout=1) as response:
                    if response.status == 200:
                        return
            except OSError:
                time.sleep(0.25)
        raise SystemExit("服务端未就绪")

    def create_workspace(self, label, name):
        self.cli("auth", "register", "--email", f"{label}@example.invalid", "--password", "Compare-1234")
        workspace = self.cli_json("workspace", "create", "--name", name)
        if self.database.query("SELECT id FROM workspaces") != [[workspace["active_workspace_id"]]]:
            raise SystemExit("服务与本次临时数据库不匹配")

    def cli(self, *args, expect_ok=True):
        if self.process.poll() is not None:
            raise SystemExit("测试服务已停止")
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
