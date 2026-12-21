package com.finance.tracker.presentation

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.BottomSheetDefaults
import androidx.compose.material3.Button
import androidx.compose.material3.Surface
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.IconButton
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.ModalBottomSheetProperties
import androidx.compose.material3.rememberBottomSheetState
import androidx.compose.material3.SheetValue
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.OutlinedTextField
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.input.KeyboardType
import com.finance.tracker.resources.Res
import com.finance.tracker.resources.ic_arrow_upward
import com.finance.tracker.resources.ic_build
import com.finance.tracker.resources.ic_chat
import com.finance.tracker.resources.ic_chevron_right
import com.finance.tracker.resources.ic_close
import com.finance.tracker.resources.ic_expand_less
import com.finance.tracker.resources.ic_expand_more
import org.jetbrains.compose.resources.painterResource
import androidx.compose.material3.Card
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Snackbar
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.finance.tracker.client.LedgerAssistantDeliveryStatus
import com.finance.tracker.core.CashMaintenanceRecoveryStore
import com.finance.tracker.core.WindowSizeClass
import com.finance.tracker.core.PlatformModalEscapeHandler
import com.finance.tracker.core.LocalFinanceColorRoles
import com.finance.tracker.core.isWebPlatform
import com.finance.tracker.core.DiagnosticLogger
import com.finance.tracker.core.DiagnosticAction
import com.finance.tracker.core.DiagnosticFeature
import com.finance.tracker.data.toDomain
import com.finance.tracker.domain.Account
import com.finance.tracker.domain.CashCategory
import com.finance.tracker.domain.LedgerOptions
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.dialog
import androidx.compose.ui.semantics.paneTitle
import com.finance.tracker.data.LedgerAssistantConversation
import com.finance.tracker.data.LedgerAssistantDraft
import com.finance.tracker.data.LedgerAssistantFile
import com.finance.tracker.data.LedgerAssistantMessage
import com.finance.tracker.data.LedgerAssistantToolResult
import com.finance.tracker.data.LedgerAssistantToolStatus
import com.finance.tracker.data.LedgerAssistantToolTrace
import com.finance.tracker.data.FinanceTransportFailure
import com.finance.tracker.data.LedgerAssistantWorkspace
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

