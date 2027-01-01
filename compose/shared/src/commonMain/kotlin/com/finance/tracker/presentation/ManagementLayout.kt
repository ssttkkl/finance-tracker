package com.finance.tracker.presentation

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.finance.tracker.core.WindowSizeClass

/** Hallmark: task-grouped settings, existing FinanceTheme; one scroll owner and one directory. */
@Composable
internal fun ManagementLayout(
    sizeClass: WindowSizeClass,
    isAdmin: Boolean,
    initialSection: ManagementSection,
    ready: Boolean,
    directoryOpen: Boolean,
    onCloseDirectory: (restoreFocus: Boolean) -> Unit,
    snackbar: SnackbarHostState,
    status: @Composable () -> Unit = {},
    content: @Composable (ManagementSection) -> Unit,
) {
    val entries = remember(isAdmin) { managementSections(isAdmin).map { it.directoryEntry() } }
    SettingsDirectoryLayout(
        entries = entries,
        initialKey = initialSection.key,
        ready = ready,
        directoryOpen = directoryOpen,
        onCloseDirectory = onCloseDirectory,
        snackbar = snackbar,
        sizeClass = sizeClass,
        tagPrefix = "management",
        useBottomSheet = true,
        screenTag = "workspace-management.screen",
        snackbarTag = "workspace-management.snackbar",
        status = status,
    ) { section ->
        content(section)
    }
}

internal fun ManagementSection.directoryEntry(): SettingsEntry<ManagementSection> = SettingsEntry(
    key = key,
    titleKey = titleKey,
    groupKey = group.key,
    groupTitleKey = group.titleKey,
    value = this,
)

internal val managementLabelWidth = 160.dp
internal val managementColumnGap = 24.dp

@Composable
internal fun ManagementSettingRow(
    label: String,
    sizeClass: WindowSizeClass,
    content: @Composable ColumnScope.() -> Unit,
) {
    if (sizeClass == WindowSizeClass.WIDE) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(managementColumnGap)) {
            Text(label, Modifier.width(managementLabelWidth).alignByBaseline(), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Box(Modifier.weight(1f).alignByBaseline()) {
                Column(Modifier.widthIn(max = 720.dp).fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp), content = content)
            }
        }
    } else {
        Column(Modifier.widthIn(max = 720.dp).fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(label, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            content()
        }
    }
}

/** A task region in the shared management surface, without a second container. */
@Composable
internal fun ManagementSectionContent(
    modifier: Modifier = Modifier,
    content: @Composable ColumnScope.() -> Unit,
) {
    Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(16.dp), content = content)
}
