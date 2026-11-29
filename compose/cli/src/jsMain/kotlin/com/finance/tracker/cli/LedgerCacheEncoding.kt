package com.finance.tracker.cli

import com.finance.tracker.business.contracts.LedgerSnapshotSection
import com.finance.tracker.business.contracts.LedgerSnapshotDto
import com.finance.tracker.business.contracts.LedgerSourceBindingFactDto
import com.finance.tracker.client.ClientStoredLedger
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.serializer

internal fun ledgerCacheText(generation: String, ledger: ClientStoredLedger): Sequence<String> =
    ledgerCachePrefix(generation, ledger.snapshot) +
        sectionText(LedgerSnapshotSection.CASH_SOURCE_BINDINGS, ledger.snapshot.facts.cashSourceBindings) +
        ledgerCacheSuffix(ledger)

internal const val ledgerCacheRowsPerGroup = 64

internal fun ledgerBindingGroupText(rows: List<LedgerSourceBindingFactDto>): String =
    cacheGroupText(ListSerializer(LedgerSourceBindingFactDto.serializer()), rows)

internal fun ledgerCachePrefix(generation: String, snapshot: LedgerSnapshotDto): Sequence<String> = sequence {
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
    yieldAll(sectionText(LedgerSnapshotSection.ACCOUNTS, facts.accounts))
    yieldAll(sectionText(LedgerSnapshotSection.ACCOUNT_ALIASES, facts.accountAliases))
    yieldAll(sectionText(LedgerSnapshotSection.STATEMENT_ACCOUNT_MAPPINGS, facts.statementAccountMappings))
    yieldAll(sectionText(LedgerSnapshotSection.CASH_CATEGORIES, facts.cashCategories))
    yieldAll(sectionText(LedgerSnapshotSection.CASH_TRANSACTIONS, facts.cashTransactions))
    yieldAll(sectionText(LedgerSnapshotSection.CASH_TRANSACTION_COMPONENTS, facts.cashTransactionComponents))
}

internal fun ledgerCacheSuffix(ledger: ClientStoredLedger): Sequence<String> = sequence {
    val facts = ledger.snapshot.facts
    yieldAll(sectionText(LedgerSnapshotSection.CASH_SOURCE_EMPTY_PAGES, facts.cashSourceEmptyPages))
    yieldAll(sectionText(LedgerSnapshotSection.TRANSACTION_RELATIONS, facts.transactionRelations))
    yieldAll(sectionText(LedgerSnapshotSection.CASH_RELATION_CANDIDATES, facts.cashRelationCandidates))
    yieldAll(sectionText(LedgerSnapshotSection.CASH_TRANSACTION_ISSUES, facts.cashTransactionIssues))
    yieldAll(sectionText(LedgerSnapshotSection.CASH_ISSUE_CANDIDATES, facts.cashIssueCandidates))
    yieldAll(sectionText(LedgerSnapshotSection.CASH_ENTRIES, facts.cashEntries))
    yieldAll(sectionText(LedgerSnapshotSection.CASH_ENTRY_MEMBERS, facts.cashEntryMembers))
    yieldAll(sectionText(LedgerSnapshotSection.CASH_INVESTMENT_FUNDING_RELATIONS, facts.cashInvestmentFundingRelations))
    yield("\"category_directory_revision\":")
    yield(Json.encodeToString(facts.categoryDirectoryRevision))
    yield("}},\"synced_at\":")
    yield(Json.encodeToString(ledger.syncedAt))
    yield("}}")
}

private inline fun <reified T> sectionText(section: LedgerSnapshotSection, rows: List<T>): Sequence<String> = sequence {
    yield("\"${section.wireName}\":[")
    val encoder = ListSerializer(serializer<T>())
    for (offset in rows.indices step ledgerCacheRowsPerGroup) {
        if (offset > 0) yield(",")
        yield(cacheGroupText(encoder, rows.subList(offset, minOf(offset + ledgerCacheRowsPerGroup, rows.size))))
    }
    yield("],")
}

private fun <T> cacheGroupText(encoder: kotlinx.serialization.KSerializer<List<T>>, rows: List<T>): String {
    val part = Json.encodeToString(encoder, rows)
    return part.substring(1, part.length - 1)
}
