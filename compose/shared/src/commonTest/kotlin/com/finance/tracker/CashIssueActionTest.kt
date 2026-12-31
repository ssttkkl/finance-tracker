package com.finance.tracker

import com.finance.tracker.domain.*
import com.finance.tracker.presentation.cashIssueRequest
import com.finance.tracker.presentation.cashAccountAttributeLabelKey
import com.finance.tracker.presentation.cashDraftEditingIssues
import com.finance.tracker.presentation.canEditDraft
import com.finance.tracker.presentation.firstDraftField
import com.finance.tracker.presentation.cashDraftEdit
import com.finance.tracker.presentation.cashDraftSingleAllocation
import com.finance.tracker.presentation.savedDraftMissingFields
import kotlin.test.*

class CashIssueActionTest {
    @Test fun draftEditProblemsUseCurrentActionAndPreferSpecificReasons() {
        val base = record().issues.single()
        val specific = base.copy(issueId = "32", code = "account_missing", nextAction = "edit", allowedResolutions = emptyList())
        val incomplete = base.copy(issueId = "33", code = "incomplete_record", nextAction = "edit", allowedResolutions = emptyList())
        val current = record().copy(issues = listOf(base, specific, incomplete))
        assertEquals(listOf(specific), cashDraftEditingIssues(current))
        assertEquals(listOf(incomplete), cashDraftEditingIssues(current.copy(issues = listOf(incomplete))))
        assertTrue(cashDraftEditingIssues(current.copy(state = "posted")).isEmpty())
    }
    @Test fun fieldsAndSpecificDraftProblemsAreAllVisible() {
        val base = record().issues.single().copy(nextAction = "edit", allowedResolutions = emptyList())
        val missing = base.copy(code = "incomplete_record", message = "流水信息尚未补齐", fieldPath = "record_type")
        val time = missing.copy(issueId = "32", fieldPath = "occurred_at")
        val account = base.copy(issueId = "33", code = "account_missing", message = "尚未选择账户", fieldPath = "account_id")
        val mismatch = base.copy(issueId = "34", code = "allocation_amount_mismatch", message = "各账户金额与合计不符", fieldPath = "components")
        val issues = listOf(missing, time, account, mismatch)
        assertEquals(issues, cashDraftEditingIssues(record().copy(issues = issues + time)))
        val old = record().copy(issues = listOf(missing.copy(fieldPath = null), account),
            fields = StructuredObject(mapOf("record_type" to StructuredNull, "record_subtype" to StructuredNull)))
        assertEquals(listOf("record_type"), old.savedDraftMissingFields())
        assertEquals(listOf(account), cashDraftEditingIssues(old))
        assertFalse(old.canEditDraft(true))
        val editable = old.copy(editableFields = listOf("account_id", "record_type", "record_subtype"))
        assertTrue(editable.canEditDraft(true))
        assertFalse(editable.canEditDraft(false))
        assertFalse(editable.copy(state = "posted").canEditDraft(true))
        assertEquals("record_type", editable.firstDraftField())
        val split = editable.copy(issues = listOf(account), editableFields = listOf("components"),
            fields = StructuredObject(mapOf("cash_granularity" to StructuredText("aggregate"))))
        assertEquals("components", split.firstDraftField())
    }

    @Test fun savedDraftUsesKnownEmptyFieldsEvenWithoutIssuePaths() {
        val old = record().copy(issues = emptyList(), editableFields = listOf("record_type", "account_id"),
            fields = StructuredObject(mapOf("account_id" to StructuredNull, "record_type" to StructuredNull)))
        assertEquals(listOf("record_type", "account_id"), old.savedDraftMissingFields())
        assertEquals("record_type", old.firstDraftField())
        assertNull(old.copy(state = "posted").firstDraftField())
        assertNull(old.copy(fields = StructuredObject(emptyMap())).firstDraftField())
        val split = old.copy(editableFields = listOf("components"), fields = StructuredObject(mapOf(
            "cash_granularity" to StructuredText("aggregate"), "components" to StructuredArray(listOf(
                StructuredObject(mapOf("account_id" to StructuredText("7"), "amount" to StructuredNull, "currency" to StructuredText("CNY")))
            ))
        )))
        assertEquals(listOf("components"), split.savedDraftMissingFields())
        assertEquals("components", split.firstDraftField())
        val empty = split.copy(fields = StructuredObject(split.fields.fields + ("components" to StructuredArray(emptyList()))))
        assertEquals(listOf("account_id", "components"), empty.savedDraftMissingFields())
        val unknown = split.copy(fields = StructuredObject(split.fields.fields - "components"))
        assertTrue(unknown.savedDraftMissingFields().isEmpty())
        assertNull(unknown.firstDraftField())
    }

