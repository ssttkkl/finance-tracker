package com.finance.tracker.presentation

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import com.finance.tracker.core.WindowSizeClass
import com.finance.tracker.core.formatLocalDateTime
import com.finance.tracker.core.localMinuteForInstant
import kotlin.time.Clock
import kotlin.time.Instant

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun CashCreationDateTimeField(
    value: String,
    onValueChange: (String) -> Unit,
    sizeClass: WindowSizeClass,
    enabled: Boolean,
    semanticId: String,
    zone: String? = null,
    errorMessage: String? = null,
) {
    val label = localizedText("copy_51f85a78ca")
    val date = value.substringBefore('T')
    val time = value.substringAfter('T', "")
    val displayValue = localDateDisplayParts(date)?.let {
        localizedText("display_date_time_full", it.year, it.month, it.day, time)
    } ?: value
    var pickerOpen by remember { mutableStateOf(false) }
    val trigger = remember { FocusRequester() }
    var restoreFocus by remember { mutableStateOf(false) }
    val openPicker = { pickerOpen = true }
    LaunchedEffect(pickerOpen, restoreFocus, enabled) {
        if (!pickerOpen && restoreFocus && enabled) {
            withFrameNanos { }
            trigger.requestFocus()
            restoreFocus = false
        }
    }
    OutlinedTextField(
        value = displayValue,
        onValueChange = {},
        label = { Text(label) },
        modifier = Modifier.fillMaxWidth().testTag(semanticId).accessibleTextFieldLabel(label)
            .clickable(enabled = enabled, onClick = openPicker),
        readOnly = true,
        enabled = enabled,
        singleLine = true,
        isError = errorMessage != null,
        supportingText = errorMessage?.let { { Text(it) } },
        trailingIcon = {
            TextButton(onClick = openPicker, enabled = enabled, modifier = Modifier.focusRequester(trigger).testTag("$semanticId-open")) {
                Text(localizedText("copy_70b208202c"))
            }
        },
    )
    if (pickerOpen && enabled) {
        val close = { restoreFocus = true; pickerOpen = false }
        val windowWidth = with(LocalDensity.current) { LocalWindowInfo.current.containerSize.width.toDp() }
        val calendarFits = windowWidth >= 360.dp
        var localSelection by remember { mutableStateOf(value.replace('T', ' ')) }
        var pickerRevision by remember { mutableIntStateOf(0) }
        val selectedDate = localSelection.substringBefore(' ')
        val selectedTime = localSelection.substringAfter(' ', "")
        val dateState = key(pickerRevision) {
            rememberDatePickerState(
                initialSelectedDateMillis = isoDateToUtcMillis(selectedDate),
                initialDisplayMode = if (calendarFits) DisplayMode.Picker else DisplayMode.Input,
            )
        }
        val timeState = key(pickerRevision) {
            rememberTimePickerState(
                initialHour = selectedTime.substringBefore(':').toIntOrNull()?.takeIf { it in 0..23 } ?: 12,
                initialMinute = selectedTime.substringAfter(':', "").substringBefore(':').toIntOrNull()?.takeIf { it in 0..59 } ?: 0,
                is24Hour = true,
            )
        }
        CashLedgerTaskOverlay {
            CashRecordModalPanel(
                sizeClass, label, compactFullScreen = true, semanticStateKey = "$semanticId-picker",
                onDismiss = close, onBack = close, contentHorizontalPadding = 0.dp,
                footer = {
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        TextButton(
                            onClick = {
                                val now = Instant.fromEpochSeconds(Clock.System.now().epochSeconds)
                                localSelection = if (zone == null) formatLocalDateTime(now.toString())
                                    else localMinuteForInstant(now.toString(), zone)?.replace('T', ' ') ?: localSelection
                                pickerRevision++
                            },
                            modifier = Modifier.testTag("$semanticId-now"),
                        ) { Text(localizedText("cash_creation_time_now")) }
                        Spacer(Modifier.weight(1f))
                        TextButton(onClick = close, modifier = Modifier.testTag("$semanticId-cancel")) {
                            Text(localizedText("copy_4d0b4688c7"))
                        }
                        Button(
                            onClick = {
                                val selectedDate = dateState.selectedDateMillis ?: return@Button
                                val hour = timeState.hour.toString().padStart(2, '0')
                                val minute = timeState.minute.toString().padStart(2, '0')
                                onValueChange("${isoDateFromUtcMillis(selectedDate)}T$hour:$minute")
                                close()
                            },
                            enabled = dateState.selectedDateMillis != null && timeState.isInputValid,
                            modifier = Modifier.testTag("$semanticId-confirm"),
                        ) { Text(localizedText("copy_f526c89937")) }
                    }
                },
            ) {
                Column(
                    Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(bottom = 16.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    key(pickerRevision) {
                        DatePicker(dateState, modifier = Modifier.testTag("$semanticId-date"), showModeToggle = calendarFits)
                        var editTime by remember { mutableStateOf(false) }
                        if (editTime) {
                            TimeInput(timeState, modifier = Modifier.testTag("$semanticId-time"))
                        } else {
                            OutlinedButton(onClick = { editTime = true }, modifier = Modifier.testTag("$semanticId-edit-time")) {
                                val hour = timeState.hour.toString().padStart(2, '0')
                                val minute = timeState.minute.toString().padStart(2, '0')
                                Text(localizedText("copy_89b4aa6364") + "  $hour:$minute")
                            }
                        }
                    }
                }
            }
        }
    }
}
