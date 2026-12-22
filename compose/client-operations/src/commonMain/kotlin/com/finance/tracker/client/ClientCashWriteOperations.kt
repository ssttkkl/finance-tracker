package com.finance.tracker.client

import com.finance.tracker.business.contracts.CashMutationReceiptDto
import com.finance.tracker.business.contracts.ManualCashCommandDto
import com.finance.tracker.business.contracts.ManualTransferCommandDto
import com.finance.tracker.business.domain.CashAmount
import kotlin.time.Instant
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

data class NewCashRecord(
    val accountId: String,
    val amount: String,
    val currency: String,
    val occurredAt: String,
    val recordType: String,
    val recordSubtype: String? = null,
    val counterparty: String? = null,
    val note: String? = null,
    val categoryId: String? = null,
    val includeCategory: Boolean = categoryId != null,
    val counterpartyAccount: String? = null,
    val counterpartyAccountAttributes: List<String>? = null,
)

data class NewCashTransfer(
    val fromAccountId: String,
    val toAccountId: String,
    val amount: String,
    val fromCurrency: String,
    val toCurrency: String,
    val date: String,
    val time: String,
    val toAmount: String? = null,
    val note: String? = null,
)

@Serializable
data class ClientPendingCommand(
    val id: String,
    val kind: String,
    val path: String,
    val body: String,
    val accountIds: List<String>,
    @SerialName("receipt") internal val storedReceipt: CashMutationReceiptDto? = null,
    val planId: String? = null,
) {
    val isCreation: Boolean get() = kind == "cash_create_manual" || kind == "cash_create_transfer"

    val receipt: CashMutationReceiptDto? get() = storedReceipt?.takeIf { isCreation && matches(it) && it.provesCreation() }

    internal fun matches(result: CashMutationReceiptDto): Boolean {
        if (result.operationKind != kind || !result.committed || result.receiptId.isBlank()) return false
        if (!isCreation) return kind == "mutation" && planId != null && planId == result.planId
        return Instant.parseOrNull(result.createdAt) != null && result.ledgerSeq.isReceiptNumber(minimum = 0)
    }

    override fun toString(): String = "ClientPendingCommand(id=$id, kind=$kind)"
}

data class ClientCashWriteResult(val operationId: String, val receipt: CashMutationReceiptDto)

fun freezeCashRecord(input: NewCashRecord, accountName: String, key: String): ClientPendingCommand {
    if (CashAmount.parseOrNull(input.amount) == null) throw ClientOperationFailure("invalid_amount")
    val command = ManualCashCommandDto(
        accountName = accountName, amount = input.amount, currency = input.currency,
        occurredAt = input.occurredAt, recordType = input.recordType, recordSubtype = input.recordSubtype,
        counterparty = input.counterparty, counterpartyAccount = input.counterpartyAccount,
        counterpartyAccountAttrs = input.counterpartyAccountAttributes, note = input.note,
        categoryId = input.categoryId.takeIf { input.includeCategory },
    )
    val encoded = clientJson.encodeToJsonElement(ManualCashCommandDto.serializer(), command) as JsonObject
    val body = JsonObject(encoded.filter { (field, value) ->
        value != JsonNull || (field == "category_id" && input.includeCategory)
    })
    return ClientPendingCommand(key, "cash_create_manual", "/api/v1/cash-records/commands", body.toString(), listOf(input.accountId))
}

fun freezeCashTransfer(input: NewCashTransfer, from: String, to: String, key: String): ClientPendingCommand {
    if (CashAmount.parseOrNull(input.amount) == null || input.toAmount?.let { CashAmount.parseOrNull(it) == null } == true)
        throw ClientOperationFailure("invalid_amount")
    val command = ManualTransferCommandDto(from, to, input.amount, input.fromCurrency, input.toCurrency,
        input.date, input.time, input.toAmount, input.note)
    val encoded = clientJson.encodeToJsonElement(ManualTransferCommandDto.serializer(), command) as JsonObject
    val body = JsonObject(encoded.filterValues { it != JsonNull })
    return ClientPendingCommand(key, "cash_create_transfer", "/api/v1/cashflow/transfer/commands", body.toString(),
        listOf(input.fromAccountId, input.toAccountId))
}

