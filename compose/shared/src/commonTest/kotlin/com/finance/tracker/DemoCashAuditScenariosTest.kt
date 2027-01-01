package com.finance.tracker

import com.finance.tracker.app.createDemoFinanceTrackerGraph
import com.finance.tracker.domain.*
import kotlinx.coroutines.test.runTest
import kotlin.test.*

class DemoCashAuditScenariosTest {
    @Test fun defaultDemoHasTwentyVisibleRowsAndConsistentIndexedPagination() = runTest {
        val repo = createDemoFinanceTrackerGraph().financeRepository
        val first = repo.fetchCashPage(CashFilters(), startIndex = 0, limit = 20)
        assertEquals(24, assertNotNull(first.totalCount))
        assertEquals(20, first.items.size)
        val rest = repo.fetchCashPage(CashFilters(), startIndex = 20, projectionVersion = first.projectionVersion)
        assertEquals(first.totalCount, (first.items + rest.items).map { it.projectionId }.distinct().size)
        assertEquals(first.totalCount, first.monthPositions.sumOf { it.endIndex - it.startIndex })
        assertTrue(first.items.any { it.attentionCount > 0 })
        assertTrue(first.monthlySummaries.first { it.month == "2026-10" }.currencies.size >= 3)
    }

    @Test fun unknownDraftAndExactFilteredSummaryNeverInventAmounts() = runTest {
        val repo = createDemoFinanceTrackerGraph().financeRepository
        val unknown = repo.fetchCashPage(CashFilters(state = "draft")).items.first { it.counterparty == "待补齐账单" }
        assertNull(unknown.amount); assertNull(unknown.currency); assertNull(unknown.occurredAt)
        assertFalse(unknown.statisticsEligible)
        assertFalse(repo.fetchCashPage(CashFilters(amountMin = "0")).items.any { it.transactionId == unknown.transactionId })
        val salary = repo.fetchCashPage(CashFilters(counterparty = "示例公司"))
        assertEquals("12000.00", salary.monthlySummaries.single().currencies.single().income)
        assertEquals("0", salary.monthlySummaries.single().currencies.single().expense)
    }

    @Test fun demoStatementPayloadUsesReadableColumnsWithoutInternalEnums() = runTest {
        val maintenance = createDemoFinanceTrackerGraph().cashMaintenanceRepository
        val payloads = listOf("audit-single", "audit-september", "audit-joint", "audit-usd-income").mapNotNull { id ->
            maintenance.record(id).fields.fields["source_payload"] as? StructuredObject
        }

        assertEquals(4, payloads.size)
        for (payload in payloads) {
            for ((key, value) in payload.fields) {
                assertFalse("_" in key, "字段名不应是 snake_case: $key")
                val text = (value as? StructuredText)?.value.orEmpty()
                assertNotEquals("not_applicable", text)
                assertFalse(text in setOf("consumption", "income", "refund", "transfer_reversal"), "枚举值不应直接展示: $text")
            }
        }
    }

    @Test fun suggestionsHaveCompleteMembersAndCommitOnlyAfterReview() = runTest {
        val graph = createDemoFinanceTrackerGraph(); val repo = graph.cashMaintenanceRepository
        for ((id, candidates, joint) in listOf(Triple("audit-single", 1, false), Triple("audit-multiple", 2, false), Triple("audit-joint", 1, true))) {
            val before = repo.record(id)
            assertEquals("pending", before.confirmationStatus)
            assertTrue(before.relations.any { it.active && it.state == "draft" })
            val plan = repo.preview(CashMaintenanceRequest("maintain_relations", id, before.rowRevision))
            val group = repo.item(plan.planId, plan.items.single().itemId).relationChoices.single()
            assertEquals(candidates, group.candidates.size)
            assertEquals(joint, group.candidates.any { it.relations.size > 1 })
            (group.members + group.candidates.flatMap { it.members }).forEach { assertNotNull(repo.record(it.transactionId!!)) }
            assertEquals(before, repo.record(id))
            val accepted = repo.preview(CashMaintenanceRequest("maintain_relations", id, before.rowRevision,
                relationChoices = listOf(CashRelationDecision(group.suggestionId, "accept", group.candidates.first().candidateId))))
            assertEquals(before, repo.record(id))
            if (joint) assertEquals("0.00", accepted.items.single().display.amount)
            val command = ImportFrozenCommand(accepted.planId, accepted.revision, "accept-$id")
            assertEquals(repo.commit(command), repo.commit(command))
            assertEquals("confirmed", repo.record(id).confirmationStatus)
            assertTrue(repo.sources("projection-$id").members.size > 1)
            if (joint) assertEquals("0.00", graph.financeRepository.fetchCashPage(CashFilters(hideZeroAmount = false)).items.first { it.transactionId == id }.amount)
        }
    }

