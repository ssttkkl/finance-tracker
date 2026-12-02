@file:kotlinx.serialization.UseSerializers(ExactJsonElementSerializer::class)

package com.finance.tracker.business.contracts

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement

@Serializable
data class LedgerVersionDto(@SerialName("ledger_seq") val ledgerSeq: String)

const val LEDGER_CHANGES_PATH = "/api/v1/ledger/changes"
const val LEDGER_CHANGES_MAX_BYTES = 4 * 1024 * 1024

@Serializable
data class LedgerChangeVersionDto(
    @SerialName("ledger_seq") val ledgerSeq: String,
    val epoch: String? = null,
)

@Serializable
data class LedgerChangesDto(
    @SerialName("workspace_id") val workspaceId: String,
    @SerialName("base_ledger_seq") val baseLedgerSeq: String,
    @SerialName("ledger_seq") val ledgerSeq: String,
    @SerialName("rules_version") val rulesVersion: String,
    val epoch: String?,
    val changes: List<LedgerSectionChangesDto>?,
)

@Serializable
data class LedgerSectionChangesDto(
    val section: String,
    val rows: List<LedgerChangedRowDto>,
    val deleted: List<String>,
)

@Serializable
data class LedgerChangedRowDto(val position: Int, val value: JsonElement)
