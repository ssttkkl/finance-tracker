package com.finance.tracker.presentation

import androidx.compose.foundation.background
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex
import androidx.paging.LoadState
import androidx.paging.compose.LazyPagingItems
import androidx.paging.compose.itemKey
import com.finance.tracker.core.*
import com.finance.tracker.domain.*

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun CashImportReviewList(
    state: ImportTaskUiState,
    rows: LazyPagingItems<ImportProjectedItem>,
    categories: List<CashCategory>,
    options: LedgerOptions,
    sizeClass: WindowSizeClass,
    listState: LazyListState,
    onFilter: (String) -> Unit,
    onOpen: (ImportProjectedItem) -> Unit,
    onProcessing: (() -> Unit)? = null,
    modifier: Modifier = Modifier,
) {
    val pendingCount = state.plan?.itemCounts?.get("pending") ?: 0L
    val allCount = state.plan?.itemCounts?.get("all")
        ?: (state.plan?.itemCounts?.get("confirmed") ?: 0L) + pendingCount
    val excludedGroup = state.filter == "duplicate" || state.filter == "skip"
    val column = if (excludedGroup) CashLedgerAuxiliaryColumn.SOURCE else CashLedgerAuxiliaryColumn.TYPE
    val reviewProgressLabel = localizedText("copy_fcabadb2a7")
    LaunchedEffect(state.plan?.planId, state.filter) { listState.scrollToItem(0) }

    Column(modifier, verticalArrangement = Arrangement.spacedBy(12.dp)) {
        val counts = state.plan?.itemCounts.orEmpty()
        val groups = listOf("draft" to "cash_import_draft_tag", "relation" to "cash_detail_suggestion",
            "deferred" to "import_group_deferred", "duplicate" to "import_group_duplicate", "skip" to "import_group_skip")
            .filter { (counts[it.first] ?: 0L) > 0 }
        BoxWithConstraints(Modifier.fillMaxWidth()) {
            Column(Modifier.heightIn(max = maxHeight * 0.5f).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(4.dp)) {
                val compact = sizeClass == WindowSizeClass.COMPACT
                if ((counts["draft"] ?: 0L) > 0) {
                    CashReviewHint(localizedText("cash_import_hint_draft"), "cash.import.hint-draft", compact)
                }
                if ((counts["relation"] ?: 0L) > 0) {
                    CashReviewHint(localizedText("cash_import_hint_relation"), "cash.import.hint-relation", compact)
                }
                FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        FilterChip(state.filter == "all", { onFilter("all") },
                            label = { Text(localizedText("cash_import_all_count", allCount.toString())) },
                            enabled = state.canEdit, modifier = Modifier.testTag("cash.import.filter-all"))
                        if (groups.isNotEmpty()) VerticalDivider(Modifier.padding(horizontal = 4.dp).height(22.dp))
                    }
                    groups.forEach { (key, label) ->
                        FilterChip(state.filter == key, { onFilter(key) },
                            label = { Text(localizedText(label) + " " + counts.getValue(key)) },
                            enabled = state.canEdit, modifier = Modifier.testTag("cash.import.filter-$key"))
                    }
                }
            }
        }
        val summariesByMonth = state.plan?.monthlySummaries?.get(state.filter).orEmpty().associateBy(CashMonthlySummary::month)
        CashWaterfallViewport(
            listState = listState,
            totalCount = rows.itemCount,
            monthAt = { ordinal -> rows.peek(ordinal)?.let { localMonthKey(it.display.occurredAt) } },
            monthPositions = emptyList(),
            isOrdinalLoaded = { ordinal -> rows.peek(ordinal) != null },
            summaryForMonth = { summariesByMonth[it] },
            showTotals = !excludedGroup,
            sizeClass = sizeClass,
            showSelection = false,
            auxiliaryColumn = column,
            modifier = Modifier.weight(1f).fillMaxWidth(),
        ) { headerLayout ->
            LazyColumn(
                Modifier.fillMaxSize().testTag("cash.import.items"),
                state = listState,
                verticalArrangement = Arrangement.spacedBy(0.dp),
            ) {
                items(
                    count = rows.itemCount,
                    key = rows.itemKey { it.itemId },
                ) { index ->
                    val item = rows[index]
                    if (item == null) {
                        CashProjectionPlaceholderRow(sizeClass, showSelection = false)
                    } else {
                        val month = localMonthKey(item.display.occurredAt)
                        val previousMonth = if (index == 0) null else rows.peek(index - 1)?.let { localMonthKey(it.display.occurredAt) }
                        val nextMonth = if (index == rows.itemCount - 1) null else rows.peek(index + 1)?.let { localMonthKey(it.display.occurredAt) }
                        val monthStart = month != previousMonth
                        val monthEnd = nextMonth?.let { it != month } ?: (index == rows.itemCount - 1)
                        val excluded = item.excluded
                        val statusTags = if (excluded != null) listOf(excluded.statusTag()) else cashAttentionTags(item.anticipatedState, item.confirmationStatus,
                            item.attentionReasons.map(ImportIssue::code), importPreview = true)
                        val attentionSummary = excluded?.reason?.message ?: if (item.isUpdate) {
                            localizedText(if (item.attentionReasons.any { it.code == "source_update_pending" }) "cash_import_defer" else "cash_import_apply_update")
                        } else if (item.anticipatedState == "draft") {
                            cashDraftIncompleteMessage(item.attentionReasons, preview = true)
                        } else item.attentionReasons.map { it.message }
                            .filter(String::isNotBlank).distinct().joinToString("；")
                            .takeIf(String::isNotBlank)
                            ?.let { localizedText("cash_import_attention_summary", it) }

                        CashWaterfallItem(
                            month = month,
                            first = monthStart,
                            last = monthEnd,
                            gapBefore = monthStart && index > 0,
                            summary = summariesByMonth[month],
                            showTotals = !excludedGroup,
                            sizeClass = sizeClass,
                            showSelection = false,
                            auxiliaryColumn = column,
                            headerLayout = headerLayout,
                        ) {
                            Column(Modifier.fillMaxWidth()) {
                                CashLedgerRow(
                                    item = item.projectedLedgerRow("import-${item.itemId}", categories, options).copy(
                                        statusTags = statusTags, attentionSummary = attentionSummary, auxiliaryColumn = column,
                                    ),
                                    checked = false,
                                    canWrite = false,
                                    sizeClass = sizeClass,
                                    selectionMode = false,
                                    lastInMonth = monthEnd,
                                    onChecked = {},
                                    onOpen = { onOpen(item) },
                                    showSelection = false,
                                    fieldLabels = false,
                                )
                            }
                        }
                    }
                }
                if (rows.loadState.append is LoadState.Loading) {
                    item(key = "cash-import-items-append-loading") {
                        Row(
                            Modifier.fillMaxWidth().padding(vertical = 16.dp),
                            horizontalArrangement = Arrangement.Center,
                            verticalAlignment = Alignment.CenterVertically,
                        ) { CircularProgressIndicator(Modifier.semantics { contentDescription = reviewProgressLabel }) }
                    }
                }
                val appendError = rows.loadState.append as? LoadState.Error
                if (appendError != null) {
                    item(key = "cash-import-items-append-error") {
                        StateMessage(cashImportTaskErrorText((appendError.error as? DomainFailure)?.code ?: "request_failed"), isError = true) {
                            if (!state.needsContextRefresh) TextButton(onClick = rows::retry) { Text(localizedText("copy_e2d53a6d3a")) }
                        }
                    }
                }
            }

            val refreshError = rows.loadState.refresh as? LoadState.Error
            when {
                refreshError != null -> StateMessage(
                    cashImportTaskErrorText((refreshError.error as? DomainFailure)?.code ?: "request_failed"),
                    isError = true,
                    modifier = Modifier.align(Alignment.Center).padding(24.dp),
                ) {
                    if (!state.needsContextRefresh) TextButton(onClick = rows::retry) { Text(localizedText("copy_e2d53a6d3a")) }
                }
                rows.itemCount == 0 && rows.loadState.refresh is LoadState.Loading ->
                    CircularProgressIndicator(Modifier.align(Alignment.Center).semantics { contentDescription = reviewProgressLabel })
                rows.itemCount == 0 -> {
                    val noItems = state.filter == "all"
                    StateMessage(
                        localizedText(if (noItems) "cash_import_empty_no_items" else "cash_import_empty_filter"),
                        modifier = Modifier.align(Alignment.Center).padding(24.dp),
                    ) {
                        if (!noItems) TextButton(onClick = { onFilter("all") }) { Text(localizedText("ledger_clear_filters")) }
                    }
                }
            }

        }
        if (onProcessing != null && "skip" !in state.plan?.itemCounts.orEmpty()) {
            TextButton(
                onClick = onProcessing,
                enabled = state.canEdit,
                modifier = Modifier.testTag("cash.import.processing"),
            ) { Text(localizedText("cash_import_processing_details")) }
        }
    }
}


@Composable
internal fun ImportProjectedItem.projectedLedgerRow(
    id: String, categories: List<CashCategory>, options: LedgerOptions,
): CashLedgerRowContent {
    val amount = reviewAmount
    return CashLedgerRowContent(
        id = id,
        occurredAt = display.occurredAt,
        counterparty = display.counterparty ?: localizedText("display_not_provided"),
        note = display.note.orEmpty(),
        accountLabel = reviewAccounts(),
        categoryLabel = cashCategoryDisplayPath(categories.firstOrNull { it.id == display.categoryId }),
        economicLabel = excluded?.location() ?: cashRecordTypeAndSubtypeLabel(display.recordType, display.recordSubtype, options),
        sourceLabel = null,
        confirmationStatus = confirmationStatus,
        amountLabel = if (amount == null) localizedText("cash_import_amount_unknown")
            else cashAmountWithCurrencyLabel(amount, display.currency),
        negative = amount?.startsWith("-") == true,
        amountUnknown = amount == null,
    )
}
