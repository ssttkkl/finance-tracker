package com.finance.tracker.data

import com.finance.tracker.business.contracts.CashPageRequestDto
import com.finance.tracker.business.contracts.CashMembersRequestDto
import com.finance.tracker.business.contracts.CashCurrentMembersDto
import com.finance.tracker.business.contracts.CashCatalogDto
import com.finance.tracker.client.CashLedgerCalls
import io.ktor.http.HttpMethod
import kotlinx.coroutines.CancellationException

internal suspend fun FinanceApiClient.onlineCashPage(request: CashPageRequestDto): CashPageDto =
    onlineRead { token, workspace -> cashPage(token, workspace, request) }

internal suspend fun FinanceApiClient.onlineCashRecord(id: String) =
    onlineRead { token, workspace -> cashRecord(token, workspace, com.finance.tracker.business.contracts.CashRecordRequestDto(id)) }

internal suspend fun FinanceApiClient.onlineCashSources(id: String) =
    onlineRead { token, workspace -> cashSources(token, workspace, CashMembersRequestDto(id)) }

internal suspend fun FinanceApiClient.onlineCashMembers(id: String): CashCurrentMembersDto =
    onlineRead { token, workspace -> cashMembers(token, workspace, CashMembersRequestDto(id)) }

internal suspend fun FinanceApiClient.onlineLedgerVersion(): Long =
    onlineRead { token, workspace -> ledgerVersion(token, workspace).ledgerSeq }
        .takeIf { it >= 0 } ?: throw ApiFailure("protocol_error", 200)

internal suspend fun FinanceApiClient.onlineCashCatalog(): CashCatalogDto =
    onlineRead { token, workspace -> cashCatalog(token, workspace) }

private suspend fun <T> FinanceApiClient.onlineRead(
    read: suspend CashLedgerCalls.(String, String) -> T,
): T = withOnlineCredentials { credentials, token, workspace ->
    CashLedgerCalls(clientHttp(credentials, clearUnauthorizedToken = false)).read(token, workspace)
}

internal suspend fun <T> FinanceApiClient.withOnlineCredentials(
    call: suspend (ApiCredentialSnapshot, String, String) -> T,
): T {
    val credentials = boundCredentials ?: throw ApiFailure("workspace_not_selected", 409)
    val workspace = expectedWorkspace ?: throw ApiFailure("workspace_not_selected", 409)
    val token = credentials.token ?: throw ApiFailure("authentication_required", 401)
    checkPageCredentials(credentials)
    val result = try {
        call(credentials, token, workspace)
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (failure: Throwable) {
        checkPageCredentials(credentials)
        if (failure is ApiFailure) rejectHttpFailure(failure, token, clearUnauthorizedToken = true)
        throw failure
    }
    checkPageCredentials(credentials)
    return result
}

suspend fun FinanceApiClient.fetchCashAccounts(): List<AccountDto> =
    request<AccountListDto>(HttpMethod.Get, "/api/v1/accounts?view=cash").items

suspend fun FinanceApiClient.classifyCashProjections(ids: List<String>, projectionVersion: Long, categoryId: String?): CashClassificationResultDto =
    cashMaintenance { categorize(expectedWorkspace, ids, projectionVersion, categoryId) }

suspend fun FinanceApiClient.fetchCashProjectionDeleteImpact(ids: List<String>, projectionVersion: Long): CashProjectionDeleteImpactDto =
    cashMaintenance { deletionImpact(expectedWorkspace, ids, projectionVersion) }

suspend fun FinanceApiClient.deleteCashProjections(ids: List<String>, projectionVersion: Long): CashProjectionDeleteResultDto =
    cashMaintenance { delete(expectedWorkspace, ids, projectionVersion) }
