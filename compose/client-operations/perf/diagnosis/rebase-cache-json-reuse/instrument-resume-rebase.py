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
        com.finance.tracker.business.contracts.useLegacyExactJsonDiagnostic = js("globalThis.useLegacyRebasePageDiagnostic") == true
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

p = root / 'compose/business-contracts/src/commonMain/kotlin/com/finance/tracker/business/contracts/ExactJsonElementSerializer.kt'
patch(p, 'object ExactJsonElementSerializer : KSerializer<JsonElement> {', '''var useLegacyExactJsonDiagnostic = false

object ExactJsonElementSerializer : KSerializer<JsonElement> {''')
patch(p, '        encoder.encodeJsonElement(rawNumbers(value))', '''
        encoder.encodeJsonElement(if (useLegacyExactJsonDiagnostic) legacyRawNumbers(value) else rawNumbers(value))'''.lstrip("\n"))
patch(p, '    private fun reuseObject(value: JsonObject): JsonObject {', '''
    @OptIn(ExperimentalSerializationApi::class)
    private fun legacyRawNumbers(value: JsonElement): JsonElement = when (value) {
        JsonNull -> JsonNull
        is JsonObject -> JsonObject(value.mapValues { legacyRawNumbers(it.value) })
        is JsonArray -> JsonArray(value.map(::legacyRawNumbers))
        is JsonPrimitive -> if (value.isString || value.booleanOrNull != null) value else {
            require(number.matches(value.content)) { "invalid_json_number" }
            JsonUnquotedLiteral(value.content)
        }
    }

    private fun reuseObject(value: JsonObject): JsonObject {'''.lstrip("\n"))

print(json.dumps({str(path.relative_to(root)): {
    'original': original, 'instrumented': hashlib.sha256(path.read_bytes()).hexdigest(),
} for path, original in changes.items()}, indent=2))