    @Test fun manualPaymentFromCardUsesPlatformTime() = runTest {
        verifyPaymentMirror("audit-single-card", manual = true)
    }

    @Test fun manualPaymentFromPlatformResolvesOnlyMatchingSuggestion() = runTest {
        verifyPaymentMirror("audit-single", manual = true)
    }

    @Test fun acceptedSuggestionAndManualPaymentHaveTheSameResult() = runTest {
        verifyPaymentMirror("audit-single", manual = false)
        verifyPaymentMirror("audit-single-card", manual = false)
    }

    @Test fun replaceSuggestionThroughSearchFromEitherMember() = runTest {
        verifyPaymentMirror("audit-single", manual = true, replace = true)
        verifyPaymentMirror("audit-single-card", manual = true, replace = true)
    }

    @Test fun paymentCannotBeAddedTwiceInOneConfirmation() = runTest {
        val repo = createDemoFinanceTrackerGraph().cashMaintenanceRepository
        val source = repo.record("audit-single")
        val card = repo.record("audit-single-card")
        val addition = CashRelationAddition(card.transactionId, card.rowRevision, "part-audit-single", "part-audit-single-card", "payment_mirror")
        val request = CashMaintenanceRequest("maintain_relations", source.transactionId, source.rowRevision)
        val initial = repo.preview(request)
        val group = repo.item(initial.planId, initial.items.single().itemId).relationChoices.single()
        val accept = CashRelationDecision(group.suggestionId, "accept", group.candidates.single().candidateId)
        for (invalid in listOf(
            request.copy(relationAdditions = listOf(addition, addition)),
            request.copy(relationChoices = listOf(accept), relationAdditions = listOf(addition)),
        )) {
            assertEquals("choice_invalid", assertFailsWith<DomainFailure> { repo.preview(invalid) }.code)
        }
        assertEquals(source, repo.record(source.transactionId))
        assertEquals(card, repo.record(card.transactionId))
    }

    @Test fun staleConfirmationCannotReviveAnIgnoredSuggestion() = runTest {
        val repo = createDemoFinanceTrackerGraph().cashMaintenanceRepository
        val card = repo.record("audit-single-card")
        val platform = repo.record("audit-single")
        val input = CashMaintenanceRequest("maintain_relations", platform.transactionId, platform.rowRevision)
        val initial = repo.preview(input)
        val group = repo.item(initial.planId, initial.items.single().itemId).relationChoices.single()
        val ignored = repo.preview(input.copy(relationChoices = listOf(CashRelationDecision(group.suggestionId, "ignore"))))
        val accept = CashRelationDecision(group.suggestionId, "accept", group.candidates.single().candidateId)
        val stale = repo.preview(input.copy(transactionId = card.transactionId, expectedRevision = card.rowRevision, relationChoices = listOf(accept)))
        repo.commit(ImportFrozenCommand(ignored.planId, ignored.revision, "ignore-platform"))
        val failure = assertFailsWith<DomainFailure> { repo.commit(ImportFrozenCommand(stale.planId, stale.revision, "accept-stale")) }
        assertEquals("record_changed", failure.code)
        for (member in listOf(card, platform)) assertFalse(repo.record(member.transactionId).relations.any { it.active })
    }

