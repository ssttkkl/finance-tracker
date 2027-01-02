package com.finance.tracker.presentation

import com.finance.tracker.core.*
import com.finance.tracker.domain.*
import com.finance.tracker.resources.Res
import com.finance.tracker.resources.ic_check
import com.finance.tracker.resources.ic_close
import com.finance.tracker.resources.ic_error
import com.finance.tracker.resources.ic_info
import com.finance.tracker.resources.ic_notice
import androidx.compose.ui.semantics.selected

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.clickable
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DatePicker
import androidx.compose.material3.DatePickerDialog
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExposedDropdownMenuBox
import androidx.compose.material3.ExposedDropdownMenuAnchorType
import androidx.compose.material3.ExposedDropdownMenuDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Surface
import androidx.compose.material3.TimePicker
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberDatePickerState
import androidx.compose.material3.rememberTimePickerState
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.testTag
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.finance.tracker.core.design.GeneratedTokens
import org.jetbrains.compose.resources.painterResource

internal fun Modifier.accessibleTextFieldLabel(label: String): Modifier =
    semantics { contentDescription = label }

@Composable
internal fun FeaturePage(
    title: String,
    semanticId: String,
    modifier: Modifier = Modifier,
    headerActions: (@Composable () -> Unit)? = null,
    headerActionsInline: Boolean = false,
    showTitle: Boolean = true,
    scrollable: Boolean = true,
    contentPadding: PaddingValues = PaddingValues(
        horizontal = GeneratedTokens.Core.Space.Token4,
        vertical = GeneratedTokens.Core.Space.Token3,
    ),
    content: @Composable ColumnScope.() -> Unit,
) {
    Column(
        modifier = modifier
            .fillMaxWidth()
            .widthIn(max = 1480.dp)
            .let { if (scrollable) it.verticalScroll(rememberScrollState()) else it }
            .padding(contentPadding)
            .testTag(semanticId),
        verticalArrangement = Arrangement.spacedBy(GeneratedTokens.Core.Space.Token4),
    ) {
        if (headerActions != null && headerActionsInline) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                if (showTitle) Text(title, modifier = Modifier.testTag(SemanticIds.destinationBodyTitle), style = MaterialTheme.typography.headlineMedium, color = MaterialTheme.colorScheme.onBackground)
                else Spacer(Modifier.weight(1f))
                headerActions()
            }
        } else {
            if (showTitle) Text(title, modifier = Modifier.testTag(SemanticIds.destinationBodyTitle), style = MaterialTheme.typography.headlineMedium, color = MaterialTheme.colorScheme.onBackground)
            headerActions?.invoke()
        }
        content()
    }
}

@Composable
internal fun SectionCard(
    modifier: Modifier = Modifier,
    content: @Composable ColumnScope.() -> Unit,
) {
    FinanceSurface(modifier = modifier, content = content)
}

