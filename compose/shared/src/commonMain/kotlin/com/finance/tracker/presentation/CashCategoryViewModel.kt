package com.finance.tracker.presentation

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.finance.tracker.core.DiagnosticAction
import com.finance.tracker.core.DiagnosticFeature
import com.finance.tracker.core.DiagnosticLogger
import com.finance.tracker.core.NoOpDiagnosticLogger
import com.finance.tracker.domain.CashCategory
import com.finance.tracker.domain.CashCategoryDeleteImpact
import com.finance.tracker.domain.CashCategoryDirectory
import com.finance.tracker.domain.CashCategoryRepository
import com.finance.tracker.domain.DeleteCashCategoryUseCase
import com.finance.tracker.domain.DomainFailure
import com.finance.tracker.domain.FailureCategory
import com.finance.tracker.domain.SaveCashCategoryUseCase
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

data class CashCategoryDraft(
    val id: String?,
    val name: String,
    val description: String,
    val parentId: String?,
)

data class CashCategoryUiState(
    val directory: CashCategoryDirectory? = null,
    val refreshRequired: Boolean = false,
    val loading: Boolean = true,
    val loadingDeleteImpact: Boolean = false,
    val errorCode: String? = null,
    val search: String = "",
    val draft: CashCategoryDraft? = null,
    val busy: Boolean = false,
    val editorErrorCode: String? = null,
    val deleting: CashCategory? = null,
    val deleteImpact: CashCategoryDeleteImpact? = null,
    val deleteFailure: ActionFailure? = null,
)

