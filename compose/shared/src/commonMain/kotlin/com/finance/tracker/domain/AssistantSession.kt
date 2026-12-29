package com.finance.tracker.domain

import com.finance.tracker.client.LedgerAssistantDeliveryStatus

internal interface AssistantSession {
    val canWrite: Boolean
    suspend fun draftCatalog(): AssistantCatalog
    suspend fun load(): List<AssistantConversation>
    suspend fun create(): String
    suspend fun pin(id: String, pinned: Boolean): AssistantConversation?
    suspend fun rename(id: String, title: String): AssistantConversation?
    suspend fun delete(id: String): Boolean
    suspend fun purgeExpiredSkillFiles()
    suspend fun readAttachment(conversationId: String, id: String): AssistantFileContent?
    suspend fun send(id: String, input: String, onUpdate: (AssistantConversation) -> Unit): AssistantConversation
    suspend fun retry(id: String, messageId: String, onUpdate: (AssistantConversation) -> Unit): AssistantConversation
    suspend fun edit(
        id: String, callId: String, fields: Map<String, String>, editRevision: Long, isCurrent: () -> Boolean,
    ): AssistantConversation
    suspend fun confirm(
        id: String, callId: String, fields: Map<String, String>, editRevision: Long,
        isCurrent: () -> Boolean, onPrepared: (AssistantConversation) -> Unit,
    ): AssistantConversation
    suspend fun cancelDraft(id: String, callId: String, isCurrent: () -> Boolean): AssistantConversation
    suspend fun recoverWrite(id: String, onUpdate: (AssistantConversation) -> Unit): AssistantConversation
}

internal class AssistantCatalog(
    val accounts: List<Account>,
    val categories: List<CashCategory>,
    val options: LedgerOptions,
)

internal class AssistantConversation(
    val id: String,
    val updatedAt: String,
    val revision: Long,
    val pinned: Boolean,
    val originalTitle: String?,
    val historyTitle: String?,
    val incompleteReply: String?,
    val messages: List<AssistantMessage>,
    val draft: AssistantDraft?,
) {
    val hasUnresolvedWrite get() = draft?.writeState == AssistantWriteState.PENDING
    val sentFiles get() = messages.asReversed().mapNotNull { it.attachment?.takeIf(AssistantFile::attached) }
}

internal data class AssistantMessage(
    val delivery: AssistantDelivery? = null,
    val reply: String? = null,
    val toolTrace: AssistantToolTrace? = null,
    val attachment: AssistantFile? = null,
    val replyStartedAt: String? = null,
    val replyInterruptedAt: String? = null,
    val confirmation: AssistantDraft? = null,
) {
    override fun toString() = "AssistantMessage"
}

internal class AssistantDelivery(val messageId: String, val input: String, val status: LedgerAssistantDeliveryStatus)

internal enum class AssistantWriteState { NOT_SUBMITTED, PENDING, SAVED }

internal class AssistantDraft(
    val localId: String,
    val fields: Map<String, String>,
    val cancelled: Boolean,
    val expired: Boolean,
    val editRevision: Long,
    val timeZoneId: String?,
    val writeState: AssistantWriteState,
)

internal enum class LedgerAssistantToolStatus { RUNNING, INTERRUPTED, COMPLETED, FAILED, WAITING, SUBMITTING, CANCELLED, SAVED }

internal class AssistantToolTrace(
    val tool: String,
    val parameters: StructuredObject,
    val status: LedgerAssistantToolStatus,
    val result: StructuredObject?,
    val draftId: String?,
)

internal interface AssistantFile {
    val id: String
    val name: String
    val attached: Boolean
    val expiresAtMs: Long?
    fun canSave(now: Long): Boolean = attached && expiresAtMs?.let { now < it } == true
}

internal interface AssistantFileContent {
    val metadata: AssistantFile
    val text: String
}
