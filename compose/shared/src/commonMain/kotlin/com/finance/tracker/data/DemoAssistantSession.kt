package com.finance.tracker.data

import com.finance.tracker.domain.*

/**
 * 演示模式的账本助手：提供入口、历史与草稿目录，不连接模型服务。
 * 发送沿用现有失败路径，页面直接显示本地化的「助手不可用」，不伪造回复。
 */
internal class DemoAssistantSession(
    private val finance: DemoFinanceRepository,
) : AssistantSession {
    private val conversations = linkedMapOf<String, AssistantConversation>()
    private var nextNumber = 1
    private var clock = 1L

    override val canWrite: Boolean = false

    override suspend fun draftCatalog(): AssistantCatalog = AssistantCatalog(
        accounts = finance.fetchCashAccounts(),
        categories = finance.fetchCashCategories().items,
        options = finance.fetchLedgerOptions(),
    )

    override suspend fun load(): List<AssistantConversation> =
        conversations.values.sortedWith(compareByDescending<AssistantConversation> { it.pinned }.thenByDescending { it.updatedAt })

    override suspend fun create(): String {
        val id = "demo-assistant-${nextNumber++}"
        conversations[id] = conversation(id, title = null, messages = emptyList())
        return id
    }

    override suspend fun pin(id: String, pinned: Boolean): AssistantConversation? = update(id) { current ->
        conversation(current.id, current.originalTitle, current.messages, pinned = pinned)
    }

    override suspend fun rename(id: String, title: String): AssistantConversation? = update(id) { current ->
        conversation(current.id, title.ifBlank { null }, current.messages, current.pinned)
    }

    override suspend fun delete(id: String): Boolean = conversations.remove(id) != null

    override suspend fun purgeExpiredSkillFiles() = Unit

    override suspend fun readAttachment(conversationId: String, id: String): AssistantFileContent? = null

    override suspend fun send(id: String, input: String, onUpdate: (AssistantConversation) -> Unit): AssistantConversation =
        throw DomainFailure("assistant_unavailable", 503, FailureCategory.RECOVERABLE)

    override suspend fun retry(id: String, messageId: String, onUpdate: (AssistantConversation) -> Unit): AssistantConversation =
        throw DomainFailure("assistant_unavailable", 503, FailureCategory.RECOVERABLE)

    override suspend fun edit(
        id: String, callId: String, fields: Map<String, String>, editRevision: Long, isCurrent: () -> Boolean,
    ): AssistantConversation = conversations.getValue(id)

    override suspend fun confirm(
        id: String, callId: String, fields: Map<String, String>, editRevision: Long,
        isCurrent: () -> Boolean, onPrepared: (AssistantConversation) -> Unit,
    ): AssistantConversation = conversations.getValue(id)

    override suspend fun cancelDraft(id: String, callId: String, isCurrent: () -> Boolean): AssistantConversation =
        conversations.getValue(id)

    override suspend fun recoverWrite(id: String, onUpdate: (AssistantConversation) -> Unit): AssistantConversation =
        conversations.getValue(id)

    private inline fun update(id: String, change: (AssistantConversation) -> AssistantConversation): AssistantConversation? {
        val current = conversations[id] ?: return null
        val next = change(current)
        conversations[id] = next
        return next
    }

    private fun conversation(
        id: String,
        title: String?,
        messages: List<AssistantMessage>,
        pinned: Boolean = false,
    ) = AssistantConversation(
        id = id,
        // 演示只要求稳定的排序键，不暴露真实时间。
        updatedAt = (10_000L + clock++).toString().padStart(6, '0'),
        revision = 1,
        pinned = pinned,
        originalTitle = title,
        historyTitle = title,
        incompleteReply = null,
        messages = messages,
        draft = null,
    )
}
