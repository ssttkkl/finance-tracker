package com.finance.tracker.presentation

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import com.finance.tracker.core.*
import com.finance.tracker.domain.*

import androidx.compose.ui.Alignment
import com.finance.tracker.resources.Res
import com.finance.tracker.resources.ic_notice
import org.jetbrains.compose.resources.painterResource

@Composable
internal fun CashReviewHint(message: String, tag: String, compact: Boolean) {
    val colors = LocalFinanceColorRoles.current
    Surface(
        modifier = Modifier.fillMaxWidth().testTag("$tag-box"),
        color = colors.warningSurface,
        contentColor = colors.ledgerStatusText,
        shape = MaterialTheme.shapes.small,
    ) {
        Row(
            Modifier.padding(horizontal = if (compact) 6.dp else 12.dp, vertical = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(if (compact) 4.dp else 6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(painterResource(Res.drawable.ic_notice), contentDescription = null,
                modifier = Modifier.size(if (compact) 16.dp else 20.dp))
            Text(message, Modifier.weight(1f).testTag(tag),
                style = if (compact) MaterialTheme.typography.bodySmall else MaterialTheme.typography.bodyMedium)
        }
    }
}

@Composable
internal fun CashDraftFieldHint(message: String, tag: String) {
    val color = LocalFinanceColorRoles.current.ledgerStatusText
    Row(Modifier.padding(start = 12.dp, top = 4.dp), verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp)) {
        Icon(painterResource(Res.drawable.ic_notice), contentDescription = null, tint = color, modifier = Modifier.size(16.dp))
        Text(message, Modifier.testTag("$tag.warning"), color = color, style = MaterialTheme.typography.bodySmall)
    }
}

internal fun cashRecordAmountUnknown(amount: String?): Boolean = amount.isNullOrBlank()

@Composable
internal fun CashRecordSummary(amountLabel: String?, negative: Boolean, counterparty: String?, secondary: String?,
    facts: List<Pair<String, String>>, modifier: Modifier = Modifier, amountTag: String? = null,
    amountUnknown: Boolean = false) {
    if (amountLabel == null && counterparty.isNullOrBlank() && secondary.isNullOrBlank() && facts.isEmpty()) return
    Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(16.dp)) {
        if (amountLabel != null || !counterparty.isNullOrBlank() || !secondary.isNullOrBlank()) {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                amountLabel?.let {
                    val tagModifier = if (amountTag == null) Modifier else Modifier.testTag(amountTag)
                    if (amountUnknown) {
                        Text(
                            it,
                            style = MaterialTheme.typography.headlineMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = tagModifier,
                        )
                    } else {
                        ProvideTextStyle(MaterialTheme.typography.headlineMedium) {
                            FinanceAmount(it, modifier = tagModifier, negative = negative)
                        }
                    }
                }
                counterparty?.takeIf(String::isNotBlank)?.let { Text(it, style = MaterialTheme.typography.titleLarge) }
                secondary?.takeIf(String::isNotBlank)?.let {
                    Text(it, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
        if (facts.isNotEmpty()) {
            Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                facts.forEach { (label, value) ->
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(16.dp), verticalAlignment = androidx.compose.ui.Alignment.Top) {
                        Text(localizedText(label), Modifier.widthIn(min = 88.dp, max = 104.dp),
                            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        Text(value, Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
                    }
                }
            }
        }
    }
}

@Composable
internal fun CashRecordStatusBanner(
    title: String,
    message: String,
    modifier: Modifier = Modifier,
) {
    FinanceNoticeBanner(
        message = message,
        tone = NoticeTone.WARNING,
        modifier = modifier,
        title = title,
    )
}

private fun draftFieldLabel(field: String): String? = when (field) {
    "components" -> "cash_import_split_amounts"
    "components.account_id" -> "cash_draft_payment_account"
    "components.amount" -> "cash_draft_payment_amount"
    "components.currency" -> "cash_draft_payment_currency"
    else -> cashFieldLabel(field)
}

@Composable
internal fun cashDraftStatusMessage(record: CashCurrentRecord, edit: CashDraftEdit?): String {
    if (edit != null && edit.hasChanges) {
        val labels = edit.missingFields.mapNotNull(::draftFieldLabel).map { localizedText(it) }
        val missing = if (labels.isEmpty()) null else localizedText("cash_import_draft_incomplete_fields", labels.joinToString("、"))
        val problem = edit.fieldErrors.firstOrNull()?.let { it.message() }
            ?: if (edit.patch == null) localizedText("cash_draft_check_edits") else null
        return listOfNotNull(missing, problem).joinToString("\n").ifEmpty { localizedText("cash_draft_unsaved") }
    }
    val problems = cashDraftEditingIssues(record)
    val missing = record.savedDraftMissingFields()
    if (missing.isEmpty() && problems.isEmpty()) return localizedText("cash_confirmation_pending")
    return cashDraftIncompleteMessage(
        problems.map { ImportIssue(it.code, it.message, it.fieldPath, it.blockingScope, it.nextAction) }, missing,
    )
}

@Composable
internal fun cashDraftIncompleteMessage(issues: List<ImportIssue>, missingFields: List<String> = emptyList(), preview: Boolean = false): String {
    val fields = missingFields.mapNotNull(::draftFieldLabel).map { localizedText(it) }.toMutableSet()
    val messages = mutableSetOf<String>()
    for (issue in issues) {
        val field = draftMissingField(issue.code, issue.fieldPath)
        val label = when (issue.code) {
            "incomplete_record", "posting_incomplete" -> field?.let(::cashFieldLabel)
            else -> field?.let(::draftFieldLabel)
        }
        if (label != null) fields += localizedText(label)
        else if (issue.code !in setOf("incomplete_record", "posting_incomplete") && issue.message.isNotBlank()) messages += issue.message
    }
    val missing = if (fields.isEmpty()) null else localizedText(if (preview) "cash_import_preview_missing" else "cash_import_draft_incomplete_fields", fields.joinToString("、"))
    return (listOfNotNull(missing) + messages).joinToString("\n").ifEmpty {
        if (issues.isNotEmpty() && issues.all { it.code == "posting_incomplete" }) localizedText("cash_confirmation_pending")
        else localizedText("cash_import_draft_incomplete_fallback")
    }
}

@Composable
internal fun CashCurrentRecordSummary(record: CashCurrentRecord, projection: CashProjection?, editingFields: Set<String>,
    accounts: List<Account>, categories: List<CashCategory>, options: LedgerOptions) {
    val fields = record.currentFields().fields
    val amount = if (projection != null) projection.amount else fields["amount"].cashText()
    val transfer = projection?.transfer?.takeIf { projection.economicType == "internal_transfer" }
    val facts = buildList {
        if (transfer != null && "account_id" !in editingFields) {
            add("cash_transfer_out" to (transfer.fromAccount.name + " · " + cashAmountWithCurrencyLabel(transfer.fromAmount, transfer.fromCurrency)))
            add("cash_transfer_in" to (transfer.toAccount.name + " · " + cashAmountWithCurrencyLabel(transfer.toAmount, transfer.toCurrency)))
        }
        for (field in listOf("account_id", "category_id", "record_subtype", "counterparty_account", "note")) {
            if (field in editingFields || transfer != null && field == "account_id") continue
            val raw = fields[field]
            if (field in setOf("record_subtype", "note") &&
                (raw.cashText().isNullOrBlank() || raw.cashText() == "not_applicable")) continue
            val value = when (field) {
                "account_id" -> if (projection != null) cashProjectionAccountLabel(projection) else cashBusinessFieldValue(field, raw, accounts, categories, options)
                "category_id" -> if (projection?.category != null) cashCategoryDisplayPath(projection.category) else cashBusinessFieldValue(field, raw, accounts, categories, options)
                "counterparty_account" -> cashCounterpartyAccountDisplay(
                    raw.cashText(),
                    fields["counterparty_account_attrs"].takeUnless { "counterparty_account_attrs" in editingFields },
                ) ?: continue
                else -> cashBusinessFieldValue(field, raw, accounts, categories, options)
            }
            cashFieldLabel(field)?.let { add(it to value) }
        }
    }
    val secondary = buildList {
        if (record.recordOrigin == "manual") add(localizedText("cash_source_manual"))
        if ("record_type" !in editingFields) {
            val business = projection?.businessLabel
            if (business != null) add(cashBusinessLabel(business)) else fields["record_type"].cashText()?.let { add(cashRecordTypeLabel(it, options)) }
        }
        if ("occurred_at" !in editingFields) add(localDateTimeDisplayLabel(cashCurrentRecordOccurredAt(record, projection)))
    }.joinToString(" · ")
    CashRecordSummary(
        if ("amount" in editingFields || transfer != null) null else projection?.let(::cashProjectionAmountLabel)
            ?: cashAmountWithCurrencyLabel(amount, fields["currency"].cashText()),
        amount?.startsWith("-") == true,
        if ("counterparty" in editingFields) null else fields["counterparty"].cashText(), secondary, facts,
        amountTag = "cash.current.amount",
        amountUnknown = cashRecordAmountUnknown(amount),
    )
}
