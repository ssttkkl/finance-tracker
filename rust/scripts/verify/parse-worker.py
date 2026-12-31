"""验证隔离进程的帧边界、密码与来源明细。只使用合成文件。"""
import json
import os
from pathlib import Path
import struct
import subprocess
import sys
import tempfile
import time
from contextlib import closing
import sqlite3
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
for angle in (90, 270):
    rotated = parse(statement(CREDIT, rotation=angle, x=420))
    assert rotated == doc, (angle, rotated.get("code"))
    rotated = parse(statement(DEBIT, rotation=angle, x=370))
    assert rotated["source_type"] == "icbc_debit" and rotated["rows"][0][0]["amount"] == "12345.67"
spaced = [*CREDIT[:2],
          "2025-01-01\t10:00:01\t0000000000000101\t借\t人民币\t70.07\t人民币\t70.07\t-70.07\t消费\t小 店"]
raw = parse(statement(spaced))["rows"][0]
assert raw[0]["amount"] == "-70.07" and json.loads(raw[1])["交易场所"] == "小 店"
# 单个数额只能靠列位置区分是入账金额还是余额。
columns = [125, 380, 535, 630, 750, 875, 1000, 1125, 1250, 1420, 1600, 1730]
table = [CREDIT[0], "入账日期\t交易卡号\t收支\t交易币种\t交易金额\t入账币种\t入账金额\t账户余额\t对方户名\t对方账号\t摘要\t交易场所"]
prefix = "2025-01-0110:00:01\t0000000000000101\t借\t人民币\t70.07\t美元\t"
for angle in (0, 90, 270):
    sheet = table + [
        prefix + "10.01\t\t\t\t消费\t小 店",
        prefix + "\t999.00\t\t\t消费\t小店",
        prefix + "10.01\t-9.99\t\t123456****2222\t转帐\t手机银行",
        prefix + "10.01\t-9.99\t甲方\t1111****2222\t转帐\t手机银行",
        prefix + "10.01\t-9.99\t\t\t冲正\t测试店",
    ]
    result = parse(statement(sheet, columns=columns, rotation=angle))["rows"]
    assert all(r[2] == "0000000000000101" for r in result if not r[3])
    assert result[0][0]["amount"] == "-10.01" and json.loads(result[0][1])["账户余额"] == ""
    assert result[1][3] and not result[1][0]["amount"]
    assert json.loads(result[2][1])["对方户名"] == "" and result[2][0]["counterparty_account"] == "123456****2222"
    assert result[3][0]["counterparty"] == "甲方" and result[3][0]["counterparty_account"] == "1111****2222"
    assert result[4][0]["record_type"] == "reversal"
ambiguous = parse(statement([*CREDIT[:2],prefix+"\t999.00\t\t\t消费\t小店"]))["rows"]
assert ambiguous[0][3] and not ambiguous[0][0]["amount"]
def debit_header(text):
    return [DEBIT[0], text, *DEBIT[1:]]
contradiction = parse(pages(debit_header("卡号：622202******1111"), debit_header("户名：甲\t卡号：622202******2222")))
assert contradiction["owner"] is None
assert parse(statement(debit_header("卡号：\t622202******1111")))["owner"] == "622202******1111"
assert parse(pages(debit_header("卡号：622202000000\t1111"), debit_header("卡号：622202000000\t2222")))["owner"] is None
assert parse(statement(debit_header("卡号：6222\t0200\t0000\t1111")))["owner"] == "6222020000001111"
debit_columns = [120,395,560,645,728,808,903,1010,1150,1310,1490,1700,1870]
lead = "2025-02-0111:00:01\t0000000000000000201\t活期\t00000\t人民币\t钞\t银联入账\t0001\t+12,345.67\t13,345.67\t"
debit_sheet = [DEBIT[0], "卡号：6222020000001111",
               "交易日期\t账号\t储种\t序号\t币种\t钞汇\t摘要\t地区\t收入/支出金额\t余额\t对方户名\t对方账号\t渠道",
               lead + "测试店1\t1234****2222\t手机银行", lead + "商户1111****2222\t\t手机银行"]