    @Test fun deferredPostingAloneIsNotAMissingField() {
        val deferred = record().issues.single().copy(code = "posting_incomplete", nextAction = "edit")
        val saved = record().copy(issues = listOf(deferred), fields = StructuredObject(mapOf(
            "amount" to StructuredText("-20"), "currency" to StructuredText("CNY"),
            "record_type" to StructuredText("consumption"), "record_subtype" to StructuredText("not_applicable"),
            "occurred_at" to StructuredText("2026-01-01T00:00:00Z"), "account_id" to StructuredText("7"),
            "cash_granularity" to StructuredText("atomic"),
        )))
        assertTrue(saved.savedDraftMissingFields().isEmpty())
        assertTrue(cashDraftEditingIssues(saved).isEmpty())
        val problem = deferred.copy(code = "account_unavailable", fieldPath = "account_id")
        assertEquals(listOf(problem), cashDraftEditingIssues(saved.copy(issues = listOf(deferred, problem))))
    }

    @Test fun filledFieldsOverrideObsoleteMissingReasonsButNotOtherProblems() {
        val account = record().issues.single().copy(code = "posting_incomplete", fieldPath = "account_id", nextAction = "edit")
        val saved = record().copy(editableFields = listOf("account_id", "currency", "components"),
            fields = StructuredObject(mapOf("account_id" to StructuredText("1"))),
            issues = listOf(account, account.copy(code = "account_missing")))
        assertTrue(cashDraftEditingIssues(saved).isEmpty())
        assertNull(saved.firstDraftField())
        val missing = account.copy(code = "allocation_missing", fieldPath = "components")
        val split = saved.copy(issues = listOf(missing, account), fields = StructuredObject(mapOf(
            "cash_granularity" to StructuredText("aggregate"), "account_id" to StructuredNull,
            "components" to StructuredArray(listOf(part("1", "40"), part("2", "60"))))))
        assertTrue(cashDraftEditingIssues(split).isEmpty())
        assertNull(split.firstDraftField())
        val mismatch = missing.copy(code = "allocation_amount_mismatch")
        val old = split.copy(issues = listOf(missing, mismatch))
        assertEquals(listOf(mismatch), cashDraftEditingIssues(old))
        assertEquals("components", old.firstDraftField())
    }

    @Test fun aMissingComponentCurrencyOpensAllocationsUnlessTheTotalAlsoNeedsItsCurrency() {
        val current = record().copy(editableFields = listOf("currency", "components"), issues = emptyList(),
            fields = StructuredObject(mapOf("cash_granularity" to StructuredText("aggregate"),
                "currency" to StructuredText("CNY"), "components" to StructuredArray(listOf(
                    part("1", "40"), part("2", "60", StructuredNull))))))
        assertEquals(listOf("currency"), current.savedDraftMissingFields())
        assertEquals("components", current.firstDraftField())
        val both = current.copy(fields = StructuredObject(current.fields.fields + ("currency" to StructuredNull)))
        assertEquals("currency", both.firstDraftField())
    }

    private fun part(id: String, amount: String, currency: StructuredValue = StructuredText("CNY")) =
        StructuredObject(mapOf("account_id" to StructuredText(id), "amount" to StructuredText(amount), "currency" to currency))

