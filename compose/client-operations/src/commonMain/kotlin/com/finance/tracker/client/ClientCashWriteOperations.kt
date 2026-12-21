package com.finance.tracker.client

import com.finance.tracker.business.contracts.CashMutationReceiptDto
import com.finance.tracker.business.contracts.ManualCashCommandDto
import com.finance.tracker.business.contracts.ManualTransferCommandDto
import com.finance.tracker.business.contracts.AccountCommandViewDto
import com.finance.tracker.business.domain.CashAmount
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
    val receipt: CashMutationReceiptDto? = null,
    val method: String = "POST",
    val batchId: String? = null,
    val beforeAccount: AccountCommandViewDto? = null,
    val reverses: String? = null,
    val completesReversal: Boolean = false,
    val rejection: String? = null,
    val planId: String? = null,
) {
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

private val legacyMaintenancePath = Regex("/api/v1/cash-mutations/plans/(mp_[A-Za-z0-9_-]{43}\\.[A-Za-z0-9_-]{16})/commit")

private fun withMaintenancePlan(command: ClientPendingCommand, encode: (String) -> String): ClientPendingCommand {
    if (command.kind != "mutation") return command
    val planId = command.planId ?: legacyMaintenancePath.matchEntire(command.path)?.groupValues?.get(1)
    if (planId == null || command.path != "/api/v1/cash-mutations/plans/${encode(planId)}/commit" ||
        command.method != "POST" || !com.finance.tracker.business.domain.isCashOperationKey(command.id))
        throw ClientOperationFailure("result_unknown", commitState = "unknown", operationId = command.id)
    return command.copy(planId = planId)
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
    command.rejection?.let {
        throw ClientOperationFailure(it, commitState = "not_committed", operationId = command.id)
    }
    val receipt = command.receipt ?: try {
        val known = if (lookupFirst) {
            try {
                findReceipt(command.id)
            } catch (failure: ClientOperationFailure) {
                if (failure.status in setOf(401, 403)) throw failure.withoutWriteProof()
                throw ClientOperationFailure("result_unknown", failure.status, failure, "unknown", command.id)
            }
        } else null
        known ?: submit(command)
    } catch (failure: ClientNetworkUnavailable) {
        throw ClientOperationFailure("result_unknown", cause = failure, commitState = "unknown", operationId = command.id)
    } catch (failure: ClientOperationFailure) {
        if (failure.status in setOf(401, 403) && failure.commitState == "unknown") throw failure
        if (cashWriteWasRejected(command.kind, failure.status, failure.code, failure.commitState))
            throw ClientOperationFailure(failure.code, failure.status, failure, "not_committed", command.id)
        if (failure.commitState == "unknown" || failure.status == 408 || failure.status?.let { it >= 500 } == true ||
            failure.code in setOf("transport_error", "protocol_error"))
            throw ClientOperationFailure("result_unknown", failure.status, failure, "unknown", command.id)
        throw failure
    }
    return validateCashCommandReceipt(command, receipt)
}

fun validateCashCommandReceipt(command: ClientPendingCommand, receipt: CashMutationReceiptDto): ClientCashWriteResult {
    val creation = command.kind in setOf("cash_create_manual", "cash_create_transfer")
    if (receipt.operationKind != command.kind || !receipt.committed || receipt.receiptId.isBlank() ||
        command.planId != null && receipt.planId != command.planId ||
        creation && receipt.ledgerSeq == null)
        throw ClientOperationFailure("result_unknown", commitState = "unknown", operationId = command.id)
    if (creation && receipt.status == "failed") {
        val reason = receipt.commitOutcome?.takeIf { !it.hasBusinessWrites && it.hasNewFailures }?.reasonCodes?.singleOrNull()
        val code = when (reason) {
            "account_changed" -> "account_changed"
            "row_save_failed" -> "invalid_record"
            else -> throw ClientOperationFailure("result_unknown", commitState = "unknown", operationId = command.id)
        }
        throw ClientOperationFailure(code, 409, commitState = "not_committed", operationId = command.id)
    }
    return ClientCashWriteResult(command.id, receipt)
}
