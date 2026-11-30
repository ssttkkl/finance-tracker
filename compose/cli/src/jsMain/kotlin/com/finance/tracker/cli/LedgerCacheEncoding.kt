package com.finance.tracker.cli

import com.finance.tracker.business.contracts.LedgerFactsDto
import com.finance.tracker.business.contracts.LedgerSnapshotSection
import com.finance.tracker.client.ClientStoredLedger
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.serializer

internal fun ledgerCacheText(
    generation: String,
    ledger: ClientStoredLedger,
    accountSection: ((String) -> Unit)? = null,
): Sequence<String> = sequence {
    val snapshot = ledger.snapshot
    val facts = snapshot.facts
    yield("{\"generation\":")
    yield(Json.encodeToString(generation))
    yield(",\"ledger\":{\"snapshot\":{\"workspace_id\":")
    yield(Json.encodeToString(snapshot.workspaceId))
    yield(",\"ledger_seq\":")
    yield(Json.encodeToString(snapshot.ledgerSeq))
    yield(",\"rules_version\":")
    yield(Json.encodeToString(snapshot.rulesVersion))
    yield(",\"facts\":{")
    for (section in LedgerSnapshotSection.entries) {
        yield("\"${section.wireName}\":")
        val chunks = ledgerCacheSectionText(section, facts)
        if (section == LedgerSnapshotSection.ACCOUNTS && accountSection != null) {
            for (chunk in chunks) {
                accountSection(chunk)
                yield(chunk)
            }
        } else {
            yieldAll(chunks)
        }
        yield(",")
    }
    yield("\"category_directory_revision\":")
    yield(Json.encodeToString(facts.categoryDirectoryRevision))
    yield("}},\"synced_at\":")
    yield(Json.encodeToString(ledger.syncedAt))
    yield("}}")
}

internal fun ledgerCacheSectionText(section: LedgerSnapshotSection, facts: LedgerFactsDto): Sequence<String> = when (section) {
    LedgerSnapshotSection.ACCOUNTS -> ledgerCacheRows(facts.accounts)
    LedgerSnapshotSection.ACCOUNT_ALIASES -> ledgerCacheRows(facts.accountAliases)
    LedgerSnapshotSection.STATEMENT_ACCOUNT_MAPPINGS -> ledgerCacheRows(facts.statementAccountMappings)
    LedgerSnapshotSection.CASH_CATEGORIES -> ledgerCacheRows(facts.cashCategories)
    LedgerSnapshotSection.CASH_TRANSACTIONS -> ledgerCacheRows(facts.cashTransactions)
    LedgerSnapshotSection.CASH_TRANSACTION_COMPONENTS -> ledgerCacheRows(facts.cashTransactionComponents)
    LedgerSnapshotSection.CASH_SOURCE_BINDINGS -> ledgerCacheRows(facts.cashSourceBindings)
    LedgerSnapshotSection.CASH_SOURCE_EMPTY_PAGES -> ledgerCacheRows(facts.cashSourceEmptyPages)
    LedgerSnapshotSection.TRANSACTION_RELATIONS -> ledgerCacheRows(facts.transactionRelations)
    LedgerSnapshotSection.CASH_RELATION_CANDIDATES -> ledgerCacheRows(facts.cashRelationCandidates)
    LedgerSnapshotSection.CASH_TRANSACTION_ISSUES -> ledgerCacheRows(facts.cashTransactionIssues)
    LedgerSnapshotSection.CASH_ISSUE_CANDIDATES -> ledgerCacheRows(facts.cashIssueCandidates)
    LedgerSnapshotSection.CASH_ENTRIES -> ledgerCacheRows(facts.cashEntries)
    LedgerSnapshotSection.CASH_ENTRY_MEMBERS -> ledgerCacheRows(facts.cashEntryMembers)
    LedgerSnapshotSection.CASH_INVESTMENT_FUNDING_RELATIONS -> ledgerCacheRows(facts.cashInvestmentFundingRelations)
}

internal inline fun <reified T> ledgerCacheRows(rows: List<T>): Sequence<String> = sequence {
    yield("[")
    val encoder = ListSerializer(serializer<T>())
    val rowsPerBlock = 64
    for (offset in rows.indices step rowsPerBlock) {
        if (offset > 0) yield(",")
        val part = Json.encodeToString(encoder, rows.subList(offset, minOf(offset + rowsPerBlock, rows.size)))
        yield(part.substring(1, part.length - 1))
    }
    yield("]")
}


internal class AccountSectionCopy {
    private val parts = mutableListOf<String>()
    private var units = 0
    private var tooLarge = false

    fun collect(part: String) {
        if (tooLarge) return
        if (part.length > 16_384 - units) {
            parts.clear()
            tooLarge = true
            return
        }
        units += part.length
        parts.add(part)
    }

    fun text(): String? = if (tooLarge || parts.isEmpty()) null else parts.joinToString("")
}