internal class LedgerAssistantUi(
    private val scope: CoroutineScope,
    private val diagnostics: DiagnosticLogger,
    private val selectedConversationId: () -> String?,
    private val captureConversationPublisher: () -> ((String) -> Unit),
    private val open: suspend () -> LedgerAssistantWorkspace,
) {
    var conversations by mutableStateOf<List<LedgerAssistantConversation>>(emptyList())
        private set
    val selectedId: String? get() = selectedConversationId()
    var busy by mutableStateOf(false)
        private set
    var confirmingId by mutableStateOf<String?>(null)
        private set
    var ready by mutableStateOf(false)
        private set
    var failureMessage by mutableStateOf<String?>(null)
        private set
    var canWrite by mutableStateOf(false)
        private set

    var accounts by mutableStateOf<List<Account>>(emptyList())
        private set
    var categories by mutableStateOf<List<CashCategory>>(emptyList())
        private set
    var options by mutableStateOf(LedgerOptions())
        private set

    private var workspace: LedgerAssistantWorkspace? = null
    val current: LedgerAssistantConversation? get() = conversations.firstOrNull { it.id == selectedId }

    private val deletedHistory = mutableSetOf<String>()
    private var historyWriteId by mutableStateOf<String?>(null)
    var historyMenu by mutableStateOf<AssistantHistoryMenuTarget?>(null)
    var historyDialog by mutableStateOf<AssistantHistoryDialog?>(null)
        private set
    var historyActionPending by mutableStateOf(false)
        private set
    var historyDeleteBlocked by mutableStateOf(false)
        private set

    suspend fun readAttachment(id: String, file: LedgerAssistantFile) = workspace?.readAttachment(id, file.id)

    suspend fun purgeExpiredSkillFiles() {
        try {
            workspace?.purgeExpiredSkillFiles()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            report(failure)
        }
    }

    fun canDeleteHistory(conversation: LedgerAssistantConversation): Boolean =
        conversation.id != historyWriteId && !conversation.hasUnresolvedWrite

    var historyFocusFallback: (() -> Boolean)? = null

    fun restoreHistoryFocus(trigger: (() -> Boolean)?) {
        if (runCatching { trigger?.invoke() }.getOrNull() != true) {
            runCatching { historyFocusFallback?.invoke() }
        }
    }

    fun requestHistoryDialog(dialog: AssistantHistoryDialog?) {
        if (historyActionPending) return
        historyDeleteBlocked = false
        historyDialog = dialog
    }

    fun pinHistory(id: String, pinned: Boolean) = updateHistory { bound ->
        bound.pin(id, pinned)?.let(::accept)
    }

    fun renameHistory(id: String, title: String) = updateHistory { bound ->
        bound.rename(id, title)?.let(::accept)
        historyDialog = null
    }

    fun deleteHistory(id: String) = updateHistory { bound ->
        if (conversations.firstOrNull { it.id == id }?.let(::canDeleteHistory) == false || !bound.delete(id)) {
            historyDeleteBlocked = true
        } else {
            deletedHistory += id
            conversations = conversations.filterNot { it.id == id }
            historyDialog = null
        }
    }

    private fun updateHistory(action: suspend (LedgerAssistantWorkspace) -> Unit) {
        val bound = workspace ?: return
        if (historyActionPending) return
        historyActionPending = true
        scope.launch {
            try {
                action(bound)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                report(failure)
            } finally {
                historyActionPending = false
            }
        }
    }

    fun load() = run {
        val bound = open()
        workspace = bound
        canWrite = bound.canWrite
        val catalog = bound.draftCatalog()
        accounts = catalog.accounts.map { Account(it.id, it.name, it.type, it.active, it.currencies) }
        categories = catalog.categories.toDomain().items
        val ledgerOptions = catalog.options.toDomain()
        options = ledgerOptions.copy(recordTypes = ledgerOptions.recordTypes.filter { it.value in setOf("consumption", "income") })
        conversations = bound.load().filterNot { it.id in deletedHistory }
        ready = true
    }

    fun clearNavigationError() {
        if (ready) failureMessage = null
    }

    fun send(text: String, onSaved: () -> Unit = {}) {
        val selected = current
        if (selected != null && confirmingId == selected.id && selected.draft?.command?.receipt == null) {
            val bound = checkNotNull(workspace)
            scope.launch {
                try {
                    accept(bound.send(selected.id, text) { accept(it); onSaved() })
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Exception) {
                    report(failure)
                }
            }
            return
        }
        val selectedId = selected?.id
        val publishConversation = if (selectedId == null) captureConversationPublisher() else null
        run {
            val bound = checkNotNull(workspace)
            val id = selectedId ?: bound.create().id
            var published = false
            accept(bound.send(id, text) {
                accept(it)
                if (!published) {
                    published = true
                    publishConversation?.invoke(id)
                    onSaved()
                }
            })
        }
    }

    fun retry(id: String, messageId: String) = run {
        accept(checkNotNull(workspace).retry(id, messageId, ::accept))
    }

    fun confirm(id: String, callId: String, fields: JsonObject, mounted: () -> Boolean) {
        val bound = workspace ?: return
        val draft = current?.takeIf { it.id == id }?.draft?.takeIf { it.localId == callId } ?: return
        val editRevision = maxOf(lastEditRevision, draft.editRevision)
        fun isCurrent() = workspace === bound && selectedId == id && mounted()
        run {
            historyWriteId = id
            try {
                accept(bound.confirm(id, callId, fields, editRevision, ::isCurrent) { prepared ->
                    accept(prepared)
                    confirmingId = id
                })
            } finally {
                confirmingId = null
                historyWriteId = null
            }
        }
    }

    private var lastEditRevision = 0L

    fun edit(id: String, callId: String, fields: JsonObject, mounted: () -> Boolean) {
        val bound = workspace ?: return
        val draft = current?.takeIf { it.id == id }?.draft?.takeIf { it.localId == callId } ?: return
        val revision = maxOf(lastEditRevision, draft.editRevision) + 1
        lastEditRevision = revision
        scope.launch {
            try {
                accept(bound.edit(id, callId, fields, revision) { workspace === bound && selectedId == id && mounted() })
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                report(failure)
            }
        }
    }

    fun cancelDraft(id: String, callId: String, mounted: () -> Boolean) {
        val bound = workspace ?: return
        run {
            accept(bound.cancelDraft(id, callId) { workspace === bound && selectedId == id && mounted() })
        }
    }

    fun recoverWrite(id: String) = run {
        historyWriteId = id
        try {
            accept(checkNotNull(workspace).recoverWrite(id, ::accept))
        } finally {
            historyWriteId = null
        }
    }

    private fun accept(conversation: LedgerAssistantConversation) {
        if (conversation.id in deletedHistory || conversations.any { it.id == conversation.id && it.revision > conversation.revision }) return
        conversations = listOf(conversation) + conversations.filterNot { it.id == conversation.id }
    }

    private fun report(failure: Exception) {
        failureMessage = when {
            failure is FinanceTransportFailure || failure is com.finance.tracker.client.ClientNetworkUnavailable ||
                failure is com.finance.tracker.domain.DomainFailure && failure.code == "network_unavailable" -> "copy_e0a1c9fd69"
            else -> "assistant_unavailable"
        }
        diagnostics.record(DiagnosticFeature.LEDGER_ASSISTANT, DiagnosticAction.UPDATE, null, null, failure::class.simpleName)
    }

    private fun run(action: suspend () -> Unit) {
        if (busy) return
        busy = true
        failureMessage = null
        scope.launch {
            try {
                action()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                report(failure)
                workspace?.let { bound ->
                    try { conversations = bound.load().filterNot { it.id in deletedHistory } }
                    catch (cancelled: CancellationException) { throw cancelled }
                    catch (refreshFailure: Exception) { report(refreshFailure) }
                }
            } finally {
                busy = false
            }
        }
    }
}

