package com.finance.tracker.data

import com.finance.tracker.business.contracts.LedgerSnapshotDto
import com.finance.tracker.business.domain.LocalCashImportReview
import com.finance.tracker.business.domain.buildLocalCashImportContextFiles
import com.finance.tracker.business.domain.prepareLocalCashImportView

internal fun localCashImportPreparationView(batchId: String, files: List<LocalCashImportFile>,
    source: LedgerSnapshotDto, review: LocalCashImportReview?): CashImportSessionDto =
    prepareLocalCashImportView(batchId, files.map(LocalCashImportFile::parsedFile), source, review)

internal fun localCashImportContextFiles(files: List<LocalCashImportFile>): List<CashImportContextFileDto> =
    buildLocalCashImportContextFiles(files.map(LocalCashImportFile::parsedFile))
