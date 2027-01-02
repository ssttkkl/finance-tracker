package com.finance.tracker.presentation

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import com.finance.tracker.core.*
import com.finance.tracker.domain.*

internal fun cashTransferIncomingAmountLinked(
    outgoing: Map<String, String>,
    incoming: Map<String, String>,
): Boolean = outgoing["currency"] == incoming["currency"]

internal fun cashTransferLinkedAmountText(outgoing: Map<String, String>): String =
    outgoing["amount"].orEmpty()

@Composable
internal fun CashTransferEntryFields(outgoing: Map<String, String>, incoming: Map<String, String>, accounts: List<Account>,
    sizeClass: WindowSizeClass, busy: Boolean, transferError: String? = null,
    onOutgoing: (Map<String, String>) -> Unit, onIncoming: (Map<String, String>) -> Unit) {
    val requester = remember { BringIntoViewRequester() }
    LaunchedEffect(transferError) { if (transferError != null) requester.bringIntoView() }
    val linked = cashTransferIncomingAmountLinked(outgoing, incoming)
    Column(Modifier.fillMaxWidth().testTag("cash.entry.transfer").bringIntoViewRequester(requester), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text(localizedText("cash_transfer_out"), style = MaterialTheme.typography.titleSmall)
        CashTransferMemberFields(outgoing, accounts, sizeClass, busy, "outgoing", amountEditable = true, linkedAmount = null, onChange = onOutgoing)
        HorizontalDivider()
        Text(localizedText("cash_transfer_in"), style = MaterialTheme.typography.titleSmall)
        CashTransferMemberFields(
            incoming, accounts, sizeClass, busy, "incoming",
            amountEditable = !linked,
            linkedAmount = if (linked) cashTransferLinkedAmountText(outgoing) else null,
            onChange = onIncoming,
        )
        transferError?.let {
            Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall,
                modifier = Modifier.testTag("cash.entry.transfer.error"))
        }
        HorizontalDivider()
    }
}

@Composable
private fun CashTransferMemberFields(values: Map<String, String>, accounts: List<Account>, sizeClass: WindowSizeClass, busy: Boolean,
    role: String, amountEditable: Boolean, linkedAmount: String?, onChange: (Map<String, String>) -> Unit) {
    val accountId = values["account_id"].orEmpty()
    val currency = values["currency"].orEmpty()
    val account = accounts.firstOrNull { it.id.toString() == accountId }
    val choices = accounts.filter { it.active || it.id.toString() == accountId }.map { it.id.toString() to it.name }
    ChoicePicker(localizedText("copy_c3d92b20c8"), accountId,
        if (choices.any { it.first == accountId }) choices else choices + (accountId to localizedText("copy_d041bb6737")), { value ->
            val currencies = accounts.firstOrNull { it.id.toString() == value }?.currencies.orEmpty()
            onChange(values + ("account_id" to value) + ("currency" to (currency.takeIf { it in currencies } ?: currencies.firstOrNull().orEmpty())))
        }, enabled = !busy, semanticId = "cash.entry.$role-account")
    @Composable
    fun Currency(modifier: Modifier) {
        ChoicePicker(localizedText("copy_a81ab5e100"), currency, (account?.currencies.orEmpty() + currency).distinct().map { it to it },
            { onChange(values + ("currency" to it)) }, modifier = modifier, enabled = !busy, semanticId = "cash.entry.$role-currency")
    }
    CashMoneyFields(
        currencyWidth = if (sizeClass == WindowSizeClass.COMPACT) 128.dp else null,
        amount = { modifier ->
            if (amountEditable) {
                OutlinedTextField(values["amount"].orEmpty(), { onChange(values + ("amount" to it)) },
                    label = { Text(localizedText(if (role == "outgoing") "cash_from_amount" else "cash_to_amount")) }, enabled = !busy, singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                    modifier = modifier.testTag("cash.entry.$role-amount"))
            } else {
                OutlinedTextField(
                    linkedAmount.orEmpty(), {},
                    readOnly = true,
                    enabled = !busy,
                    singleLine = true,
                    label = { Text(localizedText("cash_to_amount")) },
                    supportingText = { Text(localizedText("cash_linked_same_amount")) },
                    modifier = modifier.testTag("cash.entry.$role-linked-amount"),
                )
            }
        },
        currency = { Currency(it) },
    )
    CashCreationDateTimeField(values["occurred_at"].orEmpty(), { onChange(values + ("occurred_at" to it)) },
        sizeClass, enabled = !busy, semanticId = "cash.entry.$role-time")
}
