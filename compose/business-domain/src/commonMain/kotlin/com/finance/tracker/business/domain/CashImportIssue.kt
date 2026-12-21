package com.finance.tracker.business.domain

import com.finance.tracker.business.contracts.CashImportIssueDto

private val issueCode = Regex("[a-z][a-z0-9_]{0,63}")

fun cashImportIssue(code: String, blockingScope: String = "row"): CashImportIssueDto {
    require(issueCode.matches(code)) { "cash_issue_invalid" }
    val (message, action) = cashIssueReasons[code] ?: ("这条记录暂时无法处理，可稍后重试" to "retry")
    return CashImportIssueDto(code, message, blockingScope = blockingScope, nextAction = action)
}
