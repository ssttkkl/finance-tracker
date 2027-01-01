package com.finance.tracker.presentation

import androidx.compose.foundation.background
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInParent
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.unit.dp
import com.finance.tracker.core.WindowSizeClass
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

/**
 * 一项目录条目：所属的一级分类、自身标题，以及供渲染派发的业务值。
 * 同一 [groupKey] 的条目必须连续，目录与分组标题都按这个顺序渲染。
 */
internal data class SettingsEntry<T>(
    val key: String,
    val titleKey: String,
    val groupKey: String,
    val groupTitleKey: String,
    val value: T,
)

/** 当前高亮项：滚动位置上方最近的一项；还没有位置信息时取第一项。 */
internal fun currentSettingsEntry(
    entries: List<SettingsEntry<*>>,
    offsets: Map<String, Int>,
    scrollPosition: Int,
): String? = offsets.entries
    .filter { entry -> entries.any { it.key == entry.key } }
    .filter { it.value <= scrollPosition }
    .maxByOrNull { it.value }?.key
    ?: entries.firstOrNull()?.key

/**
 * 分组设置的单一滚动区与右侧目录（紧凑屏改为目录抽屉）。
 * `tagPrefix` 决定测试标记前缀，各页面保留自己的可访问层级。
 */
@Composable
internal fun <T> SettingsDirectoryLayout(
    entries: List<SettingsEntry<T>>,
    initialKey: String,
    ready: Boolean,
    directoryOpen: Boolean,
    onCloseDirectory: (restoreFocus: Boolean) -> Unit,
    snackbar: SnackbarHostState,
    sizeClass: WindowSizeClass,
    tagPrefix: String,
    screenTag: String,
    snackbarTag: String,
    /** 末段较矮时是否补足视口高度，使其能顶到工具栏下方；内容本就够长时不受影响。 */
    tailAlignment: Boolean = true,
    useBottomSheet: Boolean = false,
    status: @Composable () -> Unit = {},
    content: @Composable (T) -> Unit,
) {
    val scroll = rememberScrollState()
    var initialAnchoring by remember(initialKey) { mutableStateOf(entries.firstOrNull()?.key != initialKey) }
    val offsets = remember { mutableStateMapOf<String, Int>() }
    val heights = remember { mutableStateMapOf<String, Int>() }
    val focusTargets = remember(entries) { entries.associate { it.key to FocusRequester() } }
    val scope = rememberCoroutineScope()
    val density = LocalDensity.current
    val windowInfo = LocalWindowInfo.current
    val insetPx = if (useBottomSheet) with(density) { -(24.dp.roundToPx()) } else with(density) { 24.dp.roundToPx() }
    val measured by remember(entries, insetPx) {
        derivedStateOf { currentSettingsEntry(entries, offsets, scroll.value + insetPx + 1) }
    }
    // 点击目录后该项保持选中，直到用户自己滚动；否则末段无法顶到顶部就选不中。
    var pinnedKey by remember(entries) { mutableStateOf<String?>(null) }
    LaunchedEffect(scroll) {
        snapshotFlow { scroll.isScrollInProgress }.collect { if (it && tailAlignment) pinnedKey = null }
    }
    val current = pinnedKey ?: measured
    val navigate: (SettingsEntry<T>) -> Unit = { entry ->
        initialAnchoring = false
        pinnedKey = entry.key
        onCloseDirectory(false)
        scope.launch {
            val offset = offsets[entry.key] ?: return@launch
            scroll.scrollTo((offset - insetPx).coerceAtLeast(0))
            snapshotFlow { windowInfo.isWindowFocused }.first { it }
            withFrameNanos { }
            focusTargets.getValue(entry.key).requestFocus()
        }
    }
    LaunchedEffect(initialKey, ready, initialAnchoring, offsets[initialKey], scroll.maxValue) {
        if (ready && initialAnchoring) {
            withFrameNanos { }
            val offset = offsets[initialKey] ?: return@LaunchedEffect
            scroll.scrollTo((offset - insetPx).coerceAtLeast(0))
        }
    }
    LaunchedEffect(sizeClass) {
        if (sizeClass != WindowSizeClass.COMPACT && directoryOpen) onCloseDirectory(false)
    }

    Column(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.surface).testTag(screenTag)) {
        Column(Modifier.fillMaxWidth().padding(horizontal = 24.dp)) { status() }
        BoxWithConstraints(Modifier.weight(1f).fillMaxWidth()) {
            val viewportHeight = maxHeight
            val sectionGap = if (sizeClass == WindowSizeClass.COMPACT) 16.dp else 24.dp
            Row(Modifier.fillMaxSize(), horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                Column(
                    Modifier.weight(1f).fillMaxHeight()
                        .onPreviewKeyEvent { initialAnchoring = false; false }
                        .pointerInput(initialKey) {
                            awaitPointerEventScope {
                                while (true) {
                                    val event = awaitPointerEvent(PointerEventPass.Initial)
                                    if (event.type == PointerEventType.Press || event.type == PointerEventType.Scroll) {
                                        initialAnchoring = false
                                        if (event.type == PointerEventType.Scroll) pinnedKey = null
                                    }
                                }
                            }
                        }
                        .verticalScroll(scroll)
                        .padding(24.dp).testTag("$tagPrefix.content"),
                    verticalArrangement = Arrangement.spacedBy(sectionGap),
                ) {
                    entries.forEachIndexed { index, entry ->
                        key(entry.key) {
                            Box(
                                Modifier.fillMaxWidth()
                                    .onGloballyPositioned { coordinates ->
                                        offsets[entry.key] = coordinates.positionInParent().y.roundToInt()
                                        heights[entry.key] = coordinates.size.height
                                    }
                                    .focusRequester(focusTargets.getValue(entry.key)).focusable()
                                    .testTag("$tagPrefix.section.${entry.key}"),
                            ) {
                                Column(Modifier.fillMaxWidth()) {
                                    if (index == 0 || entries[index - 1].groupKey != entry.groupKey) {
                                        Text(
                                            localizedText(entry.groupTitleKey),
                                            Modifier.padding(bottom = 24.dp).semantics { heading() }
                                                .testTag("$tagPrefix.group.${entry.groupKey}"),
                                            style = MaterialTheme.typography.titleLarge,
                                        )
                                    }
                                    content(entry.value)
                                    val next = entries.getOrNull(index + 1)
                                    if (next != null && next.groupKey != entry.groupKey) {
                                        HorizontalDivider(Modifier.padding(top = sectionGap), color = MaterialTheme.colorScheme.outlineVariant)
                                    }
                                }
                            }
                        }
                    }
                    // Allows even the last short section to align beneath the fixed Toolbar.
                    if (tailAlignment) {
                        val lastKey = entries.lastOrNull()?.key
                        val lastHeight = with(density) { (lastKey?.let { heights[it] } ?: 0).toDp() }
                        Spacer(Modifier.height((viewportHeight - lastHeight - (if (useBottomSheet) 24.dp else 48.dp)).coerceAtLeast(0.dp)))
                    } else {
                        Spacer(Modifier.height(24.dp))
                    }
                }
                if (sizeClass != WindowSizeClass.COMPACT) {
                    SettingsDirectory(
                        entries, current, navigate, tagPrefix,
                        Modifier.width(if (sizeClass == WindowSizeClass.REGULAR) 184.dp else 208.dp)
                            .fillMaxHeight().verticalScroll(rememberScrollState())
                            .padding(top = 24.dp, end = 16.dp).testTag("$tagPrefix.directory"),
                    )
                }
            }
            if (!directoryOpen) SnackbarHost(
                snackbar,
                Modifier.align(Alignment.BottomCenter).imePadding().testTag(snackbarTag),
            )
        }
    }
    if (directoryOpen && sizeClass == WindowSizeClass.COMPACT) {
        if (useBottomSheet) {
            val title = localizedText("management_directory")
            AdaptiveTaskDialog(compact = true, title = title, onDismiss = { onCloseDirectory(true) }) {
                Column(Modifier.fillMaxWidth().testTag("$tagPrefix.directory.dialog")) {
                    Row(Modifier.fillMaxWidth().padding(horizontal = 20.dp), verticalAlignment = Alignment.CenterVertically) {
                        Text(title, Modifier.weight(1f).semantics { heading() }, style = MaterialTheme.typography.titleLarge)
                        TextButton(onClick = { onCloseDirectory(true) }, modifier = Modifier.testTag("$tagPrefix.directory.close")) {
                            Text(localizedText("copy_4d0b4688c7"))
                        }
                    }
                    SettingsDirectory(entries, current, navigate, tagPrefix,
                        Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = 16.dp))
                }
            }
        } else SecondaryPageContainer(
            title = localizedText("management_directory"),
            sizeClass = sizeClass,
            onClose = { onCloseDirectory(true) },
            modifier = Modifier.testTag("$tagPrefix.directory.dialog"),
            showFooter = false,
            footer = {},
        ) {
            SettingsDirectory(entries, current, navigate, tagPrefix, Modifier.fillMaxWidth())
        }
    }
}

