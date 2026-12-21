"""验证隔离进程的帧边界、密码与来源明细。只使用合成文件。"""
import json
import os
from pathlib import Path
import struct
import subprocess
import sys
import tempfile
import time
import socket
import http.client
import urllib.request
from io import BytesIO
from pypdf import PdfWriter
from synthetic_pdf import CREDIT, DEBIT, statement

server = Path(sys.argv[1]).resolve()
if not __debug__:
    raise RuntimeError("测试需要启用断言")
pdf = statement(CREDIT, "synthetic-only")


def invoke(kind, data, password=None, limit=100000):
    header = json.dumps(dict(kind=kind, size=len(data), password=password, max_rows=limit)).encode()
    return subprocess.run([server, "worker", "--kind", kind],
                          input=struct.pack(">I", len(header)) + header + data,
                          capture_output=True, timeout=10, env={"FT_PDFIUM_LIBRARY_PATH": os.getenv(
                              "FT_PDFIUM_LIBRARY_PATH", str(server.parent/("libpdfium.dylib" if sys.platform=="darwin" else "libpdfium.so")))})


def parse(data, password=None, kind="pdf"):
    p = invoke(kind, data, password)
    assert p.returncode == 0 and not p.stderr, (p.returncode, len(p.stderr))
    assert len(p.stdout) >= 4 and struct.unpack(">I", p.stdout[:4])[0] == len(p.stdout)-4
    assert b"synthetic-only" not in p.stdout and b"wrong-example" not in p.stdout
    return json.loads(p.stdout[4:])


def pages(*sheets):
    writer = PdfWriter()
    for lines in sheets:
        writer.append(BytesIO(statement(lines)))
    data = BytesIO()
    writer.write(data)
    return data.getvalue()


assert parse(pages(["封面"], CREDIT))["code"] == "import_channel_unrecognized"
assert parse(statement(CREDIT + DEBIT))["code"] == "import_channel_unrecognized"
assert parse(pages(CREDIT, [DEBIT[1]]))["source_type"] == "icbc_credit"
assert len(parse(pages(DEBIT, DEBIT))["rows"]) == 2
assert parse(pdf)["code"] == "import_pdf_password_required"
assert parse(pdf, "wrong-example")["code"] == "import_pdf_password_invalid"
doc = parse(pdf, "synthetic-only")
assert doc["source_type"] == "icbc_credit" and len(doc["rows"]) == 1
row, original, card, issue = doc["rows"][0]
assert issue is None
assert not {"original", "card", "issue"}.intersection(row)
assert row["amount"] == "-70.07" and json.loads(original) and card
assert parse(statement(CREDIT, "synthetic-only", "RC4-128"), "synthetic-only") == doc
foreign = [*CREDIT[:2],
           "2025-01-0510:00:010000000000000101借人民币70.07美元10.01-10.01消费合成商户",
           "2025-01-0610:00:010000000000000101贷USD2.50CNY17.5117.51退货合成商户"]
settled = parse(statement(foreign, "synthetic-only"), "synthetic-only")["rows"]
assert [(item[0]["amount"],item[0]["currency"]) for item in settled] == [("-10.01","USD"),("17.51","CNY")]
assert json.loads(settled[0][1])["交易金额"] == "70.07"
assert parse(statement(DEBIT))["rows"][0][0]["amount"] == "12345.67"
assert parse(b"%PDF-1.4 stub")["code"] == "import_pdf_unreadable"
assert parse(b"bad", kind="xls")["code"] == "import_parse_failed"
limit = invoke("pdf", statement(CREDIT + CREDIT[-1:]), limit=1)
assert json.loads(limit.stdout[4:])["code"] == "import_rows_too_large"
for request in [b"", b"\xff"*4, b"\x00\x00\x00\x08{}"]:
    p = subprocess.run([server,"worker","--kind","pdf"],input=request,capture_output=True,timeout=5)
    assert p.returncode and not p.stdout and not p.stderr
print("worker OK")

