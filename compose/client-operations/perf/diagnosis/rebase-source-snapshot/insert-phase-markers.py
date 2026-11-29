"""Add a shared boundary-only observer to both compiled arms of the disposable diagnostic."""
from pathlib import Path

client = Path("compose/client-operations/src/commonMain/kotlin/com/finance/tracker/client")
cli = Path("compose/cli/src/jsMain/kotlin/com/finance/tracker/cli")


def amend(path, before, after):
    text = path.read_text()
    assert text.count(before) == 1, (path, before)
    path.write_text(text.replace(before, after))


p = client / "ClientCashImportOperations.kt"
amend(p, "class CashImportFileInput(", """var rebasePhaseBoundary: ((String) -> Unit)? = null

class CashImportFileInput(""")
amend(p, """                val ledger = session.refreshLedgerForRebase(scope)
                scope""", """                rebasePhaseBoundary?.invoke("refresh_start")
                val ledger = session.refreshLedgerForRebase(scope)
                rebasePhaseBoundary?.invoke("refresh_ready")
                scope""")
amend(p, """                        encodeCashImportRequest(rebaseCashImportReview(parsedFiles(ledger, batch), snapshot, original, {}, ledger.rebaseCoverage))""", """                        val files = parsedFiles(ledger, batch)
                        rebasePhaseBoundary?.invoke("rebase_start")
                        val request = rebaseCashImportReview(files, snapshot, original, {}, ledger.rebaseCoverage)
                        rebasePhaseBoundary?.invoke("rebase_done")
                        encodeCashImportRequest(request).also { rebasePhaseBoundary?.invoke("replacement_encoded") }""")
amend(p, """                        save(ledger, batch, next)
                        store.checkpoint()
                        batch = batch(ledger, batch.id)""", """                        save(ledger, batch, next)
                        store.checkpoint()
                        rebasePhaseBoundary?.invoke("durable_checkpoint")
                        batch = batch(ledger, batch.id)""")
p = cli / "Main.kt"
amend(p, "suspend fun main() {", """suspend fun main() {
    val rebasePhase: dynamic = js("globalThis.recordRebasePhase")
    if (rebasePhase != null)
        com.finance.tracker.client.rebasePhaseBoundary = { phase -> rebasePhase(phase) }""")
p = cli / "NodeRebaseSnapshotStage.kt"
amend(p, """    override fun coverage(binding: LedgerSourceBindingFactDto): JsonElement {
        val position""", """    override fun coverage(binding: LedgerSourceBindingFactDto): JsonElement {
        com.finance.tracker.client.rebasePhaseBoundary?.invoke("coverage_access")
        val position""")
