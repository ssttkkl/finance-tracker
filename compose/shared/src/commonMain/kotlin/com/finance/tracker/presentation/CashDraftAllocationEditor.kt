package com.finance.tracker.presentation

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.semantics.error
import androidx.compose.ui.semantics.semantics
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import com.finance.tracker.core.*
import com.finance.tracker.domain.*

@Composable
internal fun CashDraftAllocationEditor(split: Boolean, allocations: List<CashDraftAllocation>, accounts: List<Account>, busy: Boolean,
    singleNeedsRepair: Boolean, focusAmount: Int?, errorRevision: Int, semanticPrefix: String = "cash.draft", showMissingFields: Boolean = false, onChange: (List<CashDraftAllocation>) -> Unit, onUseSingle: () -> Unit) {
    if (!split && !singleNeedsRepair) return
    Column(Modifier.fillMaxWidth().testTag("$semanticPrefix.allocations"), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text(localizedText("cash_account_allocations"), style = MaterialTheme.typography.titleSmall)
        if (!split) {
            OutlinedButton(onClick = onUseSingle, enabled = !busy, border = financeInteractiveBorder(!busy),
                modifier = Modifier.testTag("$semanticPrefix.use-single")) { Text(localizedText("cash_allocation_use_fields")) }
        } else {
            allocations.forEachIndexed { index, part ->
                key(part.ordinal) {
                    fun update(value: CashDraftAllocation) = onChange(allocations.toMutableList().apply { set(index, value) })
                    val missingAccount = showMissingFields && part.accountId.isBlank()
                    val missingAmount = showMissingFields && part.amount.isBlank()
                    val missingCurrency = showMissingFields && part.currency.isBlank()
                    val amountError = part.amountError()?.let { localizedText(it) }
                    val target = remember { BringIntoViewRequester() }
                    val focusAmountField = focusAmount == part.ordinal && (amountError != null || (!missingAccount && missingAmount))
                    if (focusAmount == part.ordinal && !focusAmountField && (missingAccount || missingCurrency)) {
                        LaunchedEffect(errorRevision) { target.bringIntoView() }
                    }
                    val prefix = "$semanticPrefix.allocation-${part.ordinal}"
                    val account = accounts.firstOrNull { it.id.toString() == part.accountId }
                    val choices = listOf("" to localizedText("display_not_provided")) + accounts.filter { it.active || it.id.toString() == part.accountId }.map { it.id.toString() to it.name }
                    Column {
                        ChoicePicker(localizedText("copy_c3d92b20c8"), part.accountId,
                            if (part.accountId.isNotEmpty() && choices.none { it.first == part.accountId }) choices + (part.accountId to localizedText("copy_d041bb6737")) else choices,
                            { update(part.copy(accountId = it)) }, enabled = !busy,
                            modifier = if (missingAccount) Modifier.bringIntoViewRequester(target) else Modifier,
                            semanticId = "$prefix-account")
                        if (missingAccount) CashDraftFieldHint(localizedText("cash_missing_account"), "$prefix-account")
                    }
                    val amountLabel = localizedText("copy_34943c40c9")
                    val locator = if (focusAmountField) {
                        val focus = remember { FocusRequester() }
                        val scroll = remember { BringIntoViewRequester() }
                        LaunchedEffect(errorRevision) {
                            scroll.bringIntoView()
                            focus.requestFocus()
                        }
                        Modifier.bringIntoViewRequester(scroll).focusRequester(focus)
                    } else Modifier
                    Column {
                        OutlinedTextField(part.amount, { update(part.copy(amount = it)) }, label = { Text(amountLabel) },
                            enabled = !busy, singleLine = true, isError = amountError != null,
                            supportingText = amountError?.let { { Text(it) } },
                            modifier = Modifier.fillMaxWidth().then(locator).webFormLabel(amountLabel, amountError)
                                .semantics { if (amountError != null) error(amountError) }
                                .testTag("$prefix-amount"))
                        if (missingAmount && amountError == null) CashDraftFieldHint(localizedText("cash_amount_required"), "$prefix-amount")
                    }
                    Column {
                        ChoicePicker(localizedText("copy_a81ab5e100"), part.currency,
                            (listOf("") + account?.currencies.orEmpty().ifEmpty { accounts.flatMap { it.currencies.orEmpty() } } + part.currency).distinct().map { it to it.ifEmpty { localizedText("display_not_provided") } },
                            { update(part.copy(currency = it)) }, enabled = !busy,
                            modifier = if (!missingAccount && missingCurrency) Modifier.bringIntoViewRequester(target) else Modifier,
                            semanticId = "$prefix-currency")
                        if (missingCurrency) CashDraftFieldHint(localizedText("cash_missing_currency"), "$prefix-currency")
                    }
                    TextButton(onClick = { onChange(allocations.filterIndexed { position, _ -> position != index }) }, enabled = !busy,
                        modifier = Modifier.testTag("$semanticPrefix.allocation-${part.ordinal}-remove")) { Text(localizedText("cash_allocation_remove")) }
                    HorizontalDivider()
                }
            }
            OutlinedButton(onClick = {
                val ordinal = (0..allocations.size).first { value -> allocations.none { it.ordinal == value } }
                onChange(allocations + CashDraftAllocation(null, ordinal, "", "", ""))
            }, enabled = !busy, border = financeInteractiveBorder(!busy),
                modifier = Modifier.testTag("$semanticPrefix.allocation-add")) { Text(localizedText("cash_allocation_add")) }
        }
    }
}