first, second = parse(statement(debit_sheet, columns=debit_columns, rotation=90))["rows"]
assert first[0]["counterparty"] == "测试店1" and first[0]["counterparty_account"] == "1234****2222"
assert second[0]["counterparty"] == "商户1111****2222" and not second[0]["counterparty_account"]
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
            # 独立解析不创建批次、收据或流水。错误密码可以重试。
            with closing(sqlite3.connect(root/"worker.db")) as db:
                def counts():
                    return [db.execute("SELECT COUNT(*) FROM " + table).fetchone()[0]
                            for table in ("cash_import_batches", "cash_mutation_receipts", "cash_transactions")]
                before = counts()
                endpoint = base + "/api/v1/cash-import/pdf/parse"
                for password, code in [(None, "import_pdf_password_required"), ("wrong-example", "import_pdf_password_invalid")]:
                    request = urllib.request.Request(endpoint, data=pdf, headers=headers)
                    if password:
                        request.add_header("X-FT-PDF-Password", password)
                    try:
                        urllib.request.urlopen(request, timeout=10)
                        raise AssertionError("加密 PDF 应要求正确密码")
                    except urllib.error.HTTPError as error:
                        assert error.code == 422 and json.load(error)["error"]["code"] == code
                request = urllib.request.Request(endpoint, data=pdf, headers=dict(headers, **{"X-FT-PDF-Password":"synthetic-only"}))
                with urllib.request.urlopen(request, timeout=10) as response:
                    data = response.read()
                    assert card.encode() not in data and b"synthetic-only" not in data and b"original" not in data
                    result = json.loads(data)
                    assert result["row_count"] == 1 and result["rows"][0]["amount"] == "-70.07"
                assert counts() == before
            # 四份尚未读取完的请求占满解析名额。就绪检查仍可用，第五份不能继续读入内存。
            batch_request = urllib.request.Request(base+"/api/v1/cash-import/batches", data=b"", headers=headers)
            with urllib.request.urlopen(batch_request, timeout=3) as response:
                batch = json.load(response)["batch_id"]
            upload = f"/api/v1/cash-import/batches/{batch}/files?filename=upload."
            for name in ("X-FT-Modified-At-Ms", "X-FT-PDF-Password"):
                conn = http.client.HTTPConnection(address, timeout=4)
                try:
                    conn.putrequest("POST", upload + "pdf")
                    conn.putheader("Authorization", headers["Authorization"])
                    conn.putheader(name, "1")
                    conn.putheader(name, "2")
                    conn.putheader("Content-Length", "0")
                    conn.endheaders()
                    response = conn.getresponse()
                    assert response.status == 400 and json.load(response)["error"]["code"] == "import_files_invalid"
                finally:
                    conn.close()
            blocked = []
            try:
                for _ in range(4):
                    conn = http.client.HTTPConnection(address, timeout=4)
                    conn.request("POST",upload+"pdf",b"x",dict(headers, **{"Content-Length":"8","Expect":"100-continue"}))
                    blocked.append(conn)
                    assert conn.sock.recv(100).startswith(b"HTTP/1.1 100")
                assert urllib.request.urlopen(base+"/readyz",timeout=3).status == 200
                for url in (base+upload+"xlsx", endpoint, base+"/api/v1/cash-import/xls/parse"):
                    extra = urllib.request.Request(url, data=b"bad", headers=headers)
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
            # 同一无编号交易的旧导出没有对方栏。补全对方后不能再正式入账一次。
            account = str(cli("account", "create", "--name", "合成信用卡", "--currency", "USD")["id"])
            path = root / "statement.pdf"
            path.write_bytes(statement([*CREDIT[:2], prefix.replace("\t", "") + "10.01-9.99转帐手机银行"]))
            saved = cli("import", "run", str(path), "--account-id", account)["confirm"]
            assert saved["inserted"] == 1 and saved["drafts"] == 0
            path.write_bytes(statement([*table, sheet[5]], columns=columns, rotation=90))
            pending = cli("import", "preview", str(path), "--account-id", account)["items"]
            assert len(pending) == 1 and pending[0]["state"] == "draft"
            assert pending[0]["issue"] == "source_identity_ambiguous"
        finally:
            process.terminate()
            process.wait(timeout=10)
    log = (root/"server.log").read_bytes()
    assert b"http_request" in log and b"request_id=" in log and b"/files" in log
    assert not any(word in log for word in (b"private-example", b"013958", b"synthetic-only", b"wrong-example"))
print("worker HTTP and CLI OK")