@Composable
private fun <T> SettingsDirectory(
    entries: List<SettingsEntry<T>>,
    current: String?,
    onSelected: (SettingsEntry<T>) -> Unit,
    tagPrefix: String,
    modifier: Modifier = Modifier,
) {
    Column(modifier, verticalArrangement = Arrangement.spacedBy(8.dp)) {
        entries.groupBy { it.groupKey }.forEach { (groupKey, children) ->
            val groupTitleKey = children.first().groupTitleKey
            Column(Modifier.fillMaxWidth()) {
                TextButton(
                    onClick = { onSelected(children.first()) },
                    modifier = Modifier.fillMaxWidth().semantics { heading() }
                        .testTag("$tagPrefix.directory.group.$groupKey"),
                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 12.dp),
                ) {
                    Box(Modifier.fillMaxWidth()) {
                        Text(
                            localizedText(groupTitleKey),
                            color = if (children.any { it.key == current }) {
                                MaterialTheme.colorScheme.primary
                            } else {
                                MaterialTheme.colorScheme.onSurface
                            },
                        )
                    }
                }
                children.forEach { entry ->
                    Row(Modifier.fillMaxWidth().padding(start = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                        Box(
                            Modifier.width(3.dp).height(24.dp).then(
                                if (entry.key == current) Modifier.background(MaterialTheme.colorScheme.primary) else Modifier,
                            ),
                        )
                        TextButton(
                            onClick = { onSelected(entry) },
                            modifier = Modifier.weight(1f).semantics { selected = entry.key == current }
                                .testTag("$tagPrefix.directory.item.${entry.key}"),
                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 12.dp),
                        ) {
                            Box(Modifier.fillMaxWidth()) {
                                Text(
                                    localizedText(entry.titleKey),
                                    color = if (entry.key == current) {
                                        MaterialTheme.colorScheme.primary
                                    } else {
                                        MaterialTheme.colorScheme.onSurfaceVariant
                                    },
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}