@Composable
internal fun Modifier.onFocusLost(onFocusLost: () -> Unit): Modifier {
    var wasFocused by remember { mutableStateOf(false) }
    return onFocusChanged { state ->
        if (state.isFocused) {
            wasFocused = true
        } else if (wasFocused) {
            wasFocused = false
            onFocusLost()
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun DatePickerInput(
    value: String,
    onValueChange: (String) -> Unit,
    label: String,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    semanticId: String? = null,
    inlinePicker: Boolean = false,
    inlinePickerActive: Boolean = false,
    onInlinePickerActiveChange: ((Boolean) -> Unit)? = null,
    errorMessage: String? = null,
) {
    var open by remember { mutableStateOf(false) }
    val pickerState = rememberDatePickerState(initialSelectedDateMillis = isoDateToUtcMillis(value))
    val inlineOpen = inlinePicker && onInlinePickerActiveChange != null && inlinePickerActive
    val setOpen: (Boolean) -> Unit = { next ->
        if (inlinePicker && onInlinePickerActiveChange != null) onInlinePickerActiveChange(next) else open = next
    }

    OutlinedTextField(
        value = isoDateDisplayLabel(value),
        onValueChange = {},
        label = { Text(label) },
        readOnly = true,
        enabled = enabled,
        singleLine = true,
        isError = errorMessage != null,
        supportingText = errorMessage?.let { { Text(it) } },
        modifier = (if (semanticId == null) modifier else modifier.testTag(semanticId))
            .semantics(mergeDescendants = true) { contentDescription = label }
            .fillMaxWidth()
            .clickable(enabled) { pickerState.selectedDateMillis = isoDateToUtcMillis(value); setOpen(true) },
        trailingIcon = {
            Row(verticalAlignment = Alignment.CenterVertically) {
                if (value.isNotEmpty()) {
                    IconButton(
                        onClick = { onValueChange("") },
                        enabled = enabled,
                        modifier = if (semanticId == null) Modifier else Modifier.testTag("$semanticId-clear"),
                    ) {
                        Icon(
                            painter = painterResource(Res.drawable.ic_close),
                            contentDescription = localizedText("copy_7b15e5e8e7"),
                        )
                    }
                }
                TextButton(
                    onClick = { pickerState.selectedDateMillis = isoDateToUtcMillis(value); setOpen(true) },
                    enabled = enabled,
                    modifier = semanticId?.let { Modifier.testTag("$it-open") } ?: Modifier,
                ) {
                    Text(localizedText("copy_70b208202c"))
                }
            }
        },
        shape = MaterialTheme.shapes.small,
    )
    if (open || inlineOpen) {
        PlatformModalEscapeHandler(enabled = isWebPlatform, onEscape = { setOpen(false) })
        val confirmSelection = {
            pickerState.selectedDateMillis?.let { onValueChange(isoDateFromUtcMillis(it)) }
            setOpen(false)
        }
        if (inlineOpen) {
            Column(Modifier.fillMaxWidth().testTag(semanticId?.let { "$it-picker" } ?: "date-picker-inline")) {
                DatePicker(state = pickerState, title = {
                    Text(label, Modifier.padding(start = 24.dp, top = 16.dp), style = MaterialTheme.typography.labelLarge)
                })
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                    TextButton(
                        onClick = { setOpen(false) },
                        modifier = semanticId?.let { Modifier.testTag("$it-cancel") } ?: Modifier,
                    ) { Text(localizedText("copy_4d0b4688c7")) }
                    TextButton(
                        onClick = confirmSelection,
                        enabled = pickerState.selectedDateMillis != null,
                        modifier = semanticId?.let { Modifier.testTag("$it-confirm") } ?: Modifier,
                    ) { Text(localizedText("ledger_filter_done")) }
                }
            }
        } else {
            DatePickerDialog(
                onDismissRequest = { open = false },
                confirmButton = {
                    TextButton(
                        onClick = confirmSelection,
                        enabled = pickerState.selectedDateMillis != null,
                        modifier = semanticId?.let { Modifier.testTag("$it-confirm") } ?: Modifier,
                    ) {
                        Text(localizedText("ledger_filter_done"))
                    }
                },
                dismissButton = {
                    TextButton(
                        onClick = { open = false },
                        modifier = semanticId?.let { Modifier.testTag("$it-cancel") } ?: Modifier,
                    ) { Text(localizedText("copy_4d0b4688c7")) }
                },
            ) {
                DatePicker(state = pickerState, modifier = semanticId?.let { Modifier.testTag("$it-picker") } ?: Modifier)
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun TimePickerInput(
    value: String,
    onValueChange: (String) -> Unit,
    label: String,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    inlinePicker: Boolean = false,
    inlinePickerActive: Boolean = false,
    onInlinePickerActiveChange: ((Boolean) -> Unit)? = null,
    errorMessage: String? = null,
) {
    var open by remember { mutableStateOf(false) }
    val inlineOpen = inlinePicker && onInlinePickerActiveChange != null && inlinePickerActive
    val setOpen: (Boolean) -> Unit = { next ->
        if (inlinePicker && onInlinePickerActiveChange != null) onInlinePickerActiveChange(next) else open = next
    }
    val parsedHour = value.substringBefore(':').toIntOrNull()?.takeIf { it in 0..23 } ?: 12
    val parsedMinute = value.substringAfter(':', "").toIntOrNull()?.takeIf { it in 0..59 } ?: 0
    val pickerState = rememberTimePickerState(initialHour = parsedHour, initialMinute = parsedMinute, is24Hour = true)
    LaunchedEffect(open, inlineOpen, value) {
        if (open || inlineOpen) {
            pickerState.hour = parsedHour
            pickerState.minute = parsedMinute
        }
    }
    OutlinedTextField(
        value = value,
        onValueChange = {},
        label = { Text(label) },
        readOnly = true,
        enabled = enabled,
        singleLine = true,
        isError = errorMessage != null,
        supportingText = errorMessage?.let { { Text(it) } },
        modifier = modifier.semantics(mergeDescendants = true) { contentDescription = label }.fillMaxWidth().clickable(enabled) { setOpen(true) },
        trailingIcon = { TextButton(onClick = { setOpen(true) }, enabled = enabled) { Text(localizedText("copy_70b208202c")) } },
        shape = RoundedCornerShape(12.dp),
    )
    if (open || inlineOpen) {
        PlatformModalEscapeHandler(enabled = isWebPlatform, onEscape = { setOpen(false) })
        val confirmSelection = {
            onValueChange("${pickerState.hour.toString().padStart(2, '0')}:${pickerState.minute.toString().padStart(2, '0')}")
            setOpen(false)
        }
        if (inlineOpen) {
            Column(Modifier.fillMaxWidth().testTag("time-picker-inline")) {
                TimePicker(state = pickerState)
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                    TextButton(onClick = { setOpen(false) }) { Text(localizedText("copy_4d0b4688c7")) }
                    TextButton(onClick = confirmSelection) { Text(localizedText("copy_f526c89937")) }
                }
            }
        } else {
            FinanceAlertDialog(
                onDismissRequest = { open = false },
                title = { Text(label) },
                text = { TimePicker(state = pickerState) },
                confirmButton = {
                    TextButton(onClick = confirmSelection) { Text(localizedText("copy_f526c89937")) }
                },
                dismissButton = { TextButton(onClick = { open = false }) { Text(localizedText("copy_4d0b4688c7")) } },
            )
        }
    }
}

@Composable
internal fun DateTimePickerInput(
    value: String,
    onValueChange: (String) -> Unit,
    label: String,
    sizeClass: WindowSizeClass,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    onInvalidValue: () -> Unit = {},
    allowEmpty: Boolean = false,
    errorMessage: String? = null,
    semanticId: String? = null,
) {
    LaunchedEffect(value) {
        if (!(allowEmpty && value.isEmpty()) && !isValidLocalDateTime(value)) onInvalidValue()
    }
    val date = value.substringBefore('T')
    val time = value.substringAfter('T', "").take(5)
    var activeInlinePicker by remember { mutableStateOf<String?>(null) }
    val dateField: @Composable (Modifier) -> Unit = { fieldModifier ->
        DatePickerInput(
            value = date,
            onValueChange = { selectedDate -> onValueChange(localDateTimeWithDate(value, selectedDate, allowEmpty)) },
            label = localizedText("copy_b6fed9af83"),
            modifier = fieldModifier,
            enabled = enabled,
            semanticId = semanticId,
            inlinePicker = true,
            inlinePickerActive = activeInlinePicker == "date",
            onInlinePickerActiveChange = { activeInlinePicker = if (it) "date" else null },
            errorMessage = errorMessage,
        )
    }
    val timeField: @Composable (Modifier) -> Unit = { fieldModifier ->
        TimePickerInput(
            value = time,
            onValueChange = { selectedTime -> onValueChange(localDateTimeWithTime(value, selectedTime, allowEmpty)) },
            label = localizedText("copy_89b4aa6364"),
            modifier = fieldModifier,
            enabled = enabled,
            inlinePicker = true,
            inlinePickerActive = activeInlinePicker == "time",
            onInlinePickerActiveChange = { activeInlinePicker = if (it) "time" else null },
        )
    }
    Column(modifier, verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(label, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        if (sizeClass == WindowSizeClass.COMPACT || activeInlinePicker != null) {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                dateField(Modifier)
                timeField(Modifier)
            }
        } else {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                dateField(Modifier.weight(1f))
                timeField(Modifier.weight(1f))
            }
        }
        if (errorMessage == null && !(allowEmpty && value.isEmpty()) && !isValidLocalDateTime(value)) {
            Text(localizedText("copy_d96835c5f4"), color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
        }
    }
}

internal data class ChoiceSection(val key: String, val label: String? = null)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ChoicePicker(
    label: String,
    value: String,
    options: List<Pair<String, String>>,
    onSelected: (String) -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    semanticId: String? = null,
    accessibleLabel: String? = null,
    autoScrollMenuIntoView: Boolean = false,
    onMenuExpandedChange: ((Boolean) -> Unit)? = null,
    menuExpanded: Boolean? = null,
    onMenuEscape: (() -> Unit)? = null,
    sectionOf: ((String) -> ChoiceSection?)? = null,
    errorMessage: String? = null,
) {
    val webAnchor = if (LocalWebFormMenus.current) remember { WebMenuAnchor() } else null
    val menuEnabled = webAnchor == null || enabled
    var internalExpanded by remember(label, semanticId, menuEnabled) { mutableStateOf(false) }
    val expanded = menuEnabled && (menuExpanded ?: internalExpanded)
    val menuBringIntoViewRequester = remember { BringIntoViewRequester() }
    LaunchedEffect(expanded, autoScrollMenuIntoView) {
        if (expanded && autoScrollMenuIntoView) menuBringIntoViewRequester.bringIntoView()
    }
    val selectedLabel = options.firstOrNull { it.first == value }?.second ?: value.ifEmpty { localizedText("copy_778fc8f994") }
    val fieldLabel: (@Composable () -> Unit)? = if (label.isBlank()) null else { { Text(label) } }
    val updateExpanded: (Boolean) -> Unit = { nextExpanded ->
        if (!nextExpanded) webAnchor?.focus?.requestFocus()
        internalExpanded = nextExpanded
        onMenuExpandedChange?.invoke(nextExpanded)
    }
    val dismissMenuFromEscape: () -> Unit = {
        if (expanded) {
            onMenuEscape?.invoke()
            updateExpanded(false)
        }
    }
    PlatformEscapeHandler(enabled = expanded, onEscape = dismissMenuFromEscape)

    ExposedDropdownMenuBox(
        expanded = expanded,
        onExpandedChange = { updateExpanded(it) },
        modifier = modifier.fillMaxWidth()
            .onPreviewKeyEvent { event ->
                if (event.type == KeyEventType.KeyDown && event.key == Key.Escape && expanded) {
                    dismissMenuFromEscape()
                    true
                } else false
            }
            .then(if (autoScrollMenuIntoView) Modifier.bringIntoViewRequester(menuBringIntoViewRequester) else Modifier),
    ) {
        OutlinedTextField(
            value = selectedLabel,
            onValueChange = {},
            readOnly = true,
            enabled = enabled,
            singleLine = false,
            maxLines = 2,
            label = fieldLabel,
            isError = errorMessage != null,
            supportingText = errorMessage?.let { { Text(it) } },
            trailingIcon = { ExposedDropdownMenuDefaults.TrailingIcon(expanded = expanded) },
            modifier = (webAnchor?.modifier ?: Modifier)
                .menuAnchor(ExposedDropdownMenuAnchorType.PrimaryNotEditable, enabled = menuEnabled)
                .fillMaxWidth()
                .then(if (semanticId == null) Modifier else Modifier.testTag(semanticId))
                .then(when {
                    webAnchor != null -> Modifier.webFormLabel(accessibleLabel ?: label.ifBlank { selectedLabel }, errorMessage)
                    accessibleLabel != null -> Modifier.semantics { contentDescription = accessibleLabel }
                    label.isBlank() -> Modifier.semantics { contentDescription = selectedLabel }
                    else -> Modifier
                }),
        )
        val menuContent: @Composable ((Int) -> Modifier) -> Unit = { itemModifier ->
            var previousSection: String? = null
            options.forEachIndexed { index, (optionValue, optionLabel) ->
                val section = sectionOf?.invoke(optionValue)
                if (section != null && section.key != previousSection) {
                    if (previousSection != null) HorizontalDivider(Modifier.padding(vertical = 4.dp))
                    section.label?.let { title ->
                        Text(title, Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp)
                            .semantics { heading() }.testTag("choice-section-${section.key}"),
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    previousSection = section.key
                }
                DropdownMenuItem(
                    text = { Text(optionLabel) },
                    trailingIcon = if (optionValue == value) ({ Icon(painterResource(Res.drawable.ic_check), null) }) else null,
                    enabled = menuEnabled,
                    onClick = {
                        onSelected(optionValue)
                        updateExpanded(false)
                    },
                    modifier = itemModifier(index).semantics { selected = optionValue == value }.testTag("choice-option-$optionValue"),
                    contentPadding = ExposedDropdownMenuDefaults.ItemContentPadding,
                )
            }
        }
        if (webAnchor != null) {
            if (expanded) WebFormMenu(webAnchor, options.size, options.indexOfFirst { it.first == value },
                onDismiss = { updateExpanded(false) }, content = menuContent)
        } else {
            ExposedDropdownMenu(
                expanded = expanded,
                onDismissRequest = { updateExpanded(false) },
                modifier = Modifier.testTag("choice-overlay-menu")
                    .onPreviewKeyEvent { event ->
                        if (event.type == KeyEventType.KeyDown && event.key == Key.Escape && expanded) {
                            dismissMenuFromEscape()
                            true
                        } else false
                    },
            ) {
                menuContent { Modifier }
            }
        }
    }
}

internal enum class NoticeTone { INFO, WARNING, ERROR }

internal enum class StateMessageKind { EMPTY, ERROR, LOADING }

internal fun resolveStateMessageKind(
    isError: Boolean,
    kind: StateMessageKind? = null,
): StateMessageKind = kind ?: if (isError) StateMessageKind.ERROR else StateMessageKind.EMPTY

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun FinanceNoticeBanner(
    message: String,
    tone: NoticeTone,
    modifier: Modifier = Modifier,
    title: String? = null,
    secondaryMessage: String? = null,
    compact: Boolean = false,
    liveRegion: Boolean = false,
    action: (@Composable () -> Unit)? = null,
) {
    val roles = LocalFinanceColorRoles.current
    val scheme = MaterialTheme.colorScheme
    val (container, content, icon) = when (tone) {
        NoticeTone.INFO -> Triple(scheme.secondaryContainer, scheme.onSecondaryContainer, Res.drawable.ic_info)
        NoticeTone.WARNING -> Triple(roles.warningSurface, roles.ledgerStatusText, Res.drawable.ic_notice)
        NoticeTone.ERROR -> Triple(scheme.errorContainer, scheme.onErrorContainer, Res.drawable.ic_error)
    }
    Surface(
        modifier = modifier
            .fillMaxWidth()
            .then(if (liveRegion) Modifier.semantics { this.liveRegion = LiveRegionMode.Polite } else Modifier),
        color = container,
        contentColor = content,
        shape = if (compact) MaterialTheme.shapes.small else MaterialTheme.shapes.medium,
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(
                    horizontal = if (compact) 12.dp else 16.dp,
                    vertical = if (compact) 8.dp else 12.dp,
                ),
            horizontalArrangement = Arrangement.spacedBy(if (compact) 8.dp else 12.dp),
            verticalAlignment = Alignment.Top,
        ) {
            Icon(
                painter = painterResource(icon),
                contentDescription = null,
                modifier = Modifier
                    .padding(top = 2.dp)
                    .size(if (compact) 18.dp else 20.dp),
            )
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                title?.takeIf(String::isNotBlank)?.let {
                    Text(it, style = MaterialTheme.typography.titleSmall)
                }
                Text(message, style = MaterialTheme.typography.bodyMedium)
                secondaryMessage?.takeIf(String::isNotBlank)?.let {
                    Text(it, style = MaterialTheme.typography.bodySmall)
                }
                action?.let { slot ->
                    MaterialTheme(
                        colorScheme = scheme.copy(
                            primary = content,
                            onPrimary = container,
                        ),
                    ) {
                        FlowRow(
                            modifier = Modifier.fillMaxWidth().padding(top = 4.dp),
                            horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
                            verticalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            slot()
                        }
                    }
                }
            }
        }
    }
}

@Composable
internal fun StateMessage(
    text: String,
    isError: Boolean = false,
    modifier: Modifier = Modifier,
    kind: StateMessageKind? = null,
    action: (@Composable () -> Unit)? = null,
) {
    val resolvedKind = resolveStateMessageKind(isError, kind)
    if (resolvedKind == StateMessageKind.ERROR) {
        FinanceNoticeBanner(
            message = text,
            tone = NoticeTone.ERROR,
            modifier = modifier,
            liveRegion = true,
            action = action,
        )
        return
    }
    Surface(
        modifier = modifier.fillMaxWidth(),
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        contentColor = MaterialTheme.colorScheme.onSurfaceVariant,
        shape = MaterialTheme.shapes.medium,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
    ) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            if (resolvedKind == StateMessageKind.LOADING) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(20.dp),
                        strokeWidth = 2.dp,
                    )
                    Text(text, Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
                }
            } else {
                Text(text, style = MaterialTheme.typography.bodyMedium)
            }
            action?.invoke()
        }
    }
}

