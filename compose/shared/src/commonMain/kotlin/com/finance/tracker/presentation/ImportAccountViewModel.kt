package com.finance.tracker.presentation

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.finance.tracker.core.ImportAccountRecovery
import com.finance.tracker.domain.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlin.random.Random

data class ImportAccountCreation(val name: String, val type: String, val currencies: List<String>, val sourceRef: String?)

data class ImportAccountUiState(
    val ready: Boolean = false, val busy: Boolean = false,
    val accounts: List<ImportAccountListItem> = emptyList(),
    val currentAccounts: Map<String, ImportAccount> = emptyMap(),
    val verifiedWithoutWrite: Boolean = false,
    val pendingKeys: List<String> = emptyList(), val changedAccountIds: Set<String> = emptySet(),
    val undoFailures: Map<String, String> = emptyMap(), val errorCode: String? = null,
    val internalFailure: Throwable? = null,
    val pendingCreation: ImportAccountCreation? = null, val createdAccountId: String? = null,
) {
    val needsExitDecision: Boolean get() = changedAccountIds.isNotEmpty() || pendingKeys.isNotEmpty()
}

class ImportAccountViewModel(
    private var repository: CashImportLifecycleRepository,
    private val recovery: ImportAccountRecovery,
    private val trackRecoveredCreation: Boolean = false,
    private val newKey: () -> String = { Random.nextBytes(24).joinToString("") { it.toUByte().toString(16).padStart(2, '0') } },
) : ViewModel() {
    private val mutableState = MutableStateFlow(ImportAccountUiState())
    val state: StateFlow<ImportAccountUiState> = mutableState.asStateFlow()
    private var generation = 0L
    private var job: Job? = null
    private val pending = linkedMapOf<String, Pending>()
    private val chains = linkedMapOf<String, Chain>()
    private var nextStep = 0L
    private data class Step(val order: Long, val before: ImportAccount?, val after: ImportAccount)
    private class Chain(val steps: MutableList<Step>, var revision: Long, var blocked: Boolean = false)
    private data class Command(val key: String, val kind: String, val accountId: String?, val revision: Long?,
        val name: String? = null, val type: String? = null, val currencies: List<String>? = null,
        val patch: StructuredObject? = null, val before: ImportAccount? = null, val undo: AccountUndo? = null, val order: Long = 0,
        val currencyRequirement: ImportCurrencyRequirement? = null, val sourceRef: String? = null)
    private class Pending(val command: Command?, var result: ImportAccount? = null, var proofApplied: Boolean = false,
        var refused: Boolean = false, var uncertain: Boolean = false, var recoveredCreation: Boolean = false)

    fun rebindForBooking(current: CashImportLifecycleRepository) {
        if (repository === current) return
        check(trackRecoveredCreation)
        val restoreAfterBinding = state.value.ready || pending.isNotEmpty()
        detach()
        repository = current
        if (restoreAfterBinding) restore()
    }

    fun detach() {
        generation++; job?.cancel(); job = null
        if (pending.isEmpty()) chains.clear()
        mutableState.value = ImportAccountUiState()
    }

    fun restore(initialAccounts: List<Account>? = null) {
        if (state.value.busy || state.value.ready && initialAccounts == null) return
        execute { token ->
            if (state.value.ready && initialAccounts != null) {
                loadAccounts(token, initialAccounts.directoryItems())
                mutableState.value = state.value.copy(currentAccounts = emptyMap())
                return@execute
            }
            val keys = recovery.keys()
            if (!current(token)) return@execute
            absorbKeys(keys)
            publish()
            // 查询失败只影响该条账户操作，不阻止加载其他账户或主导入。
            for (key in keys) {
                try { resolveOne(token, key) }
                catch (cancelled: CancellationException) { throw cancelled }
                catch (cause: DomainFailure) { if (cause.category == FailureCategory.UNKNOWN || cause.code == "internal_error") throw cause; if (current(token)) mutableState.value = state.value.copy(errorCode = safeCode(cause)) }
                if (!current(token)) return@execute
            }
            absorbRemaining(token)
            if (!current(token)) return@execute
            val directory = if (initialAccounts == null || keys.isNotEmpty()) repository.accounts()
                else initialAccounts.directoryItems()
            loadAccounts(token, directory)
            if (current(token)) mutableState.value = state.value.copy(ready = true)
        }
    }

    fun resolvePending() = execute { token ->
        val keys = recovery.keys()
        if (!current(token)) return@execute
        absorbKeys(keys)
        publish()
        resolveKnownPending(token)
        if (!current(token)) return@execute
        absorbRemaining(token)
        refreshAccountDirectory(token)
    }

    private suspend fun resolveKnownPending(token: Long): Set<String> {
        val absent = mutableSetOf<String>()
        for (key in pending.keys.toList()) {
            try { resolveOne(token, key) }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (cause: DomainFailure) {
                if (cause.category == FailureCategory.UNKNOWN || cause.code == "internal_error") throw cause
                if (cause.accountReceiptAbsent) absent += key
            }
            if (!current(token)) return emptySet()
        }
        return absent
    }

    fun refreshAccounts() = execute { refreshAccountDirectory(it) }

    private suspend fun refreshAccountDirectory(token: Long) {
        try {
            loadAccounts(token, repository.refreshAccounts())
            if (current(token)) mutableState.value = state.value.copy(currentAccounts = state.value.currentAccounts.filterKeys { it == state.value.createdAccountId })
        }
        catch (failure: DomainFailure) {
            if (failure.category == FailureCategory.UNKNOWN || failure.code == "internal_error") throw failure
            if (current(token)) mutableState.value = state.value.copy(errorCode = "account_directory_refresh_failed")
        }
    }
    fun loadAccount(accountId: String, onLoaded: (ImportAccount) -> Unit = {},
        onReadFailure: ((DomainFailure) -> Unit)? = null) = readAccount(accountId, repository::account, onLoaded, onReadFailure)

    fun loadSelectionAccount(accountId: String, onLoaded: (ImportAccount) -> Unit,
        onReadFailure: ((DomainFailure) -> Unit)? = null) = readAccount(accountId, repository::selectionAccount, onLoaded, onReadFailure)

    private fun readAccount(accountId: String, read: suspend (String) -> ImportAccount, onLoaded: (ImportAccount) -> Unit,
        onReadFailure: ((DomainFailure) -> Unit)?) = execute { token ->
        val account = try { read(accountId) }
        catch (failure: DomainFailure) {
            val temporaryReadFailure = failure.code == "network_unavailable" && failure.status == 0 ||
                failure.code == "account_unavailable" && failure.status == 503
            if (onReadFailure == null || !temporaryReadFailure) throw failure
            if (current(token)) onReadFailure(failure)
            return@execute
        }
        if (!current(token)) return@execute
        adoptCurrent(token, account, accountId)
        if (!account.selectableForCash) {
            mutableState.value = state.value.copy(errorCode = "account_unavailable")
        } else onLoaded(account)
    }

    fun create(name: String, type: String, currencies: List<String>, sourceRef: String? = null) {
        if (!available()) return
        val input = ImportAccountCreation(name, type, currencies.toList(), sourceRef)
        val existing = pending.entries.firstOrNull { it.value.command?.accountId == null }
        if (existing != null) {
            if (existing.value.command?.creationInput() == input) retryOriginal(existing.key)
            return
        }
        mutableState.value = state.value.copy(createdAccountId = null)
        begin(Command(newKey(), "account_create", null, null, name = name, type = type, currencies = input.currencies, sourceRef = sourceRef))
    }

    fun consumeCreatedAccount() {
        mutableState.value = state.value.copy(createdAccountId = null)
    }

    private fun Command.creationInput(): ImportAccountCreation? =
        if (kind == "account_create") ImportAccountCreation(requireNotNull(name), requireNotNull(type), requireNotNull(currencies), sourceRef) else null

    fun update(before: ImportAccount, patch: StructuredObject) {
        if (!available() || before.deleted || before.capabilities["can_update"] != true ||
            pending.values.any { it.command == null || it.command.accountId == before.accountId }) return
        val allowed = setOf("name", "active", "currencies")
        if (patch.fields.keys.any { it !in allowed }) {
            mutableState.value = state.value.copy(errorCode = "account_payload_invalid"); return
        }
        begin(Command(newKey(), "account_update", before.accountId, before.revision, patch = freeze(patch) as StructuredObject, before = before.copy(currencies = before.currencies.toList(), capabilities = before.capabilities.toMap())))
    }

    fun ensureCurrencies(requiredByAccount: Map<String, List<String>>,
        suggestedSnapshots: Map<String, ImportAccount> = emptyMap(),
        canSubmit: () -> Boolean = { true },
        onComplete: (Map<String, ImportAccount>) -> Unit) {
        if (!available()) return
        val displayed = state.value.accounts.associate { it.id to it.currencies }
        execute { token ->
            val absent = resolveKnownPending(token)
            if (!current(token)) return@execute
            val retries = pending.filterKeys { it in absent }.values.mapNotNull { it.command?.currencyRequirement }.associateBy { it.accountId }
            val readOnly = retries.size != pending.size || retries.values.any { retry ->
                !requiredByAccount[retry.accountId].orEmpty().containsAll(retry.currencies)
            }
            val ready = linkedMapOf<String, ImportAccount>()
            val prepared = mutableListOf<Command>()
            for ((accountId, required) in requiredByAccount.entries.sortedBy { it.key }.map { it.key to it.value }) {
                if (!current(token)) return@execute
                val retry = retries[accountId].takeUnless { readOnly }
                if (retry != null) {
                    prepared += requireNotNull(pending[retry.idempotencyKey]?.command)
                    continue
                }
                // 选择账户或导入建议已提供快照时不再读账户；只有都缺失时才补读。
                val shown = displayed[accountId]
                val cached = state.value.currentAccounts[accountId].takeUnless { readOnly }
                val suggested = if (cached == null && !readOnly) suggestedSnapshots[accountId] else null
                val snapshot = when {
                    cached != null -> cached
                    suggested != null -> { adoptCurrent(token, suggested, accountId); suggested }
                    else -> {
                        val read = repository.selectionAccount(accountId)
                        if (!current(token)) return@execute
                        adoptCurrent(token, read, accountId)
                        read
                    }
                }
                if (!snapshot.selectableForCash) {
                    mutableState.value = state.value.copy(errorCode = "account_unavailable")
                    return@execute
                }
                val missing = snapshot.missingCurrencies(required)
                if (missing.isEmpty()) { ready[accountId] = snapshot; continue }
                if (shown == null || missing.any { it in shown }) {
                    mutableState.value = state.value.copy(errorCode = "import_account_currency_required")
                    return@execute
                }
                if (readOnly) {
                    mutableState.value = state.value.copy(errorCode = "account_result_unknown")
                    return@execute
                }
                if (!canSubmit()) {
                    mutableState.value = state.value.copy(errorCode = "network_unavailable")
                    return@execute
                }
                if (snapshot.capabilities["can_update"] != true)
                    throw DomainFailure("workspace_forbidden", 403, FailureCategory.RECOVERABLE)
                val key = newKey()
                prepared += Command(
                    key, "account_update", accountId, snapshot.revision,
                    patch = StructuredObject(mapOf("currencies" to StructuredArray(
                        (snapshot.currencies + missing).distinct().map(::StructuredText),
                    ))),
                    before = snapshot.copy(currencies = snapshot.currencies.toList(), capabilities = snapshot.capabilities.toMap()),
                    order = ++nextStep,
                    currencyRequirement = ImportCurrencyRequirement(key, accountId, snapshot.revision, missing),
                )
            }
            if (prepared.isEmpty()) {
                if (current(token) && state.value.errorCode == null) {
                    mutableState.value = state.value.copy(verifiedWithoutWrite = readOnly)
                    onComplete(ready)
                }
                return@execute
            }
            // 先完成全部预检，再统一持久化恢复键；避免“键已保存但请求从未发出”。
            if (prepared.size > 100) {
                mutableState.value = state.value.copy(errorCode = "account_payload_invalid")
                return@execute
            }
            val existingKeys = recovery.keys()
            if (!current(token)) return@execute
            if (!canSubmit()) {
                mutableState.value = state.value.copy(errorCode = "network_unavailable")
                return@execute
            }
            val newCount = prepared.count { it.key !in pending }
            if (existingKeys.size + newCount > 64) {
                mutableState.value = state.value.copy(errorCode = "account_recovery_limit")
                return@execute
            }
            register(token, prepared, canSubmit)
            val previouslyUncertain = prepared.filter { pending[it.key]?.uncertain == true }.map { it.key }.toSet()
            for (command in prepared) pending.getValue(command.key).uncertain = true
            publish()
            val results = try {
                repository.ensureAccountCurrencies(prepared.map { requireNotNull(it.currencyRequirement) })
            } catch (failure: DomainFailure) {
                // 整请求被明确拒绝（或服务端保证未执行）时，批量中的每条命令都未执行；其余结果保留恢复键。
                for (command in prepared) {
                    if (!failure.rejectsAccountWrite(command.key !in previouslyUncertain, batch = true)) continue
                    if (!current(token)) return@execute
                    pending.getValue(command.key).refused = true
                    finish(token, command.key)
                }
                throw failure
            }
            if (!current(token)) return@execute
            if (results.size != prepared.size) invalidAccount()
            val byAccount = results.associateBy { it.accountId }
            var failureCode: String? = null
            var unknownFailure: DomainFailure? = null
            for (command in prepared) {
                val key = command.key
                val operation = pending[key] ?: invalidAccount()
                val failure = (byAccount[command.accountId] ?: invalidAccount()).failure
                if (failure != null) {
                    if (failure.rejectsAccountWrite(key !in previouslyUncertain)) {
                        operation.refused = true
                        if (failure.code == "account_changed") chains[command.accountId]?.blocked = true
                        finish(token, key)
                    }
                    if (failureCode == null) failureCode = failure.code
                    // 冲突账户的缓存修订已失效：移除快照，下一次操作重新读取。
                    if (failure.code == "account_changed" || failure.code == "account_not_found") {
                        mutableState.value = state.value.copy(
                            currentAccounts = state.value.currentAccounts - command.accountId!!)
                    }
                    // 未知结果先保留恢复键，但同批已成功的项仍需采纳；处理完再抛给最外层。
                    if ((failure.category == FailureCategory.UNKNOWN || failure.code == "internal_error") && unknownFailure == null) {
                        unknownFailure = failure
                    }
                    continue
                }
                // 收据视图不含能力位；沿用选择时快照的最近一次读取结果。
                val account = ((byAccount[command.accountId] ?: invalidAccount()).account ?: invalidAccount())
                    .let { it.copy(capabilities = command.before?.capabilities ?: it.capabilities) }
                account.requireWriteResult(command.kind, command.accountId, command.revision)
                operation.result = account
                // 批量结果是提交事务写入的收据视图，不再逐项回读。
                finish(token, key, verify = key in previouslyUncertain)
                val latest = state.value.currentAccounts[command.accountId]
                if (latest?.selectableForCash != true) {
                    if (failureCode == null) failureCode = "account_unavailable"
                } else ready[command.accountId!!] = latest
            }
            if (!current(token)) return@execute
            unknownFailure?.let { throw it }
            if (failureCode != null) mutableState.value = state.value.copy(errorCode = failureCode)
            else if (ready.any { (id, account) -> account.missingCurrencies(requiredByAccount.getValue(id)).isNotEmpty() }) {
                mutableState.value = state.value.copy(errorCode = "account_changed")
            } else if (state.value.errorCode == null) onComplete(ready)
        }
    }

    // 只有本次登记完成后才允许发送。取消期间只清理新键，不能清掉先前已发出的请求。
    private suspend fun register(token: Long, commands: List<Command>, canPrepare: () -> Boolean = { true }) {
        val added = mutableListOf<Command>()
        suspend fun checkActive() {
            currentCoroutineContext().ensureActive()
            if (!current(token)) throw CancellationException("account_task_superseded")
            if (!canPrepare()) throw DomainFailure("network_unavailable", 0, FailureCategory.RECOVERABLE)
        }
        try {
            for (command in commands) {
                if (command.key in pending) continue
                checkActive()
                added += command
                recovery.add(command.key)
            }
            for (command in commands) {
                checkActive()
                if (!recovery.verify(command.key))
                    throw DomainFailure("account_recovery_unavailable", 0, FailureCategory.RECOVERABLE)
            }
            checkActive()
        } catch (failure: Exception) {
            withContext(NonCancellable) {
                for (command in added) {
                    try { recovery.complete(command.key) }
                    catch (cleanup: DomainFailure) { failure.addSuppressed(cleanup) }
                }
            }
            throw failure
        }
        for (command in added) pending[command.key] = Pending(command)
    }

    private fun begin(original: Command) = execute { token ->
        send(token, original.copy(order = ++nextStep))
    }

    fun retryOriginal(key: String) {
        if (!available()) return
        val command = pending[key]?.command ?: return
        execute { send(it, command) }
    }

    fun resolve(key: String) {
        if (key !in pending || state.value.busy) return
        execute { resolveOne(it, key) }
    }

    private suspend fun send(token: Long, command: Command, canSubmit: () -> Boolean = { true }): Boolean {
        val key = command.key
        val previous = pending[key]
        if (previous?.result != null || previous?.refused == true) return finish(token, key)
        if (previous?.uncertain == true) {
            val receipt = try { repository.accountReceiptByKey(key) }
            catch (failure: DomainFailure) {
                if (!failure.accountReceiptAbsent) throw failure
                null
            }
            if (!current(token)) return false
            if (receipt != null) {
                previous.confirm(receipt)
                return finish(token, key)
            }
        }
        register(token, listOf(command))
        val operation = pending.getValue(key)
        publish()
        if (!canSubmit()) {
            command.accountId?.let { failUndo(it, "network_unavailable") }
            return false
        }
        val firstAttempt = !operation.uncertain
        operation.uncertain = true
        val result = try {
            when (command.kind) {
                "account_create" -> repository.createAccount(command.name!!, command.type!!, command.currencies!!, key)
                "account_update" -> repository.updateAccount(command.accountId!!, command.revision!!, command.patch!!, key)
                "account_delete" -> repository.deleteAccount(command.accountId!!, command.revision!!, key)
                else -> invalidAccount()
            }.requireWriteResult(command.kind, command.accountId, command.revision)
        } catch (failure: DomainFailure) {
            if (!current(token)) return false
            if (failure.rejectsAccountWrite(firstAttempt)) {
                operation.refused = true
                if (command.undo != null) failUndo(command.accountId!!, failure.code)
                if (failure.code == "account_changed") chains[command.accountId]?.blocked = true
                finish(token, key)
            }
            if (failure.category == FailureCategory.UNKNOWN || failure.code == "internal_error") throw failure
            if (current(token)) mutableState.value = state.value.copy(errorCode = failure.code)
            return false
        }
        if (!current(token)) return false
        operation.result = result
        return finish(token, key)
    }

    private suspend fun resolveOne(token: Long, key: String): Boolean {
        val operation = pending[key] ?: return false
        if (operation.result == null && !operation.refused) {
            val receipt = repository.accountReceiptByKey(key)
            if (!current(token)) return false
            operation.confirm(receipt)
        }
        return finish(token, key)
    }

    private fun Pending.confirm(receipt: ImportReceipt) {
        result = receipt.requireAccountResult(command?.kind, command?.accountId, command?.revision)
        recoveredCreation = trackRecoveredCreation && receipt.operationKind == "account_create"
    }

    private suspend fun finish(token: Long, key: String, verify: Boolean = true): Boolean {
        val operation = pending[key] ?: return false
        val result = operation.result
        if (result != null) {
            if (!operation.proofApplied) {
                operation.command?.let { applyProof(it, result) }
                operation.proofApplied = true
                publish()
            }
            if (result.deleted) {
                mutableState.value = state.value.copy(currentAccounts = state.value.currentAccounts - result.accountId,
                    accounts = state.value.accounts.filterNot { it.id == result.accountId })
            } else if (!verify) {
                adoptCurrent(token, result, result.accountId)
            } else {
                try { adoptCurrent(token, repository.account(result.accountId), result.accountId) }
                catch (failure: DomainFailure) {
                    if (failure.code != "account_not_found" || failure.status != 404) throw failure
                    if (!current(token)) return false
                    chains.remove(result.accountId)
                    mutableState.value = state.value.copy(currentAccounts = state.value.currentAccounts - result.accountId,
                        accounts = state.value.accounts.filterNot { it.id == result.accountId })
                }
            }
            if (!current(token)) return false
        }
        recovery.complete(key)
        if (!current(token)) return false
        pending.remove(key)
        if (result != null && result.accountId in state.value.currentAccounts &&
            (operation.command?.kind == "account_create" || operation.recoveredCreation)) {
            mutableState.value = state.value.copy(createdAccountId = result.accountId)
        }
        publish()
        return !operation.refused
    }

    private fun applyProof(command: Command, result: ImportAccount) {
        val id = result.accountId
        val chain = chains[id]
        if (command.undo == null) {
            if (chain == null) chains[id] = Chain(mutableListOf(Step(command.order, command.before, result)), result.revision)
            else {
                if (command.revision != chain.revision) chain.blocked = true
                chain.steps += Step(command.order, command.before, result); chain.revision = result.revision
            }
        } else if (chain != null) {
            chain.revision = result.revision
            if (command.undo != AccountUndo.DEACTIVATE) chain.steps.removeAt(chain.steps.lastIndex)
            if (chain.steps.isEmpty()) chains.remove(id)
        }
    }

    fun undo(canSubmit: () -> Boolean = { true }) {
        if (!available()) return
        if (!canSubmit()) { mutableState.value = state.value.copy(errorCode = "network_unavailable"); return }
        execute { token ->
            val paused = mutableSetOf<String>()
            while (current(token)) {
                val (id, chain) = chains.entries.asSequence()
                    .filterNot { it.key in paused }
                    .maxByOrNull { it.value.steps.last().order } ?: break
                try {
                    if (pending.values.any { it.command == null || it.command.accountId == id })
                        throw DomainFailure("account_result_unknown", 409, FailureCategory.RECOVERABLE)
                    if (chain.blocked) throw DomainFailure("account_changed", 409, FailureCategory.RECOVERABLE)
                    val account = repository.account(id)
                    if (!current(token)) return@execute
                    if (!canSubmit()) {
                        failUndo(id, "network_unavailable")
                        break
                    }
                    adoptCurrent(token, account, id)
                    val step = chain.steps.last()
                    val undo = account.reversal(step.before, step.after, chain.revision)
                    val kind = if (undo.action == AccountUndo.DELETE) "account_delete" else "account_update"
                    val command = Command(newKey(), kind, id, account.revision, patch = undo.patch, undo = undo.action)
                    val succeeded = send(token, command, canSubmit)
                    if (!current(token)) return@execute
                    if (succeeded) mutableState.value = state.value.copy(undoFailures = state.value.undoFailures - id)
                    else paused += id
                } catch (failure: DomainFailure) {
                    if (!current(token)) return@execute
                    if (failure.category == FailureCategory.UNKNOWN || failure.code == "internal_error") throw failure
                    if (failure.code == "account_changed") chain.blocked = true
                    failUndo(id, failure.code)
                    paused += id
                }
            }
        }
    }

    private fun freeze(value: StructuredValue): StructuredValue = when (value) {
        is StructuredObject -> StructuredObject(value.fields.mapValues { freeze(it.value) })
        is StructuredArray -> StructuredArray(value.values.map(::freeze))
        else -> value
    }

    private fun absorbKeys(keys: List<String>) {
        for (key in keys) if (pending.size < 64 && key !in pending) pending[key] = Pending(null)
    }
    private suspend fun absorbRemaining(token: Long) {
        val keys = recovery.keys()
        if (current(token)) { absorbKeys(keys); publish() }
    }

    private fun List<Account>.directoryItems() =
        map { ImportAccountListItem(it.id.toString(), it.name, it.type, it.active, it.currencies) }

    private fun loadAccounts(token: Long, accounts: List<ImportAccountListItem>) {
        if (accounts.any { it.id.toLongOrNull()?.let { id -> id > 0 } != true }) invalidAccount()
        if (current(token)) mutableState.value = state.value.copy(accounts = accounts)
    }
    private fun adoptCurrent(token: Long, account: ImportAccount, expectedId: String) {
        if (!current(token)) return
        if (account.accountId != expectedId || account.accountId.toLongOrNull()?.let { it > 0 } != true || account.revision <= 0) invalidAccount()
        mutableState.value = if (account.deleted) state.value.copy(currentAccounts = state.value.currentAccounts - expectedId,
            accounts = state.value.accounts.filterNot { it.id == expectedId })
        else state.value.copy(currentAccounts = state.value.currentAccounts + (expectedId to account),
            accounts = state.value.accounts.filterNot { it.id == expectedId } + ImportAccountListItem(account.accountId, account.name, account.type, account.active, account.currencies))
    }
    private fun publish() {
        mutableState.value = state.value.copy(
            pendingKeys = pending.keys.toList(),
            changedAccountIds = chains.keys.toSet(),
            pendingCreation = pending.values.firstNotNullOfOrNull { it.command?.creationInput() },
        )
    }
    private fun failUndo(id: String, code: String) { mutableState.value = state.value.copy(undoFailures = state.value.undoFailures + (id to code)) }
    private fun available() = state.value.ready && !state.value.busy && state.value.internalFailure == null
    private fun current(token: Long) = generation == token
    private fun execute(action: suspend (Long) -> Unit) {
        if (state.value.busy) return
        val token = generation
        mutableState.value = state.value.copy(busy = true, errorCode = null, verifiedWithoutWrite = false)
        job = viewModelScope.launch {
            try { action(token) }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (cause: Exception) {
                if (current(token)) {
                    val internal = cause !is DomainFailure || cause.category == FailureCategory.UNKNOWN || cause.code == "internal_error"
                    mutableState.value = state.value.copy(errorCode = safeCode(cause), internalFailure = cause.takeIf { internal })
                    if (internal) com.finance.tracker.core.createDiagnosticLogger().record(com.finance.tracker.core.DiagnosticFeature.CASH_IMPORT,
                        com.finance.tracker.core.DiagnosticAction.MAP_ACCOUNTS, "unknown_error", null, cause::class.simpleName)
                }
            }
            finally { if (current(token)) { publish(); mutableState.value = state.value.copy(busy = false) } }
        }
    }
    private fun safeCode(cause: Exception) = (cause as? DomainFailure)?.code ?: "unknown_error"
    private fun invalidAccount(): Nothing = throw IllegalStateException("account_result_invalid")
}
