package com.finance.tracker.cli

import com.finance.tracker.business.contracts.CASH_IMPORT_RECEIPT_PAGE_PATH
import com.finance.tracker.business.contracts.CashImportAccountInput
import com.finance.tracker.business.contracts.LedgerSnapshotDto
import com.finance.tracker.business.domain.CashImportResultContent
import com.finance.tracker.business.domain.ParsedImportFile
import com.finance.tracker.business.domain.captureCashStatement
import com.finance.tracker.business.domain.parseLocalCashCsvStatement
import com.finance.tracker.business.domain.toParsedImportFile
import com.finance.tracker.client.CashAccountCurrenciesResult
import com.finance.tracker.client.CashAccountType
import com.finance.tracker.client.CashImportReviewOperations
import com.finance.tracker.client.ClientCashImportResume
import com.finance.tracker.client.ClientOperationFailure
import com.finance.tracker.client.PreparedCashImport
import com.finance.tracker.client.rebaseCashImportReview
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

private fun stringifyFixture(value: dynamic): String = js("JSON.stringify(value)")

private const val writeSetPath = "/api/v1/cash-import/write-set"
private class Statements(private val suite: Suite, files: dynamic) {
    val names = files.names.unsafeCast<Array<String>>().toList()
    val replacement = files.replacement as String
    val ledgerName = files.ledgerName as String
    val fixture = benchmarkJson.parseToJsonElement(stringifyFixture(files.summary)).jsonObject

    fun source(name: String, ref: String = newReference()) = statementSource(suite.fixturePath(name), null, ref)

    suspend fun parsed(prepared: PreparedCashImport): List<ParsedImportFile> =
        names.mapIndexed { i, name ->
            val file = source(name, prepared.files[i].ref).read()
            captureCashStatement(file.ref, file.name, file.mediaType, file.modifiedAtMillis, file.source,
                file.bytes, parseLocalCashCsvStatement(file.bytes)).toParsedImportFile()
        }
}

private suspend fun Suite.prepare(
    workspace: String,
    statements: Statements,
    names: List<String> = statements.names,
): PreparedCashImport = withCashImport(origin) { imports ->
    imports.prepare(workspace, names.map { statements.source(it) })
}

private fun checkPrepared(batch: PreparedCashImport, statements: Statements) {
    check(batch.files.map { it.name } == statements.names && batch.files.all { it.status == "parsed" })
    check(batch.context.files.map { it.recognizedRowCount } == listOf(300, 350, 350))
    check(batch.context.sourceAccounts.size == 1 && batch.context.sessionId == batch.batchId)
}

private suspend fun Suite.mapping(workspace: String, batch: PreparedCashImport, accountId: String): List<CashImportAccountInput> {
    val account = withClient(origin) { it.account(workspace, accountId) }
    return batch.context.sourceAccounts.map { CashImportAccountInput(it.sourceAccountRef, accountId, account.accountRevision) }
}

private suspend fun Suite.openReview(
    workspace: String,
    statements: Statements,
    accountId: String,
): CashImportReviewOperations.Review {
    val batch = prepare(workspace, statements)
    val choices = mapping(workspace, batch, accountId)
    return withCashImport(origin) { it.mapAccounts(workspace, batch.batchId, batch.revision, choices, "UTC") }
}

private suspend fun Suite.cancel(workspace: String, batch: PreparedCashImport) {
    withCashImport(origin) { it.cancel(workspace, batch.batchId, batch.revision) }
}

private fun checkReview(review: CashImportReviewOperations.Review, workspace: String, accountId: String) {
    check(review.workspaceId == workspace && review.plan.canCommit)
    check(review.plan.fileResults.map { it.recognizedRowCount } == listOf(300, 350, 350))
    check(review.plan.summary["create_posted"] == 985L)
    check(review.plan.summary["duplicate"] == 10L && review.plan.summary["skip"] == 5L)
    check(review.plan.itemCounts["confirmed"] == 985L)
    val transactions = review.calculation.request.changes.transactions
    check(transactions.size == 985 && transactions.all { it.values.accountId == accountId && it.values.currency == "CNY" })
}

