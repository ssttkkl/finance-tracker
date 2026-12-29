package com.finance.tracker.client

import com.finance.tracker.business.contracts.CashMonthlySummaryDto
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
data class CashLedgerSummary(
    @SerialName("workspace_id") val workspaceId: String,
    @SerialName("ledger_seq") val ledgerSeq: String,
    val filters: Map<String, String?>,
    val months: List<CashMonthlySummaryDto>,
    @SerialName("pending_item_count") val pendingItemCount: Long,
)
