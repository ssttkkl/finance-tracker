package com.finance.tracker.presentation

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import com.finance.tracker.core.design.GeneratedTokens.Core.Space
import com.finance.tracker.core.PlatformEscapeHandler
import com.finance.tracker.core.SemanticIds
import com.finance.tracker.core.isWebPlatform
import com.finance.tracker.resources.Res
import com.finance.tracker.resources.ic_add
import com.finance.tracker.resources.ic_close
import com.finance.tracker.resources.ic_delete
import com.finance.tracker.resources.ic_file_download
import com.finance.tracker.resources.ic_label
import com.finance.tracker.resources.ic_more_vert
import com.finance.tracker.resources.ic_refresh
import org.jetbrains.compose.resources.painterResource

@Composable
internal fun CashLedgerActions(
    compact: Boolean,
    canWrite: Boolean,
    canRefresh: Boolean,
    onRefresh: () -> Unit,
    onImport: () -> Unit,
    onCreate: () -> Unit,
) {
    val refreshLabel = localizedText("ledger_refresh")
    val importLabel = localizedText("copy_aee4e0d769")
    val importIcon: @Composable () -> Unit = {
        Icon(painterResource(Res.drawable.ic_file_download), null, Modifier.size(18.dp).testTag("ledger.import.icon"))
    }
    BoxWithConstraints {
        val actionWidth = maxWidth / LocalDensity.current.fontScale
        val useMenu = compact || actionWidth < 584.dp
        Row(Modifier.padding(end = if (useMenu) 0.dp else Space.Token4), verticalAlignment = Alignment.CenterVertically) {
            if (!useMenu || !canWrite) {
                TextButton(onClick = onRefresh, enabled = canRefresh, modifier = Modifier.testTag(SemanticIds.ledgerRefresh)) {
                    Icon(painterResource(Res.drawable.ic_refresh), null, Modifier.size(18.dp))
                    Spacer(Modifier.width(Space.Token2))
                    Text(refreshLabel)
                }
            }
            if (canWrite && !useMenu) {
                TextButton(onClick = onImport, modifier = Modifier.testTag(SemanticIds.ledgerImport)) {
                    importIcon()
                    Spacer(Modifier.width(Space.Token2))
                    Text(importLabel)
                }
                Spacer(Modifier.width(Space.Token2))
            }
            if (canWrite) {
                Button(
                    onClick = onCreate,
                    modifier = Modifier.testTag(SemanticIds.ledgerAdd),
                    contentPadding = PaddingValues(horizontal = Space.Token4, vertical = Space.Token2),
                ) {
                    Icon(painterResource(Res.drawable.ic_add), null, Modifier.size(18.dp))
                    Spacer(Modifier.width(6.dp))
                    Text(localizedText(if (actionWidth < 440.dp) "ledger_add_short" else "copy_1f62e3f53f"), maxLines = 1)
                }
                if (useMenu) {
                    var expanded by remember { mutableStateOf(false) }
                    val anchor = if (isWebPlatform) remember { WebMenuAnchor() } else null
                    val dismiss = {
                        expanded = false
                        anchor?.focus?.requestFocus()
                        Unit
                    }
                    val entries: @Composable ((Int) -> Modifier) -> Unit = { itemModifier ->
                        DropdownMenuItem(
                            text = { Text(importLabel) },
                            leadingIcon = importIcon,
                            onClick = {
                                dismiss()
                                onImport()
                            },
                            modifier = itemModifier(0).testTag(SemanticIds.ledgerImport),
                        )
                        DropdownMenuItem(
                            text = { Text(refreshLabel) },
                            leadingIcon = { Icon(painterResource(Res.drawable.ic_refresh), null) },
                            enabled = canRefresh,
                            onClick = {
                                dismiss()
                                onRefresh()
                            },
                            modifier = itemModifier(1).testTag(SemanticIds.ledgerRefresh),
                        )
                    }
                    Box {
                        IconButton(
                            onClick = { expanded = true },
                            modifier = (anchor?.modifier ?: Modifier).testTag(SemanticIds.ledgerMoreActions),
                        ) {
                            Icon(painterResource(Res.drawable.ic_more_vert), localizedText("ledger_actions"))
                        }
                        if (anchor != null) {
                            PlatformEscapeHandler(enabled = expanded, onEscape = dismiss)
                            if (expanded) WebFormMenu(anchor, count = 2, selected = 0, onDismiss = dismiss,
                                minWidth = 176.dp, content = entries)
                        } else {
                            DropdownMenu(expanded = expanded, onDismissRequest = dismiss) { entries { Modifier } }
                        }
                    }
                }
            }
        }
    }
}

@Composable
internal fun CashSelectionActions(
    showActions: Boolean,
    canSubmit: Boolean,
    onSetCategory: () -> Unit,
    onDelete: () -> Unit,
    onCancel: () -> Unit,
) {
    BoxWithConstraints {
        val showIcons = maxWidth / LocalDensity.current.fontScale >= 350.dp
        Row(verticalAlignment = Alignment.CenterVertically) {
            if (showActions) {
                TextButton(
                    onClick = onSetCategory,
                    enabled = canSubmit,
                    modifier = Modifier.testTag(SemanticIds.ledgerBatchCategory),
                    contentPadding = PaddingValues(horizontal = Space.Token2),
                ) {
                    if (showIcons) {
                        Icon(painterResource(Res.drawable.ic_label), null, Modifier.size(18.dp))
                        Spacer(Modifier.width(Space.Token1))
                    }
                    Text(localizedText("ledger_action_set_category"))
                }
                TextButton(
                    onClick = onDelete,
                    enabled = canSubmit,
                    modifier = Modifier.testTag(SemanticIds.ledgerBatchDelete),
                    colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error),
                    contentPadding = PaddingValues(horizontal = Space.Token2),
                ) {
                    if (showIcons) {
                        Icon(painterResource(Res.drawable.ic_delete), null, Modifier.size(18.dp))
                        Spacer(Modifier.width(Space.Token1))
                    }
                    Text(localizedText("ledger_action_delete"))
                }
            }
            IconButton(onClick = onCancel, modifier = Modifier.testTag(SemanticIds.ledgerCancelSelection)) {
                Icon(painterResource(Res.drawable.ic_close), localizedText("ledger_action_cancel_selection"))
            }
        }
    }
}
