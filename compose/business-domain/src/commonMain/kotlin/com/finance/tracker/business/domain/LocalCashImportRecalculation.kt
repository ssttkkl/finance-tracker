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
): LocalCashImportRecalculation = recalculateStages(source) { facts, input, previous, ids ->
    val (plan, changes) = calculate(facts, input, previous, ids)
    RecalculationStage(plan, changes) { freezeLocalCashImportPreviewPlan(plan) }
}

internal fun LocalCashImportReview.recalculateWithFrozenPlans(
    source: LedgerSnapshotDto,
    calculate: (LedgerSnapshotDto, JsonObject, Map<String, Any?>, Map<String, String>) -> CalculatedImportPlan,
): LocalCashImportRecalculation = recalculateStages(source) { facts, input, previous, ids ->
    val (plan, frozen, changes) = calculate(facts, input, previous, ids)
    RecalculationStage(plan, changes) { frozen }
}

private class RecalculationStage(
    val plan: Map<String, Any?>, val changes: CashWriteSetDto, val frozen: () -> JsonObject,
)

private fun LocalCashImportReview.recalculateStages(
    source: LedgerSnapshotDto,
    calculate: (LedgerSnapshotDto, JsonObject, Map<String, Any?>, Map<String, String>) -> RecalculationStage,
): LocalCashImportRecalculation {
    val original = conclusion() ?: throw CashImportPlanError("plan_changed")
    val undecided = JsonObject(inputJson() + mapOf("relation_choices" to JsonArray(emptyList()), "entry_choices" to JsonArray(emptyList())))
    val previous = previousPlan()
    var stage = calculate(source, undecided, previous, recordIds())
    val relations = rebindRelations(source, stage.changes, stage.frozen)
    val relationInput = relations.inputJson()
    val relationPrevious = relations.previousPlan()
    if (relationInput != undecided || relationPrevious != previous) {
        stage = calculate(source, relationInput, relationPrevious, recordIds())
    }
    val entries = rebindEntries(source, stage.plan, stage.changes, relations, stage.frozen)
    val input = if (entries === relations) relationInput else entries.inputJson()
    if (entries !== relations) stage = calculate(source, input, entries.previousPlan(), recordIds())
    val current = localCashImportConclusion(source, stage.frozen(), stage.changes)
    return LocalCashImportRecalculation(input, stage.plan, stage.changes, current == original)
}
