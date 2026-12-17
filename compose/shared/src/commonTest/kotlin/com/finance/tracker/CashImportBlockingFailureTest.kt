package com.finance.tracker

import com.finance.tracker.presentation.ImportAccountUiState
import com.finance.tracker.presentation.cashImportLoadBlocked
import com.finance.tracker.domain.DomainFailure
import com.finance.tracker.domain.FailureCategory
import com.finance.tracker.presentation.cashImportLoadMessageCode
import com.finance.tracker.presentation.cashImportAccountsReadyForConfirmation
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class CashImportBlockingFailureTest {
    @Test fun restoredPreviewRequiresDirectoryAndSettledAccountOperations() {
        val ready = ImportAccountUiState(ready = true)
        assertFalse(cashImportAccountsReadyForConfirmation(false, ready))
        assertFalse(cashImportAccountsReadyForConfirmation(true, ImportAccountUiState()))
        assertFalse(cashImportAccountsReadyForConfirmation(true, ready.copy(busy = true)))
        assertFalse(cashImportAccountsReadyForConfirmation(true, ready.copy(pendingKeys = listOf("account-1"))))
        assertTrue(cashImportAccountsReadyForConfirmation(true, ready))
    }

    @Test fun catalogTransportFailureUsesNetworkMessageWhileServerErrorsStayGeneric() {
        val offline = DomainFailure("network_unavailable", 0, FailureCategory.RECOVERABLE)
        assertEquals("network_unavailable", cashImportLoadMessageCode(offline, ImportAccountUiState()))
        assertNull(cashImportLoadMessageCode(DomainFailure("internal_error", 500, FailureCategory.UNKNOWN), ImportAccountUiState()))
    }

    @Test fun auxiliaryLoadFailureBlocksTheImportTask() {
        assertTrue(cashImportLoadBlocked(true, ImportAccountUiState(ready = true)))
    }

    @Test fun accountLoadFailureBlocksOnlyAfterTheRequestSettlesWithoutReadiness() {
        val failed = ImportAccountUiState(ready = false, busy = false, errorCode = "request_failed")
        assertTrue(cashImportLoadBlocked(false, failed))
        assertFalse(cashImportLoadBlocked(false, failed.copy(busy = true)))
        assertFalse(cashImportLoadBlocked(false, failed.copy(ready = true)))
        assertFalse(cashImportLoadBlocked(false, failed.copy(errorCode = null)))
    }

    @Test fun operationalAccountErrorsAfterReadinessDoNotBlockTheTask() {
        assertFalse(cashImportLoadBlocked(false, ImportAccountUiState(ready = true, errorCode = "account_in_use")))
    }
}