private fun checkCommitted(result: CashImportResultContent, batchId: String) {
    val receipt = result.displayReceipt()
    check(result.batchId == batchId && result.hasServerItems && receipt.committed && receipt.receiptId.isNotEmpty())
    check(receipt.summary["created_posted"] == 985L && receipt.summary["duplicate"] == 10L)
}

private data class ImportWorkspace(val id: String, val name: String, val account: String)

private suspend fun Suite.newImportWorkspace(): ImportWorkspace {
    val name = "Perf import " + newReference()
    val id = withClient(origin) { checkNotNull(it.createWorkspace(name).activeWorkspaceId) }
    try {
        val account = withCashWrites(origin) {
            checkNotNull(it.createAccount(id, "Synthetic settlement", CashAccountType.CASH, listOf("CNY")).receipt.account)
        }
        return ImportWorkspace(id, name, account.accountId)
    } catch (failure: Throwable) {
        deleteImportWorkspace(id, name, failure)
        throw failure
    }
}

private suspend fun Suite.deleteImportWorkspace(id: String, name: String, firstFailure: Throwable?) {
    try {
        withClient(origin) { it.deleteWorkspace(id, name) }
        select(workspace)
    } catch (failure: Throwable) {
        val original = firstFailure ?: throw failure
        original.addSuppressed(failure)
    }
}

private suspend fun Suite.withImportWorkspace(ws: ImportWorkspace, block: suspend (ImportWorkspace) -> Unit) {
    var firstFailure: Throwable? = null
    try {
        block(ws)
    } catch (failure: Throwable) {
        firstFailure = failure
        throw failure
    } finally {
        deleteImportWorkspace(ws.id, ws.name, firstFailure)
    }
}

private suspend fun Suite.inNewWorkspace(block: suspend (ImportWorkspace) -> Unit) =
    withImportWorkspace(newImportWorkspace(), block)

private suspend fun Suite.seedLedger(workspace: ImportWorkspace, statements: Statements) {
    val batch = prepare(workspace.id, statements, listOf(statements.ledgerName))
    val choices = mapping(workspace.id, batch, workspace.account)
    val review = withCashImport(origin) { it.mapAccounts(workspace.id, batch.batchId, batch.revision, choices, "UTC") }
    check(review.plan.summary["create_posted"] == 3000L)
    val before = count("receipts", workspace.id)
    val written = withCashImport(origin) { it.confirm(workspace.id, batch.batchId, review.plan.sessionRevision) }
    val expectedReceipt = written.displayReceipt()
    val storedReceipt = hostCall("receiptId", workspace.id, batch.batchId) as String?
    check(written.hasServerItems && expectedReceipt.committed && expectedReceipt.summary["created_posted"] == 3000L)
    check(expectedReceipt.receiptId == storedReceipt && count("receipts", workspace.id) == before + 1)
    check(count("rows", workspace.id) == 3000)
}