internal fun assistantMessageRows(
    messages: List<LedgerAssistantMessage>,
    deferLatestFiles: Boolean = false,
): List<List<LedgerAssistantMessage>> = buildList {
    val files = mutableListOf<LedgerAssistantMessage>()
    fun finishTurn() {
        if (files.isEmpty()) return
        if (isEmpty()) add(files.toList()) else this[lastIndex] = last() + files
        files.clear()
    }
    var hasReply = false
    messages.forEachIndexed { index, item ->
        if (index == 0 || item.delivery != null) {
            finishTurn()
            hasReply = messages.subList(index + 1, messages.size).asSequence().takeWhile { it.delivery == null }.any { !it.reply.isNullOrBlank() }
        }
        item.attachment?.let { files.add(LedgerAssistantMessage(attachment = it)) }
        val legacyWrite = item.result?.tool in setOf("saved_transaction", "cancelled_transaction")
        val result = item.result.takeIf { !hasReply || legacyWrite }
        val message = if (result == item.result && item.attachment == null) item else item.copy(result = result, attachment = null)
        if (message.delivery == null && message.reply == null && message.result == null &&
            message.toolTrace == null && message.confirmation == null) return@forEachIndexed
        val previous = lastOrNull()
        val preceding = previous?.lastOrNull()
        val continuesTools = preceding?.toolTrace != null && message.toolTrace != null &&
            preceding.confirmation == null && preceding.result == null && message.result == null
        val followsTools = message.reply != null && previous?.firstOrNull()?.toolTrace != null &&
            preceding?.confirmation == null && preceding?.result == null
        if (previous != null && (continuesTools || followsTools)) this[lastIndex] = previous + message
        else add(listOf(message))
    }
    if (!deferLatestFiles) finishTurn()
}

