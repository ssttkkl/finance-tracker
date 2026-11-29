package com.finance.tracker.client

import com.finance.tracker.business.contracts.LedgerSnapshotReadPage
import com.finance.tracker.business.domain.*

fun diagnosticSourceRead(
    readPage: (Int) -> String,
    pageCount: Int,
    files: List<ParsedImportFile>,
    bounded: BoundedSourceReadDiagnostic?,
    requireActive: () -> Unit,
    stage: (String, Int) -> Unit,
    onStaged: () -> Unit,
): PreparedCashSourcePlan {
    val assembly = LedgerSnapshotAssembly("synthetic", 27, bounded?.let { it::accept })
    var maxPageRows = 0
    for (index in 0 until pageCount) {
        requireActive()
        val page = readClientResponse(LedgerSnapshotReadPage.serializer(), ClientHttpResponse(200, readPage(index)))
        if (page.ledgerSeq != "27") invalidReadPage()
        maxPageRows = maxOf(maxPageRows, page.chunk.items.size + page.moreChunks.sumOf { it.items.size })
        assembly.append(page)
    }
    assembly.requireComplete()
    if (bounded == null) {
        val snapshot = assembly.complete()
        stage("validated", maxPageRows)
        return prepareLocalCashImportSources(files, snapshot).also { requireActive() }
    }
    bounded.finish()
    stage("validated", maxPageRows)
    onStaged()
    bounded.authenticate()
    stage("authenticated", bounded.indexedRows)
    return bounded.prepare(files)
}