private suspend fun Suite.editingBenchmarks(ws: ImportWorkspace, files: Statements) {
    val work = ws.id
    scenario("import.batches") {
        val batch = prepare(work, files)
        val listed = measure { withCashImport(origin) { it.batches(work) } }
        val match = listed.single { it.batchId == batch.batchId }
        check(match.revision == batch.revision.toString() && match.fileCount == 3 && match.status == "open")
        cancel(work, batch)
    }
    scenario("import.prepare") {
        val batch = measure { prepare(work, files) }
        checkPrepared(batch, files)
        cancel(work, batch)
    }
    scenario("import.add-file") {
        val batch = prepare(work, files, files.names.take(2))
        val changed = measure { withCashImport(origin) {
            it.addFiles(work, batch.batchId, batch.revision, listOf(files.source(files.names.last())))
        } }
        check(changed.batchId == batch.batchId && changed.revision == batch.revision + 1)
        check(changed.files.take(2) == batch.files)
        checkPrepared(changed, files)
        cancel(work, changed)
    }
    scenario("import.replace-file") {
        val batch = prepare(work, files)
        val changed = measure { withCashImport(origin) {
            it.replaceFile(work, batch.batchId, batch.revision, files.source(files.replacement, batch.files.first().ref))
        } }
        check(changed.batchId == batch.batchId && changed.revision == batch.revision + 1)
        check(changed.files.first().ref == batch.files.first().ref && changed.files.first().name == files.replacement)
        check(changed.files.first().status == "parsed" && changed.files.drop(1) == batch.files.drop(1))
        check(changed.context.files.sumOf { checkNotNull(it.recognizedRowCount) } == 1000)
        cancel(work, changed)
    }
    scenario("import.remove-file") {
        val batch = prepare(work, files)
        val changed = measure { withCashImport(origin) { it.removeFile(work, batch.batchId, batch.revision, batch.files.first().ref) } }
        check(changed.batchId == batch.batchId && changed.revision == batch.revision + 1)
        check(changed.files == batch.files.drop(1))
        cancel(work, changed)
    }
    scenario("import.map-accounts") {
        val batch = prepare(work, files)
        val choices = mapping(work, batch, ws.account)
        val profiling = process.env.FT_PERF_ORDINARY_MAP_PROFILE == "1"
        val receiptsBefore = if (profiling) count("receipts", work) else null
        val mark = if (profiling) markRequests() else null
        val result = measure {
            withCashImport(origin, reportProgress = profiling) {
                it.mapAccounts(work, batch.batchId, batch.revision, choices, "UTC")
            }
        }
        checkReview(result, work, ws.account)
        if (mark != null) {
            check(count("rows", work) == 3000 && count("receipts", work) == receiptsBefore)
            val authorized = hostCall("mapProfileAuthorization", mark, work) as Boolean
            check(writeCount(mark) == 0 && authorized)
        }
        cancel(work, batch.copy(revision = result.plan.sessionRevision))
    }
    scenario("import.cancel") {
        val batch = prepare(work, files)
        val mark = markRequests()
        measure { cancel(work, batch) }
        check(withCashImport(origin) { it.batches(work) }.none { it.batchId == batch.batchId })
        check(writeCount(mark) == 0)
    }
}

private suspend fun Suite.reviewBenchmarks(ws: ImportWorkspace, files: Statements) {
    val work = ws.id
    var opened: CashImportReviewOperations.Review? = null
    suspend fun plan() = opened ?: openReview(work, files, ws.account).also {
        checkReview(it, work, ws.account)
        opened = it
    }
    scenario("import.review") {
        recordFixture(files.fixture)
        val original = plan()
        val reviewed = measure { withCashImport(origin) { it.review(work, original.plan.sessionId, "UTC") } }
        checkReview(reviewed, work, ws.account)
        check(reviewed.plan.planId == original.plan.planId && reviewed.plan.sessionRevision == original.plan.sessionRevision)
    }
    scenario("import.items") {
        val original = plan()
        val first = original.items(null, 20)
        val next = measure { original.items(checkNotNull(first.nextCursor), 20) }
        check(next.items.size == 20 && next.items.map { it.previewItemId }.toSet().size == 20)
        check(next.items.none { item -> first.items.any { it.previewItemId == item.previewItemId } })
    }
    scenario("import.item") {
        val original = plan()
        val first = original.plan.items.first()
        val detail = measure { original.item(first.previewItemId) }
        check(detail.previewItemId == first.previewItemId && detail.members.single().rowRef == first.memberRefs.single().rowRef)
        check(detail.members.single().plannedAction == "create_posted")
    }
    scenario("import.processing") {
        val original = plan()
        val processing = measure { original.processing(null, 20) }
        check(processing.nextCursor == null && processing.items.size == 15)
        check(processing.items.count { it.plannedAction == "duplicate_in_batch" } == 10)
        check(processing.items.count { it.plannedAction == "skip" && it.code == "unpaid_closed" } == 5)
        check(processing.items.map { checkNotNull(it.rowRef) }.toSet().size == 15)
    }
    scenario("import.result-input") {
        val original = plan()
        val raw = measure { original.resultInput() }
        val value = raw.content()
        val processing = original.processing(null, 20)
        check(value.getValue("files").jsonArray.size == 3)
        val refs = value.getValue("rows").jsonArray.map { it.jsonObject.getValue("row_ref").jsonPrimitive.content }
        check(refs.size == 15 && refs.toSet() == processing.items.mapNotNull { it.rowRef }.toSet())
    }
    var rebaseInput: Triple<List<ParsedImportFile>, LedgerSnapshotDto, CashImportReviewOperations.Review>? = null
    scenario("import.rebase") {
        val (parsed, snapshot, initial) = rebaseInput ?: run {
            val batch = prepare(work, files)
            val choices = mapping(work, batch, ws.account)
            val review = withCashImport(origin) { it.mapAccounts(work, batch.batchId, batch.revision, choices, "UTC") }
            val parsedFiles = files.parsed(batch)
            withCashWrites(origin) { it.createAccount(work, "Unrelated synthetic account", CashAccountType.CASH, listOf("CNY")) }
            val fresh = withClient(origin) { it.ledger(work).ledger.snapshot }
            Triple(parsedFiles, fresh, review).also { rebaseInput = it }
        }
        val original = initial.calculation.request
        val rebased = measure { rebaseCashImportReview(parsed, snapshot, initial.calculation.review) {} }
        check(rebased.baseLedgerSeq == snapshot.ledgerSeq && rebased.baseLedgerSeq.toLong() > original.baseLedgerSeq.toLong())
        check(rebased.changes.transactions == original.changes.transactions)
    }
}

