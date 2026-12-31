package com.finance.tracker

import com.finance.tracker.domain.*
import com.finance.tracker.presentation.draftMissingFields
import com.finance.tracker.presentation.cashDraftEdit
import com.finance.tracker.presentation.cashDraftPatch
import com.finance.tracker.presentation.draftSubtype
import com.finance.tracker.presentation.withDraftSubtype
import com.finance.tracker.presentation.CashDraftAllocation
import com.finance.tracker.presentation.CashDraftAllocationInput
import com.finance.tracker.presentation.cashRecordFieldPatch
import com.finance.tracker.presentation.validateCashImportFinancialPatch
import com.finance.tracker.presentation.validateCashDraftFinancialPatch
import com.finance.tracker.presentation.localDateTimeWithDate
import com.finance.tracker.presentation.localDateTimeWithTime
import kotlin.test.*

class CashDraftInputTest {
    @Test fun draftUsesCurrentTotalsAndPreciseFieldErrorsForSaveAndNotice() {
        val values = mapOf("amount" to "-30", "currency" to "CNY", "cash_granularity" to "aggregate")
        val account = Account(1, "钱包", "cash", true, listOf("CNY"))
        val parts = listOf(CashDraftAllocation(null, 3, "1", "-10", "CNY"), CashDraftAllocation(null, 2, "1", "-15", "CNY"))
        val current = record().copy(editableFields = record().editableFields + listOf("components", "cash_granularity"))
        val original = current.copy(fields = cashDraftPatch(current, values, "UTC", parts))
        fun edit(total: String, change: List<CashDraftAllocation>? = null) = cashDraftEdit(original,
            values + ("amount" to total), mapOf("amount" to total), change, listOf(account), "UTC", dirty = true)
        assertEquals("cash_import_invalid_allocation", edit("-30").fieldErrors.single().messageKey)
        assertTrue(edit("-25").fieldErrors.isEmpty())
        assertNotNull(edit("-25").patch)
        val excessive = edit("-25", listOf(parts.first(), parts.last().copy(amount = "-0.1234567890123456789")))
        assertEquals("cash_create_amount_out_of_range", excessive.fieldErrors.single().messageKey)
        assertEquals(2, excessive.fieldErrors.single().allocationOrdinal)
        assertNull(excessive.patch)
        val currency = edit("-25", parts.map { it.copy(currency = "USD") })
        assertEquals("cash_create_choose_account_again", currency.fieldErrors.single().messageKey)
    }

    @Test fun changingANoteDoesNotHideAnUncorrectedAllocationMismatch() {
        val values = mapOf("amount" to "-30", "currency" to "CNY", "cash_granularity" to "aggregate")
        val parts = listOf(CashDraftAllocation(null, 0, "", "-10", "CNY"), CashDraftAllocation(null, 1, "", "-15", "CNY"))
        val current = record().copy(editableFields = record().editableFields + listOf("components", "cash_granularity"))
        val original = current.copy(fields = cashDraftPatch(current, values, "UTC", parts))
        fun edit(changed: List<CashDraftAllocation>?) =
            cashDraftEdit(original, values, mapOf("note" to "补充说明"), changed, emptyList(), "UTC", dirty = true)
        val invalid = edit(null)
        assertEquals(listOf("account_id"), invalid.missingFields)
        assertEquals("invalid_allocation", invalid.errorCode)
        assertNull(invalid.patch)
        val repaired = edit(listOf(parts.first(), parts.last().copy(amount = "-20")))
        assertEquals(listOf("account_id"), repaired.missingFields)
        assertNull(repaired.errorCode)
        assertNotNull(repaired.patch)
    }

    @Test fun draftPromptsFollowTheCurrentFieldsWithoutTreatingZeroAsMissing() {
        val incomplete = mapOf("record_type" to "", "record_subtype" to "", "account_id" to "", "amount" to "0")
        fun fields(values: Map<String, String>) = draftMissingFields(values, emptyList())
        assertEquals(listOf("record_type", "account_id"), fields(incomplete))
        val typed = incomplete + mapOf("record_type" to "consumption", "record_subtype" to "not_applicable")
        assertEquals(listOf("account_id"), fields(typed))
        val complete = typed + ("account_id" to "3")
        assertTrue(fields(complete).isEmpty())
        assertEquals(listOf("record_type"), fields(complete + ("record_type" to "")))
        val transfer = complete + mapOf("record_type" to "transfer_out", "record_subtype" to "")
        assertEquals(listOf("record_subtype"), fields(transfer))
        assertEquals(listOf("amount", "currency", "occurred_at"),
            fields(complete + mapOf("amount" to "", "currency" to "", "occurred_at" to "")))
    }