# 服务端自检不能略过缺失的动态库。健康服务在密码失败后仍应能继续处理文件。
with tempfile.TemporaryDirectory() as directory:
    root = Path(directory)
    with socket.socket() as sock:
        sock.bind(("127.0.0.1", 0))
        address = f"127.0.0.1:{sock.getsockname()[1]}"
    base = "http://" + address
    env = dict(os.environ, FT_IMPORT_STAGING_BACKEND="memory", FT_IMPORT_STAGING_ALLOW_MEMORY="1",
               FT_CLI_STATE=str(root/"state.json"), FT_DATABASE_URL=f"sqlite://{root}/worker.db?mode=rwc",
               FT_BIND=address, RUST_LOG="ft_server=error,ft_server::diagnostics=info")
    missing = subprocess.run([server], env=dict(env, FT_PDFIUM_LIBRARY_PATH=str(root/"missing")),
                             capture_output=True, timeout=10)
    assert missing.returncode != 0 and b"pdfium_unavailable" in missing.stdout + missing.stderr
    assert not (root/"worker.db").exists()
    invalid = subprocess.run([server], env=dict(env, FT_PARSE_TIMEOUT_MS="60001"),
                             capture_output=True, timeout=10)
    assert invalid.returncode and b"config_invalid_parse_timeout" in invalid.stdout + invalid.stderr
    library = Path(env.get("FT_PDFIUM_LIBRARY_PATH", server.parent/(
        "libpdfium.dylib" if sys.platform == "darwin" else "libpdfium.so")))
    link = root/"pdfium"
    link.symlink_to(library)
    env["FT_PDFIUM_LIBRARY_PATH"] = str(link)
    with (root/"server.log").open("wb") as logs:
        process = subprocess.Popen([server], env=env, stdout=logs, stderr=logs)
        try:
            for _ in range(100):
                try:
                    with urllib.request.urlopen(base+"/readyz",timeout=2) as reply:
                        assert reply.status == 200
                        break
                except OSError:
                    time.sleep(.05)
            else:
                raise AssertionError("启动检查失败")
            def cli(*args):
                r = subprocess.run([server.with_name("ft-cli"), "--server", base, *args],
                                   env=env, capture_output=True, timeout=15)
                assert r.returncode == 0, (args[:2],r.returncode)
                return json.loads(r.stdout)
            cli("auth","register","--email","worker@example.invalid","--password","Test-password-123")
            cli("workspace","create","--name","worker")
            bill = root/"private-example-密码013958.pdf"
            bill.write_bytes(statement(CREDIT,"013958"))
            token = json.loads((root/"state.json").read_text())["token"]
            headers = {"Authorization":"Bearer "+token}
            legacy = urllib.request.Request(base+"/api/v1/cash-import/batches/nope/files?filename=private-example.pdf&password=013958", data=b"", headers=headers)
            try:
                urllib.request.urlopen(legacy,timeout=2)
                raise AssertionError("不接受查询串中的密码")
            except urllib.error.HTTPError as error:
                assert error.code == 400
            logs.flush()
            assert b"013958" not in (root/"server.log").read_bytes()
            # 四份尚未读取完的请求占满解析名额。就绪检查仍可用，第五份不能继续读入内存。
            blocked = []
            try:
                for _ in range(4):
                    conn = http.client.HTTPConnection(address, timeout=4)
                    conn.request("POST","/api/v1/cash-import/pdf/parse",b"x",dict(headers, **{"Content-Length":"8","Expect":"100-continue"}))
                    blocked.append(conn)
                    assert conn.sock.recv(100).startswith(b"HTTP/1.1 100")
                assert urllib.request.urlopen(base+"/readyz",timeout=3).status == 200
                extra = urllib.request.Request(base+"/api/v1/cash-import/xls/parse", data=b"bad", headers=headers)
                try:
                    urllib.request.urlopen(extra,timeout=3)
                    raise AssertionError("并发超过上限应拒绝")
                except urllib.error.HTTPError as error:
                    assert error.code == 503 and json.load(error)["error"]["code"] == "worker_busy"
            finally:
                for conn in blocked:
                    conn.close()
            link.unlink()
            try:
                urllib.request.urlopen(base+"/readyz",timeout=2)
                raise AssertionError("缺少动态库时应拒绝就绪")
            except urllib.error.HTTPError as error:
                assert error.code == 503 and json.load(error)["error"]["code"] == "pdfium_unavailable"
            link.symlink_to(library)
            prepared = cli("import","prepare",str(bill))
            assert len(prepared["sources"]) == 1 and prepared["sources"][0]["count"] == 1
        finally:
            process.terminate()
            process.wait(timeout=10)
    log = (root/"server.log").read_bytes()
    assert b"http_request" in log and b"request_id=" in log and b"/files" in log
    assert b"private-example" not in log and b"013958" not in log
print("worker HTTP and CLI OK")