fun freezeMaintenanceCommand(planId: String, revision: Long, key: String, encode: (String) -> String): ClientPendingCommand {
    if (revision < 1 || revision == Long.MAX_VALUE || planId.isBlank() || !com.finance.tracker.business.domain.isCashOperationKey(key))
        throw ClientOperationFailure("plan_input_invalid")
    return ClientPendingCommand(key, "mutation", "/api/v1/cash-mutations/plans/${encode(planId)}/commit",
        buildJsonObject { put("expected_plan_revision", revision) }.toString(), emptyList(), planId = planId)
}

fun cashWriteWasRejected(kind: String, status: Int?, code: String, commitState: String?): Boolean {
    if (commitState != null) return commitState == "not_committed"
    return when (kind) {
        "cash_create_manual" -> status in setOf(400, 422) && code == "invalid_record"
        "mutation" -> status in setOf(409, 410) &&
            code in setOf("record_changed", "issue_changed", "relation_context_changed", "plan_changed", "plan_expired")
        else -> false
    }
}

/** The host supplies the original scope, frozen command, and access to its permanent receipt. */
suspend fun executeCashCommand(
    command: ClientPendingCommand,
    lookupFirst: Boolean,
    findReceipt: suspend (String) -> CashMutationReceiptDto?,
    submit: suspend (ClientPendingCommand) -> CashMutationReceiptDto,
): ClientCashWriteResult {
    command.receipt?.let { return ClientCashWriteResult(command.id, it) }
    val lookupOnly = command.storedReceipt != null || command.body.isBlank()
    val receipt = try {
        val known = if (lookupFirst || lookupOnly) {
            try {
                findReceipt(command.id)
            } catch (failure: ClientOperationFailure) {
                if (failure.status in setOf(401, 403)) throw failure.withoutWriteProof()
                throw ClientOperationFailure("result_unknown", failure.status, failure, "unknown", command.id)
            }
        } else null
        known ?: if (lookupOnly) command.unknownResult() else submit(command)
    } catch (failure: ClientNetworkUnavailable) {
        throw ClientOperationFailure("result_unknown", cause = failure, commitState = "unknown", operationId = command.id)
    } catch (failure: ClientOperationFailure) {
        if (failure.status in setOf(401, 403) && failure.commitState == "unknown") throw failure
        if (failure.commitState == "unknown" || failure.status == 408 || failure.status?.let { it >= 500 } == true ||
            failure.code in setOf("transport_error", "protocol_error"))
            throw ClientOperationFailure("result_unknown", failure.status, failure, "unknown", command.id)
        if (cashWriteWasRejected(command.kind, failure.status, failure.code, failure.commitState))
            throw ClientOperationFailure(failure.code, failure.status, failure, "not_committed", command.id)
        throw failure
    }
    return validateCashCommandReceipt(command, receipt)
}

private fun String?.isReceiptNumber(minimum: Long): Boolean {
    val value = this?.toLongOrNull() ?: return false
    return value >= minimum && value.toString() == this
}

private fun CashMutationReceiptDto.provesCreation(): Boolean =
    status == "success" && commitOutcome == null && retainedTransactionId.isReceiptNumber(minimum = 1)

private fun ClientPendingCommand.unknownResult(): Nothing =
    throw ClientOperationFailure("result_unknown", commitState = "unknown", operationId = id)

fun validateCashCommandReceipt(command: ClientPendingCommand, receipt: CashMutationReceiptDto): ClientCashWriteResult {
    if (!command.matches(receipt)) command.unknownResult()
    if (!command.isCreation || receipt.provesCreation()) return ClientCashWriteResult(command.id, receipt)
    if (receipt.status != "failed" || receipt.retainedTransactionId != null) command.unknownResult()
    val reason = receipt.commitOutcome?.takeIf { !it.hasBusinessWrites && it.hasNewFailures }?.reasonCodes?.singleOrNull()
    val code = when (reason) {
        "account_changed" -> "account_changed"
        "row_save_failed" -> "invalid_record"
        else -> command.unknownResult()
    }
    throw ClientOperationFailure(code, 409, commitState = "not_committed", operationId = command.id)
}
