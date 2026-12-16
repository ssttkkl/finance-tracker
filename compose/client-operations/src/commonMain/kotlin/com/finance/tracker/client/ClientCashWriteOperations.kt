package com.finance.tracker.client

import com.finance.tracker.business.contracts.LedgerAccountFactDto
import com.finance.tracker.business.contracts.CashMutationReceiptDto
import com.finance.tracker.business.contracts.ManualCashCommandDto
import com.finance.tracker.business.contracts.ManualTransferCommandDto
import com.finance.tracker.business.contracts.AccountCommandViewDto
import com.finance.tracker.business.contracts.ImportCurrencyRequirementDto
import com.finance.tracker.business.domain.CashAmount
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

enum class CashAccountType { CASH, LOAN, LEND }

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

interface ClientCashCommandStore {
    suspend fun commands(session: ClientStoredSession, workspaceId: String): List<ClientPendingCommand>
    suspend fun command(session: ClientStoredSession, workspaceId: String, id: String): ClientPendingCommand?
    /** Freeze account commands only if the initial batch and session both still match in the same transaction. */
    suspend fun saveCommand(
        session: ClientStoredSession, workspaceId: String, previous: ClientPendingCommand?, command: ClientPendingCommand,
        expectedBatch: ClientCashImportBatch? = null,
    ): Boolean
    suspend fun checkpoint()
}

@Serializable
data class ClientPendingWrite(val id: String, val kind: String)

data class ClientCashWriteResult(val operationId: String, val receipt: CashMutationReceiptDto)