private suspend fun Suite.accountImportBenchmarks(files: Statements) {
    scenario("import.create-account") {
        inNewWorkspace { ws ->
            val batch = prepare(ws.id, files)
            val result = measure { withImportAccounts(origin) {
                it.create(ws.id, batch.batchId, batch.revision, "Extra synthetic account", CashAccountType.CASH, listOf("USD"))
            } }
            val account = checkNotNull(result.receipt.account)
            check(result.receipt.committed && account.currencies == listOf("USD"))
            check(count("accounts", ws.id) == 2)
        }
    }
    scenario("import.extend-account") {
        inNewWorkspace { ws ->
            val batch = prepare(ws.id, files)
            val account = withClient(origin) { it.account(ws.id, ws.account) }
            val result = measure { withImportAccounts(origin) {
                it.ensureCurrencies(ws.id, batch.batchId, batch.revision, ws.account, account.accountRevision, listOf("CNY", "USD"))
            } } as CashAccountCurrenciesResult.Updated
            val updated = checkNotNull(result.write.receipt.account)
            check(updated.accountId == ws.account && updated.currencies.toSet() == setOf("CNY", "USD"))
            check(updated.accountRevision == account.accountRevision + 1 && count("accounts", ws.id) == 1)
        }
    }
    scenario("import.undo-account") {
        inNewWorkspace { ws ->
            val batch = prepare(ws.id, files)
            val initial = withClient(origin) { it.account(ws.id, ws.account) }
            withImportAccounts(origin) {
                it.ensureCurrencies(ws.id, batch.batchId, batch.revision, ws.account, initial.accountRevision, listOf("USD"))
            }
            val undone = measure { withImportAccounts(origin) { it.undo(ws.id, batch.batchId, batch.revision) } }.single()
            check(undone.accountId == ws.account && undone.status == "restored")
            val account = withClient(origin) { it.account(ws.id, ws.account) }
            check(account.currencies == initial.currencies && account.active == initial.active)
        }
    }
    scenario("import.cancel-keep-accounts") {
        inNewWorkspace { ws ->
            val batch = prepare(ws.id, files)
            val created = withImportAccounts(origin) {
                it.create(ws.id, batch.batchId, batch.revision, "Retained synthetic account", CashAccountType.CASH, listOf("USD"))
            }
            val kept = measure { withImportAccounts(origin) { it.cancel(ws.id, batch.batchId, batch.revision) } }.single()
            check(kept.accountId == created.receipt.account?.accountId && kept.status == "kept")
            check(count("accounts", ws.id) == 2 && withCashImport(origin) { it.batches(ws.id) }.none { it.batchId == batch.batchId })
        }
    }
}