internal fun invalidAmountSupportingText(invalid: Boolean): (@Composable () -> Unit)? =
    if (invalid) ({ Text(localizedText("copy_d9ea7affdf")) }) else null

@Composable
internal fun InlineError(text: String?) {
    if (text != null) {
        FinanceNoticeBanner(
            message = text,
            tone = NoticeTone.ERROR,
            compact = true,
            liveRegion = true,
        )
    }
}

@Composable
internal fun TaskProgressIndicator(modifier: Modifier = Modifier) {
    val label = localizedText("copy_1cac8ac7f5")
    LinearProgressIndicator(modifier.fillMaxWidth().semantics { contentDescription = label })
}

/** 忙碌按钮保留业务名称，并在名称前显示带可访问名称的进度。 */
@Composable
internal fun BusyButtonLabel(busy: Boolean, label: String) {
    if (busy) {
        val progressLabel = localizedText("copy_1cac8ac7f5")
        CircularProgressIndicator(
            modifier = Modifier.size(ButtonDefaults.IconSize).semantics { contentDescription = progressLabel },
            strokeWidth = 2.dp,
        )
        Spacer(Modifier.width(ButtonDefaults.IconSpacing))
    }
    Text(label)
}

@Composable
internal fun ConfirmationDialog(
    title: String,
    message: String,
    confirmLabel: String,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
    error: String? = null,
    busy: Boolean = false,
    confirmEnabled: Boolean = true,
    destructive: Boolean = false,
    semanticId: String? = null,
    supportingContent: (@Composable () -> Unit)? = null,
) {
    PlatformModalEscapeHandler(enabled = isWebPlatform, onEscape = onDismiss)
    semanticId?.let { PlatformControlAccessibility("$it.confirm", ControlAccessibilityState.Button(confirmEnabled)) }
    FinanceAlertDialog(
        modifier = semanticId?.let { Modifier.testTag("$it.dialog") } ?: Modifier,
        webPopup = semanticId?.startsWith("cash-category.") == true,
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (busy) TaskProgressIndicator()
                Text(message)
                supportingContent?.invoke()
                InlineError(error)
            }
        },
        confirmButton = {
            TextButton(
                onClick = onConfirm,
                enabled = confirmEnabled,
                colors = if (destructive) ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error) else ButtonDefaults.textButtonColors(),
                modifier = semanticId?.let { Modifier.testTag("$it.confirm") } ?: Modifier,
            ) { Text(confirmLabel) }
        },
        dismissButton = {
            TextButton(
                onClick = onDismiss,
                modifier = semanticId?.let { Modifier.testTag("$it.cancel") } ?: Modifier,
            ) { Text(localizedText("copy_4d0b4688c7")) }
        },
    )
}