    @Test fun atomicDraftKeepsMissingPaymentDetailsWhenTheMainAccountIsAlreadySet() {
        val account = record().issues.single().copy(code = "account_missing", fieldPath = "account_id", nextAction = "edit")
        val values = mapOf("account_id" to "1", "amount" to "40", "currency" to "CNY", "cash_granularity" to "atomic")
        val unknown = record().copy(editableFields = values.keys.toList() + listOf("components", "note"),
            fields = StructuredObject(values.mapValues { StructuredText(it.value) }), issues = listOf(account))
        assertNull(unknown.firstDraftField())
        for (parts in listOf(StructuredArray(emptyList()), StructuredArray(listOf(part("", "40"))))) {
            val current = unknown.copy(fields = StructuredObject(unknown.fields.fields + ("components" to parts)))
            assertEquals(listOf("components.account_id"), current.savedDraftMissingFields())
            assertEquals("components", current.firstDraftField())
            val note = cashDraftEdit(current, values, mapOf("note" to "核对"), null, emptyList(), "UTC", true)
            assertEquals(listOf("components.account_id"), note.missingFields)
            val fixed = cashDraftEdit(current, values, emptyMap(), cashDraftSingleAllocation(values, emptyList()),
                listOf(Account(1, "余额", "cash", currencies = listOf("CNY"))), "UTC", true)
            assertTrue(fixed.missingFields.isEmpty())
            assertTrue(fixed.hasChanges)
            assertNotNull(fixed.patch)
            val updated = cashDraftEdit(current, values + ("account_id" to "2"), mapOf("account_id" to "2"),
                null, listOf(Account(2, "零钱", "cash", currencies = listOf("CNY"))), "UTC", true)
            assertTrue(updated.missingFields.isEmpty())
        }
        val missingDetails = unknown.copy(fields = StructuredObject(unknown.fields.fields +
            ("components" to StructuredArray(listOf(part("1", "", StructuredNull))))))
        assertEquals(listOf("components.amount", "components.currency"), missingDetails.savedDraftMissingFields())
        val unknownSplit = values + ("cash_granularity" to "aggregate") - "account_id"
        val oldSplit = unknown.copy(issues = emptyList(), fields = StructuredObject(unknownSplit.mapValues { StructuredText(it.value) }))
        assertTrue(cashDraftEdit(oldSplit, unknownSplit, mapOf("note" to "说明"), null, emptyList(), "UTC", true).missingFields.isEmpty())
    }

    @Test fun accountAttributesHaveBusinessLabelsAndUnknownValuesAreHidden() {
        assertEquals("cash_account_full", cashAccountAttributeLabelKey("full"))
        assertEquals("cash_account_tail", cashAccountAttributeLabelKey("tail"))
        assertEquals("cash_account_masked", cashAccountAttributeLabelKey("masked"))
        assertEquals("cash_account_reconstructed", cashAccountAttributeLabelKey("reconstructed"))
        assertNull(cashAccountAttributeLabelKey("new_protocol_value"))
    }
    @Test fun sourceChoiceUsesCurrentIssueAndRowRevision() {
        val request = cashIssueRequest(record(), "31", "keep_existing")
        assertEquals("resolve_issue", request.intent)
        assertEquals(7L, request.expectedRevision)
        assertEquals(listOf(CashIssueResolution("31", 4, "keep_existing")), request.issueResolutions)
    }
    @Test fun rejectsUnadvertisedChoiceAndStaleIssue() {
        assertFailsWith<DomainFailure> { cashIssueRequest(record(), "31", "create_independent") }
        assertFailsWith<DomainFailure> { cashIssueRequest(record(), "old", "keep_existing") }
        assertFailsWith<DomainFailure> { cashIssueRequest(record(), "31", "keep_existing", "12") }
    }
    @Test fun mergeUsesAdvertisedTargetRevisionWithoutNumericConversion() {
        val candidate = CashIdentityCandidate("9007199254740993", 9, "posted", ImportDisplay(null, null, null, null, null, emptyList()))
        val issue = record().issues.single().copy(code = "source_identity_ambiguous", allowedResolutions = listOf("merge_into"), candidates = listOf(candidate))
        val current = record().copy(issues = listOf(issue))
        assertEquals(CashIssueResolution("31", 4, "merge_into", candidate.transactionId, 9),
            cashIssueRequest(current, "31", "merge_into", candidate.transactionId).issueResolutions!!.single())
        assertFailsWith<DomainFailure> { cashIssueRequest(current, "31", "merge_into", "12") }
        assertFailsWith<DomainFailure> { cashIssueRequest(current, "31", "merge_into") }
    }
    private fun record() = CashCurrentRecord("import", null, "11", "draft", 7, "pending", StructuredObject(emptyMap()), emptyList(),
        listOf(CashRecordIssue("31", 4, "source_update_pending", "", null, "posting", "resolve_issue", listOf("apply_source", "keep_existing"), StructuredObject(emptyMap()), null, emptyList())), emptyList(), null)
}
