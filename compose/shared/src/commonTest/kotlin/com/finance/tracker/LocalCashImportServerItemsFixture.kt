package com.finance.tracker

import com.finance.tracker.business.contracts.CashMutationResultDto

internal fun localCashImportServerResultItemsFixture() = listOf(
    CashMutationResultDto("1", "row", "row:0", "created", transactionId = "9007199254740993"))
