#!/usr/bin/env python3
"""上传安全门禁：字节上限、行数上限、解压比炸弹。

服务端需以收紧的限额启动：`FT_IMPORT_MAX_UPLOAD_BYTES=4096`、`FT_IMPORT_MAX_ROWS=2`。

用法：upload-limits.py <base_url>
"""

import io
import json
import os
import sys
import urllib.error
import urllib.request
import zipfile

BASE = sys.argv[1].rstrip("/")
FAILURES = []
CHECKS = 0

WECHAT_HEADER = "交易时间,交易类型,交易对方,商品,收/支,金额(元),支付方式,当前状态,交易单号,商户单号,备注"


def call(method, path, body=None, headers=None):
    request = urllib.request.Request(BASE + path, data=body, method=method)
    request.add_header("accept", "application/json")
    for name, value in (headers or {}).items():
        request.add_header(name, value)
    try:
        with urllib.request.urlopen(request, timeout=120) as response:
            return response.status, json.loads(response.read() or b"null")
    except urllib.error.HTTPError as err:
        raw = err.read()
        try:
            return err.code, json.loads(raw or b"null")
        except json.JSONDecodeError:
            return err.code, raw.decode("utf-8", "replace")


def error_code(payload):
    return payload.get("error", {}).get("code") if isinstance(payload, dict) else None


def check(name, actual, expected):
    global CHECKS
    CHECKS += 1
    if actual != expected:
        FAILURES.append("%s：期望 %r 实际 %r" % (name, expected, actual))


def main():
    email = "limits-%d@example.com" % os.getpid()
    status, payload = call(
        "POST",
        "/api/v1/auth/register",
        json.dumps({"email": email, "password": "password-123456"}).encode(),
        {"content-type": "application/json"},
    )
    assert status == 200, payload
    token = payload["token"]
    auth = {"authorization": "Bearer " + token}
    status, workspace = call(
        "POST", "/api/v1/auth/workspaces", json.dumps({"name": "Limits"}).encode(),
        dict(auth, **{"content-type": "application/json"}),
    )
    assert status == 200, workspace
    call("POST", "/api/v1/auth/workspaces/%s/select" % workspace["id"], None, auth)
    status, account = call("POST", "/api/v1/accounts",
        json.dumps({"name":"零钱","type":"cash","currencies":["CNY"]}).encode(),
        dict(auth, **{"content-type":"application/json","x-ft-workspace-id":workspace["id"],
                      "idempotency-key":"limits-account"}))
    assert status == 200, account

    def upload(filename, body):
        status, batch = call("POST", "/api/v1/cash-import/batches", None, auth)
        assert status == 200, batch
        return call(
            "POST",
            "/api/v1/cash-import/batches/%s/files?filename=%s" % (batch["batch_id"], filename),
            body,
            dict(auth, **{"content-type": "application/octet-stream"}),
        )

    # 行数上限
    rows = "\n".join(
        "2023-06-1%d 08:00:00,商户消费,星巴克,咖啡,支出,28.00,零钱,已支付,W%d,M%d," % (index, index, index)
        for index in range(3)
    )
    csv = ("微信支付账单明细\n" + WECHAT_HEADER + "\n" + rows + "\n").encode()
    status, payload = upload("over-rows.csv", csv)
    check("行数上限", (status, error_code(payload)), (422, "import_rows_too_large"))

    # 字节上限
    padding = b"x" * 8192
    status, payload = upload("over-bytes.csv", csv + padding)
    check("字节上限", (status, error_code(payload)), (413, "import_file_too_large"))

    # 解压比炸弹：3MB 全零压进不到 4KB 的 deflate 容器，绕过字节上限后才由解压比守卫拦下
    buffer = io.BytesIO()
    with zipfile.ZipFile(buffer, "w", zipfile.ZIP_DEFLATED) as archive:
        archive.writestr("xl/worksheets/sheet1.xml", b"\0" * (3 * 1024 * 1024))
    bomb = buffer.getvalue()
    status, payload = upload("bomb.xlsx", bomb)
    check("解压比炸弹", (status, error_code(payload)), (400, "import_archive_bomb"))
    check("炸弹载荷在字节上限内", len(bomb) < 4096, True)

    print("断言 %d 条，失败 %d 条" % (CHECKS, len(FAILURES)))
    for message in FAILURES:
        print("  ! " + message)
    return 1 if FAILURES else 0


if __name__ == "__main__":
    sys.exit(main())