    @Test fun draftPromptsCheckEveryPartAndIgnoreTheUnusedAccountField() {
        val split = mapOf("cash_granularity" to "aggregate", "account_id" to "", "amount" to "-2")
        val first = CashDraftAllocation(null, 0, "42", "-1", "CNY")
        val second = first.copy(ordinal = 1, accountId = "", amount = "")
        fun fields(part: CashDraftAllocation) = draftMissingFields(split, listOf(first, part))
        assertEquals(listOf("account_id", "components"), fields(second))
        assertEquals(listOf("components"), fields(second.copy(accountId = "9")))
        assertEquals(listOf("account_id"), fields(second.copy(amount = "-1")))
        assertEquals(listOf("currency"), fields(first.copy(ordinal = 1, currency = "")))
        assertTrue(fields(first.copy(ordinal = 1)).isEmpty())
        assertEquals(listOf("account_id", "components"), draftMissingFields(split, emptyList()))
    }

    @Test fun onlyOneLegalSubtypeCanBeSelectedAutomatically() {
        val options = LedgerOptions(listOf(
            RecordTypeOption("consumption", "消费", listOf(SimpleOption("not_applicable", "无细分"))),
            RecordTypeOption("withdrawal_out", "提现", listOf(SimpleOption("withdraw_to_bank", "提现到银行卡"))),
            RecordTypeOption("transfer_out", "转账", listOf(SimpleOption("ordinary_transfer", "普通转账"),
                SimpleOption("internal_account_transfer", "账户间转账"))),
        ))
        assertEquals("not_applicable", options.draftSubtype("consumption"))
        assertEquals("withdraw_to_bank", options.draftSubtype("withdrawal_out"))
        assertEquals("", options.draftSubtype("transfer_out"))
        assertEquals("internal_account_transfer", options.draftSubtype("transfer_out", "internal_account_transfer"))
        assertEquals("", options.draftSubtype("transfer_out", "withdraw_to_bank"))
        assertEquals("withdraw_to_bank", options.draftSubtype("withdrawal_out", "ordinary_transfer"))
        assertEquals("", options.draftSubtype(null))
        assertEquals("", options.draftSubtype("unknown"))
        val missing = mapOf("record_type" to "withdrawal_out", "record_subtype" to "")
        assertEquals("withdraw_to_bank", missing.withDraftSubtype(options)["record_subtype"])
        val manual = mapOf("record_type" to "transfer_out", "record_subtype" to "internal_account_transfer")
        assertEquals(manual, manual.withDraftSubtype(options))
        val locked = missing - "record_subtype"
        assertEquals(locked, locked.withDraftSubtype(options))
    }

    @Test fun automaticSubtypeCanBeSavedWithoutConfirmingDiscardOnExit() {
        val options = LedgerOptions(listOf(
            RecordTypeOption("consumption", "消费", listOf(SimpleOption("not_applicable", "无细分"))),
        ))
        val initial = mapOf("record_type" to "consumption", "record_subtype" to "")
        val record = record().copy(editableFields = initial.keys.toList(), fields = StructuredObject(
            mapOf("record_type" to StructuredText("consumption"), "record_subtype" to StructuredNull)))
        val values = initial.withDraftSubtype(options)
        val changes = values.filter { (field, value) -> initial[field] != value }
        val edit = cashDraftEdit(record, values, changes, null, emptyList(), "UTC", dirty = false)
        assertFalse(edit.dirty)
        assertTrue(edit.hasChanges)
        assertEquals(mapOf("record_subtype" to StructuredText("not_applicable")), edit.patch?.fields)
        assertTrue(edit.missingFields.isEmpty())
        val unchanged = cashDraftEdit(record, initial, emptyMap(), null, emptyList(), "UTC", dirty = false)
        assertFalse(unchanged.hasChanges)
    }

