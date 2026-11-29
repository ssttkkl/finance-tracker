package com.finance.tracker.business.domain

import com.finance.tracker.business.contracts.CashProjectionTransaction
import com.finance.tracker.business.contracts.LedgerAccountFactDto
import com.finance.tracker.business.contracts.LedgerCashComponentFactDto
import com.finance.tracker.business.contracts.LedgerCashEntryFactDto
import com.finance.tracker.business.contracts.LedgerCashEntryMemberFactDto
import com.finance.tracker.business.contracts.LedgerCashIssueFactDto
import com.finance.tracker.business.contracts.LedgerCashRelationFactDto
import com.finance.tracker.business.contracts.LedgerCashTransactionFactDto
import com.finance.tracker.business.contracts.LedgerCategoryFactDto
import com.finance.tracker.business.contracts.LedgerInvestmentFundingFactDto
import com.finance.tracker.business.contracts.LedgerSnapshotDto

class CashLedgerReadFacts internal constructor(
    val workspaceId: String,
    val ledgerSeq: String,
    val accounts: List<LedgerAccountFactDto>,
    val cashCategories: List<LedgerCategoryFactDto>,
    val cashTransactions: List<LedgerCashTransactionFactDto>,
    val cashTransactionComponents: List<LedgerCashComponentFactDto>,
    val transactionRelations: List<LedgerCashRelationFactDto>,
    val cashTransactionIssues: List<LedgerCashIssueFactDto>,
    val cashEntries: List<LedgerCashEntryFactDto>,
    val cashEntryMembers: List<LedgerCashEntryMemberFactDto>,
    val cashInvestmentFundingRelations: List<LedgerInvestmentFundingFactDto>,
    internal val projectionTransactions: List<CashProjectionTransaction> = cashTransactions,
    internal val sourceOrder: () -> CashLedgerSourceOrder,
) {
    constructor(
        workspaceId: String,
        ledgerSeq: String,
        accounts: List<LedgerAccountFactDto>,
        cashCategories: List<LedgerCategoryFactDto>,
        cashTransactions: List<LedgerCashTransactionFactDto>,
        cashTransactionComponents: List<LedgerCashComponentFactDto>,
        transactionRelations: List<LedgerCashRelationFactDto>,
        cashTransactionIssues: List<LedgerCashIssueFactDto>,
        cashEntries: List<LedgerCashEntryFactDto>,
        cashEntryMembers: List<LedgerCashEntryMemberFactDto>,
        cashInvestmentFundingRelations: List<LedgerInvestmentFundingFactDto>,
        sourceBindingOrder: List<List<String>>,
    ) : this(workspaceId, ledgerSeq, accounts, cashCategories, cashTransactions, cashTransactionComponents,
        transactionRelations, cashTransactionIssues, cashEntries, cashEntryMembers, cashInvestmentFundingRelations, sourceOrder = {
            val byTransaction = sourceBindingOrder.groupBy { it.first() }
            CashLedgerSourceOrder(sourceBindingOrder.size) { id -> byTransaction[id].orEmpty().map { it.subList(1, 6) } }
        })
}

internal class CashLedgerSourceOrder(val count: Int, val keys: (String) -> List<List<String>>)

fun LedgerSnapshotDto.cashLedgerReadFacts(
    projectionTransactions: List<CashProjectionTransaction> = facts.cashTransactions,
): CashLedgerReadFacts = CashLedgerReadFacts(
    workspaceId, ledgerSeq, facts.accounts, facts.cashCategories, facts.cashTransactions, facts.cashTransactionComponents,
    facts.transactionRelations, facts.cashTransactionIssues, facts.cashEntries, facts.cashEntryMembers,
    facts.cashInvestmentFundingRelations, projectionTransactions,
) {
    val bindings = facts.cashSourceBindings.groupBy { it.transactionId }
    CashLedgerSourceOrder(facts.cashSourceBindings.size) { id ->
        bindings[id].orEmpty().map {
            listOf(it.sourceType, it.sourceScopeKind, it.sourceScopeKey, it.identityKind, it.identityKey)
        }
    }
}
