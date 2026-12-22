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
    private val journal: (suspend (FinanceApiClient) -> CashCreationJournal)? = null,
) : CashCreationRepository {
    override val supportsIdempotentSave = true
    override val supportsDurableRecovery: Boolean get() = journal != null

    override suspend fun pending(workspaceId: String, principalEmail: String): CashCreationRecovery? =
        bound(workspaceId, principalEmail) { fixed -> checkNotNull(journal).invoke(fixed).read() }

    override suspend fun acknowledgeRecovery(commandId: String, workspaceId: String, principalEmail: String) {
        bound(workspaceId, principalEmail) { fixed ->
            val storage = checkNotNull(journal).invoke(fixed)
            val saved = storage.read()
            if (saved != null && saved.command.id == commandId && saved.command.receipt != null) storage.swap(saved, null)
        }
    }

    override suspend fun saveRecovery(recovery: CashCreationRecovery, workspaceId: String, principalEmail: String, lookupFirst: Boolean) {
        bound(workspaceId, principalEmail, write = true) { fixed ->
            val storage = checkNotNull(journal).invoke(fixed)
            val saved = storage.read()
            if (saved != null && saved.command.copy(storedReceipt = null) != recovery.command.copy(storedReceipt = null))
                creationConflict()
            if (saved == null && !storage.swap(null, recovery)) creationConflict()
            val original = saved ?: recovery
            val receipt = try {
                fixed.executeFixedCashCommand(original.command, lookupFirst || saved != null)
            } catch (failure: ClientOperationFailure) {
                if (failure.commitState == "not_committed" && !storage.swap(original, null))
                    throw ClientOperationFailure("result_unknown", cause = failure, commitState = "unknown", operationId = original.command.id)
                throw failure
            }
            if (original.command.receipt == null && !storage.swap(original, original.copy(command = original.command.copy(storedReceipt = receipt))))
                throw ClientOperationFailure("result_unknown", commitState = "unknown", operationId = original.command.id)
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

    override suspend fun save(mode: CashCreationMode, input: StructuredObject, key: String, accountIds: List<String>,
        workspaceId: String, principalEmail: String) = save(mode, input, key, accountIds, workspaceId, principalEmail, lookupFirst = false)

    override suspend fun resume(mode: CashCreationMode, input: StructuredObject, key: String, accountIds: List<String>,
        workspaceId: String, principalEmail: String) = save(mode, input, key, accountIds, workspaceId, principalEmail, lookupFirst = true)

    private suspend fun save(mode: CashCreationMode, input: StructuredObject, key: String, accountIds: List<String>,
        workspaceId: String, principalEmail: String, lookupFirst: Boolean) {
        bound(workspaceId, principalEmail, write = true) { fixed ->
            val command = freezeComposeCashCreation(mode, input, key, accountIds)
            fixed.executeFixedCashCommand(command, lookupFirst)
        }
    }
}

internal fun freezeComposeCashCreation(mode: CashCreationMode, input: StructuredObject, key: String, accountIds: List<String>): ClientPendingCommand {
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
