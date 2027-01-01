package com.finance.tracker.presentation

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.layout.layout
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex
import com.finance.tracker.core.design.GeneratedTokens.Core.Space
import com.finance.tracker.core.SemanticIds
import com.finance.tracker.domain.CashMonthPosition
import com.finance.tracker.domain.CashMonthlySummary
import com.finance.tracker.core.WindowSizeClass

internal data class CashWaterfallHeaderLayout(val heightLimit: Dp, val summaryBounds: Modifier)

@Composable
private fun CashWaterfallSectionHeader(
    month: String,
    summary: CashMonthlySummary?,
    showTotals: Boolean,
    sizeClass: WindowSizeClass,
    showSelection: Boolean,
    auxiliaryColumn: CashLedgerAuxiliaryColumn,
    modifier: Modifier,
    header: CashWaterfallHeaderLayout,
) {
    Column(modifier.fillMaxWidth().heightIn(max = header.heightLimit)) {
        if (showTotals) {
            CashProjectionMonthHeader(
                CashProjectionMonthGroup(month, emptyList(), summary),
                compact = sizeClass == WindowSizeClass.COMPACT,
                modifier = header.summaryBounds.weight(1f, fill = false).padding(
                    horizontal = Space.Token4,
                    vertical = if (header.heightLimit < 156.dp) Space.Token1 else Space.Token2,
                ),
            )
        } else {
            Text(localMonthLabel(month), header.summaryBounds.padding(horizontal = Space.Token4, vertical = Space.Token2),
                style = MaterialTheme.typography.titleMedium)
        }
        if (sizeClass != WindowSizeClass.COMPACT) {
            CashLedgerTableHeader(Modifier.padding(horizontal = Space.Token4), showSelection, auxiliaryColumn, sizeClass,
                short = header.heightLimit < 156.dp)
        }
    }
}

@Composable
internal fun CashWaterfallItem(
    month: String,
    first: Boolean,
    last: Boolean,
    gapBefore: Boolean,
    summary: CashMonthlySummary?,
    showTotals: Boolean,
    sizeClass: WindowSizeClass,
    showSelection: Boolean,
    auxiliaryColumn: CashLedgerAuxiliaryColumn,
    headerLayout: CashWaterfallHeaderLayout,
    row: @Composable () -> Unit,
) {
    CashLedgerGroupSurface(first, last, gapBefore) {
        Column(Modifier.fillMaxWidth()) {
            if (first) CashWaterfallSectionHeader(month, summary, showTotals, sizeClass, showSelection,
                auxiliaryColumn, Modifier.testTag("ledger.month-header-$month"), headerLayout)
            row()
        }
    }
}

internal fun cashStickyHeaderOffset(headerHeight: Int, nextGroupOffset: Int?): Int =
    if (nextGroupOffset == null) 0 else minOf(0, nextGroupOffset - headerHeight)

@Composable
internal fun CashWaterfallViewport(
    listState: LazyListState,
    totalCount: Int,
    monthAt: (Int) -> String?,
    monthPositions: List<CashMonthPosition>,
    isOrdinalLoaded: (Int) -> Boolean,
    summaryForMonth: (String) -> CashMonthlySummary?,
    showTotals: Boolean,
    sizeClass: WindowSizeClass,
    showSelection: Boolean,
    auxiliaryColumn: CashLedgerAuxiliaryColumn,
    modifier: Modifier = Modifier,
    minimumTableWidth: Dp = 488.dp,
    content: @Composable BoxScope.(CashWaterfallHeaderLayout) -> Unit,
) {
    BoxWithConstraints(modifier.clipToBounds()) {
        // 行内和固定汇总共用实测上限。横屏和多币种时仍给流水留下操作空间。
        val headerHeightLimit = if (showTotals) maxOf(maxHeight - 56.dp, maxHeight * 0.45f) else Dp.Infinity
        val tableWidth = minimumTableWidth * LocalDensity.current.fontScale.coerceAtLeast(1f)
        val scroll = rememberScrollState()
        val scrollTable = sizeClass != WindowSizeClass.COMPACT && maxWidth < tableWidth && totalCount > 0
        val table = if (scrollTable) Modifier.horizontalScroll(scroll).width(tableWidth) else Modifier.fillMaxWidth()
        // 侧栏展开后，允许局部横向查看表格，汇总仍按可见宽度排版。
        val summaryBounds = if (scrollTable) Modifier.width(maxWidth).offset { IntOffset(scroll.value, 0) } else Modifier
        val headerLayout = CashWaterfallHeaderLayout(headerHeightLimit, summaryBounds)
        Box(table) {
            content(headerLayout)
            val visible = listState.layoutInfo.visibleItemsInfo
            val first = visible.firstOrNull { it.index in 0 until totalCount }
            val gap = with(LocalDensity.current) { Space.Token3.roundToPx() }
            // 与行内分组采用同一边界。首项的顶部间距还可见时，直接显示行内标题。
            val stickyMonth = if (first == null || !listState.canScrollBackward) null else {
                monthAt(first.index)?.takeUnless { month ->
                    first.index > 0 && first.offset + gap >= 0 && monthAt(first.index - 1) != month
                }
            }
            if (stickyMonth != null) {
                val nextGroupIndex = visible.firstOrNull { item ->
                    item.index in 0 until totalCount && monthAt(item.index)?.let { it != stickyMonth } == true
                }?.index
                val stickyTag = if (sizeClass == WindowSizeClass.COMPACT) null else Modifier.testTag(SemanticIds.ledgerStickyTableHeader)
                Surface(
                    Modifier.align(Alignment.TopStart).fillMaxWidth().layout { measurable, constraints ->
                        val header = measurable.measure(constraints)
                        layout(header.width, header.height) {
                            // 滚动时列表可只重排位置。此处读取当前帧坐标，避免沿用重组时的旧偏移。
                            val nextOffset = nextGroupIndex?.let { index ->
                                listState.layoutInfo.visibleItemsInfo.firstOrNull { it.index == index }?.offset
                            }
                            header.placeRelative(0, cashStickyHeaderOffset(header.height, nextOffset))
                        }
                    }.testTag(SemanticIds.ledgerStickySummary),
                    shape = MaterialTheme.shapes.medium,
                    color = MaterialTheme.colorScheme.surfaceContainerLow,
                    tonalElevation = 0.dp,
                ) {
                    CashWaterfallSectionHeader(stickyMonth, summaryForMonth(stickyMonth), showTotals,
                        sizeClass, showSelection, auxiliaryColumn, stickyTag ?: Modifier, headerLayout)
                }
            }
        }
        if (totalCount > 0) {
            CashLedgerScrollbar(listState, totalCount, monthPositions, isOrdinalLoaded,
                compact = sizeClass == WindowSizeClass.COMPACT,
                modifier = Modifier.align(Alignment.CenterEnd).zIndex(1f))
        }
    }
}
