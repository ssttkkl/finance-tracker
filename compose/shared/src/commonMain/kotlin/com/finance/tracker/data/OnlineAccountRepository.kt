package com.finance.tracker.data

import com.finance.tracker.domain.CashImportLifecycleRepository
import com.finance.tracker.domain.ImportAccountListItem
import com.finance.tracker.domain.Session
import io.ktor.http.HttpMethod
import kotlinx.coroutines.CancellationException

internal class OnlineAccountRepository(
    private val imports: CashImportLifecycleRepository,
    private val operations: CashBusinessOperations,
) : CashImportLifecycleRepository by imports {
    override fun forSession(session: Session) = imports.forSession(session)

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

    override suspend fun createAccount(name: String, type: String, currencies: List<String>, idempotencyKey: String) =
        accountCall(write = true) { it.create(name, type, currencies, idempotencyKey).toDomain() }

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
