package com.finance.tracker.data

import com.finance.tracker.domain.*
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonPrimitive
import com.finance.tracker.client.ClientOperationFailure
import com.finance.tracker.client.NewCashRecord
import com.finance.tracker.client.NewCashTransfer
import com.finance.tracker.client.freezeCashRecord
import com.finance.tracker.client.freezeCashTransfer
import com.finance.tracker.client.ClientPendingCommand

internal class KtorCashCreationRepository(
    private val operations: CashBusinessOperations,
    private val journal: suspend (FinanceApiClient) -> CashCreationJournal,
) : CashCreationRepository {
    override val supportsRecovery = true

    override suspend fun pending(workspaceId: String, principalEmail: String): CashCreationRequest.Pending? =
        bound(workspaceId, principalEmail) { fixed ->
            journal(fixed).read()?.let { CashCreationRequest.Pending(it.command.id, it.draft) }
        }

    override suspend fun acknowledgeRecovery(commandId: String, workspaceId: String, principalEmail: String) {
        bound(workspaceId, principalEmail) { fixed ->
            val storage = journal(fixed)
            val saved = storage.read()
            if (saved != null && saved.command.id == commandId && saved.command.receipt != null) storage.swap(saved, null)
        }
    }

    override suspend fun save(request: CashCreationRequest, workspaceId: String, principalEmail: String) {
        var preparingNew = request is CashCreationRequest.New
        try {
            bound(workspaceId, principalEmail, write = true) { fixed ->
                val storage = journal(fixed)
                val original = when (request) {
                    is CashCreationRequest.Pending -> storage.read()?.takeIf {
                        it.command.id == request.id && it.draft == request.draft
                    } ?: creationConflict()
                    is CashCreationRequest.New -> storage.prepare(request)
                }
                preparingNew = false
                submit(fixed, storage, original, lookupFirst = request is CashCreationRequest.Pending)
            }
        } catch (failure: DomainFailure) {
            if (!preparingNew || failure.code == "operation_conflict" || failure.commitState == "unknown") throw failure
            throw DomainFailure(failure.code, failure.status, failure.category, commitState = "not_committed",
                diagnostic = failure.diagnostic, cause = failure)
        }
    }

    private suspend fun CashCreationJournal.prepare(request: CashCreationRequest.New): CashCreationRecovery {
        if (read() != null) creationConflict()
        val command = freezeComposeCashCreation(request.draft.mode, request.input, request.id, request.accountIds)
        val pending = CashCreationRecovery(command, request.draft)
        val saved = try {
            swap(null, pending)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            // 写入成功后的回读也可能失败。只有确认存储仍为空，才允许修改表单重新提交。
            val current = try {
                read()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (readFailure: Exception) {
                throw ClientOperationFailure("result_unknown", cause = readFailure, commitState = "unknown", operationId = command.id)
            }
            if (current == null) throw failure
            if (current.command.id != command.id || current.draft != request.draft) creationConflict()
            throw ClientOperationFailure("result_unknown", cause = failure, commitState = "unknown", operationId = command.id)
        }
        if (!saved) creationConflict()
        return pending
    }

    private suspend fun submit(
        fixed: FinanceApiClient, storage: CashCreationJournal, original: CashCreationRecovery, lookupFirst: Boolean,
    ) {
        val command = original.command
        val receipt = try {
            fixed.executeFixedCashCommand(command, lookupFirst)
        } catch (failure: ClientOperationFailure) {
            if (failure.commitState == "not_committed" && !storage.swap(original, null)) {
                throw ClientOperationFailure("result_unknown", cause = failure, commitState = "unknown", operationId = command.id)
            }
            throw failure
        }
        if (command.receipt == null && !storage.swap(original, original.copy(command = command.copy(storedReceipt = receipt)))) {
            throw ClientOperationFailure("result_unknown", commitState = "unknown", operationId = command.id)
        }
    }

    private suspend fun <T> bound(workspaceId: String, principalEmail: String, write: Boolean = false,
        action: suspend (FinanceApiClient) -> T): T {
        return try {
            operations.run(write) { fixed ->
                if (fixed.expectedWorkspace != workspaceId || fixed.expectedPrincipalEmail != principalEmail)
                    throw CancellationException("ledger_session_operation_superseded")
                action(fixed)
            }
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (failure: Exception) { throw failure.toDomainFailure() }
    }

    private fun creationConflict(): Nothing = throw DomainFailure("operation_conflict", 409, FailureCategory.RECOVERABLE)
}

private fun freezeComposeCashCreation(mode: CashCreationMode, input: StructuredObject, key: String, accountIds: List<String>): ClientPendingCommand {
    val fields = input.toJsonObject()
    fun text(field: String) = fields[field]?.takeUnless { it == JsonNull }?.jsonPrimitive?.content
    fun required(field: String) = checkNotNull(text(field)) { "cash_creation_input_missing" }
    return when (mode) {
        CashCreationMode.ORDINARY -> freezeCashRecord(NewCashRecord(
            accountIds.single(), required("amount"), required("currency"), required("occurred_at"), required("record_type"),
            text("record_subtype"), text("counterparty"), text("note"), text("category_id"), "category_id" in fields,
            text("counterparty_account"), fields["counterparty_account_attrs"]?.jsonArray?.map { it.jsonPrimitive.content },
        ), required("account_name"), key)
        CashCreationMode.TRANSFER -> freezeCashTransfer(NewCashTransfer(
            accountIds[0], accountIds[1], required("amount"), required("from_currency"), required("to_currency"),
            required("date"), required("time"), text("to_amount"), text("note"),
        ), required("from_account"), required("to_account"), key)
    }
}
