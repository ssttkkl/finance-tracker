package com.finance.tracker

import com.finance.tracker.domain.*
import com.finance.tracker.presentation.*
import kotlin.test.*

class ImportTaskExitTest {
    private val accounts = ImportAccountUiState(ready = true)

    @Test fun completedAccountChangesNeverRequireAnExitDecision() {
        assertEquals(ImportTaskExitAction.CANCEL, importTaskExitAction(ImportTaskUiState(), accounts))
        assertEquals(ImportTaskExitAction.FINISH, importTaskExitAction(completed("failed", false), accounts))
        for (status in listOf("completed", "partial", "no_changes")) {
            assertEquals(ImportTaskExitAction.FINISH, importTaskExitAction(completed(status, false), accounts))
            assertEquals(ImportTaskExitAction.FINISH, importTaskExitAction(completed(status, true), accounts))
        }
        assertEquals(ImportTaskExitAction.FINISH, importTaskExitAction(completed("failed", true), accounts))
        assertEquals(ImportTaskExitAction.FINISH, importTaskExitAction(completed("failed", null), accounts))
    }

    @Test fun unknownFinancialResultsKeepTheirPointers() {
        val frozen = ImportFrozenCommand("plan", 1, "original")
        for (submission in listOf(ImportSubmissionState.UNKNOWN, ImportSubmissionState.CHECKING, ImportSubmissionState.SAVING)) {
            val state = ImportTaskUiState(frozenCommand = frozen, submission = submission)
            assertEquals(ImportTaskExitAction.KEEP_RECOVERY, importTaskExitAction(state, accounts))
        }
        assertEquals(ImportTaskExitAction.KEEP_RECOVERY, importTaskExitAction(ImportTaskUiState(recoveryReady = false), accounts))
        val safe = ImportTaskUiState(frozenCommand = frozen, submission = ImportSubmissionState.RETRY_ORIGINAL)
        assertEquals(ImportTaskExitAction.CANCEL, importTaskExitAction(safe, accounts))
    }

    @Test fun unknownAccountsAreResolvedIndependentlyAndBusyWorkCannotExit() {
        val unknown = accounts.copy(pendingKeys = listOf("account-original"))
        assertEquals(ImportTaskExitAction.CANCEL, importTaskExitAction(ImportTaskUiState(), unknown))
        assertEquals(ImportTaskExitAction.FINISH, importTaskExitAction(completed("completed", true), unknown))
        assertEquals(ImportTaskExitAction.KEEP_RECOVERY, importTaskExitAction(ImportTaskUiState(receiptToFetch = "receipt"), unknown))
        assertEquals(ImportTaskExitAction.BLOCK, importTaskExitAction(ImportTaskUiState(busy = true), unknown))
        assertEquals(ImportTaskExitAction.BLOCK, importTaskExitAction(ImportTaskUiState(), unknown.copy(busy = true)))
        assertEquals(ImportTaskExitAction.CANCEL, importTaskExitAction(ImportTaskUiState(), ImportAccountUiState(ready = true)))
    }

    private fun completed(status: String, writes: Boolean?): ImportTaskUiState = ImportTaskUiState(
        receipt = ImportReceipt("receipt", "plan", "import", true, "now", status, emptyMap(),
            0, 0, 1, null, null, null, null,
            writes?.let { ImportCommitOutcome(status == "failed", it, emptyList()) }), submission = ImportSubmissionState.COMPLETE)
}
