"""防止正式客户端重新接入端侧账单计算与写集提交入口。"""
from pathlib import Path

compose = Path(__file__).resolve().parents[3]
blocked = (
    "CASH_IMPORT_RECEIPT_PAGE_PATH", "cash-import/write-set", "LedgerSessionImports",
    "LocalCashImportLifecycleRepository", "LocalCashImportTask(", "captureImportsFor(",
    "LocalCashImportSubmission", "executeCashImportPreview(", "captureLocalCashImportFile",
    "class LocalCashImportReview", "fun prepareLocalCashImportOperations(", "fun captureCashStatement(",
    "LedgerImportBatches", "SqlLedgerImportBatchStore", "openCashImportPreview(",
)
violations = []
for module in ("shared", "webApp", "cashImportWorker", "client-operations", "business-domain"):
    for path in (compose/module/"src").glob("*Main/**/*.kt"):
        text = path.read_text(encoding="utf-8")
        for marker in blocked:
            if marker in text:
                violations.append(f"{path.relative_to(compose)}  {marker}")
if violations:
    raise SystemExit("\n".join(violations))
print("三端未保留原导入会话和写集请求入口")