@Composable
internal fun LedgerAssistantScreen(
    ui: LedgerAssistantUi?,
    sizeClass: WindowSizeClass,
) {
    val connection = LocalSessionConnection.current
    val current = ui?.current
    val markdownImages = rememberAssistantMarkdownImages()
    val copyNotices = remember(current?.id) { SnackbarHostState() }
    val noticeScope = key(current?.id) { rememberCoroutineScope() }
    var copyNoticeJob by remember(current?.id) { mutableStateOf<Job?>(null) }
    var copyNoticeMessage by remember(current?.id) { mutableStateOf<String?>(null) }
    val copied = localizedText("assistant_reply_copied")
    val copyFailed = localizedText("assistant_reply_copy_failed")
    fun showCopyResult(success: Boolean) {
        val message = if (success) copied else copyFailed
        if (copyNoticeMessage == message) return
        copyNoticeJob?.cancel()
        copyNoticeMessage = message
        copyNoticeJob = noticeScope.launch {
            copyNotices.showSnackbar(message, duration = SnackbarDuration.Short)
            copyNoticeMessage = null
        }
    }
    val currentMessages = current?.messages.orEmpty()
    val lastInput = currentMessages.indexOfLast { it.delivery != null }
    val lastInputMessage = currentMessages.getOrNull(lastInput)
    val lastDelivery = lastInputMessage?.delivery
    val preview = current?.incompleteReply
    val hasPreview = !preview.isNullOrBlank()
    val rows = remember(currentMessages, hasPreview) { assistantMessageRows(currentMessages, deferLatestFiles = hasPreview) }
    val visibleReply = hasPreview || currentMessages.drop(lastInput + 1).any { !it.reply.isNullOrBlank() || it.attachment != null }
    val awaitingReply = lastDelivery?.status == LedgerAssistantDeliveryStatus.SENDING
    val replyInterrupted = visibleReply && (lastDelivery?.status == LedgerAssistantDeliveryStatus.NOT_DELIVERED ||
        (hasPreview && current?.draft?.command?.receipt != null && ui?.busy == false))

    var input by remember(current?.id) { mutableStateOf("") }
    var toolSheet by remember(current?.id) { mutableStateOf<AssistantToolSelection?>(null) }
    var toolReturnFocus by remember(current?.id) { mutableStateOf<FocusRequester?>(null) }
    val windowFocused = LocalWindowInfo.current.isWindowFocused
    LaunchedEffect(toolReturnFocus, windowFocused) {
        val trigger = toolReturnFocus ?: return@LaunchedEffect
        if (windowFocused) {
            androidx.compose.runtime.withFrameNanos { }
            trigger.requestFocus()
            toolReturnFocus = null
        }
    }
    val listState = key(current?.id) { rememberLazyListState() }
    var followNextUpdate by remember(current?.id) { mutableStateOf(true) }
    var previousMessageCount by remember(current?.id) { mutableStateOf(0) }
    val hasDraft = current?.draft?.cancelled == false
    val today = rememberAssistantToday()
    val replyCopies = remember(rows, hasDraft, hasPreview, replyInterrupted) {
        assistantReplyCopies(rows, latestPending = hasDraft || hasPreview || replyInterrupted)
    }
    val interruptedCopy = if (replyInterrupted) remember(currentMessages, lastInputMessage, preview) {
        (currentMessages.drop(lastInput + 1).mapNotNull { it.reply } + listOfNotNull(preview))
            .filter(String::isNotBlank).takeIf { it.isNotEmpty() }?.let {
                AssistantReplyCopy(it.joinToString("\n\n"), lastInputMessage?.replyInterruptedAt ?: lastInputMessage?.replyStartedAt)
            }
    } else null
    LaunchedEffect(current?.id, rows.size, current?.draft?.localId, hasPreview, replyInterrupted) {
        val messageCount = rows.size
        val itemCount = messageCount + (if (hasPreview || replyInterrupted) 1 else 0)
        val lastVisible = listState.layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: -1
        if (toolSheet == null && itemCount > 0 && !listState.isScrollInProgress &&
            (followNextUpdate || lastVisible >= previousMessageCount - 1)) {
            listState.scrollToItem(itemCount - 1)
        }
        previousMessageCount = messageCount
        followNextUpdate = false
    }
    val pendingCommand = current?.draft?.command
    val canQueue = current != null && ui?.confirmingId == current.id &&
        pendingCommand != null && pendingCommand.receipt == null
    val canSend = ui?.ready == true && (!ui.busy || canQueue) && connection.canSubmit &&
        current?.messages?.none {
            it.delivery?.status in setOf(LedgerAssistantDeliveryStatus.NOT_DELIVERED, LedgerAssistantDeliveryStatus.WAITING_FOR_RECORD)
        } != false
    val colors = MaterialTheme.colorScheme
    fun send() {
        followNextUpdate = true
        val submitted = input
        ui?.send(submitted) { if (input == submitted) input = "" }
    }
    Box(
        Modifier.fillMaxSize().background(colors.background).testTag("page.ledger-assistant"),
        contentAlignment = Alignment.Center,
    ) {
        Column(
            Modifier.widthIn(max = 768.dp).fillMaxWidth().fillMaxHeight()
                .padding(horizontal = if (sizeClass == WindowSizeClass.COMPACT) 16.dp else 24.dp),
            verticalArrangement = if (current == null) Arrangement.Center else Arrangement.Top,
        ) {
            if (current == null && ui?.selectedId == null) {
                AssistantGlyph(Modifier.size(42.dp), colors.primary)
                Text(
                    localizedText("assistant_empty_heading"),
                    Modifier.padding(top = 20.dp, bottom = 22.dp),
                    color = colors.onBackground,
                    style = if (sizeClass == WindowSizeClass.COMPACT) MaterialTheme.typography.headlineMedium
                        else MaterialTheme.typography.displaySmall,
                )
                AssistantComposer(input, { input = it }, canSend && input.isNotBlank(), true, sizeClass, ::send)
                Row(Modifier.padding(top = 6.dp), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    val query = localizedText("assistant_example_query_prompt")
                    val write = localizedText("assistant_example_write_prompt")
                    TextButton(onClick = { ui?.send(query) }, enabled = canSend) { Text(localizedText("assistant_example_query")) }
                    TextButton(onClick = { ui?.send(write) }, enabled = canSend) { Text(localizedText("assistant_example_write")) }
                }
            } else if (current != null) {
                LazyColumn(
                    Modifier.weight(1f).fillMaxWidth(),
                    state = listState,
                    contentPadding = PaddingValues(top = if (sizeClass == WindowSizeClass.COMPACT) 16.dp else 32.dp, bottom = 16.dp),
                    verticalArrangement = Arrangement.spacedBy(24.dp),
                ) {
                    itemsIndexed(rows) { rowIndex, row ->
                        val message = row.first()
                        message.delivery?.let { delivery ->
                            BoxWithConstraints(Modifier.fillMaxWidth(), contentAlignment = Alignment.CenterEnd) {
                                val bubbleMaxWidth = maxWidth * 0.85f
                                Column(horizontalAlignment = Alignment.End) {
                                    Column(
                                        Modifier.widthIn(max = bubbleMaxWidth).clip(MaterialTheme.shapes.large)
                                            .background(colors.secondaryContainer)
                                            .testTag("assistant.user-bubble")
                                            .padding(horizontal = 16.dp, vertical = 12.dp),
                                    ) {
                                        SelectionContainer {
                                            Text(
                                                delivery.input, Modifier.testTag("assistant.user-message"),
                                                color = colors.onSecondaryContainer, style = MaterialTheme.typography.bodyLarge,
                                            )
                                        }
                                        if (delivery.status == LedgerAssistantDeliveryStatus.WAITING_FOR_RECORD) {
                                            Text(
                                                localizedText("assistant_save_unknown"),
                                                Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                                                color = colors.onSecondaryContainer,
                                            )
                                        }
                                    }
                                    if (delivery.status == LedgerAssistantDeliveryStatus.NOT_DELIVERED && !replyInterrupted) {
                                        AssistantRetryStatus(
                                            "assistant_not_delivered", Modifier.testTag("assistant.delivery-status"),
                                            enabled = !ui.busy && connection.canSubmit,
                                        ) {
                                            followNextUpdate = true
                                            ui.retry(current.id, delivery.messageId)
                                        }
                                    } else if (delivery == lastDelivery && awaitingReply && !visibleReply) {
                                        LinearProgressIndicator(
                                            Modifier.padding(top = 6.dp).width(84.dp).height(2.dp)
                                                .testTag("assistant.waiting"),
                                        )
                                    }
                                }
                            }
                        }
                        if (row.any { it.toolTrace != null || it.reply != null || it.result != null || it.attachment != null || it.confirmation != null }) {
                            Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                if (row.any { it.toolTrace != null }) {
                                    Column(Modifier.fillMaxWidth()) {
                                        row.forEachIndexed { index, item ->
                                            item.toolTrace?.let { trace ->
                                                key(current.id, index, trace.tool, trace.draftId) {
                                                    AssistantToolSummary(trace) { toolSheet = AssistantToolSelection(trace, it) }
                                                }
                                            }
                                        }
                                    }
                                }
                                row.forEach { item -> item.reply?.let { AssistantReply(it, markdownImages) } }
                                row.forEach { item ->
                                    item.result?.let { AssistantLegacyResult(it) }
                                    item.confirmation?.let { draft ->
                                        val currentDraft = current.draft?.localId == draft.localId
                                        AssistantDraftCard(
                                            draft, ui.accounts, ui.categories, ui.options, sizeClass,
                                            busy = ui.busy,
                                            submitting = currentDraft && ui.confirmingId == current.id && draft.command?.receipt == null,
                                            canEdit = currentDraft && ui.canWrite,
                                            canConfirm = connection.canSubmit,
                                            onEdit = { fields, mounted -> ui.edit(current.id, draft.localId, fields, mounted) },
                                            onConfirm = { fields, mounted -> ui.confirm(current.id, draft.localId, fields, mounted) },
                                            onCancel = { mounted -> ui.cancelDraft(current.id, draft.localId, mounted) },
                                            onRecover = if (currentDraft && draft.command != null) ({ ui.recoverWrite(current.id) }) else null,
                                        )
                                    }
                                    item.attachment?.let { file -> AssistantAttachmentCard(file) { ui.readAttachment(current.id, file) } }
                                }
                                replyCopies[rowIndex]?.let { AssistantReplyActions(it, today, ::showCopyResult) }
                            }
                        }
                    }
                    if (hasPreview || replyInterrupted) item {
                        Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            preview?.let {
                                AssistantReply(it, markdownImages)
                                currentMessages.drop(lastInput + 1).forEach { item ->
                                    item.attachment?.let { file -> AssistantAttachmentCard(file) { ui.readAttachment(current.id, file) } }
                                }
                            }
                            if (replyInterrupted) AssistantReplyActions(interruptedCopy, today, ::showCopyResult) {
                                AssistantRetryStatus(
                                    "assistant_reply_interrupted", Modifier.testTag("assistant.reply-interrupted"),
                                    enabled = !ui.busy && connection.canSubmit, inline = true,
                                ) {
                                    followNextUpdate = true
                                    if (lastDelivery?.status == LedgerAssistantDeliveryStatus.NOT_DELIVERED) {
                                        ui.retry(current.id, lastDelivery.messageId)
                                    } else ui.recoverWrite(current.id)
                                }
                            }
                        }
                    }
                }

                Column(Modifier.fillMaxWidth().assistantComposerKeyboardPadding(), horizontalAlignment = Alignment.CenterHorizontally) {
                    SnackbarHost(copyNotices, Modifier.testTag("assistant.copy-notice")) { notice ->
                        Snackbar(notice, Modifier.padding(bottom = 8.dp))
                    }
                    if (currentMessages.isNotEmpty()) {
                        Text(
                            localizedText("assistant_accuracy_notice"),
                            Modifier.fillMaxWidth().padding(bottom = 6.dp),
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            style = MaterialTheme.typography.labelSmall,
                            textAlign = androidx.compose.ui.text.style.TextAlign.Center,
                        )
                    }
                    AssistantComposer(input, { input = it }, canSend && input.isNotBlank(), false, sizeClass, ::send)
                }
            }
            if (ui?.busy == true && !awaitingReply && !hasPreview) CircularProgressIndicator(Modifier.padding(8.dp).testTag("assistant.loading"))
            if (ui == null || ui.failureMessage != null) StateMessage(localizedText(ui?.failureMessage ?: "assistant_unavailable"), isError = true) {
                if (ui != null && !ui.ready) TextButton(onClick = ui::load) { Text(localizedText("assistant_retry")) }
            }
        }
    }
    toolSheet?.let { selection ->
        AssistantToolSheet(selection.trace) {
            toolSheet = null
            toolReturnFocus = selection.focusRequester
        }
    }
}