@Composable
internal fun FormActions(
    primaryLabel: String,
    busy: Boolean,
    onPrimary: () -> Unit,
    onCancel: () -> Unit,
    modifier: Modifier = Modifier,
    primaryEnabled: Boolean = true,
) {
    Row(modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        TextButton(onClick = onCancel) { Text(localizedText("copy_4d0b4688c7")) }
        Button(onClick = onPrimary, enabled = primaryEnabled && !busy) {
            Text(if (busy) localizedText("copy_1cac8ac7f5") else primaryLabel)
        }
    }
}

@Composable
internal fun userError(cause: Throwable): String = localizedText(userErrorResourceKey(cause))

internal fun userErrorResourceKey(cause: Throwable): String {
    val failure = cause as? DomainFailure ?: return "copy_382ef5a830"
    if (failure.category != FailureCategory.RECOVERABLE) return "copy_382ef5a830"
    return when (failure.code) {
        "authentication_required" -> "copy_8e38717a57"
        "workspace_forbidden" -> "copy_dd9a4bdee0"
        "network_unavailable" -> "copy_e0a1c9fd69"
        "conflict", "projection_version_conflict", "revision_conflict", "record_changed", "entry_changed", "plan_changed", "plan_expired", "issue_changed", "relation_context_changed", "choice_invalid" -> "copy_e6bcabc334"
        "invalid_record", "invalid_category", "invalid_workspace_name" -> "copy_245533bbc7"
        "relation_account_mismatch" -> "cash_relation_account_mismatch"
        "relation_currency_mismatch" -> "cash_relation_currency_mismatch"
        "relation_amount_invalid" -> "cash_relation_amount_invalid"
        "relation_role_incompatible" -> "cash_relation_role_incompatible"
        "relation_refund_exceeds_remaining" -> "cash_relation_refund_exceeds_remaining"
        "relation_refund_incomplete" -> "cash_relation_refund_incomplete"
        "relation_endpoint_occupied" -> "cash_relation_endpoint_occupied"
        "relation_aggregate_unsupported" -> "cash_relation_aggregate_unsupported"
        "relation_endpoint_incompatible" -> "cash_relation_endpoint_incompatible"
        "relation_mirror_incomplete", "relation_graph_invalid", "relation_endpoint_incomplete",
        "relation_group_incomplete", "relation_group_changed", "relation_data_invalid",
        "relation_mirror_component_duplicate" -> "cash_relation_state_invalid"
        "relation_impact_required" -> "copy_158b593262"
        "invalid_filter" -> "copy_a3181b5117"
        "invalid_cursor" -> "copy_c70b07dcbf"
        "investment.updated" -> "copy_73bb0a253d"
        "valuation.invalid_display_currency" -> "copy_466b674272"
        "category.duplicate_name" -> "copy_5449de9c15"
        "category.depth_limit" -> "copy_63d3cf7b13"
        "category.invalid_name" -> "copy_0c1ca213b2"
        "category.invalid_description" -> "copy_4db735902d"
        "category.has_children" -> "copy_f4bdccd114"
        "category.revision_conflict" -> "copy_0386a8ce78"
        "import_password_required" -> "copy_0b292384b1"
        "import_password_invalid" -> "copy_40830925d6"
        "token_store_unavailable" -> "copy_74726f9a95"
        else -> "copy_e6a62f3e45"
    }
}