class CashCategoryViewModel(
    private val repository: CashCategoryRepository,
    private val saveCategory: SaveCashCategoryUseCase = SaveCashCategoryUseCase(repository),
    private val deleteCategory: DeleteCashCategoryUseCase = DeleteCashCategoryUseCase(repository),
    private val diagnostics: DiagnosticLogger = NoOpDiagnosticLogger,
    private val refreshFactsForReview: suspend () -> Unit = {
        throw DomainFailure("projection.unavailable", 503, FailureCategory.RECOVERABLE)
    },
) : ViewModel() {
    private val mutableState = MutableStateFlow(CashCategoryUiState())
    val state: StateFlow<CashCategoryUiState> = mutableState.asStateFlow()

    fun load() = loadDirectory(verifyDeletion = false)

    fun verifyDeletion() = loadDirectory(verifyDeletion = true)

    private fun loadDirectory(verifyDeletion: Boolean) {
        if (verifyDeletion && (state.value.loading || state.value.busy || state.value.loadingDeleteImpact)) return
        viewModelScope.launch {
            mutableState.value = mutableState.value.copy(loading = true, errorCode = null)
            try {
                if (verifyDeletion) refreshFactsForReview()
                val directory = repository.fetchCashCategories()
                val current = mutableState.value
                mutableState.value = current.copy(
                    directory = directory,
                    refreshRequired = false,
                    editorErrorCode = if (current.refreshRequired) null else current.editorErrorCode,
                    loading = false,
                    deleteFailure = if (!verifyDeletion) current.deleteFailure else current.deleteFailure.afterRefreshingFacts(),
                    deleting = current.deleting.takeUnless { verifyDeletion },
                    deleteImpact = current.deleteImpact.takeUnless { verifyDeletion },
                )
            } catch (cause: CancellationException) {
                throw cause
            } catch (cause: Throwable) {
                cause.recordDiagnosticFailure(diagnostics, DiagnosticFeature.CASH_CATEGORIES, DiagnosticAction.LOAD)
                mutableState.value = mutableState.value.copy(loading = false, refreshRequired = true, errorCode = cause.safeErrorCode())
            }
        }
    }

    fun setSearch(value: String) {
        mutableState.value = mutableState.value.copy(search = value)
    }

    fun startCreate() {
        mutableState.value = mutableState.value.copy(
            draft = CashCategoryDraft(id = null, name = "", description = "", parentId = null),
            editorErrorCode = null,
        )
    }

    fun startChild(parentId: String) {
        mutableState.value = mutableState.value.copy(
            draft = CashCategoryDraft(id = null, name = "", description = "", parentId = parentId),
            editorErrorCode = null,
        )
    }

    fun edit(category: CashCategory) {
        mutableState.value = mutableState.value.copy(
            draft = CashCategoryDraft(category.id, category.name, category.description.orEmpty(), category.parentId),
            editorErrorCode = null,
        )
    }

    fun updateDraft(draft: CashCategoryDraft) {
        mutableState.value = mutableState.value.copy(draft = draft, editorErrorCode = null)
    }

    fun cancelEditor() {
        mutableState.value = mutableState.value.copy(draft = null, editorErrorCode = null)
    }

    fun save(canWrite: Boolean) {
        val current = mutableState.value
        val draft = current.draft ?: return
        if (!canWrite || current.busy || current.refreshRequired || current.loading || current.loadingDeleteImpact) return
        viewModelScope.launch {
            mutableState.value = mutableState.value.copy(busy = true, editorErrorCode = null, errorCode = null)
            try {
                val directory = current.directory ?: repository.fetchCashCategories()
                saveCategory(
                    id = draft.id,
                    name = draft.name,
                    parentId = draft.parentId,
                    description = draft.description,
                    expectedRevision = directory.revision.toLong(),
                )
                mutableState.value = mutableState.value.copy(draft = null, editorErrorCode = null)
                reloadAfterWrite()
            } catch (cause: CancellationException) {
                throw cause
            } catch (cause: Throwable) {
                cause.recordDiagnosticFailure(diagnostics, DiagnosticFeature.CASH_CATEGORIES, DiagnosticAction.UPDATE)
                val error = cause.safeErrorCode()
                if (error == "category.revision_conflict") reloadAfterWrite()
                mutableState.value = mutableState.value.copy(editorErrorCode = error)
            } finally {
                mutableState.value = mutableState.value.copy(busy = false)
            }
        }
    }

    private suspend fun reloadAfterWrite() {
        try {
            val directory = repository.fetchCashCategories()
            mutableState.value = mutableState.value.copy(directory = directory, loading = false)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Throwable) {
            failure.recordDiagnosticFailure(diagnostics, DiagnosticFeature.CASH_CATEGORIES, DiagnosticAction.LOAD)
            mutableState.value = mutableState.value.copy(refreshRequired = true, loading = false, errorCode = failure.safeErrorCode())
        }
    }

    fun move(category: CashCategory, direction: String, canWrite: Boolean, targetId: String? = null) {
        val current = mutableState.value
        if (!canWrite || current.busy || current.refreshRequired || current.loading || current.loadingDeleteImpact) return
        viewModelScope.launch {
            mutableState.value = mutableState.value.copy(busy = true, errorCode = null)
            try {
                val directory = current.directory ?: repository.fetchCashCategories()
                repository.reorderCashCategory(category.id, direction, directory.revision, targetId)
                reloadAfterWrite()
            } catch (cause: CancellationException) {
                throw cause
            } catch (cause: Throwable) {
                cause.recordDiagnosticFailure(diagnostics, DiagnosticFeature.CASH_CATEGORIES, DiagnosticAction.UPDATE)
                val error = cause.safeErrorCode()
                if (error == "category.revision_conflict") reloadAfterWrite()
                if (!state.value.refreshRequired) mutableState.value = mutableState.value.copy(errorCode = error)
            } finally {
                mutableState.value = mutableState.value.copy(busy = false)
            }
        }
    }

    private suspend fun refreshStaleDeletion() {
        mutableState.value = mutableState.value.copy(
            deleting = null, deleteImpact = null, deleteFailure = null,
            loadingDeleteImpact = false, loading = true, errorCode = null,
        )
        reloadAfterWrite()
        if (!state.value.refreshRequired) {
            mutableState.value = state.value.copy(
                deleteFailure = ActionFailure("category_delete_changed", ActionFailurePresentation.SHORT),
            )
        }
    }

    fun requestDelete(category: CashCategory, canWrite: Boolean) {
        val current = mutableState.value
        if (!canWrite || current.busy || current.refreshRequired || current.loading || current.loadingDeleteImpact || current.deleteFailure?.unknown == true) return
        viewModelScope.launch {
            mutableState.value = mutableState.value.copy(
                loadingDeleteImpact = true,
                deleteFailure = null,
                errorCode = null,
            )
            try {
                val impact = repository.fetchCashCategoryDeletionImpact(category.id)
                val directory = mutableState.value.directory
                if (impact.categoryId != category.id || impact.revision != current.directory?.revision ||
                    directory?.revision != impact.revision || category !in directory.items) {
                    refreshStaleDeletion()
                    return@launch
                }
                mutableState.value = mutableState.value.copy(
                    deleting = category,
                    deleteImpact = impact,
                    loadingDeleteImpact = false,
                )
            } catch (cause: CancellationException) {
                throw cause
            } catch (cause: Throwable) {
                cause.recordDiagnosticFailure(diagnostics, DiagnosticFeature.CASH_CATEGORIES, DiagnosticAction.LOAD_DETAILS)
                if (cause is DomainFailure && cause.code in setOf("category.not_found", "category_not_found")) {
                    refreshStaleDeletion()
                    return@launch
                }
                mutableState.value = mutableState.value.copy(
                    loadingDeleteImpact = false,
                    deleteFailure = cause.readActionFailure(),
                )
            }
        }
    }

    fun confirmDelete(canWrite: Boolean) {
        val current = mutableState.value
        val category = current.deleting ?: return
        val impact = current.deleteImpact ?: return
        if (!canWrite || current.busy || current.refreshRequired || current.loading || current.loadingDeleteImpact || current.deleteFailure?.short == false || impact.childCount > 0) return
        viewModelScope.launch {
            mutableState.value = mutableState.value.copy(busy = true, deleteFailure = null)
            try {
                deleteCategory(category, impact)
                mutableState.value = mutableState.value.copy(
                    draft = null, deleting = null, deleteImpact = null, deleteFailure = null,
                )
                load()
            } catch (cause: CancellationException) {
                throw cause
            } catch (cause: Throwable) {
                cause.recordDiagnosticFailure(diagnostics, DiagnosticFeature.CASH_CATEGORIES, DiagnosticAction.DELETE)
                val failure = cause.writeActionFailure()
                if (!failure.unknown && failure.code in setOf("category.revision_conflict", "category_not_found")) {
                    refreshStaleDeletion()
                    return@launch
                }
                mutableState.value = mutableState.value.copy(deleteFailure = failure)
                if (failure.unknown || failure.code in setOf("category.not_found", "category.has_children")) {
                    mutableState.value = mutableState.value.copy(busy = false)
                    verifyDeletion()
                }
            } finally {
                mutableState.value = mutableState.value.copy(busy = false)
            }
        }
    }

    fun dismissDelete() {
        val current = mutableState.value
        mutableState.value = current.copy(deleting = null, deleteImpact = null)
    }

    fun consumeDeleteNotice(failure: ActionFailure) {
        val current = mutableState.value
        if (current.deleteFailure === failure && failure.short) {
            mutableState.value = current.copy(deleteFailure = null)
        }
    }
}

private fun Throwable.safeErrorCode(): String = when (this) {
    is DomainFailure -> if (category == FailureCategory.RECOVERABLE) code else "unknown_error"
    else -> "unknown_error"
}