    @Test fun changedCashTimesUseUtcBoundsAndKeepEmptyOrUnchangedDrafts() {
        for ((local, zone, utc) in listOf(
            Triple("1900-01-01T00:00", "UTC", "1900-01-01T00:00:00Z"),
            Triple("2100-12-31T23:59", "UTC", "2100-12-31T23:59:00Z"),
            Triple("1899-12-31T23:30", "Etc/GMT+1", "1900-01-01T00:30:00Z"),
            Triple("2101-01-01T00:30", "Etc/GMT-1", "2100-12-31T23:30:00Z"))) {
            val changes = mapOf("occurred_at" to local)
            assertEquals(StructuredText(utc), cashDraftPatch(record(), changes, zone).fields["occurred_at"])
            assertEquals(StructuredText(utc), cashRecordFieldPatch(listOf("occurred_at"), changes, zone).fields["occurred_at"])
        }
        for ((local, zone) in listOf("1899-12-31T23:59" to "UTC", "2101-01-01T00:00" to "UTC",
            "1900-01-01T00:00" to "Etc/GMT-1", "2100-12-31T23:30" to "Etc/GMT+1")) {
            assertEquals("invalid_datetime", assertFailsWith<DomainFailure> {
                cashDraftPatch(record(), mapOf("occurred_at" to local), zone)
            }.code)
            assertEquals("invalid_datetime", assertFailsWith<DomainFailure> {
                cashRecordFieldPatch(listOf("occurred_at"), mapOf("occurred_at" to local), zone)
            }.code)
        }
        assertEquals(StructuredNull, cashDraftPatch(record(), mapOf("occurred_at" to ""), "UTC").fields["occurred_at"])
        assertTrue(cashDraftPatch(record(), emptyMap(), "UTC").fields.isEmpty())
    }
    @Test fun importFinancialContradictionsAreRejectedBeforePreviewButPartialValuesRemainAllowed() {
        val original = StructuredObject(mapOf("amount" to StructuredText("-12.5"), "currency" to StructuredText("CNY"),
            "account_id" to StructuredText("101"), "cash_granularity" to StructuredText("atomic")))
        val accounts = listOf(Account(101, "账户", "cash", currencies = listOf("CNY")))
        fun check(parts: List<CashDraftAllocation>) = validateCashImportFinancialPatch(original,
            cashRecordFieldPatch(listOf("components"), emptyMap(), "UTC", parts), accounts)
        assertFailsWith<DomainFailure> { check(listOf(CashDraftAllocation(null, 0, "101", "-1", "CNY"))) }
        assertFailsWith<DomainFailure> { check(listOf(CashDraftAllocation(null, 0, "101", "12.5", "CNY"))) }
        assertFailsWith<DomainFailure> { check(listOf(CashDraftAllocation(null, 0, "missing", "-12.5", "CNY"))) }
        assertFailsWith<DomainFailure> { check(listOf(CashDraftAllocation(null, 0, "101", "-6", "CNY"), CashDraftAllocation(null, 0, "101", "-6.5", "CNY"))) }
        check(listOf(CashDraftAllocation(null, 0, "101", "", "CNY")))
        check(listOf(CashDraftAllocation(null, 0, "101", "-12.5000", "CNY")))
    }

    @Test fun draftFinancialChecksLinkSingleScalarsAndRejectKnownContradictions() {
        val account = Account(101, "账户", "cash", currencies = listOf("CNY"))
        val draft = record().copy(fields = StructuredObject(mapOf(
            "amount" to StructuredText("-12.5"), "currency" to StructuredText("CNY"), "account_id" to StructuredText("101"),
            "cash_granularity" to StructuredText("atomic"), "components" to StructuredArray(listOf(StructuredObject(mapOf(
                "ordinal" to StructuredNumber("0"), "account_id" to StructuredText("101"),
                "amount" to StructuredText("-12.5"), "currency" to StructuredText("CNY"))))))))
        validateCashDraftFinancialPatch(draft, StructuredObject(mapOf("amount" to StructuredText("-20"))), listOf(account))
        val invalid = StructuredObject(mapOf("components" to StructuredArray(listOf(StructuredObject(mapOf(
            "ordinal" to StructuredNumber("0"), "account_id" to StructuredText("101"),
            "amount" to StructuredText("-10"), "currency" to StructuredText("CNY")))))))
        assertFailsWith<DomainFailure> { validateCashDraftFinancialPatch(draft, invalid, listOf(account)) }
    }