private suspend fun Suite.writeImportBenchmarks(files: Statements) {
    scenario("import.confirm") {
        inNewWorkspace { ws ->
            val review = openReview(ws.id, files, ws.account)
            checkReview(review, ws.id, ws.account)
            val batch = review.plan.sessionId
            val before = count("receipts", ws.id)
            val mark = markRequests()
            val result = measure { withCashImport(origin) { it.confirm(ws.id, batch, review.plan.sessionRevision) } }
            checkCommitted(result, batch)
            check(requestCount(mark, "POST", writeSetPath) == 1)
            check(count("receipts", ws.id) == before + 1 && count("rows", ws.id) == 985)
        }
    }
    scenario("import.resume") {
        inNewWorkspace { ws ->
            val review = openReview(ws.id, files, ws.account)
            val batch = review.plan.sessionId
            val before = count("receipts", ws.id)
            hostCall("dropReply", "POST", writeSetPath)
            try {
                withCashImport(origin) { it.confirm(ws.id, batch, review.plan.sessionRevision) }
                error("Missing simulated lost response")
            } catch (failure: ClientOperationFailure) {
                check(failure.code == "result_unknown")
            }
            val original = hostCall("waitForReceipt", ws.id, batch) as String
            val mark = markRequests()
            val result = measure { withCashImport(origin) { it.resume(ws.id, batch) } } as ClientCashImportResume.Committed
            checkCommitted(result.result, batch)
            check(result.result.displayReceipt().receiptId == original)
            check(requestCount(mark, "POST", writeSetPath) == 0) { "Resume submitted another write set" }
            val receiptStarts = hostCall("cashImportReceiptStarts", mark, ws.id, batch, CASH_IMPORT_RECEIPT_PAGE_PATH) as Int
            check(receiptStarts == 1) { "Resume must fetch the original receipt exactly once" }
            check(count("receipts", ws.id) == before + 1 && count("rows", ws.id) == 985)
        }
    }
}

private val importReadScenarios = setOf("batches", "prepare", "add-file", "replace-file", "remove-file", "map-accounts",
    "cancel", "review", "items", "item", "processing", "result-input", "rebase")

private suspend fun Suite.prepareImportBenchmarks(includeReadScenarios: Boolean) {
    val files = Statements(this, hostCall("prepareImportFixtures"))
    if (includeReadScenarios) {
        val ws = newImportWorkspace()
        try {
            seedLedger(ws, files)
            hostCall("saveImportWorkspace", ws.id, ws.name, ws.account)
        } catch (failure: Throwable) {
            deleteImportWorkspace(ws.id, ws.name, failure)
            throw failure
        }
    }
}

internal suspend fun Suite.importBenchmarks() {
    val selection = (process.env.FT_PERF_SELECT as? String)?.split(",")
    val includeReadScenarios = selection == null || selection.any { it.removePrefix("import.") in importReadScenarios }
    if (fixtureSection) {
        prepareImportBenchmarks(includeReadScenarios)
        return
    }

    val prepared = hostCall("preparedImport")
    val files = Statements(this, prepared.files)
    if (includeReadScenarios) {
        val ws = checkNotNull(prepared.workspace)
        withImportWorkspace(ImportWorkspace(ws.id as String, ws.name as String, ws.account as String)) {
            editingBenchmarks(it, files)
            reviewBenchmarks(it, files)
        }
    }
    accountImportBenchmarks(files)
    writeImportBenchmarks(files)
    if (selection == null || "import.result" in selection) {
        inNewWorkspace { ws ->
            val review = openReview(ws.id, files, ws.account)
            val batch = review.plan.sessionId
            val saved = withCashImport(origin) { it.confirm(ws.id, batch, review.plan.sessionRevision) }
            checkCommitted(saved, batch)
            scenario("import.result") {
                val mark = markRequests()
                val result = measure { withCashImport(origin) { it.result(ws.id, batch) } }
                checkCommitted(result, batch)
                check(result.displayReceipt() == saved.displayReceipt() && writeCount(mark) == 0)
            }
        }
    }
}
