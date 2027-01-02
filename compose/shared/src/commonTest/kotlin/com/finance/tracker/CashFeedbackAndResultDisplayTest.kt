package com.finance.tracker

import com.finance.tracker.domain.*
import com.finance.tracker.presentation.*
import kotlin.test.*

class CashFeedbackAndResultDisplayTest {
    @Test fun stateMessageKindDefaultsFromErrorFlagAndRespectsExplicitLoading() {
        assertEquals(StateMessageKind.EMPTY, resolveStateMessageKind(isError = false))
        assertEquals(StateMessageKind.ERROR, resolveStateMessageKind(isError = true))
        assertEquals(StateMessageKind.LOADING, resolveStateMessageKind(isError = false, kind = StateMessageKind.LOADING))
        assertEquals(StateMessageKind.LOADING, resolveStateMessageKind(isError = true, kind = StateMessageKind.LOADING))
    }

    @Test fun sessionConnectionNoticeSeparatesCheckingInfoFromUnavailableWarning() {
        assertEquals(NoticeTone.INFO, sessionConnectionNoticeTone(checking = true))
        assertEquals("session_checking", sessionConnectionNoticeMessageKey(checking = true))
        assertEquals(NoticeTone.WARNING, sessionConnectionNoticeTone(checking = false))
        assertEquals("session_connection_unavailable", sessionConnectionNoticeMessageKey(checking = false))
        assertEquals(NoticeTone.WARNING, cashPendingNoticeTone())
    }

    @Test fun importResultMetricsAlwaysKeepCreatedRowAndHideZeroSecondaryCounts() {
        val emptyReceipt = receipt(summary = mapOf("created_posted" to 0L, "duplicate" to 0L, "skipped" to 0L))
        assertEquals(
            listOf(CashImportResultMetric("created_posted", "cash_import_result_created", 0L)),
            importResultMetricRows(emptyReceipt),
        )

        val mixedReceipt = receipt(
            summary = mapOf(
                "created_posted" to 0L,
                "updated_posted" to 2L,
                "saved_draft" to 3L,
                "finalized_draft" to 0L,
                "deferred_update" to 1L,
                "duplicate" to 4L,
                "skipped" to 0L,
            ),
        )
        assertEquals(
            listOf(
                CashImportResultMetric("created_posted", "cash_import_result_created", 0L),
                CashImportResultMetric("updated_posted", "cash_import_result_updated", 2L),
                CashImportResultMetric("saved_draft", "cash_import_result_drafts", 3L),
                CashImportResultMetric("deferred_update", "cash_import_defer", 1L),
                CashImportResultMetric("duplicate", "cash_import_result_duplicate", 4L),
            ),
            importResultMetricRows(mixedReceipt),
        )
    }

    @Test fun importRecoveryNoticeMapsExitFailureSaveFailureSnapshotWaitAndPendingReadFailure() {
        val doneReceipt = receipt(pendingItemCount = 2L)
        assertNull(cashImportRecoveryNotice(ImportTaskUiState(receipt = doneReceipt), failed = false))

        assertEquals(
            CashImportRecoveryNoticeSpec(NoticeTone.ERROR, "cash_import_exit_failed", showRetry = false),
            cashImportRecoveryNotice(
                ImportTaskUiState(receipt = doneReceipt, errorCode = "import_recovery_unavailable"),
                failed = false,
            ),
        )
        assertEquals(
            CashImportRecoveryNoticeSpec(NoticeTone.ERROR, "cash_import_receipt_save_failed", showRetry = true),
            cashImportRecoveryNotice(
                ImportTaskUiState(receipt = doneReceipt, errorCode = "import_receipt_save_failed"),
                failed = false,
            ),
        )
        assertEquals(
            CashImportRecoveryNoticeSpec(NoticeTone.INFO, "cash_import_pending_read_wait", showRetry = true),
            cashImportRecoveryNotice(
                ImportTaskUiState(receipt = doneReceipt.copy(pendingItemCount = null), errorCode = "read_snapshot_changed"),
                failed = false,
            ),
        )
        assertEquals(
            CashImportRecoveryNoticeSpec(NoticeTone.ERROR, "cash_import_pending_read_failed", showRetry = true),
            cashImportRecoveryNotice(
                ImportTaskUiState(receipt = doneReceipt.copy(pendingItemCount = null)),
                failed = false,
            ),
        )
        assertEquals(
            CashImportRecoveryNoticeSpec(NoticeTone.ERROR, "cash_import_pending_read_failed", showRetry = false),
            cashImportRecoveryNotice(
                ImportTaskUiState(receipt = doneReceipt.copy(pendingItemCount = null), internalFailure = IllegalStateException("boom")),
                failed = false,
            ),
        )
        assertEquals(
            CashImportRecoveryNoticeSpec(NoticeTone.WARNING, null, showRetry = true),
            cashImportRecoveryNotice(
                ImportTaskUiState(receiptToFetch = "r-1"),
                failed = false,
            ),
        )
        assertEquals(
            CashImportRecoveryNoticeSpec(NoticeTone.ERROR, null, showRetry = false),
            cashImportRecoveryNotice(
                ImportTaskUiState(receiptToFetch = "r-1", errorCode = "unknown_error", internalFailure = IllegalStateException("boom")),
                failed = false,
            ),
        )
        assertEquals(
            CashImportRecoveryNoticeSpec(NoticeTone.ERROR, "cash_import_exit_failed", showRetry = false),
            cashImportRecoveryNotice(
                ImportTaskUiState(receipt = doneReceipt, errorCode = "import_recovery_unavailable"),
                failed = true,
            ),
        )
        assertNull(
            cashImportRecoveryNotice(
                ImportTaskUiState(receipt = doneReceipt.copy(pendingItemCount = null)),
                failed = true,
            ),
        )
        assertNull(
            cashImportRecoveryNotice(
                ImportTaskUiState(receipt = doneReceipt.copy(pendingItemCount = null), busy = true),
                failed = false,
            ),
        )
    }

