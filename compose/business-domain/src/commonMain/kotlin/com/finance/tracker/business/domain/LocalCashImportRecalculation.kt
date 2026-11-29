package com.finance.tracker.business.domain

import com.finance.tracker.business.contracts.CashWriteSetDto
import com.finance.tracker.business.contracts.LedgerSnapshotDto
import kotlinx.serialization.json.*

/** A recalculated review, not a submission permit. Receipt verification and original-operation recovery remain separate. */
class LocalCashImportRecalculation internal constructor(val input: JsonObject, val plan: Map<String, Any?>,
    val changes: CashWriteSetDto, val conclusionUnchanged: Boolean)

/** Run the original calculation on one snapshot, restoring relations before entry edits and comparing the full result. */
fun LocalCashImportReview.recalculate(source: LedgerSnapshotDto,
    calculate: (LedgerSnapshotDto, JsonObject, Map<String, Any?>, Map<String, String>) -> Pair<Map<String, Any?>, CashWriteSetDto>,
): LocalCashImportRecalculation = recalculateStages(source, returnsPreview = true) { facts, input, previous, ids, _ ->
    calculate(facts, input, previous, ids)
}

internal fun LocalCashImportReview.recalculateStages(source: LedgerSnapshotDto, returnsPreview: Boolean,
    calculate: (LedgerSnapshotDto, JsonObject, Map<String, Any?>, Map<String, String>, Boolean) -> Pair<Map<String, Any?>, CashWriteSetDto>,
): LocalCashImportRecalculation {
    val original = conclusion() ?: throw CashImportPlanError("plan_changed")
    val input = inputJson()
    val retainEntryTargetDetails = returnsPreview || input.getValue("entry_choices").jsonArray.isNotEmpty()
    val undecided = JsonObject(input + mapOf("relation_choices" to JsonArray(emptyList()), "entry_choices" to JsonArray(emptyList())))
    val previous = previousPlan()
    val fresh = calculate(source, undecided, previous, recordIds(), retainEntryTargetDetails)
    val relations = rebindRelations(source, fresh.first, fresh.second)
    val relationInput = relations.inputJson()
    val relationPrevious = relations.previousPlan()
    val decided = if (relationInput == undecided && relationPrevious == previous) fresh
        else calculate(source, relationInput, relationPrevious, recordIds(), retainEntryTargetDetails)
    val entries = rebindEntries(source, decided.first, decided.second, relations)
    val finalInput = if (entries === relations) relationInput else entries.inputJson()
    val final = if (entries === relations) decided
        else calculate(source, finalInput, entries.previousPlan(), recordIds(), retainEntryTargetDetails)
    val current = localCashImportConclusion(source, freezeLocalCashImportPreviewPlan(final.first), final.second)
    return LocalCashImportRecalculation(finalInput, final.first, final.second, current == original)
}
