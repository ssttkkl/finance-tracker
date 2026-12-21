package com.finance.tracker

import com.finance.tracker.business.contracts.*
import com.finance.tracker.business.domain.CASH_RULES_VERSION
import kotlinx.serialization.json.*

internal fun localCashLedgerOwnerSnapshot(sequence: String = "9007199254740993", amount: String = "-2"): LedgerSnapshotDto {
    val empty = LedgerFactsDto(emptyList(), emptyList(), emptyList(), emptyList(), emptyList(), emptyList(), emptyList(),
        emptyList(), emptyList(), emptyList(), emptyList(), emptyList(), emptyList(), emptyList(), emptyList(), "0")
    val rows = (1..2).map { id -> LedgerCashTransactionFactDto(id.toString(), "10", "posted", "legacy", null,
        "1", "atomic", null, "record:$id", JsonNull, JsonNull, null, JsonArray(emptyList()), "2026-04-0${id}T00:00:00Z",
        if (id == 1) "-1" else amount, "CNY", "source", "", JsonArray(emptyList()), "source", null,
        "consumption", "not_applicable", "2026-04-03T00:00:00Z", null, "", "") }
    return LedgerSnapshotDto("workspace", sequence, CASH_RULES_VERSION, empty.copy(
        accounts = listOf(LedgerAccountFactDto("10", "Cash", "cash", true, JsonArray(emptyList()), "1")),
        cashTransactions = rows,
        cashEntries = rows.map { LedgerCashEntryFactDto("entry:${it.id}", it.id, it.id, "1", null, "public note",
            "Cafe", "", JsonArray(emptyList()), JsonArray(emptyList()), null) },
        cashEntryMembers = rows.map { LedgerCashEntryMemberFactDto(it.id, "entry:${it.id}", JsonObject(emptyMap()), JsonArray(emptyList())) }))
}