    @Test fun knownPartsCannotExceedTheTotalEvenWhileAnotherAmountIsBlank() {
        val account = Account(101, "账户", "cash", currencies = listOf("CNY"))
        val amounts = listOf(CashDraftAllocation(null, 0, "101", "-20.00000000000001", "CNY"),
            CashDraftAllocation(null, 1, "", "", "CNY"))
        val draft = record().copy(fields = StructuredObject(mapOf("cash_granularity" to StructuredText("aggregate"),
            "amount" to StructuredText("-20"), "currency" to StructuredText("CNY"))))
        fun parts(values: List<CashDraftAllocation>) = cashRecordFieldPatch(listOf("components"), emptyMap(), "UTC", values)
        assertFailsWith<DomainFailure> { validateCashDraftFinancialPatch(draft, parts(amounts), listOf(account)) }
        validateCashDraftFinancialPatch(draft, parts(listOf(amounts.first().copy(amount = "-20"), amounts.last())), listOf(account))
        val inconsistent = draft.copy(fields = StructuredObject(draft.fields.fields + parts(listOf(
            amounts.first().copy(amount = "-10"), amounts.last().copy(amount = "-9"))).fields))
        assertFailsWith<DomainFailure> {
            validateCashDraftFinancialPatch(inconsistent, StructuredObject(mapOf("record_type" to StructuredText("other"))), listOf(account))
        }
    }

