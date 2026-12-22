package com.finance.tracker.data

import com.finance.tracker.domain.*
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

internal class OnlineAssistantSession(private val workspace: LedgerAssistantWorkspace) : AssistantSession {
    override val canWrite get() = workspace.canWrite

    override suspend fun draftCatalog() = domainCall {
        val catalog = workspace.draftCatalog()
        val options = catalog.options.toDomain()
        AssistantCatalog(
            catalog.accounts.map { Account(it.id, it.name, it.type, it.active, it.currencies) },
            catalog.categories.toDomain().items,
            options.copy(recordTypes = options.recordTypes.filter { it.value == "consumption" || it.value == "income" }),
        )
    }

    override suspend fun load() = domainCall { workspace.load().map { it.toDomain() } }
    override suspend fun create() = domainCall { workspace.create().id }
    override suspend fun pin(id: String, pinned: Boolean) = domainCall { workspace.pin(id, pinned)?.toDomain() }
    override suspend fun rename(id: String, title: String) = domainCall { workspace.rename(id, title)?.toDomain() }
    override suspend fun delete(id: String) = domainCall { workspace.delete(id) }
    override suspend fun purgeExpiredSkillFiles() { domainCall { workspace.purgeExpiredSkillFiles() } }
    override suspend fun readAttachment(conversationId: String, id: String) =
        domainCall { workspace.readAttachment(conversationId, id) }

    override suspend fun send(id: String, input: String, onUpdate: (AssistantConversation) -> Unit) = domainCall {
        workspace.send(id, input) { onUpdate(it.toDomain()) }.toDomain()
    }

    override suspend fun retry(id: String, messageId: String, onUpdate: (AssistantConversation) -> Unit) = domainCall {
        workspace.retry(id, messageId) { onUpdate(it.toDomain()) }.toDomain()
    }

    override suspend fun edit(
        id: String, callId: String, fields: Map<String, String>, editRevision: Long, isCurrent: () -> Boolean,
    ) = domainCall {
        workspace.edit(id, callId, fields.toDraftJson(), editRevision, isCurrent).toDomain()
    }

    override suspend fun confirm(
        id: String, callId: String, fields: Map<String, String>, editRevision: Long,
        isCurrent: () -> Boolean, onPrepared: (AssistantConversation) -> Unit,
    ) = domainCall {
        workspace.confirm(id, callId, fields.toDraftJson(), editRevision, isCurrent) { onPrepared(it.toDomain()) }.toDomain()
    }

    override suspend fun cancelDraft(id: String, callId: String, isCurrent: () -> Boolean) = domainCall {
        workspace.cancelDraft(id, callId, isCurrent).toDomain()
    }

    override suspend fun recoverWrite(id: String, onUpdate: (AssistantConversation) -> Unit) = domainCall {
        workspace.recoverWrite(id) { onUpdate(it.toDomain()) }.toDomain()
    }
}

private fun Map<String, String>.toDraftJson() = JsonObject(mapValues { JsonPrimitive(it.value) })

internal fun LedgerAssistantConversation.toDomain() = AssistantConversation(
    id, updatedAt, revision, pinned, originalTitle, historyTitle, incompleteReply,
    messages.map { it.display }, draft?.display,
)

internal fun LedgerAssistantMessage.toDomain() = AssistantMessage(
    delivery?.let { AssistantDelivery(it.messageId, it.input, it.status) }, reply,
    toolTrace?.let { AssistantToolTrace(it.tool, it.parameters.toStructuredObject(), it.status, it.result?.toStructuredObject(), it.draftId) },
    attachment, replyStartedAt, replyInterruptedAt, confirmation?.display,
)

internal fun LedgerAssistantDraft.toDomain() = AssistantDraft(
    localId, fields.mapValues { (_, value) ->
        require(value is JsonPrimitive && value.isString)
        value.content
    },
    cancelled, expired, editRevision, timeZoneId,
    when {
        command == null -> AssistantWriteState.NOT_SUBMITTED
        command.receipt == null -> AssistantWriteState.PENDING
        else -> AssistantWriteState.SAVED
    },
)
