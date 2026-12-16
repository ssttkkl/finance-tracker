package com.finance.tracker.data

import com.finance.tracker.business.contracts.CashPageRequestDto
import com.finance.tracker.client.CashLedgerCalls
import io.ktor.http.HttpMethod
import kotlinx.coroutines.CancellationException

internal suspend fun FinanceApiClient.onlineCashPage(request: CashPageRequestDto): CashPageDto {
    val credentials = boundCredentials ?: throw ApiFailure("workspace_not_selected", 409)
    val workspace = expectedWorkspace ?: throw ApiFailure("workspace_not_selected", 409)
    val token = credentials.token ?: throw ApiFailure("authentication_required", 401)
    checkPageCredentials(credentials)
    val page = try {
        CashLedgerCalls(clientHttp(credentials, clearUnauthorizedToken = false)).cashPage(token, workspace, request)
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (failure: Throwable) {
        checkPageCredentials(credentials)
        if (failure is ApiFailure) rejectHttpFailure(failure, token, clearUnauthorizedToken = true)
        throw failure
    }
    checkPageCredentials(credentials)
    return page
}

suspend fun FinanceApiClient.fetchCashAccounts(): List<AccountDto> =
    request<AccountListDto>(HttpMethod.Get, "/api/v1/accounts?view=cash").items

suspend fun FinanceApiClient.classifyCashProjections(ids: List<String>, projectionVersion: Long, categoryId: String?): CashClassificationResultDto =
    cashMaintenance { categorize(expectedWorkspace, ids, projectionVersion, categoryId) }

suspend fun FinanceApiClient.fetchCashProjectionDeleteImpact(ids: List<String>, projectionVersion: Long): CashProjectionDeleteImpactDto =
    cashMaintenance { deletionImpact(expectedWorkspace, ids, projectionVersion) }

suspend fun FinanceApiClient.deleteCashProjections(ids: List<String>, projectionVersion: Long): CashProjectionDeleteResultDto =
    cashMaintenance { delete(expectedWorkspace, ids, projectionVersion) }