    @Test fun switchingBackToSingleNeverSubmitsHiddenSplitEdits() {
        val first = CashDraftAllocation("31", 4, "101", "-10.00", "CNY")
        val added = CashDraftAllocation(null, 0, "102", "-2", "CNY")
        val initial = listOf(first)
        val split = CashDraftAllocationInput(initial).switchMode().changeParts(initial + added)
        assertEquals(initial + added, split.patchParts(true, emptyMap(), initial))
        assertNull(split.switchMode().patchParts(false, emptyMap(), initial))
        assertNull(split.changeParts(emptyList()).switchMode().patchParts(false, emptyMap(), initial))
    }
    @Test fun usingSingleFieldsDoesNotCarryConsentAcrossModeSwitches() {
        val initial = emptyList<CashDraftAllocation>()
        val fields = mapOf("account_id" to "101", "amount" to "-12.500", "currency" to "CNY")
        val chosen = CashDraftAllocationInput(initial).chooseSingle()
        assertEquals("-12.500", chosen.patchParts(false, fields, initial)!!.single().amount)
        val switched = chosen.switchMode().changeParts(listOf(CashDraftAllocation(null, 2, "102", "-1", "CNY"))).switchMode()
        assertNull(switched.patchParts(false, fields, initial))
        assertEquals("101", switched.chooseSingle().patchParts(false, fields, initial)!!.single().accountId)
    }
    @Test fun explicitAllocationsPreserveComponentIdentityOrderAndExactAmounts() {
        val current = record().copy(editableFields = record().editableFields + "components")
        val patch = cashDraftPatch(current, emptyMap(), "UTC", listOf(
            CashDraftAllocation("9007199254740993", 4, "101", "12345678901234567890.0100", "CNY"),
            CashDraftAllocation(null, 9, "", "", "")))
        val parts = (patch.fields["components"] as? StructuredArray)?.values.orEmpty()
        assertEquals(2, parts.size)
        val existing = (parts.first() as StructuredObject).fields
        assertEquals(StructuredText("9007199254740993"), existing["component_id"])
        assertEquals(StructuredNumber("4"), existing["ordinal"])
        assertEquals(StructuredText("12345678901234567890.0100"), existing["amount"])
        val added = (parts.last() as StructuredObject).fields
        assertFalse("component_id" in added)
        for (field in listOf("account_id", "amount", "currency")) assertEquals(StructuredNull, added[field])
        assertEquals(setOf("components"), patch.fields.keys)
    }
    @Test fun explicitEmptyAllocationsStayEmptyAndReadonlyOrMalformedPartsAreRejected() {
        val current = record().copy(editableFields = record().editableFields + "components")
        assertEquals(StructuredArray(emptyList()), cashDraftPatch(current, emptyMap(), "UTC", emptyList()).fields["components"])
        assertFailsWith<DomainFailure> { cashDraftPatch(record(), emptyMap(), "UTC", emptyList()) }
        assertFailsWith<DomainFailure> { cashDraftPatch(current, emptyMap(), "UTC", listOf(CashDraftAllocation(null, 0, "101", "1e3", "CNY"))) }
        assertFailsWith<DomainFailure> { cashDraftPatch(current, emptyMap(), "UTC", listOf(CashDraftAllocation(null, 0, "101", "2", "CN"))) }
    }
    @Test fun accountOnlyChangeDoesNotPretendOldFinancialValuesWereChosen() {
        val current = record().copy(editableFields = record().editableFields + listOf("account_id", "components"),
            fields = StructuredObject(record().fields.fields + ("components" to StructuredArray(listOf(StructuredObject(mapOf(
                "component_id" to StructuredText("31"), "ordinal" to StructuredNumber("0"), "amount" to StructuredText("-10"), "currency" to StructuredText("CNY"))))))))
        assertEquals(setOf("account_id"), cashDraftPatch(current, mapOf("account_id" to "101"), "Asia/Shanghai").fields.keys)
    }
    @Test fun pickerClearProducesExplicitUnknownRatherThanPartialTimestamp() {
        val dateCleared = localDateTimeWithDate("2026-10-24T12:30", "", allowEmpty = true)
        val timeCleared = localDateTimeWithTime("2026-10-24T12:30", "", allowEmpty = true)
        assertEquals("", dateCleared); assertEquals("", timeCleared)
        assertEquals(StructuredNull, cashDraftPatch(record(), mapOf("occurred_at" to dateCleared), "Asia/Shanghai").fields["occurred_at"])
        assertEquals("2026-10-25T12:30", localDateTimeWithDate("2026-10-24T12:30", "2026-10-25", true))
    }
    @Test fun noChangeKeepsOriginalTimestampAndPreciseAmount() {
        assertTrue(cashDraftPatch(record(), emptyMap(), "Asia/Shanghai").fields.isEmpty())
    }
    @Test fun zeroAndExplicitClearsRemainExact() {
        val patch = cashDraftPatch(record(), mapOf("amount" to "0.00", "note" to "", "category_id" to "", "currency" to ""), "Asia/Shanghai")
        assertEquals(StructuredText("0.00"), patch.fields["amount"])
        assertEquals(StructuredText(""), patch.fields["note"])
        assertEquals(StructuredNull, patch.fields["category_id"])
        assertEquals(StructuredNull, patch.fields["currency"])
    }
    @Test fun localTimeIsConvertedAndInvalidOrReadonlyInputRejected() {
        assertEquals(StructuredText("2026-10-24T04:30:00Z"), cashDraftPatch(record(), mapOf("occurred_at" to "2026-10-24T12:30"), "Asia/Shanghai").fields["occurred_at"])
        assertFailsWith<DomainFailure> { cashDraftPatch(record(), mapOf("occurred_at" to "2026-03-08T02:30"), "America/New_York") }
        assertFailsWith<DomainFailure> { cashDraftPatch(record(), mapOf("record_origin" to "manual"), "UTC") }
        assertFailsWith<DomainFailure> { cashDraftPatch(record(), mapOf("amount" to "1e3"), "UTC") }
    }
    private fun record() = CashCurrentRecord("import", null, "11", "draft", 3, "pending",
        StructuredObject(mapOf("occurred_at" to StructuredText("2026-10-01T01:02:03.123Z"), "amount" to StructuredText("12345678901234567890.0100"), "note" to StructuredText("来源备注"), "category_id" to StructuredText("31"))),
        listOf("occurred_at", "amount", "note", "currency", "category_id"), emptyList(), emptyList(), null)
}
