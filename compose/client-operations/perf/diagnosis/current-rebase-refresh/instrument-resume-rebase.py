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
                cashImportResumeProbe?.let { observe ->
                    observe("fresh_ledger_retained")
                    throw ClientOperationFailure("diagnostic_refresh_complete", commitState = "not_committed")
                }
                scope'''.replace("REFRESH_METHOD", refresh))

p = client / 'ClientSessionOperations.kt'
patch(p, '''        val snapshot = if (binding.supportsCompatibleReadPages) readPagedSnapshot(binding, workspace, minimumSeq, directRows)''', '''        cashImportResumeProbe?.invoke("fresh_snapshot_fetch_start")
        val snapshot = if (binding.supportsCompatibleReadPages) readPagedSnapshot(binding, workspace, minimumSeq, directRows)''')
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

patch(p, '            if (!store.saveLedger(binding, expectedGeneration, it)) {', '''
            cashImportResumeProbe?.invoke("fresh_publish_start")
            if (!store.saveLedger(binding, expectedGeneration, it)) {'''.lstrip("\n"))
patch(p, '            if (directRows) {', '''
            cashImportResumeProbe?.invoke("page_request:" + position.section + ":" + position.offset)
            if (directRows) {'''.lstrip("\n"))
patch(p, '                        assembly.decodeDirect(http.request(call), null)', '''
                        assembly.decodeDirect(http.request(call)) { stage, count ->
                            cashImportResumeProbe?.invoke(stage + ":" + (count ?: 0))
                        }'''.lstrip("\n"))
patch(p, '                append()\n            } else {\n                val page = ledgerRequest<LedgerSnapshotReadPage>', '''
                append()
                cashImportResumeProbe?.invoke("page_appended:direct")
            } else {
                val page = ledgerRequest<LedgerSnapshotReadPage>'''.lstrip("\n"))
patch(p, '                assembly.append(page)\n            }', '''
                val dimensions = (listOf(page.chunk) + page.moreChunks).joinToString(",") {
                    it.position.section + ":" + it.position.offset + ":" + it.items.size + ":" + (it.fragment?.totalBytes ?: 0)
                }
                cashImportResumeProbe?.invoke("page_json:" + dimensions)
                assembly.append(page)
                cashImportResumeProbe?.invoke("page_appended:" + dimensions)
            }'''.lstrip("\n"))

p = cli / 'Main.kt'
patch(p, 'suspend fun main() {', '''suspend fun main() {
    val resumeBoundary: dynamic = js("globalThis.recordCashImportResumeBoundary")
    if (resumeBoundary != null) {
        com.finance.tracker.client.cashImportResumeProbe = { site -> resumeBoundary(site) }
    }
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

patch(p, '        ClientHttpResponse(status, result.body as String, (result.readPages as String?) == COMPATIBLE_READ_PAGES_VERSION)', '''
        val responseBody = result.body as String
        if (request.path.substringBefore('?') == LEDGER_SNAPSHOT_PAGE_PATH) {
            val recordPage: dynamic = js("globalThis.recordCashImportSnapshotBody")
            if (recordPage != null) recordPage(responseBody)
        }
        ClientHttpResponse(status, responseBody, (result.readPages as String?) == COMPATIBLE_READ_PAGES_VERSION)'''.lstrip("\n"))

patch(p, '        database.close(committed || store.accessInvalidated)', '''
        com.finance.tracker.client.cashImportResumeProbe?.invoke("local_commit_start")
        database.close(committed || store.accessInvalidated)
        com.finance.tracker.client.cashImportResumeProbe?.invoke("local_commit_finished")'''.lstrip("\n"))

p = root / 'compose/backend/src/main/kotlin/com/finance/tracker/backend/LedgerReadService.kt'
patch(p, '    internal fun snapshotPage(token:', '''
    private val snapshotTargetProbe = System.getenv("FT_SNAPSHOT_TARGET_DIAGNOSTIC_FILE")?.let { java.io.File(it) }
    private val snapshotFactsProbe = System.getenv("FT_SNAPSHOT_FACTS_DIAGNOSTIC_FILE")?.let { java.io.File(it) }

    internal fun snapshotPage(token:'''.lstrip("\n"))
patch(p, '        val (principal, header, chunks) = database.read { connection ->', '''
        val target = when (snapshotTargetProbe?.readText()) {
            null, "4" -> snapshotReadPageTargetBytes
            "1" -> 1024 * 1024
            else -> error("invalid_snapshot_page_target_diagnostic")
        }
        val (principal, header, chunks) = database.read { connection ->'''.lstrip("\n"))
patch(p, 'val chunks = page.readChunks(snapshotReadPageTargetBytes)', 'val chunks = page.readChunks(target)')
patch(p, '        val bytes = encoding.encode(encodedReadPageBytes(header, chunks), LEDGER_SNAPSHOT_PAGE_MAX_BYTES, page.chunkPositions(chunks))', '''
        val bytes = encoding.encode(encodedReadPageBytes(header, chunks), LEDGER_SNAPSHOT_PAGE_MAX_BYTES, page.chunkPositions(chunks))
        snapshotFactsProbe?.let { trace ->
            val itemBytes = chunks.sumOf { it.itemBytes - (it.items.size - 1).coerceAtLeast(0) }
            val itemCount = chunks.sumOf { it.items.size }
            val fragments = chunks.count { it.fragment != null }
            trace.appendText("$target,$itemBytes,$itemCount,$fragments\\n")
        }'''.lstrip("\n"))

print(json.dumps({str(path.relative_to(root)): {
    'original': original, 'instrumented': hashlib.sha256(path.read_bytes()).hexdigest(),
} for path, original in changes.items()}, indent=2))
