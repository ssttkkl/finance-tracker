package com.finance.tracker.core

import com.finance.tracker.business.contracts.CashCurrentRecordDto
import com.finance.tracker.business.contracts.CashSourceEvidenceDto

/** One immutable capture for the evidence and every source member's complete current record. */
internal data class LocalCashSourceRecords(val evidence: CashSourceEvidenceDto, val records: Map<String, CashCurrentRecordDto>)
