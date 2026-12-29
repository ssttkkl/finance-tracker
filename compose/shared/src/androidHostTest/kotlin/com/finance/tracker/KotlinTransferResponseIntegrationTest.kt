package com.finance.tracker

import com.finance.tracker.domain.CashCreationMode
import kotlin.test.Test
import kotlinx.coroutines.test.runTest

class KotlinTransferResponseIntegrationTest {
    @Test fun sameCurrencyAndExchangeCommandsPreserveOrderedAccountsAndBothAmounts() = runTest {
        verifyCreationCommands(CashCreationMode.TRANSFER, "transfer-commands", "/api/v1/cashflow/transfer/commands",
            "1.230000000000000001", 50)
    }
}
