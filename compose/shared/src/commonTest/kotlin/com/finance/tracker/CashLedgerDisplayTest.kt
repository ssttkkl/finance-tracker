package com.finance.tracker

import com.finance.tracker.app.*
import com.finance.tracker.core.*
import com.finance.tracker.data.*
import com.finance.tracker.domain.*
import com.finance.tracker.presentation.*

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class CashLedgerDisplayTest {
    @Test fun nextMonthPushesOnlyTheVisiblePartOfThePreviousHeaderOutOfTheList() {
        assertEquals(0, cashStickyHeaderOffset(96, null))
        assertEquals(0, cashStickyHeaderOffset(96, 200))
        assertEquals(0, cashStickyHeaderOffset(96, 96))
        assertEquals(-58, cashStickyHeaderOffset(96, 38))
        assertEquals(-96, cashStickyHeaderOffset(96, 0))
        assertEquals(-6, cashStickyHeaderOffset(44, 38))
        assertEquals(-67, cashStickyHeaderOffset(105, 38))
    }

    @Test fun amountFilterChecksTheExpandedDigitsWithoutRounding() {
        val boundary = "-000" + "9".repeat(20) + "." + "0".repeat(18)
        for (text in listOf(boundary, "0", "+1", "1e19", "-1.00e-16", "001e-18", "0e999999999999999999")) {
            assertTrue(isFilterAmount(text), text)
        }
        for (text in listOf(boundary + "0", "9".repeat(21), "1e20", "1.00e-17", "0e-19",
            "0e1000000000000000000", "1e9223372036854775808", "0.1e-9223372036854775808", "1e", "1.2.3", "NaN")) {
            assertFalse(isFilterAmount(text), text)
        }
        assertEquals("-0.00120", filterAmountText("-1.20e-3"))
        assertEquals("10000000000000000000", filterAmountText("1e19"))
        assertTrue(isExactDecimalString("9".repeat(40)))
    }

    @Test fun draftTagDoesNotClaimThatFieldsAreMissing() {
        for (preview in listOf(false, true)) {
            for (codes in listOf(emptyList(), listOf("incomplete_record"), listOf("allocation_amount_missing"))) {
                val tag = cashAttentionTags("draft", "pending", codes, importPreview = preview).single()
                assertEquals("cash_import_draft_tag", tag.labelId)
            }
            val tags = cashAttentionTags("draft", "pending", listOf("source_identity_ambiguous"), importPreview = preview)
            assertEquals(listOf(CashLedgerRowStatusTag.DRAFT, CashLedgerRowStatusTag.SOURCE_IDENTITY), tags)
        }
    }

    @Test fun pendingRelationHasItsOwnLabelWithoutDraftStatus() {
        val tag = cashAttentionTags("posted", "pending", listOf("relation_pending")).single()
        assertEquals("cash_pair_suggestion", tag.labelId)
        val preview = cashAttentionTags("posted", "pending", listOf("relation_pending"), importPreview = true).single()
        assertEquals("cash_detail_suggestion", preview.labelId)
        assertEquals(tag.testKey, preview.testKey)
        assertTrue(cashAttentionTags("posted", "confirmed", emptyList(), importPreview = true).isEmpty())
    }

    @Test fun internalTransferIsLabeledAsTransferRatherThanItsMergeState() {
        for (subtype in listOf("ordinary_transfer", "currency_exchange", "credit_repayment")) {
            assertEquals("ledger_quick_transfer", cashProjectionEconomicTypeResourceKey(
                projection(amount = "0", economicType = "internal_transfer", businessLabel = subtype)))
        }
    }
    @Test
    fun quickEconomicTypesOnlyIncludeExistingFilterOptions() {
        val partial = listOf(CashEconomicTypeFilterOption("expense"), CashEconomicTypeFilterOption("income"))
        assertEquals(listOf("expense", "income"), cashQuickEconomicTypes(partial))
        assertEquals(listOf("expense", "income", "internal_transfer"),
            cashQuickEconomicTypes(partial + CashEconomicTypeFilterOption("internal_transfer", listOf("ordinary_transfer"))))
        assertTrue(cashQuickEconomicTypes(emptyList()).isEmpty())
    }

    @Test
    fun scrollbarProgressMapsToClampedTransactionOrdinals() {
        assertEquals(0, cashLedgerOrdinalForProgress(0f, 5))
        assertEquals(2, cashLedgerOrdinalForProgress(0.5f, 5))
        assertEquals(4, cashLedgerOrdinalForProgress(1f, 5))
        assertEquals(0, cashLedgerOrdinalForProgress(-2f, 1))
        assertEquals(null, cashLedgerOrdinalForProgress(0.5f, 0))
        assertEquals(0, cashLedgerOrdinalForProgress(0.5f, 1))
        assertEquals(5_000, cashLedgerOrdinalForProgress(0.5f, 10_000))
    }

    @Test
    fun scrollbarKeepsFractionalPositionWithinVisibleRow() {
        assertEquals(0, cashLedgerPixelOffsetForPosition(2.0, 100))
        assertEquals(20, cashLedgerPixelOffsetForPosition(2.2, 100))
        assertEquals(80, cashLedgerPixelOffsetForPosition(2.8, 100))
        assertEquals(0, cashLedgerPixelOffsetForPosition(3.4, 0))
    }

    @Test
    fun ambiguousSourceIdentityHasSpecificAttentionReason() {
        assertEquals(listOf(CashLedgerRowStatusTag.SOURCE_IDENTITY),
            cashAttentionTags("posted", "pending", listOf("source_identity_ambiguous")))
    }

    @Test
    fun scrollbarOrdinalMapsToCachedMonthRangesWithoutLoadedRows() {
        val positions = listOf(
            CashMonthPosition("2026-07", 0, 3),
            CashMonthPosition("2026-06", 3, 5),
        )

        assertEquals("2026-07", cashLedgerMonthForOrdinal(positions, 0))
        assertEquals("2026-07", cashLedgerMonthForOrdinal(positions, 2))
        assertEquals("2026-06", cashLedgerMonthForOrdinal(positions, 3))
        assertEquals("2026-06", cashLedgerMonthForOrdinal(positions, 4))
        assertEquals(null, cashLedgerMonthForOrdinal(positions, -1))
        assertEquals(null, cashLedgerMonthForOrdinal(positions, 5))
    }

    @Test
    fun projectionRowsKeepFullCategoryPathAndBusinessLabels() {
        val category = CashCategory(
            id = "work-meal",
            name = "工作餐",
            path = listOf(CashCategoryPathItem("food", "餐饮")),
            depth = 2,
        )
        val row = projection(amount = "-12.50", category = category)

        assertEquals("餐饮 / 工作餐", cashCategoryDisplayPathValue(category))
        assertEquals("cash_type_expense", cashProjectionEconomicTypeResourceKey(row))
        assertEquals("-12.5 CNY", cashProjectionAmountLabel(row))
        assertNull(cashProjectionSourceResourceKey(row))
    }

    @Test
    fun hiddenZeroAmountAloneIsNotAnActiveFilter() {
        assertFalse(CashFilters().hasActiveFilters)
        assertFalse(CashFilters(hideZeroAmount = false).hasActiveFilters)
        assertTrue(CashFilters(counterparty = "咖啡").hasActiveFilters)
        assertTrue(CashFilters(dateFrom = "2026-10-01").hasActiveFilters)
    }

    @Test
    fun amountLabelsTrimTrailingZerosAndKeepSign() {
        assertEquals("+35 CNY", cashAmountWithCurrencyLabel("35.00", "CNY"))
        assertEquals("-28.5 CNY", cashAmountWithCurrencyLabel("-28.50", "CNY"))
        assertEquals("0 CNY", cashAmountWithCurrencyLabel("0.00", "CNY"))
        assertEquals("— CNY", cashAmountWithCurrencyLabel(null, "CNY"))
        assertEquals("+12.34 USD", cashAmountWithCurrencyLabel("12.3400", "USD"))
        assertEquals("12.5 USD", cashAmountWithCurrencyLabel("12.5", "USD").removePrefix("+"))
    }

    @Test
    fun bankSecurityTransferShowsBothAccountsAndAmounts() {
        val row = projection(
            amount = "0",
            economicType = "internal_transfer",
            businessLabel = "bank_security_transfer",
            transfer = CashTransfer(
                fromAccount = Account(1, "银行卡", "cash"),
                fromAmount = "-100",
                fromCurrency = "USD",
                toAccount = Account(2, "证券账户", "investment"),
                toAmount = "650",
                toCurrency = "CNY",
            ),
        )

        assertEquals("cash_source_bank_security_transfer", cashProjectionEconomicTypeResourceKey(row))
        assertEquals("银行卡 → 证券账户", cashProjectionAccountValue(row))
        assertEquals("100 USD → 650 CNY", cashProjectionAmountLabel(row))
        assertEquals("cash_source_bank_security_transfer", cashProjectionSourceResourceKey(row))
    }

    @Test
    fun splitDraftDisplaysMappedAccountsWithoutInventingAPrimaryAccount() {
        val row = projection(amount = "-100").copy(
            state = "draft", account = null, componentAccounts = listOf(
                Account(1, "余额", "cash"), Account(2, "花呗", "loan"),
            ),
        )
        assertEquals("余额、花呗", cashProjectionAccountValue(row))
        assertNull(cashProjectionAccountValue(row.copy(componentAccounts = emptyList())))
    }

    @Test
    fun evidenceMemberUsesBusinessRoleForTypeAndImpact() {
        val member = EvidenceMember(
            id = "refund-1",
            amount = "-12.50",
            roles = listOf("refund"),
        )

        assertEquals("copy_b82ef83b7f", cashEvidenceMemberResourceKey(member))
        assertEquals("cash_impact_refund", cashEvidenceMemberImpactResourceKey(member))
    }

    @Test
    fun projectionMonthGroupsUseLocalTimeAndKeepTheMatchingSummaryWithRows() {
        val april = projection(amount = "-2.10").copy(
            projectionId = "april",
            occurredAt = "2026-04-16T12:00:00Z",
        )
        val may = projection(amount = "+12.30").copy(
            projectionId = "may",
            occurredAt = "2026-05-01T12:00:00Z",
        )
        val summaries = listOf(
            CashMonthlySummary("2026-04", listOf(CashMonthlyCurrencySummary("CNY", "0", "2.1"))),
            CashMonthlySummary("2026-05", listOf(CashMonthlyCurrencySummary("CNY", "12.3", "0"))),
        )

        val groups = cashProjectionMonthGroups(listOf(april, may), summaries)

        assertEquals(listOf("2026-05", "2026-04"), groups.map { it.month })
        assertEquals(listOf("may"), groups.first().items.map { it.projectionId })
        assertEquals("12.3", groups.first().summary?.currencies?.single()?.income)
        assertEquals(LocalDateDisplayParts(2026, 4, 16), localDateTimeDisplayParts(april.occurredAt)?.date)
    }

    @Test
    fun nativeDateAndTimePickerValuesUseValidatedIsoCalendarValues() {
        assertEquals(0L, isoDateToUtcMillis("1970-01-01"))
        assertEquals("1969-12-31", isoDateFromUtcMillis(-1L))
        assertEquals("2000-02-29", isoDateFromUtcMillis(requireNotNull(isoDateToUtcMillis("2000-02-29"))))
        assertEquals(null, isoDateToUtcMillis("1900-02-29"))
        assertEquals(LocalDateDisplayParts(2026, 4, 15), localDateDisplayParts("2026-04-15"))
        assertEquals(true, isValidLocalDateTime("2026-04-15T23:59"))
        assertEquals(false, isValidLocalDateTime("2026-04-15T24:00"))
        assertEquals(false, isValidLocalDateTime("2026-02-29T12:00"))
    }

    @Test
    fun mergedDetailUsesRepresentativeDateInsteadOfOpenedMemberDate() {
        val member = CashCurrentRecord(recordOrigin = "import", entry = null, transactionId = "bank",
            state = "posted", rowRevision = 1, confirmationStatus = "confirmed",
            fields = StructuredObject(mapOf("occurred_at" to StructuredText("2026-09-25T10:00:00Z"))),
            editableFields = emptyList(), issues = emptyList(), relations = emptyList(), projectionRef = null)
        val merged = projection("-100").copy(occurredAt = "2026-09-24T09:00:00Z")
        assertEquals("2026-09-24T09:00:00Z", cashCurrentRecordOccurredAt(member, merged))
        assertNull(cashCurrentRecordOccurredAt(member, merged.copy(occurredAt = null)))
        assertEquals("2026-09-25T10:00:00Z", cashCurrentRecordOccurredAt(member, null))
    }

    @Test fun undatedRowsLeadTheListAndTheirOwnMonthGroup() {
        val rows = listOf(
            projection(amount = "-1", occurredAt = "2026-10-02T09:00:00Z", id = "october"),
            projection(amount = "-2", occurredAt = null, id = "undated"),
            projection(amount = "-3", occurredAt = "2026-09-30T09:00:00Z", id = "september"),
        )

        val groups = cashProjectionMonthGroups(rows, emptyList())

        assertEquals(listOf(UNKNOWN_MONTH_KEY, "2026-10", "2026-09"), groups.map { it.month })
        assertEquals(listOf("undated"), groups.first().items.map { it.projectionId })
    }

    @Test fun monthGroupUsesTheSameLocalMonthAsTheRowDate() {
        // 分组键必须与行内日期使用同一本地时区，跨月边界的瞬间不会落进上一个月。
        val instant = "2026-09-30T17:00:00Z"
        val rows = listOf(projection(amount = "-1", occurredAt = instant, id = "edge"))

        assertEquals(localMonthKey(instant), cashProjectionMonthGroups(rows, emptyList()).single().month)
    }

    private fun projection(
        amount: String,
        category: CashCategory? = null,
        economicType: String = "expense",
        businessLabel: String? = null,
        transfer: CashTransfer? = null,
        occurredAt: String? = "2026-09-25T09:00:00Z",
        id: String = "projection-1",
    ) = CashProjection(
        projectionId = id,
        occurredAt = occurredAt,
        account = Account(1, "银行卡", "cash"),
        category = category,
        amount = amount,
        currency = "CNY",
        economicType = economicType,
        businessLabel = businessLabel,
        recordId = "record-1",
            transactionId = "11",
        transfer = transfer,
    )
}
