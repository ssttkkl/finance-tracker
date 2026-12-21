package com.finance.tracker.data

import com.finance.tracker.business.contracts.OnlineImportContextDto
import com.finance.tracker.core.getLocalTimeZoneId
import com.finance.tracker.domain.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

internal class OnlineImportPreparation(
    private val operations: CashBusinessOperations,
    private val timezone: () -> String = ::getLocalTimeZoneId,
) : CashImportPreparation {
    private val mutex = Mutex()
    private class Task(val id: String) {
        var revision = 0L
        var lastView: OnlineImportContextDto? = null
        val displayed = mutableMapOf<String, ImportProjectedItem>()
        var names = emptyMap<String, String>()
        var planId: String? = null
        var summary: ImportPlan? = null
    }
    private var creation = 0L
    private val reads = mutableMapOf<Any, String>()
    private var active: Task? = null

    private fun reject(code: String = "plan_changed", status: Int = 409): Nothing =
        throw DomainFailure(code, status, FailureCategory.RECOVERABLE)

    private suspend fun <T> online(write: Boolean = false, call: suspend FinanceApiClient.() -> T): T =
        try {
            operations.run(write) { api, _ -> api.call() }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            val mapped = failure.toDomainFailure()
            if (mapped.category == FailureCategory.UNKNOWN && failure !is ApiFailure) throw failure
            throw mapped
        }

    private suspend fun read(id: String): Pair<Task, OnlineImportContextDto> {
        val request = Any()
        mutex.withLock {
            if (active?.id?.let { it != id } == true) reject("session_changed")
            reads[request] = id
        }
        try {
            val view = online { readOnlineImport(id) }
            return mutex.withLock {
                if (request !in reads) reject("session_changed")
                val current = active ?: Task(id).also { active = it }
                if (current.id != id) reject("session_changed")
                current to view
            }
        } finally {
            withContext(NonCancellable) { mutex.withLock { reads.remove(request) } }
        }
    }

    private suspend fun accept(
        task: Task, view: OnlineImportContextDto, upload: ImportUpload? = null,
    ): ImportContext = mutex.withLock {
        if (active !== task || view.sessionId != task.id) reject("session_changed")
        if (upload != null) {
            val name = upload.file.name.substringAfterLast('/').substringAfterLast('\\')
            task.names = task.names + (upload.clientFileRef to name)
        }
        if (view.sessionRevision >= task.revision) {
            task.revision = view.sessionRevision
            if (view.lastPlanId != task.planId) {
                task.summary = null
                task.displayed.clear()
            }
            task.planId = view.lastPlanId
            task.lastView = view
        }
        val latest = task.lastView ?: reject("session_changed")
        task.names = task.names.filterKeys { key -> latest.files.any { it.clientFileRef == key } }
        latest.toOnlineImportContext(task.names)
    }

    override suspend fun createSession(): ImportContext {
        val started = mutex.withLock { ++creation }
        val view = online(true) { createOnlineImport() }
        val task = Task(view.sessionId)
        mutex.withLock {
            if (started != creation) reject("session_changed")
            reads.clear()
            active = task
        }
        return accept(task, view)
    }

    override suspend fun context(sessionId: String): ImportContext {
        val (task, view) = read(sessionId)
        return accept(task, view)
    }

    override suspend fun uploadToSession(
        sessionId: String, files: List<ImportUpload>, replacingFileRef: String?,
        onContext: suspend (ImportContext) -> Unit,
    ) = sendFiles(files, sessionId, null, replacingFileRef, onContext)

    override suspend fun upload(
        files: List<ImportUpload>, context: ImportContext?, replacingFileRef: String?,
        onContext: suspend (ImportContext) -> Unit,
    ): ImportUploadBatch {
        if (context != null && context.origin != ImportContextOrigin.REMOTE) reject("import_payload_invalid", 422)
        return sendFiles(files, context?.sessionId, context?.revision, replacingFileRef, onContext)
    }

    private suspend fun sendFiles(
        files: List<ImportUpload>, id: String?, revision: Long?, replacingFileRef: String?,
        onContext: suspend (ImportContext) -> Unit,
    ): ImportUploadBatch {
        val inputs = files.toList()
        if (inputs.size !in 1..20 || inputs.distinctBy { it.clientFileRef }.size != inputs.size ||
            replacingFileRef != null && (id == null || inputs.size != 1)) reject("import_payload_invalid", 422)
        val sessionId = id ?: createSession().also { onContext(it) }.sessionId
        val (task, current) = read(sessionId)
        accept(task, current)
        var view = current
        if (replacingFileRef != null && revision != null && view.sessionRevision != revision) reject("session_changed")
        val failures = mutableListOf<ImportLocalFileFailure>()
        suspend fun result(interruption: ImportUploadInterruption? = null) = mutex.withLock {
            if (active !== task) reject("session_changed")
            val latest = task.lastView ?: reject("session_changed")
            ImportUploadBatch(latest.toOnlineImportContext(task.names), failures.toList(), interruption)
        }
        for ((index, file) in inputs.withIndex()) {
            val input = CashImportUploadInput(file.clientFileRef, localImportFileSource(file.file), file.password, file.sourceHint)
            view = try {
                online(true) { uploadOnlineImportFile(view, input, replacingFileRef) }
            } catch (failure: LocalImportFileReadFailure) {
                failures += ImportLocalFileFailure(file.clientFileRef, "import_file_read_failed")
                continue
            } catch (failure: DomainFailure) {
                if (failure.status == 0 && failure.code in localFileInputFailures) {
                    failures += ImportLocalFileFailure(file.clientFileRef, failure.code)
                    continue
                }
                if (failure.status == 401 || failure.category == FailureCategory.UNKNOWN) throw failure
                return result(ImportUploadInterruption(failure.code, failure.status,
                    failure.receiptId, inputs.drop(index).map { it.clientFileRef }, failure.diagnostic))
            }
            onContext(accept(task, view, file))
        }
        return result()
    }

    override suspend fun removeFile(sessionId: String, fileRef: String, revision: Long): ImportContext {
        val (task, current) = read(sessionId)
        if (current.sessionRevision != revision) reject("session_changed")
        val view = online(true) { removeOnlineImportFile(current, fileRef) }
        return accept(task, view)
    }

    override suspend fun cancel(sessionId: String): ImportContext {
        val closed = try {
            online(true) { finishOnlineImport(sessionId, null) } as OnlineImportExit.Closed
        } catch (failure: DomainFailure) {
            val missing = failure.status == 404 && failure.code == "import_batch_not_found"
            val expired = failure.status == 410 && failure.code == "import_batch_expired"
            if (!missing && !expired) throw failure
            null
        }
        mutex.withLock {
            reads.entries.removeAll { it.value == sessionId }
            if (active?.id == sessionId) active = null
        }
        return ImportContext(sessionId, closed?.session?.sessionRevision, null, "cancelled", emptyList(), emptyList(),
            null, null, false, null)
    }

    private suspend fun remember(task: Task, plan: ImportPlan): ImportPlan = mutex.withLock {
        if (active !== task || plan.sessionRevision < task.revision) reject()
        task.revision = plan.sessionRevision
        task.lastView = null
        if (task.planId != plan.planId) task.displayed.clear()
        task.displayed.putAll(plan.items.associateBy { it.itemId })
        task.planId = plan.planId
        task.summary = plan.copy(items = emptyList(), monthlySummaries = emptyMap())
        plan
    }

    override suspend fun preview(sessionId: String, revision: Long, previousPlanId: String?, choices: ImportChoiceSet): ImportPlan {
        val (task, view) = read(sessionId)
        val names = mutex.withLock { task.names }
        val result = online(true) {
            if (view.sessionRevision != revision || view.lastPlanId != previousPlanId) reject()
            previewOnlineImport(view, choices, timezone(), names, replaceEntryChoices = true, replaceRowChoices = true)
        }
        return remember(task, result)
    }

    private suspend fun owner(planId: String) = mutex.withLock { active?.takeIf { it.planId == planId } ?: reject() }

    internal suspend fun reference(planId: String): Pair<String, Long> = mutex.withLock {
        val current = active?.takeIf { it.planId == planId } ?: reject()
        current.id to current.revision
    }

    override suspend fun plan(planId: String): ImportPlan {
        val task = owner(planId)
        val names = mutex.withLock { task.names }
        return remember(task, online {
            val view = readOnlineImport(task.id)
            if (view.lastPlanId != planId) reject()
            openOnlineImportPlan(view, timezone(), names)
        })
    }

    private suspend fun <T> page(
        planId: String, publish: Task.(T) -> Unit = {}, request: suspend FinanceApiClient.(ImportPlan) -> T,
    ): T {
        val task = owner(planId)
        val current = mutex.withLock { task.summary?.takeIf { it.planId == planId } } ?: plan(planId)
        val result = online { request(current) }
        return mutex.withLock {
            if (active !== task || task.planId != planId) reject()
            task.publish(result)
            result
        }
    }

    override suspend fun items(planId: String, cursor: String?, limit: Int, confirmationStatus: String, startIndex: Int?) =
        page<ImportItemPage>(planId, { page ->
            displayed.putAll(page.items.associateBy { it.itemId })
        }) { onlineImportItems(it, cursor, limit, confirmationStatus, startIndex) }

    override suspend fun item(planId: String, itemId: String): ImportItemDetail {
        val task = owner(planId)
        val selected = mutex.withLock { task.displayed[itemId] } ?: reject("plan_item_not_found", 404)
        return page(planId) { onlineImportDetail(it, selected) }
    }

    override suspend fun processing(planId: String, cursor: String?, limit: Int) =
        page(planId) { onlineImportProcessing(it, cursor, limit) }
}
