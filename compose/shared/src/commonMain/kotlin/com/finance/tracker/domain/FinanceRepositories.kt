package com.finance.tracker.domain


interface FileSource {
    val name: String
    val mediaType: String?
    val size: Long?
    val lastModifiedAtMillis: Long? get() = null
    suspend fun read(): ByteArray
}

data class CashCatalog(val accounts: List<Account>, val options: LedgerOptions, val categories: CashCategoryDirectory)

interface CashCatalogRepository {
    suspend fun fetchCashCatalog(): CashCatalog
}

interface CashLedgerRepository {
    /** Explicit user synchronization; remote and demo readers already fetch current pages. */
    suspend fun refreshCashLedger() = Unit
    /** Must synchronize online facts, never return successfully from a cached fallback. */
    suspend fun refreshCashLedgerForReview(): Unit =
        throw DomainFailure("projection.unavailable", 503, FailureCategory.RECOVERABLE)
    /** Local committed ledger version for cheap foreground polling; null when unsupported. */
    suspend fun ledgerVersion(): Long? = null
    suspend fun fetchCashPage(
        filters: CashFilters,
        cursor: String? = null,
        startIndex: Int? = null,
        projectionVersion: Long? = null,
        limit: Int = 20,
        expectedSnapshot: String? = null,
    ): CashPage
    suspend fun fetchCashAccounts(): List<Account>
    suspend fun fetchLedgerOptions(): LedgerOptions
    suspend fun classifyCashProjections(ids: List<String>, projectionVersion: Long, categoryId: String?): CashClassificationResult
    suspend fun fetchCashProjectionDeleteImpact(ids: List<String>, projectionVersion: Long): CashProjectionDeleteImpact
    suspend fun deleteCashProjections(ids: List<String>, projectionVersion: Long): CashProjectionDeleteResult

}

interface CashCategoryRepository {
    suspend fun fetchCashCategories(): CashCategoryDirectory
    suspend fun createCashCategory(name: String, parentId: String?, description: String, expectedRevision: Long): CashCategoryWriteResult
    suspend fun updateCashCategory(id: String, name: String, parentId: String?, description: String, expectedRevision: Long): CashCategoryWriteResult
    suspend fun reorderCashCategory(id: String, direction: String, expectedRevision: Long, targetId: String? = null): CashCategoryWriteResult
    suspend fun fetchCashCategoryDeletionImpact(id: String): CashCategoryDeleteImpact
    suspend fun deleteCashCategory(id: String, impact: CashCategoryDeleteImpact): CashCategoryDeleteResult
}

interface InvestmentRepository {
    suspend fun fetchInvestmentAccounts(): List<Account>
    suspend fun fetchInvestmentPage(filters: InvestmentFilters, cursor: String? = null): InvestmentPage
    suspend fun fetchInvestmentEvidence(eventId: String): InvestmentEvidence
    suspend fun fetchInvestmentPortfolio(
        displayCurrency: String? = null,
        period: String = "24h",
        phase: String = "valuation",
    ): Portfolio
    suspend fun refreshInvestmentPortfolio(displayCurrency: String? = null, period: String = "24h")
    suspend fun streamInvestmentPortfolio(
        displayCurrency: String? = null,
        period: String = "24h",
        onPortfolio: (Portfolio) -> Unit,
        onRefreshError: () -> Unit,
    )
}

interface FinanceRepository : CashLedgerRepository, CashCategoryRepository, InvestmentRepository
