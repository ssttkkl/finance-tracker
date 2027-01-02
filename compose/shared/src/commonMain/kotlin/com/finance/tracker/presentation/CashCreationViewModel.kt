package com.finance.tracker.presentation

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.finance.tracker.core.DiagnosticAction
import com.finance.tracker.core.DiagnosticFeature
import com.finance.tracker.core.DiagnosticLogger
import com.finance.tracker.core.NoOpDiagnosticLogger
import com.finance.tracker.domain.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlin.random.Random

data class CashCreationState(val draft: CashCreationDraft? = null, val baseline: CashCreationDraft? = null,
    val busy: Boolean = false, val errorCode: String? = null, val unknown: Boolean = false, val savedRevision: Int = 0,
    val canResumeSave: Boolean = false, val visible: Boolean = false,
    val fieldErrors: List<CashFormError> = emptyList()) {
    val dirty: Boolean get() {
        val current = draft ?: return baseline != null
        val original = baseline ?: return true
        return current.transfer != original.transfer ||
            current.ordinary.values - "record_type" != original.ordinary.values - "record_type"
    }
}
class CashCreationViewModel(private val repository: CashCreationRepository, private val workspaceId: String?,
    private val principalEmail: String,
    private val diagnostics: DiagnosticLogger = NoOpDiagnosticLogger,
) : ViewModel() {
    private var original: CashCreationRequest.Pending? = null
    private val mutableState = MutableStateFlow(CashCreationState())
    val state = mutableState.asStateFlow()
    fun open(accounts: List<Account>, occurredAt: String) {
        if (state.value.busy) return
        if (state.value.draft != null) {
            mutableState.value = state.value.copy(visible = true)
            return
        }
        val active = accounts.filter { it.active }
        val from = active.firstOrNull(); val to = active.firstOrNull { it.id != from?.id }
        val draft = CashCreationDraft(CashOrdinaryInput(mapOf("amount" to "", "currency" to from?.currencies?.firstOrNull().orEmpty(),
            "occurred_at" to occurredAt, "account_id" to from?.id?.toString().orEmpty(), "record_type" to "consumption",
            "record_subtype" to "", "category_id" to "", "counterparty" to "", "counterparty_account" to "",
            "counterparty_account_attrs" to "", "note" to "")),
            CashTransferInput(from?.id?.toString().orEmpty(), to?.id?.toString().orEmpty(), from?.currencies?.firstOrNull().orEmpty(),
                to?.currencies?.firstOrNull().orEmpty(), occurredAt = occurredAt))
        val durable = repository.supportsRecovery && workspaceId != null
        mutableState.value = state.value.copy(draft = draft, baseline = draft, errorCode = null, unknown = false, visible = true,
            busy = durable, fieldErrors = emptyList())
        if (durable) viewModelScope.launch {
            try {
                val saved = repository.pending(requireNotNull(workspaceId), principalEmail)
                if (saved == null) mutableState.value = state.value.copy(busy = false)
                else {
                    original = saved
                    mutableState.value = state.value.copy(draft = saved.draft, baseline = saved.draft,
                        busy = false, unknown = true, canResumeSave = true)
                }
            } catch (cancelled: CancellationException) {
                mutableState.value = state.value.copy(busy = false)
                throw cancelled
            } catch (failure: Exception) {
                mutableState.value = state.value.copy(busy = false, unknown = true, canResumeSave = false,
                    errorCode = (failure as? DomainFailure)?.code ?: "request_failed")
            }
        }
    }
    fun update(draft: CashCreationDraft) {
        if (state.value.busy || state.value.unknown || state.value.draft == null) return
        mutableState.value = state.value.copy(draft = draft, errorCode = null)
    }
    fun selectCreatedAccount(account: Account) {
        val draft = state.value.draft ?: return
        val id = account.id.toString()
        val currency = account.currencies.orEmpty().firstOrNull().orEmpty()
        val transfer = draft.transfer
        val nextTransfer = when {
            transfer.fromAccountId.isEmpty() -> transfer.copy(fromAccountId = id, fromCurrency = currency)
            transfer.toAccountId.isEmpty() && transfer.fromAccountId != id -> transfer.copy(toAccountId = id, toCurrency = currency)
            else -> transfer
        }
        update(draft.copy(ordinary = CashOrdinaryInput(draft.ordinary.values + mapOf("account_id" to id, "currency" to currency)),
            transfer = nextTransfer))
    }

    fun close(): Boolean {
        if (state.value.busy) return false
        if (state.value.canResumeSave) {
            mutableState.value = state.value.copy(visible = false)
            return true
        }
        original = null
        mutableState.value = CashCreationState(savedRevision = state.value.savedRevision)
        return true
    }
    fun save(accounts: List<Account>, timeZoneId: String) {
        val draft = state.value.draft ?: return
        if (state.value.busy || state.value.unknown && !state.value.canResumeSave) return
        val workspace = workspaceId ?: return
        val recoverable = repository.supportsRecovery
        val transfer = draft.mode == CashCreationMode.TRANSFER
        val split = draft.ordinary.values["cash_granularity"] == "aggregate"
        if (original == null) {
            val preflight = if (transfer) validateCashTransferCreation(draft.transfer, accounts, timeZoneId)
                else validateCashOrdinaryCreation(draft.ordinary, accounts, timeZoneId)
            if (preflight.isNotEmpty()) {
                mutableState.value = state.value.copy(fieldErrors = preflight, errorCode = null)
                return
            }
        }
        val command = original ?: try {
            val input = if (draft.mode == CashCreationMode.ORDINARY) cashOrdinaryCreation(draft.ordinary, accounts, timeZoneId)
                else cashTransferCreation(draft.transfer, accounts, timeZoneId)
            val accountIds = if (draft.mode == CashCreationMode.ORDINARY) listOf(draft.ordinary.values.getValue("account_id"))
                else listOf(draft.transfer.fromAccountId, draft.transfer.toAccountId)
            val key = Random.nextBytes(24).toHexString()
            CashCreationRequest.New(key, draft, input, accountIds)
        } catch (failure: DomainFailure) {
            val mapped = cashFieldErrorKeyFor(failure.code, transfer, split)
            mutableState.value = state.value.copy(
                fieldErrors = mapped?.let { listOf(CashFormError(it.field, it.messageKey)) }.orEmpty(),
                errorCode = failure.code.takeIf { mapped == null },
            )
            return
        }
        mutableState.value = state.value.copy(busy = true, errorCode = null, fieldErrors = emptyList())
        viewModelScope.launch {
            try {
                repository.save(command, workspace, principalEmail)
            } catch (cancelled: CancellationException) {
                if (recoverable) original = CashCreationRequest.Pending(command.id, draft)
                mutableState.value = state.value.copy(busy = false, unknown = recoverable, canResumeSave = recoverable)
                throw cancelled
            } catch (failure: Exception) {
                val known = failure as? DomainFailure
                val unknown = known == null || known.commitState != "not_committed" && (
                    recoverable || known.commitState == "unknown" || known.status == 0 || known.status == 408 ||
                        known.status >= 500 || known.status in 200..299
                    )
                val canResume = recoverable && unknown && known?.code != "operation_conflict"
                original = if (canResume) CashCreationRequest.Pending(command.id, draft) else null
                val mapped = known?.let { cashFieldErrorKeyFor(it.code, transfer, split) }
                mutableState.value = state.value.copy(busy = false, unknown = unknown, canResumeSave = canResume,
                    fieldErrors = mapped?.let { listOf(CashFormError(it.field, it.messageKey)) }.orEmpty(),
                    errorCode = (known?.code ?: "request_failed").takeIf { mapped == null })
                return@launch
            }
            original = null
            mutableState.value = CashCreationState(savedRevision = state.value.savedRevision + 1)
            if (recoverable) {
                try {
                    repository.acknowledgeRecovery(command.id, workspace, principalEmail)
                } catch (failure: DomainFailure) {
                    failure.recordDiagnosticFailure(diagnostics, DiagnosticFeature.CASH_LEDGER, DiagnosticAction.CREATE)
                }
            }
        }
    }
}