    @Test fun importUnknownResultBannerNeverSwallowsErrorsOrMasksSystemFailuresAsWarnings() {
        val snapshotWithoutReceipt = ImportTaskUiState(errorCode = "read_snapshot_changed")
        assertEquals(
            CashImportUnknownBannerSpec(NoticeTone.ERROR, "read_snapshot_changed", null, attachRecoveryRetry = false),
            cashImportUnknownResultBanner(snapshotWithoutReceipt, cashImportRecoveryNotice(snapshotWithoutReceipt, failed = false)),
        )

        val internalWithReceiptToFetch = ImportTaskUiState(
            receiptToFetch = "r-1",
            errorCode = "unknown_error",
            internalFailure = IllegalStateException("decode failed"),
        )
        assertEquals(
            CashImportUnknownBannerSpec(NoticeTone.ERROR, "unknown_error", null, attachRecoveryRetry = true),
            cashImportUnknownResultBanner(internalWithReceiptToFetch, cashImportRecoveryNotice(internalWithReceiptToFetch, failed = false)),
        )

        val unresolvedWithoutCode = ImportTaskUiState(
            submission = ImportSubmissionState.UNKNOWN,
            frozenCommand = ImportFrozenCommand("p-1", 1L, "k-1"),
        )
        assertEquals(
            CashImportUnknownBannerSpec(NoticeTone.WARNING, null, "cash_import_unknown", attachRecoveryRetry = false),
            cashImportUnknownResultBanner(unresolvedWithoutCode, cashImportRecoveryNotice(unresolvedWithoutCode, failed = false)),
        )

        val recoverableFetch = ImportTaskUiState(receiptToFetch = "r-1", errorCode = "network_unavailable")
        assertEquals(
            CashImportUnknownBannerSpec(NoticeTone.WARNING, "network_unavailable", null, attachRecoveryRetry = true),
            cashImportUnknownResultBanner(recoverableFetch, cashImportRecoveryNotice(recoverableFetch, failed = false)),
        )
    }

    @Test fun cashRecordAmountUnknownOnlyTriggersForNullOrBlankAmounts() {
        assertTrue(cashRecordAmountUnknown(null))
        assertTrue(cashRecordAmountUnknown(""))
        assertTrue(cashRecordAmountUnknown("   "))
        assertEquals("— CNY", cashAmountWithCurrencyLabel("", "CNY"))
        assertEquals("— CNY", cashAmountWithCurrencyLabel("   ", "CNY"))
        assertFalse(cashRecordAmountUnknown("0"))
        assertFalse(cashRecordAmountUnknown("-18.50"))
        assertFalse(cashRecordAmountUnknown("120.00"))
    }

