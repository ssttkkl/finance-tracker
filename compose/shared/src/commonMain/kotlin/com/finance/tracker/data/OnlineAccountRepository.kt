package com.finance.tracker.data

import com.finance.tracker.domain.CashImportLifecycleRepository
import com.finance.tracker.domain.CashImportWorkflow
import com.finance.tracker.domain.ImportAccount
import com.finance.tracker.domain.ImportCurrencyRequirementResult
import com.finance.tracker.domain.ImportAccountListItem
import com.finance.tracker.domain.Session
import com.finance.tracker.domain.StructuredObject
import com.finance.tracker.domain.ImportCurrencyRequirement
import io.ktor.http.HttpMethod
import kotlinx.coroutines.CancellationException

internal class OnlineAccountRepository(
    imports: CashImportWorkflow,
    private val operations: CashBusinessOperations,
    private val bind: ((Session) -> CashImportLifecycleRepository)? = null,
) : CashImportLifecycleRepository, CashImportWorkflow by imports {
    constructor(imports: CashImportLifecycleRepository, operations: CashBusinessOperations) :
        this(imports, operations, imports::forSession)

    override fun forSession(session: Session) = bind?.invoke(session) ?: this

    override suspend fun accounts() = online {
        onlineCashCatalog().accounts.map { ImportAccountListItem(it.id.toString(), it.name, it.type, it.active, it.currencies) }
    }

    override suspend fun refreshAccounts() = accounts()

    override suspend fun account(accountId: String) = accountCall {
        val id = accountId.toLongOrNull()?.takeIf { it > 0 } ?: invalidCashInput()
        val current = request<ImportAccountDto>(HttpMethod.Get, "/api/v1/accounts/by-id/$id?view=cash",
            clearUnauthorizedToken = false, preserveHttpRejectionOnBodyFailure = true, requireResponseBody = true)
        if (current.accountId != accountId || current.accountRevision <= 0 || current.deleted)
            throw ApiFailure("protocol_error", 200)
        current.toDomain()
    }

    override suspend fun selectionAccount(accountId: String) = account(accountId)

    override suspend fun createAccount(name: String, type: String, currencies: List<String>, idempotencyKey: String): ImportAccount {
        val frozen = currencies.toList()
        return accountCall(write = true) { it.create(name, type, frozen, idempotencyKey).toDomain() }
    }

    override suspend fun updateAccount(accountId: String, revision: Long, patch: StructuredObject, idempotencyKey: String): ImportAccount {
        val frozen = patch.toJsonObject()
        return accountCall(write = true) { it.update(accountId, revision, frozen, idempotencyKey).toDomain() }
    }

    override suspend fun deleteAccount(accountId: String, revision: Long, idempotencyKey: String) =
        accountCall(write = true) { it.delete(accountId, revision, idempotencyKey).toDomain() }

    override suspend fun ensureAccountCurrencies(requirements: List<ImportCurrencyRequirement>): List<ImportCurrencyRequirementResult> {
        val items = requirements.map { ImportCurrencyRequirementDto(it.idempotencyKey, it.accountId, it.revision, it.currencies.toList()) }
        return accountCall(write = true) { api ->
            val results = api.ensureCurrencies(items)
            if (results.map { it.accountId } != items.map { it.accountId }) throw ApiFailure("protocol_error", 200)
            results.map { it.toDomain() }
        }
    }

    override suspend fun accountReceiptByKey(key: String) = accountCall { it.receiptByKey(key).toDomain() }

    private suspend fun <T> accountCall(write: Boolean = false, call: suspend FinanceApiClient.(ImportAccountApi) -> T) =
        online(write) {
            withOnlineCredentials { credentials, _, workspace ->
                call(ImportAccountApi(this, ImportAccountScope(workspace, credentials)))
            }
        }

    private suspend fun <T> online(write: Boolean = false, block: suspend FinanceApiClient.() -> T): T =
        try {
            operations.run(write) { api, _ -> api.block() }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            throw failure.toDomainFailure()
        }
}
