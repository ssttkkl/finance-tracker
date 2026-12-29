"""检查正式客户端是否重新引入本地账本、账单计算或写集提交入口。"""
from pathlib import Path

compose = Path(__file__).resolve().parents[3] / "compose"
blocked = (
    "connection.offline", "session_offline",
    "/api/v1/ledger/snapshot",
    "class LedgerSnapshotDto", "class SqlLedgerSnapshotStore", "class SqlLedgerSessionStore",
    "class CashLedgerOperations", "class LocalCashLedgerQuery", "class CashRelationCoreRules",
    "object CashBankStatementTextReader", "object CashPlatformStatementTextReader",
    "CASH_IMPORT_RECEIPT_PAGE_PATH", "cash-import/write-set", "LedgerSessionImports",
    "LocalCashImportLifecycleRepository", "LocalCashImportTask(", "captureImportsFor(",
    "LocalCashImportSubmission", "executeCashImportPreview(", "captureLocalCashImportFile",
    "class LocalCashImportReview", "fun prepareLocalCashImportOperations(", "fun captureCashStatement(",
    "class CashImportSessionDto", "class CashImportPreviewInput", "class CashImportPlanDto",
    "class ImportPairChoice", "class CashImportRelationInput",
    "LedgerImportBatches", "SqlLedgerImportBatchStore", "openCashImportPreview(",
)
if not (compose / "shared/src/commonMain/kotlin").is_dir():
    raise SystemExit(f"找不到 Compose 共享源码目录 {compose}")
violations = []
for pattern in ("*/src/*Main/**/*.kt", "*/src/main/**/*.kt", "iosApp/iosApp/**/*.swift",
                "shared/src/commonMain/composeResources/values*/strings.xml"):
    for path in compose.glob(pattern):
        text = path.read_text(encoding="utf-8")
        for marker in blocked:
            if marker in text:
                violations.append(f"{path.relative_to(compose)}  {marker}")
if violations:
    raise SystemExit("\n".join(violations))
print("三端未发现已移除的本地账本、账单计算和写集提交入口")
