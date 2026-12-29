package com.finance.tracker.data

/** 业务请求使用原会话的凭据和工作区。 */
internal interface CashBusinessOperations {
    suspend fun <T> run(write: Boolean = false, action: suspend (FinanceApiClient) -> T): T
}
