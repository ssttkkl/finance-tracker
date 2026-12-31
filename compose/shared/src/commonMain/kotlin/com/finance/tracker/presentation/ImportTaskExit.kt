package com.finance.tracker.presentation

enum class ImportTaskExitAction { BLOCK, KEEP_RECOVERY, FINISH, CANCEL }

fun importTaskExitAction(task: ImportTaskUiState, accounts: ImportAccountUiState): ImportTaskExitAction = when {
    task.busy || accounts.busy -> ImportTaskExitAction.BLOCK
    !task.recoveryReady ||
        task.receiptToFetch != null || task.frozenCommand != null &&
        task.submission != ImportSubmissionState.RETRY_ORIGINAL -> ImportTaskExitAction.KEEP_RECOVERY
    task.receipt != null -> ImportTaskExitAction.FINISH
    else -> ImportTaskExitAction.CANCEL
}