    private suspend fun verifyPaymentMirror(anchor: String, manual: Boolean, replace: Boolean = false) {
        val graph = createDemoFinanceTrackerGraph()
        val repo = graph.cashMaintenanceRepository
        val times = mapOf("audit-single" to "2026-10-29T04:30:00Z", "audit-single-card" to "2026-10-29T04:31:00Z")
        val target = times.keys.single { it != anchor }
        val before = times.keys.associateWith { repo.record(it) }
        val untouched = listOf("audit-multiple", "audit-joint").associateWith { repo.record(it).relations }
        val filters = CashFilters(importTransactionIds = times.keys)
        val originalPage = graph.financeRepository.fetchCashPage(filters)
        assertEquals(2, originalPage.items.size)
        val request = CashMaintenanceRequest("maintain_relations", anchor, before.getValue(anchor).rowRevision)
        val initial = repo.preview(request)
        val suggestion = repo.item(initial.planId, initial.items.single().itemId).relationChoices.single()
        val candidate = suggestion.candidates.single()
        val chosen = if (manual) {
            val addition = CashRelationAddition(target, before.getValue(target).rowRevision, "part-$anchor", "part-$target", "payment_mirror")
            val choices = if (replace) listOf(CashRelationDecision(suggestion.suggestionId, "ignore")) else emptyList()
            request.copy(relationAdditions = listOf(addition), relationChoices = choices)
        } else {
            request.copy(relationChoices = listOf(CashRelationDecision(suggestion.suggestionId, "accept", candidate.candidateId)))
        }
        val plan = repo.preview(chosen)
        val preview = plan.items.single()
        assertEquals(times.getValue("audit-single"), preview.display.occurredAt)
        assertEquals("-28.00", preview.display.amount)
        assertEquals("CNY", preview.display.currency)
        assertEquals("confirmed", preview.confirmationStatus)
        assertEquals(0L, plan.itemCounts["pending"])
        assertTrue(repo.item(plan.planId, preview.itemId).relationChoices.none { it.action == "defer" })
        // 退出预览再回来，两笔流水和原建议都应保留。
        assertEquals(originalPage, graph.financeRepository.fetchCashPage(filters))
        for ((id, row) in before) assertEquals(row, repo.record(id))
        val reopened = repo.preview(chosen)
        val command = ImportFrozenCommand(reopened.planId, reopened.revision, "mirror-$anchor-$manual")
        val receipt = repo.commit(command)
        assertEquals(receipt, repo.commit(command))
        assertEquals(receipt, repo.resolve(command).receipt)
        val page = graph.financeRepository.fetchCashPage(filters)
        assertEquals(0L, page.pendingItemCount)
        assertEquals("28.00", page.monthlySummaries.single().currencies.single().expense)
        val saved = page.items.single()
        assertEquals(preview.display.occurredAt, saved.occurredAt)
        assertEquals(preview.display.amount, saved.amount)
        assertEquals(preview.display.currency, saved.currency)
        assertEquals("confirmed", saved.confirmationStatus)
        assertEquals(0L, saved.attentionCount)
        val evidence = repo.sources(saved.projectionId)
        assertEquals(times, evidence.members.associate { it.transactionId to it.occurredAt })
        assertEquals(saved.occurredAt, evidence.projection.occurredAt)
        for (member in evidence.members) {
            val row = repo.record(member.transactionId)
            assertEquals(before.getValue(member.transactionId).fields.fields["source_payload"], member.sourcePayload)
            assertEquals("confirmed", row.confirmationStatus)
            assertEquals("confirmed", row.relations.single { it.active }.state)
            val next = repo.preview(CashMaintenanceRequest("maintain_relations", member.transactionId, row.rowRevision))
            assertTrue(repo.item(next.planId, next.items.single().itemId).relationChoices.none { it.suggestionId == suggestion.suggestionId })
        }
        for ((id, relations) in untouched) assertEquals(relations, repo.record(id).relations)
    }

    @Test fun associationSearchIncludesOnlyEligibleRowsAndExactDayAmount() = runTest {
        val repo = createDemoFinanceTrackerGraph().cashMaintenanceRepository
        val page = repo.associationTargets("audit-single", CashAssociationSearch(query = "山海咖啡", kind = "payment_mirror"))
        assertTrue(page.items.any { it.unavailableReason == null && it.componentChoices.isNotEmpty() })
        assertTrue(page.items.all { it.unavailableReason == null && it.componentChoices.isNotEmpty() })
        val exact = repo.associationTargets("audit-single", CashAssociationSearch(query = "山海咖啡", amount = "-28.0000", dateFrom = "2026-10-29", dateTo = "2026-10-29", kind = "payment_mirror"))
        assertTrue(exact.items.isNotEmpty())
        assertTrue(exact.items.all { (it.fields.fields["amount"] as StructuredText).value == "-28.00" })
    }

    @Test fun builtInImportHasMultipleSourceGroupsAndReadOnlyDraftAndCurrencyScenarios() = runTest {
        val graph = createDemoFinanceTrackerGraph(); val repo = graph.cashImportRepository
        val context = repo.upload(listOf(ImportUpload("audit-file", graph.demoStatement!!)), repo.createSession()).context!!
        assertTrue(context.sourceAccounts.size >= 3)
        assertEquals(context.files.sumOf { it.recognizedRowCount ?: 0 }, context.sourceAccounts.sumOf { it.rowCount })
        val plan = repo.preview(context.sessionId, context.revision!!, null, context.lastChoices!!)
        assertTrue(plan.items.any { it.anticipatedState == "draft" && !it.statisticsEligible })
        assertTrue(plan.items.mapNotNull { it.display.currency }.distinct().size >= 3)
        assertTrue(plan.monthlySummaries["all"].orEmpty().any { month -> month.currencies.size >= 3 })
        assertTrue(plan.monthlySummaries["pending"].orEmpty().all { month -> month.currencies.all { it.income == "0" && it.expense == "0" } })
        assertEquals(context.files.sumOf { it.recognizedRowCount ?: 0 }.toLong(), plan.itemCounts["all"])
        assertTrue(repo.item(plan.planId, plan.items.first().itemId).members.first().fields.fields["source_payload"] is StructuredObject)
    }
}