    @Test fun importDisplayLedgerRowPreservesUnknownAmountAndFormatsKnownAmount() {
        val unknown = importDisplayLedgerRowContent(
            id = "candidate-1",
            display = ImportDisplay(
                occurredAt = "2026-10-02T09:00:00Z",
                amount = "   ",
                currency = "CNY",
                counterparty = "   ",
                note = "未识别金额",
                accounts = emptyList(),
            ),
            categoryLabel = "未分类",
            typeLabel = "消费",
            unknownAmountLabel = "金额未知",
            fallbackCounterparty = "未提供",
            fallbackAccount = "未提供",
        )
        assertTrue(unknown.amountUnknown)
        assertFalse(unknown.negative)
        assertEquals("金额未知", unknown.amountLabel)
        assertEquals("未提供", unknown.counterparty)
        assertEquals("未提供", unknown.accountLabel)

        val expense = importDisplayLedgerRowContent(
            id = "candidate-2",
            display = ImportDisplay(
                occurredAt = "2026-10-03T12:30:00Z",
                amount = "-28.50",
                currency = "CNY",
                counterparty = "瑞幸咖啡",
                note = "拿铁",
                accounts = listOf("招行储蓄卡", "支付宝余额"),
            ),
            categoryLabel = "餐饮 / 饮品",
            typeLabel = "消费",
            unknownAmountLabel = "金额未知",
            fallbackCounterparty = "未提供",
            fallbackAccount = "未提供",
        )
        assertFalse(expense.amountUnknown)
        assertTrue(expense.negative)
        assertEquals("-28.5 CNY", expense.amountLabel)
        assertEquals("瑞幸咖啡", expense.counterparty)
        assertEquals("招行储蓄卡、支付宝余额", expense.accountLabel)

        val income = importDisplayLedgerRowContent(
            id = "candidate-3",
            display = ImportDisplay(
                occurredAt = "2026-10-04T09:00:00Z",
                amount = "100.00",
                currency = "CNY",
                counterparty = "薪资",
                note = null,
                accounts = listOf("招行储蓄卡"),
            ),
            categoryLabel = "收入",
            typeLabel = "收入",
            unknownAmountLabel = "金额未知",
            fallbackCounterparty = "未提供",
            fallbackAccount = "未提供",
        )
        assertFalse(income.amountUnknown)
        assertFalse(income.negative)
        assertEquals("+100 CNY", income.amountLabel)

        val zero = importDisplayLedgerRowContent(
            id = "candidate-4",
            display = ImportDisplay(
                occurredAt = "2026-10-04T09:00:00Z",
                amount = "0.00",
                currency = "CNY",
                counterparty = "零额",
                note = null,
                accounts = listOf("招行储蓄卡"),
            ),
            categoryLabel = "未分类",
            typeLabel = null,
            unknownAmountLabel = "金额未知",
            fallbackCounterparty = "未提供",
            fallbackAccount = "未提供",
        )
        assertFalse(zero.amountUnknown)
        assertFalse(zero.negative)
        assertEquals("0 CNY", zero.amountLabel)
    }

    @Test fun transferIncomingAmountLinksOnlyWhenBothSidesShareCurrency() {
        val sameCurrencyOut = mapOf("currency" to "CNY", "amount" to "12.34")
        val sameCurrencyIn = mapOf("currency" to "CNY", "amount" to "5.00")
        val crossCurrencyIn = mapOf("currency" to "USD", "amount" to "2.00")

        assertTrue(cashTransferIncomingAmountLinked(sameCurrencyOut, sameCurrencyIn))
        assertEquals("12.34", cashTransferLinkedAmountText(sameCurrencyOut))
        assertFalse(cashTransferIncomingAmountLinked(sameCurrencyOut, crossCurrencyIn))
        assertEquals("", cashTransferLinkedAmountText(mapOf("currency" to "CNY")))
    }

    private fun receipt(
        summary: Map<String, Long> = emptyMap(),
        pendingItemCount: Long? = 0L,
    ) = ImportReceipt(
        receiptId = "r-1",
        planId = "p-1",
        operationKind = "import",
        committed = true,
        createdAt = "2026-10-03T12:00:00Z",
        status = "succeeded",
        summary = summary,
        needsAttentionCount = pendingItemCount,
        pendingItemCount = pendingItemCount,
        projectionVersion = 1L,
        retainedTransactionId = null,
        accountId = null,
        accountRevision = null,
        account = null,
    )
}
