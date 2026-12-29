package com.finance.tracker.presentation

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import com.finance.tracker.core.*
import com.finance.tracker.domain.*
import com.finance.tracker.resources.Res
import com.finance.tracker.resources.ic_arrow_forward
import org.jetbrains.compose.resources.painterResource

@Composable
internal fun CashStatementChanges(record: CashCurrentRecord, projection: CashProjection?, statement: CashRecordIssue, changes: List<ImportFieldDiff>,
    accounts: List<Account>, categories: List<CashCategory>, options: LedgerOptions) {
    val fields = record.fields.fields
    val amount = fields["amount"].cashText()
    val account = if (projection != null) cashProjectionAccountLabel(projection) else cashBusinessFieldValue("account_id", fields["account_id"], accounts, categories, options)
    val time = localDateTimeDisplayLabel(cashCurrentRecordOccurredAt(record, projection))
    CashRecordSummary(cashAmountWithCurrencyLabel(amount, fields["currency"].cashText()),
        amount?.startsWith("-") == true, null, "$account  ·  $time", emptyList())
    HorizontalDivider()
    Column(Modifier.fillMaxWidth().testTag("cash.statement.changes"), verticalArrangement = Arrangement.spacedBy(16.dp)) {
        if (changes.isEmpty()) Text(localizedText(
            if (statement.pendingSourcePayloadPresent == true) "cash_statement_source_only" else "cash_statement_unchanged"
        ))
        CashStatementFields(changes, accounts, categories, options)
    }
}

@Composable
internal fun CashStatementFields(changes: List<ImportFieldDiff>, accounts: List<Account>,
    categories: List<CashCategory>, options: LedgerOptions, incoming: Boolean = false) {
    for (diff in changes) {
        val label = diff.sourceField?.let { localizedText("cash_import_statement_column", it) }
            ?: cashFieldLabel(diff.field)?.let { localizedText(it) } ?: continue
        val after = if (incoming) diff.incoming else diff.effective
        val empty = diff.current == null || diff.current == StructuredNull || diff.current == StructuredText("")
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(localizedText(if (empty) "cash_statement_supplied" else "cash_statement_changed", label),
                style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp),
                itemVerticalAlignment = Alignment.CenterVertically) {
                Text(if (empty) localizedText("cash_statement_blank") else
                    cashBusinessFieldValue(diff.field, diff.current, accounts, categories, options),
                    style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Icon(painterResource(Res.drawable.ic_arrow_forward), contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant)
                Text(if (after == null || after == StructuredNull || after == StructuredText(""))
                    localizedText("cash_statement_blank") else
                    cashBusinessFieldValue(diff.field, after, accounts, categories, options),
                    style = MaterialTheme.typography.titleMedium)
            }
        }
    }
}

@Composable
internal fun CashStatementActions(state: CashRecordTaskState, changes: List<ImportFieldDiff>, writable: Boolean,
    compact: Boolean, onUpdate: () -> Unit, onKeep: () -> Unit) {
    val plan = state.plan ?: return
    val enabled = writable && !state.busy && !state.unresolved && !state.previewDirty &&
        plan.canCommit && plan.invalidatedChoices.isEmpty() && !cashHasUnresolvedEffects(state)
    val field = changes.singleOrNull()?.let { cashFieldLabel(it.field) }
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp, if (compact) Alignment.End else Alignment.Start)) {
        TextButton(onClick = onKeep, enabled = enabled, modifier = Modifier.testTag("cash.statement.keep")) {
            Text(localizedText("cash_statement_keep"))
        }
        Button(onClick = onUpdate, enabled = enabled && changes.all { cashFieldLabel(it.field) != null },
            modifier = Modifier.testTag("cash.statement.update")) {
            Text(if (field == null) localizedText("cash_statement_apply")
                else localizedText("cash_statement_apply_field", localizedText(field)))
        }
    }
}