class ClientCashWriteOperations(
    private val session: ClientSessionOperations,
    private val store: ClientCashCommandStore,
    private val nextId: () -> String,
) {
    suspend fun createAccount(
        workspace: String?, name: String, type: CashAccountType, currencies: List<String>,
    ): ClientCashWriteResult = createAccount(workspace, name, type, currencies, batch = null)

    internal suspend fun createAccount(
        workspace: String?, name: String, type: CashAccountType, currencies: List<String>, batch: EditableImportBatch?,
    ): ClientCashWriteResult =
        executeAccount(workspace, "account_create", batch = batch) { key ->
            ClientAccountOperations.create(name, type.name.lowercase(), currencies, key)
        }

    internal suspend fun ensureImportAccountCurrencies(
        batch: EditableImportBatch, before: AccountCommandViewDto, currencies: List<String>,
    ): ClientCashWriteResult =
        executeAccount(batch.workspaceId, "account_update", batch, before) { key ->
            ClientAccountOperations.currencyRequirements(listOf(ImportCurrencyRequirementDto(key, before.accountId,
                before.accountRevision, currencies)))
        }

    internal suspend fun reverseAccountChange(
        batch: EditableImportBatch, original: ClientPendingCommand, action: AccountCompensationAction,
    ): ClientCashWriteResult {
        val current = action.current
        val deletes = action.kind == AccountCompensationKind.DELETE
        val kind = if (deletes) "account_delete" else "account_update"
        return executeAccount(batch.workspaceId, kind, batch, reverses = original.id,
            completesReversal = action.kind != AccountCompensationKind.DEACTIVATE) { key ->
            if (deletes) ClientAccountOperations.delete(current.accountId, current.accountRevision, key, session::component)
            else ClientAccountOperations.update(current.accountId, current.accountRevision, checkNotNull(action.patch), key, session::component)
        }
    }

    private suspend fun executeAccount(
        workspace: String?, kind: String, batch: EditableImportBatch?, before: AccountCommandViewDto? = null,
        reverses: String? = null, completesReversal: Boolean = false,
        request: (String) -> ClientAccountRequest,
    ): ClientCashWriteResult {
        val scope = batch?.scope ?: session.ledgerScope(workspace)
        session.requireOnlineWriter(scope)
        val id = nextId()
        val command = request(id)
        return freezeAndExecute(scope, ClientPendingCommand(id, kind, command.path, checkNotNull(command.body), emptyList(),
            method = command.method, batchId = batch?.batch?.id, beforeAccount = before, reverses = reverses,
            completesReversal = completesReversal), batch?.batch)
    }

    internal suspend fun importCommands(batch: EditableImportBatch): List<ClientPendingCommand> {
        val commands = store.commands(batch.scope.binding, batch.workspaceId).filter { it.batchId == batch.batch.id }
        session.requireCurrent(batch.scope.binding)
        return commands
    }

    suspend fun add(workspace: String?, input: NewCashRecord): ClientCashWriteResult =
        execute(workspace) { accounts, key ->
            freezeCashRecord(input, accountNames(accounts, listOf(input.accountId)).single(), key)
        }

    suspend fun transfer(workspace: String?, input: NewCashTransfer): ClientCashWriteResult =
        execute(workspace) { accounts, key ->
            val (from, to) = accountNames(accounts, listOf(input.fromAccountId, input.toAccountId))
            freezeCashTransfer(input, from, to, key)
        }

    suspend fun commitMaintenance(workspace: String?, planId: String, revision: Long): ClientCashWriteResult {
        val command = freezeMaintenanceCommand(planId, revision, nextId(), session::component)
        val scope = session.ledgerScope(workspace)
        session.requireOnlineWriter(scope)
        return freezeAndExecute(scope, command)
    }

    suspend fun pending(workspace: String?): List<ClientPendingWrite> {
        val scope = session.pendingLedgerScope(workspace)
        val pending = store.commands(scope.binding, scope.id)
            .filter { it.receipt == null && it.rejection == null }.map { ClientPendingWrite(it.id, it.kind) }
        session.requireCurrent(scope.binding)
        return pending
    }

    suspend fun resume(workspace: String?, id: String): ClientCashWriteResult {
        val scope = session.ledgerScope(workspace)
        val command = original(scope, id)
        return complete(scope, command, lookupFirst = true)
    }

    private suspend fun execute(
        workspace: String?, freeze: (List<LedgerAccountFactDto>, String) -> ClientPendingCommand,
    ): ClientCashWriteResult {
        val (scope, accounts) = session.cashWriteScope(workspace)
        session.requireOnlineWriter(scope)
        return freezeAndExecute(scope, freeze(accounts, nextId()))
    }

    private suspend fun freezeAndExecute(
        scope: ClientImportWorkspace, command: ClientPendingCommand, batch: ClientCashImportBatch? = null,
    ): ClientCashWriteResult {
        save(scope, null, command, batch)
        store.checkpoint()
        return complete(scope, original(scope, command.id), lookupFirst = false)
    }

    private suspend fun original(scope: ClientImportWorkspace, id: String): ClientPendingCommand {
        session.requireCurrent(scope.binding)
        val command = store.command(scope.binding, scope.id, id)
        session.requireCurrent(scope.binding)
        return command ?: throw ClientOperationFailure("operation_not_found", 404)
    }

    private suspend fun complete(scope: ClientImportWorkspace, command: ClientPendingCommand, lookupFirst: Boolean): ClientCashWriteResult {
        val verified = withMaintenancePlan(command, session::component)
        val result = try {
            val original = if (lookupFirst && verified.planId != null && command.receipt == null && command.rejection == null) {
                resolveMaintenanceCommand(scope, verified)
            } else verified
            if (original.kind.startsWith("account_")) completeAccount(scope, original, lookupFirst)
            else executeCashCommand(original, lookupFirst && verified.planId == null,
                findReceipt = { key ->
                    if (scope.offline) throw ClientNetworkUnavailable()
                    session.cashWriteReceipt(scope, key)
                },
                submit = { original ->
                    if (scope.offline) throw ClientNetworkUnavailable()
                    session.submitCommand(scope, original)
                })
        } catch (failure: ClientOperationFailure) {
            if (failure.commitState == "not_committed" && command.rejection == null)
                save(scope, command, verified.copy(rejection = failure.code, receipt = null, body = "", accountIds = emptyList()))
            if (failure.operationId == null && failure.commitState != null)
                throw ClientOperationFailure(failure.code, failure.status, failure, failure.commitState, command.id)
            throw failure
        }
        if (command.receipt == null)
            save(scope, command, verified.copy(receipt = result.receipt, body = "", accountIds = emptyList()))
        return result
    }

    private suspend fun completeAccount(scope: ClientImportWorkspace, original: ClientPendingCommand, lookupFirst: Boolean): ClientCashWriteResult {
        original.rejection?.let { throw ClientOperationFailure(it, commitState = "not_committed") }
        val action = when {
            original.receipt != null -> AccountWriteAction.VERIFY
            lookupFirst -> AccountWriteAction.RESUME
            else -> AccountWriteAction.SUBMIT
        }
        val confirmed = executeAccountWrite(accountWriteExpectation(original), action, read = {
            val receipt = original.receipt ?: run {
                if (scope.offline) throw ClientNetworkUnavailable()
                session.accountReceipt(scope, original.id)
            }
            receipt?.let { accountReceiptEvidence(it, it) }
        }, submit = {
            if (scope.offline) throw ClientNetworkUnavailable()
            val receipt = session.submitCommand(scope, original)
            accountReceiptEvidence(receipt, receipt)
        })
        return ClientCashWriteResult(original.id, confirmed.result)
    }

    private suspend fun resolveMaintenanceCommand(scope: ClientImportWorkspace, command: ClientPendingCommand): ClientPendingCommand {
        val resolution = resumeCashMaintenance(canReplay = { true }, verify = {
            try {
                val response = session.boundCashMaintenance(scope).resolve(scope.id,
                    checkNotNull(command.planId), command.id)
                cashMaintenanceRecovery(response.status, response.receipt)
            } catch (failure: ClientNetworkUnavailable) {
                throw ClientOperationFailure("result_unknown", cause = failure, commitState = "unknown", operationId = command.id)
            } catch (failure: ClientOperationFailure) {
                if (failure.status in setOf(401, 403)) throw failure.withoutWriteProof()
                throw ClientOperationFailure("result_unknown", failure.status, failure, "unknown", command.id)
            }
        }, submit = {
            executeCashCommand(command, lookupFirst = false, findReceipt = { error("original_retry_does_not_query") },
                submit = { session.submitCommand(scope, it) }).receipt
        })
        return when (resolution.status) {
            CashMaintenanceRecoveryStatus.COMMITTED -> command.copy(receipt = checkNotNull(resolution.receipt))
            CashMaintenanceRecoveryStatus.NOT_COMMITTED -> throw ClientOperationFailure("commit_not_applied", 409,
                commitState = "not_committed", operationId = command.id)
            CashMaintenanceRecoveryStatus.PENDING, CashMaintenanceRecoveryStatus.RETRY_ORIGINAL ->
                throw ClientOperationFailure("result_unknown", commitState = "unknown", operationId = command.id)
        }
    }

    private suspend fun save(
        scope: ClientImportWorkspace, previous: ClientPendingCommand?, command: ClientPendingCommand, expectedBatch: ClientCashImportBatch? = null,
    ) {
        session.requireCurrent(scope.binding)
        if (!store.saveCommand(scope.binding, scope.id, previous, command, expectedBatch))
            throw ClientOperationFailure("operation_conflict", operationId = command.id)
    }

    private fun accountNames(accounts: List<LedgerAccountFactDto>, ids: List<String>): List<String> {
        return ids.map { id ->
            cashAccountFact(accounts, id)?.takeIf { it.active }?.name
                ?: throw ClientOperationFailure("account_not_available")
        }
    }
}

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
        command.method != "POST" || !com.finance.tracker.business.domain.isCashWriteSetKey(command.id))
        throw ClientOperationFailure("result_unknown", commitState = "unknown", operationId = command.id)
    return command.copy(planId = planId)
}

fun freezeMaintenanceCommand(planId: String, revision: Long, key: String, encode: (String) -> String): ClientPendingCommand {
    if (revision < 1 || revision == Long.MAX_VALUE || planId.isBlank() || !com.finance.tracker.business.domain.isCashWriteSetKey(key))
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
