"""Insert diagnostic boundaries into a disposable production checkout."""
from pathlib import Path
import hashlib
import json
import sys

root = Path.cwd()
client = root / 'compose/client-operations/src/commonMain/kotlin/com/finance/tracker/client'
cli = root / 'compose/cli/src/jsMain/kotlin/com/finance/tracker/cli'
changes = {}
refresh = "refreshLedger" if sys.argv[1] == "baseline" else "refreshLedgerForRebase"


def patch(path, old, new):
    if path not in changes:
        changes[path] = hashlib.sha256(path.read_bytes()).hexdigest()
    text = path.read_text()
    assert text.count(old) == 1, (path, old, text.count(old))
    path.write_text(text.replace(old, new))


p = client / 'ClientCashImportOperations.kt'
patch(p, 'class CashImportFileInput(', '''var cashImportResumeProbe: ((String) -> Unit)? = null

class CashImportFileInput(''')
patch(p, '''        var scope = session.localImportWorkspace(workspaceId)
        var batch = batch(scope.binding, scope.id, batchId)''', '''        cashImportResumeProbe?.invoke("session_scope_start")
        var scope = session.localImportWorkspace(workspaceId)
        cashImportResumeProbe?.invoke("original_attempt_read_start")
        var batch = batch(scope.binding, scope.id, batchId)
        cashImportResumeProbe?.invoke("original_attempt_retained")''')
patch(p, '''            override suspend fun rebase(attempt: StoredCashImportSubmission, reason: ClientOperationFailure): CashMutationReceiptDto? {
                val ledger = session.REFRESH_METHOD(scope)
                scope'''.replace("REFRESH_METHOD", refresh), '''            override suspend fun rebase(attempt: StoredCashImportSubmission, reason: ClientOperationFailure): CashMutationReceiptDto? {
                cashImportResumeProbe?.invoke("rejected_base_refresh_start")
                val ledger = session.REFRESH_METHOD(scope)
                cashImportResumeProbe?.invoke("fresh_ledger_retained")
                scope'''.replace("REFRESH_METHOD", refresh))
patch(p, '''                val before = cashWriteSetJson.decodeFromString<CashWriteSetRequestDto>(attempt.request).baseLedgerSeq
                val snapshot''', '''                cashImportResumeProbe?.invoke("original_request_base_decode_start")
                val before = cashWriteSetJson.decodeFromString<CashWriteSetRequestDto>(attempt.request).baseLedgerSeq
                cashImportResumeProbe?.invoke("original_request_base_decoded")
                val snapshot''')
patch(p, '''                    rebaseRejectedCashImport(before, snapshot.ledgerSeq, reason, { receipt(attempt.key) }, calculate = {
                        val original = checkNotNull(batch.review).let(LocalCashImportReview::decode)
                        encodeCashImportRequest(rebaseCashImportReview(parsedFiles(ledger, batch), snapshot, original) {})
                    }, retire = { replacement ->''', '''                    cashImportResumeProbe?.invoke("original_receipt_check_start")
                    rebaseRejectedCashImport(before, snapshot.ledgerSeq, reason, { receipt(attempt.key) }, calculate = {
                        cashImportResumeProbe?.invoke("original_receipt_absent_files_and_review_start")
                        val original = checkNotNull(batch.review).let(LocalCashImportReview::decode)
                        val files = parsedFiles(ledger, batch)
                        cashImportResumeProbe?.invoke("pure_start")
                        val request = try {
                            rebaseCashImportReview(files, snapshot, original) {}
                        } finally {
                            cashImportResumeProbe?.invoke("pure_end")
                        }
                        encodeCashImportRequest(request).also { cashImportResumeProbe?.invoke("replacement_body_encoded") }
                    }, retire = { replacement ->
                        cashImportResumeProbe?.invoke("replacement_cas_start")''')
patch(p, '''                        store.checkpoint()
                        batch = batch(ledger, batch.id)
                    })''', '''                        store.checkpoint()
                        batch = batch(ledger, batch.id)
                        cashImportResumeProbe?.invoke("replacement_cas_checkpointed")
                    })''')

p = client / 'ClientSessionOperations.kt'
patch(p, '''        val snapshot = if (binding.supportsCompatibleReadPages) readPagedSnapshot(binding, workspace, minimumSeq)''', '''        cashImportResumeProbe?.invoke("fresh_snapshot_fetch_start")
        val snapshot = if (binding.supportsCompatibleReadPages) readPagedSnapshot(binding, workspace, minimumSeq)''')
patch(p, '''        if (snapshot.workspaceId != workspace || revision(snapshot.ledgerSeq) < minimumSeq || snapshot.rulesVersion.isBlank())''', '''        cashImportResumeProbe?.invoke("fresh_snapshot_decoded")
        if (snapshot.workspaceId != workspace || revision(snapshot.ledgerSeq) < minimumSeq || snapshot.rulesVersion.isBlank())''')
patch(p, '''            if (!store.saveLedger(binding, expectedGeneration, it)) {
                requireCurrent(binding)
                throw ClientOperationFailure("read_snapshot_changed")
            }
        }''', '''            if (!store.saveLedger(binding, expectedGeneration, it)) {
                requireCurrent(binding)
                throw ClientOperationFailure("read_snapshot_changed")
            }
            cashImportResumeProbe?.invoke("fresh_snapshot_published")
        }''')

p = cli / 'Main.kt'
patch(p, 'suspend fun main() {', '''suspend fun main() {
    val resumeBoundary: dynamic = js("globalThis.recordCashImportResumeBoundary")
    if (resumeBoundary != null) com.finance.tracker.client.cashImportResumeProbe = { site -> resumeBoundary(site) }
    com.finance.tracker.client.cashImportResumeProbe?.invoke("cli_main_enter")''')

p = cli / 'NodeHost.kt'
patch(p, '''        val state = readLocalState {
            val manifest = database.readLedgerManifest(key)''', '''        com.finance.tracker.client.cashImportResumeProbe?.invoke("old_snapshot_cache_read_start")
        val state = readLocalState {
            val manifest = database.readLedgerManifest(key)''')
patch(p, '''                val decoded = Json.decodeFromString<ClientLedgerState>(database.readLedgerSnapshot(key, manifest) as String)''', '''                val decoded = Json.decodeFromString<ClientLedgerState>(
                    (database.readLedgerSnapshot(key, manifest) as String).also {
                        com.finance.tracker.client.cashImportResumeProbe?.invoke("old_snapshot_authenticated_text")
                    },
                )''')
patch(p, '''        traceCashPhase("ledger_cache_decoded")''', '''        traceCashPhase("ledger_cache_decoded")
        com.finance.tracker.client.cashImportResumeProbe?.invoke("old_snapshot_cache_decoded")''')

print(json.dumps({str(path.relative_to(root)): {
    'original': original, 'instrumented': hashlib.sha256(path.read_bytes()).hexdigest(),
} for path, original in changes.items()}, indent=2))
