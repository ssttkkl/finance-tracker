package com.finance.tracker

import com.finance.tracker.domain.Account
import com.finance.tracker.domain.CashOrdinaryInput
import com.finance.tracker.domain.CashTransferInput
import com.finance.tracker.presentation.CashDraftAllocation
import com.finance.tracker.presentation.validateCashAllocation
import com.finance.tracker.presentation.validateCashOrdinaryCreation
import com.finance.tracker.presentation.validateCashScalarChanges
import com.finance.tracker.presentation.validateCashTransferCreation
import com.finance.tracker.presentation.validateCashTransferSides
import com.finance.tracker.presentation.manualEntryAmounts
import com.finance.tracker.presentation.updateManualEntryAmount
import com.finance.tracker.presentation.cashMoneyFieldsFit
import androidx.compose.ui.unit.dp
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class CashFormValidationTest {
    @Test
    fun moneyPairFitsAvailableFormWidthAtCurrentScale() {
        assertEquals(true, cashMoneyFieldsFit(312.dp, 112.dp, 1f))
        assertEquals(false, cashMoneyFieldsFit(312.dp, 168.dp, 1.5f))
        assertEquals(true, cashMoneyFieldsFit(520.dp, 168.dp, 1.5f))
    }

    private val account = Account(id = 1, name = "日常", type = "cash", currencies = listOf("CNY"), active = true)

    @Test
    fun manualAmountKeepsPrecisionAndOnlyChangesSignWhenDirectionChanges() {
        val initial = mapOf("record_type" to "consumption", "amount" to "-36.00")
        val input = manualEntryAmounts(initial, initial)!!
        assertEquals("36.00", input)
        val note = updateManualEntryAmount(initial, initial + ("note" to "coffee"), "note")
        assertEquals("-36.00", note["amount"])
        val unknown = updateManualEntryAmount(initial, initial + ("record_type" to ""), "record_type")
        val income = updateManualEntryAmount(initial, unknown + ("record_type" to "income"), "record_type")
        assertEquals("36.00", income["amount"])
        val split = updateManualEntryAmount(initial, income + ("cash_granularity" to "aggregate"), "cash_granularity")
        val atomic = updateManualEntryAmount(initial, split + ("record_type" to "consumption") + ("cash_granularity" to "atomic"), "cash_granularity")
        assertEquals("-36.00", atomic["amount"])
        assertEquals("-36.12345678", updateManualEntryAmount(initial, initial + ("amount" to "36.12345678"), "amount")["amount"])
        assertNull(manualEntryAmounts(initial, initial + ("record_type" to "refund")))
        assertNull(manualEntryAmounts(initial + ("amount" to "36"), initial))
        assertNull(manualEntryAmounts(initial, initial + ("cash_granularity" to "aggregate")))
    }

    @Test fun allocationAmountErrorsPointToTheExactPartAndPreserveZeroAndEmptyDraftValues() {
        val part = CashDraftAllocation(null, 7, "1", "0", "CNY")
        val second = part.copy(ordinal = 4, amount = "0.1234567890123456789")
        val tooLong = assertNotNull(validateCashAllocation(listOf(part, second)))
        assertEquals("cash_create_amount_out_of_range", tooLong.messageKey)
        assertEquals(4, tooLong.allocationOrdinal)
        assertEquals("copy_d9ea7affdf", validateCashAllocation(listOf(second.copy(amount = "0..1")))?.messageKey)
        assertNull(validateCashAllocation(listOf(part, second.copy(amount = ""))))
        assertNull(validateCashAllocation(listOf(part, second.copy(amount = "-1.123456789012345678"))))
    }

    @Test
    fun ordinaryCollectsEveryFieldErrorAtOnce() {
        val errors = validateCashOrdinaryCreation(
            CashOrdinaryInput(mapOf(
                "amount" to "abc",
                "currency" to "US",
                "account_id" to "missing",
                "occurred_at" to "",
                "record_type" to "unknown",
            )),
            listOf(account),
            "Asia/Shanghai",
        )
        assertEquals(listOf("amount", "currency", "account_id", "occurred_at", "record_type"), errors.map { it.field })
    }

    @Test
    fun transferCollectsAllSideErrors() {
        val errors = validateCashTransferCreation(
            CashTransferInput(fromAccountId = "missing", toAccountId = "", fromCurrency = "US", toCurrency = "EU",
                amount = "abc", toAmount = "abc", occurredAt = ""),
            listOf(account),
            "Asia/Shanghai",
        )
        assertEquals(setOf("transfer"), errors.map { it.field }.toSet())
        assertEquals(true, errors.size > 1)
    }

    @Test
    fun scalarAndAllocationErrorsAreSeparate() {
        assertEquals(
            setOf("amount", "currency", "occurred_at"),
            validateCashScalarChanges(mapOf("amount" to "abc", "currency" to "US", "occurred_at" to "not-a-date"), "Asia/Shanghai")
                .map { it.field }.toSet(),
        )
        assertEquals(emptyList(), validateCashScalarChanges(mapOf("amount" to "-12.5"), "Asia/Shanghai"))
        val allocation = validateCashAllocation(listOf(CashDraftAllocation(null, 0, "1", "abc", "US")))
        assertNotNull(allocation)
        assertEquals("components", allocation.field)
    }

    @Test
    fun transferSidesReportTransferSection() {
        val errors = validateCashTransferSides(
            mapOf("amount" to "abc", "account_id" to "", "currency" to "US", "occurred_at" to ""),
            mapOf("amount" to "abc", "account_id" to "", "currency" to "US", "occurred_at" to ""),
            "Asia/Shanghai",
        )
        assertEquals(setOf("transfer"), errors.map { it.field }.toSet())
    }
}