@Composable
internal expect fun Modifier.assistantComposerKeyboardPadding(): Modifier

@Composable
private fun AssistantComposer(
    value: String,
    onChange: (String) -> Unit,
    canSend: Boolean,
    empty: Boolean,
    sizeClass: WindowSizeClass,
    onSend: () -> Unit,
) {
    val hint = localizedText("assistant_prompt")
    Box(Modifier.fillMaxWidth().testTag("assistant.composer")) {
    OutlinedTextField(
        value = value,
        onValueChange = onChange,
        modifier = Modifier.fillMaxWidth()
            .padding(bottom = if (empty) 0.dp else if (sizeClass == WindowSizeClass.COMPACT) 8.dp else 16.dp)
            .testTag("assistant.input").semantics { contentDescription = hint },
        shape = MaterialTheme.shapes.extraLarge,
        placeholder = { Text(hint) },
        minLines = 1,
        maxLines = 6,
        trailingIcon = {
            FilledIconButton(
                onClick = onSend,
                enabled = canSend,
                modifier = Modifier.padding(end = 4.dp).testTag("assistant.send"),
            ) {
                Icon(painterResource(Res.drawable.ic_arrow_upward), localizedText("assistant_send"))
            }
        },
    )
    }
}

@Composable
private fun AssistantRetryStatus(label: String, modifier: Modifier, enabled: Boolean, inline: Boolean = false, onRetry: () -> Unit) {
    val color = MaterialTheme.colorScheme.error
    val style = MaterialTheme.typography.labelSmall
    val retryLabel = localizedText("assistant_retry")
    Row(if (inline) modifier else modifier.padding(top = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(
            localizedText(label),
            Modifier.semantics { liveRegion = LiveRegionMode.Polite },
            color = color, style = style, fontWeight = FontWeight.Normal,
        )
        if (inline) {
            TextButton(
                onClick = onRetry,
                enabled = enabled,
                modifier = Modifier.testTag("assistant.retry"),
                colors = ButtonDefaults.textButtonColors(contentColor = color),
                contentPadding = PaddingValues(horizontal = 6.dp),
            ) {
                Text(retryLabel, style = style, fontWeight = FontWeight.Bold)
            }
        } else {
            Text(
                retryLabel,
                Modifier.clickable(enabled = enabled, role = Role.Button, onClick = onRetry)
                    .semantics { contentDescription = retryLabel }
                    .padding(start = 8.dp, top = 3.dp, bottom = 3.dp).testTag("assistant.retry"),
                color = color, style = style, fontWeight = FontWeight.Bold,
            )
        }
    }
}

private fun formatAssistantToolData(data: JsonElement, indent: String = ""): String = when (data) {
    is JsonObject -> if (data.isEmpty()) "$indent{}" else data.entries.joinToString("\n") { (name, value) ->
        "$indent$name" + if (value is JsonPrimitive) "  ${value.content}" else "\n" + formatAssistantToolData(value, "$indent  ")
    }
    is JsonArray -> if (data.isEmpty()) "$indent[]" else data.mapIndexed { index, value ->
        "$indent[${index + 1}]\n" + formatAssistantToolData(value, "$indent  ")
    }.joinToString("\n")
    is JsonPrimitive -> "$indent${data.content}"
}

private data class AssistantToolSelection(val trace: LedgerAssistantToolTrace, val focusRequester: FocusRequester)

@Composable
private fun assistantToolLabel(tool: String) = localizedText(when (tool) {
    "list_accounts" -> "assistant_tool_accounts"
    "list_categories" -> "assistant_tool_categories"
    "list_transactions" -> "assistant_tool_transactions"
    "summarize_transactions" -> "assistant_tool_summary"
    "get_transaction" -> "assistant_tool_detail"
    "create_transaction" -> "assistant_tool_create"
    "read_skill" -> "assistant_tool_skill"
    com.finance.tracker.business.contracts.LEDGER_ASSISTANT_HISTORY_TOOL -> "assistant_tool_historical_result"
    "run_script" -> "assistant_tool_script"
    "send_file" -> "assistant_tool_send_file"
    else -> "assistant_tool_unknown"
})

@Composable
private fun assistantToolStatus(status: LedgerAssistantToolStatus) = localizedText(when (status) {
    LedgerAssistantToolStatus.RUNNING -> "assistant_tool_running"
    LedgerAssistantToolStatus.INTERRUPTED -> "assistant_tool_interrupted"
    LedgerAssistantToolStatus.COMPLETED -> "assistant_tool_completed"
    LedgerAssistantToolStatus.FAILED -> "assistant_tool_failed"
    LedgerAssistantToolStatus.WAITING -> "assistant_tool_waiting"
    LedgerAssistantToolStatus.SUBMITTING -> "assistant_save_unknown"
    LedgerAssistantToolStatus.CANCELLED -> "assistant_cancelled"
    LedgerAssistantToolStatus.SAVED -> "assistant_saved"
})

@Composable
private fun AssistantToolSummary(trace: LedgerAssistantToolTrace, onOpen: (FocusRequester) -> Unit) {
    val restoreFocus = remember { FocusRequester() }
    val label = assistantToolLabel(trace.tool)
    val status = assistantToolStatus(trace.status)
    val interactions = remember { MutableInteractionSource() }
    val hovered by interactions.collectIsHoveredAsState()
    val focused by interactions.collectIsFocusedAsState()
    val scheme = MaterialTheme.colorScheme
    val tint = if (hovered || focused) scheme.onSurface else scheme.onSurfaceVariant
    val shape = MaterialTheme.shapes.small
    Row(
        modifier = Modifier.focusRequester(restoreFocus).testTag("assistant.tool.toggle")
            .then(if (focused) Modifier.border(1.dp, LocalFinanceColorRoles.current.focus, shape) else Modifier)
            .clickable(
                interactionSource = interactions,
                indication = null,
                role = Role.Button,
                onClick = { onOpen(restoreFocus) },
            )
            .heightIn(min = 32.dp)
            .widthIn(min = 48.dp)
            .padding(end = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Icon(
            painterResource(if (hovered) Res.drawable.ic_chevron_right else Res.drawable.ic_build),
            contentDescription = null,
            modifier = Modifier.size(16.dp),
            tint = tint,
        )
        Text("$label · $status", color = tint, style = MaterialTheme.typography.labelMedium)
    }
}

@Composable
private fun AssistantToolSheet(trace: LedgerAssistantToolTrace, onDismiss: () -> Unit) {
    val label = assistantToolLabel(trace.tool)
    val status = assistantToolStatus(trace.status)
    AssistantBottomSheet(label, "assistant.tool.sheet", "assistant.tool.close", localizedText("assistant_close_tool"), onDismiss) {
        AssistantToolSheetContent(trace, status)
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun AssistantBottomSheet(
    title: String,
    tag: String,
    closeTag: String,
    closeLabel: String,
    onDismiss: () -> Unit,
    content: @Composable () -> Unit,
) {
    val closeFocus = remember { FocusRequester() }
    val bodyHeight = with(LocalDensity.current) { LocalWindowInfo.current.containerSize.height.toDp() } * 0.68f
    val sheetModifier = Modifier.testTag(tag).semantics { paneTitle = title }
    val body: @Composable (() -> Unit) -> Unit = { close ->
        Row(
            Modifier.fillMaxWidth().padding(start = 24.dp, end = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(title, Modifier.weight(1f).semantics { heading() }, style = MaterialTheme.typography.titleLarge)
            IconButton(onClick = close, modifier = Modifier.focusRequester(closeFocus).testTag(closeTag)) {
                Icon(painterResource(Res.drawable.ic_close), closeLabel)
            }
        }
        Column(Modifier.fillMaxWidth().heightIn(max = bodyHeight).verticalScroll(rememberScrollState())) {
            content()
        }
    }
    if (isWebPlatform) {
        // Keep the Web sheet in the root canvas until its content and scrim finish exiting.
        var open by remember { mutableStateOf(true) }
        val close = { open = false }
        val visibility = rememberAssistantOverlayTransition(open, onDismiss)
        PlatformModalEscapeHandler(enabled = open || visibility.currentState || !visibility.isIdle, onEscape = close)
        WebRootOverlay {
            val reducedMotion = rememberAssistantReducedMotion()
            val motion = MaterialTheme.motionScheme
            AnimatedVisibility(
                visibility,
                enter = if (reducedMotion) EnterTransition.None else fadeIn(motion.fastEffectsSpec()),
                exit = if (reducedMotion) ExitTransition.None else fadeOut(motion.fastEffectsSpec()),
            ) {
                Box(Modifier.fillMaxSize().onPreviewKeyEvent { !open }, contentAlignment = Alignment.BottomCenter) {
                    Box(
                        Modifier.matchParentSize()
                            .background(MaterialTheme.colorScheme.scrim.copy(alpha = 0.32f))
                            .focusProperties { canFocus = false }.clearAndSetSemantics { }
                            .clickable(interactionSource = null, indication = null, onClick = close),
                    )
                    Surface(
                        modifier = sheetModifier.widthIn(max = 640.dp).fillMaxWidth().semantics { dialog() }
                            .animateEnterExit(
                                enter = if (reducedMotion) EnterTransition.None else slideInVertically(motion.defaultSpatialSpec()) { it },
                                exit = if (reducedMotion) ExitTransition.None else slideOutVertically(motion.fastSpatialSpec()) { it },
                            ),
                        shape = BottomSheetDefaults.ExpandedShape,
                        color = MaterialTheme.colorScheme.surfaceContainerLow,
                    ) {
                        Column(Modifier.fillMaxWidth().focusProperties { onExit = { cancelFocusChange() } }.focusGroup()
                            .then(if (open) Modifier else Modifier.clearAndSetSemantics { })) {
                            BottomSheetDefaults.DragHandle(Modifier.align(Alignment.CenterHorizontally))
                            body(close)
                        }
                    }
                    if (!open) Box(Modifier.matchParentSize().focusProperties { canFocus = false }.clearAndSetSemantics { }
                        .clickable(interactionSource = null, indication = null) {})
                }
                LaunchedEffect(closeFocus) { closeFocus.requestFocus() }
            }
        }
    } else {
        val sheetState = rememberBottomSheetState(
            initialValue = SheetValue.Hidden,
            enabledValues = setOf(SheetValue.Hidden, SheetValue.Expanded),
        )
        val scope = rememberCoroutineScope()
        var closing by remember { mutableStateOf(false) }
        ModalBottomSheet(
            onDismissRequest = onDismiss,
            sheetState = sheetState,
            sheetMaxWidth = 640.dp,
            modifier = sheetModifier,
            properties = ModalBottomSheetProperties(shouldDismissOnBackPress = true),
        ) {
            body {
                if (!closing) {
                    closing = true
                    scope.launch {
                        try {
                            sheetState.hide()
                            if (!sheetState.isVisible) onDismiss()
                        } finally {
                            closing = false
                        }
                    }
                }
            }
            LaunchedEffect(sheetState.currentValue) {
                if (sheetState.currentValue == SheetValue.Expanded) closeFocus.requestFocus()
            }
        }
    }
}

@Composable
private fun AssistantToolSheetContent(trace: LedgerAssistantToolTrace, status: String) {
    Column(
        Modifier.fillMaxWidth().padding(start = 24.dp, end = 24.dp, top = 8.dp, bottom = 24.dp)
            .testTag("assistant.tool.detail"),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        AssistantToolDetailSection(localizedText("assistant_tool_status"), status)
        AssistantToolDetailSection(localizedText("assistant_tool_call_name"), trace.tool)
        AssistantToolDetailSection(
            localizedText("assistant_tool_parameters"),
            remember(trace.parameters) { formatAssistantToolData(trace.parameters) },
        )
        AssistantToolDetailSection(
            localizedText("assistant_tool_result"),
            trace.result?.let { result ->
                remember(result) { formatAssistantToolData(result) }
            } ?: status,
        )
    }
}

@Composable
private fun AssistantToolDetailSection(label: String, value: String) {
    val color = MaterialTheme.colorScheme.onSurfaceVariant
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(label, color = color, style = MaterialTheme.typography.labelMedium)
        Text(value, color = color, style = MaterialTheme.typography.bodyMedium)
    }
}

@Composable
internal fun AssistantGlyph(modifier: Modifier, color: androidx.compose.ui.graphics.Color) {
    Icon(painterResource(Res.drawable.ic_chat), contentDescription = null, modifier = modifier, tint = color)
}

@Composable
private fun AssistantLegacyResult(result: LedgerAssistantToolResult) {
    val payload = result.payload
    fun JsonObject.rows(key: String) = (this[key] as? JsonArray).orEmpty().filterIsInstance<JsonObject>()
    val missing = localizedText("assistant_no_records")
    val lines = when (result.tool) {
        "cancelled_transaction", "saved_transaction" -> listOf(
            listOfNotNull(
                localizedText(if (result.tool == "saved_transaction") "assistant_record_written" else "assistant_cancelled"),
                payload.string("amount"), payload.string("currency"), payload.string("account_name"),
            ).joinToString(" · "),
        )
        "list_accounts", "list_categories" -> payload.rows(if (result.tool == "list_accounts") "accounts" else "items")
            .mapNotNull { it.string("name") }
        "list_transactions", "get_transaction" -> {
            val rows = if (result.tool == "get_transaction") listOfNotNull(payload["entry"] as? JsonObject) else payload.rows("items")
            rows.map {
                listOfNotNull(it.string("occurred_at"), it.string("counterparty") ?: it.string("note"),
                    it.string("amount"), it.string("currency")).joinToString(" · ")
            }
        }
        "summarize_transactions" -> {
            val income = localizedText("assistant_income")
            val expense = localizedText("assistant_expense")
            payload.rows("months").flatMap { month ->
                month.rows("currencies").map { totals ->
                    listOfNotNull(month.string("month"), totals.string("currency"), totals.string("income")?.let { "$income $it" },
                        totals.string("expense")?.let { "$expense $it" }).joinToString(" · ")
                }
            }
        }
        else -> return
    }
    Text(lines.filter(String::isNotBlank).ifEmpty { listOf(missing) }.joinToString("\n"), style = MaterialTheme.typography.bodyMedium)
}

private fun JsonObject.string(key: String): String? =
    (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.content
