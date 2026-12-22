package com.finance.tracker.data

import com.finance.tracker.domain.LedgerAssistantToolStatus
import ai.koog.agents.core.agent.AIAgent
import ai.koog.agents.core.agent.execution.path
import ai.koog.agents.core.dsl.builder.node
import ai.koog.agents.core.dsl.builder.strategy
import ai.koog.agents.core.tools.SimpleTool
import ai.koog.agents.core.tools.ToolRegistry
import ai.koog.agents.snapshot.feature.AgentCheckpointData
import ai.koog.agents.snapshot.feature.Persistence
import ai.koog.agents.snapshot.feature.withPersistence
import ai.koog.prompt.executor.model.PromptExecutor
import ai.koog.prompt.llm.LLMCapability
import ai.koog.prompt.llm.LLMProvider
import ai.koog.prompt.llm.LLModel
import ai.koog.prompt.message.Message
import ai.koog.prompt.message.MessagePart
import ai.koog.serialization.typeToken
import kotlinx.serialization.Serializable
import com.finance.tracker.domain.DomainFailure
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

internal const val RUN_ASSISTANT_SCRIPT = "run_script"
internal class LedgerAssistantContinuation(
    val input: String?,
    val previousToolId: String? = null,
    val previousToolResult: JsonObject? = null,
)

internal class LedgerAssistantRound(
    val checkpoint: String,
    val messages: List<LedgerAssistantMessage>,
    val draft: LedgerAssistantDraft?,
)

private val assistantCheckpointJson = Json { ignoreUnknownKeys = false }
private val assistantAgentModel = LLModel(LLMProvider.OpenAI, "ledger-assistant", listOf(LLMCapability.Tools))

@Serializable
private data class LedgerAssistantHostInput(val unused: String? = null)

private class LedgerAssistantHostTool(name: String) : SimpleTool<LedgerAssistantHostInput>(
    typeToken<LedgerAssistantHostInput>(), name, "Ledger workspace tool",
) {
    override suspend fun execute(args: LedgerAssistantHostInput): String = error("Ledger tools are resolved by their host")
}

internal suspend fun runLedgerAssistantAgent(
    executor: PromptExecutor,
    conversationId: String,
    savedCheckpoint: String?,
    continuation: LedgerAssistantContinuation,
    onReadMessages: suspend (List<LedgerAssistantMessage>) -> Unit = {},
    persistSkill: (suspend (LedgerAssistantSkillCommit, List<LedgerAssistantMessage>) -> Unit)? = null,
    executeSkill: suspend (String, String, JsonObject) -> LedgerAssistantSkillOutcome,
): LedgerAssistantRound {
    var appendInitialInput = savedCheckpoint == null
    var resumePreviousResponse = savedCheckpoint != null
    var latest: AgentCheckpointData? = null
    var draft: LedgerAssistantDraft? = null
    val messages = mutableListOf<LedgerAssistantMessage>()
    val agentStrategy = strategy<Unit, Unit>("ledger-assistant") {
        val ask by node<Unit, Message.Assistant> {
            val response = llm.writeSession {
                if (appendInitialInput) {
                    appendPrompt { user(checkNotNull(continuation.input)) }
                    appendInitialInput = false
                }
                requestLLM()
            }
            latest = checkNotNull(withPersistence { context ->
                createCheckpointAfterNode(
                    context, context.executionInfo.path(), response, typeToken<Message.Assistant>(), 0,
                )
            })
            response
        }
        val handle by node<Message.Assistant, Boolean> { response ->
            val calls = response.parts.filterIsInstance<MessagePart.Tool.Call>()
            if (resumePreviousResponse) {
                resumePreviousResponse = false
                val toolId = continuation.previousToolId
                llm.writeSession {
                    appendPrompt {
                        if (toolId != null) {
                            val call = calls.single()
                            check(call.id == toolId && call.tool == RUN_ASSISTANT_SCRIPT)
                            toolResult(tool = call.tool, id = toolId, output = checkNotNull(continuation.previousToolResult).toString())
                        } else {
                            check(calls.isEmpty())
                        }
                        continuation.input?.let { user(it) }
                    }
                }
                return@node true
            }

            val text = response.parts.filterIsInstance<MessagePart.Text>().joinToString("") { it.text }
            if (text.isNotBlank()) messages += LedgerAssistantMessage(reply = text)
            if (calls.isEmpty()) return@node false
            check(calls.size == 1) { "ledger_assistant_multiple_calls" }
            val call = calls.single()
            val id = checkNotNull(call.id)
            val fields = try {
                Json.parseToJsonElement(call.args) as? JsonObject
            } catch (_: IllegalArgumentException) {
                null
            }
            val parameters = ledgerAssistantTraceParameters(call.tool, fields)
            val readTrace = LedgerAssistantToolTrace(call.tool, parameters, LedgerAssistantToolStatus.RUNNING)
            messages += LedgerAssistantMessage(toolTrace = readTrace)
            onReadMessages(messages.toList())
            var skill = try {
                if (fields == null || call.tool !in ledgerAssistantSkillToolNames) {
                    LedgerAssistantSkillOutcome(buildJsonObject { put("error", "invalid_tool_input") })
                } else executeSkill(id, call.tool, fields)
            } catch (_: DomainFailure) {
                LedgerAssistantSkillOutcome(buildJsonObject { put("error", "ledger_read_unavailable") })
            }
            val proposedDraft = skill.proposedDraft
            if (proposedDraft != null) {
                val pending = LedgerAssistantDraft(newAssistantId(), id, proposedDraft)
                draft = pending
                messages[messages.lastIndex] = LedgerAssistantMessage(
                    toolTrace = readTrace.copy(
                        status = LedgerAssistantToolStatus.WAITING,
                        draftId = pending.localId,
                        parameters = JsonObject(parameters + ledgerAssistantDraftParameters(proposedDraft)),
                    ),
                )
                return@node false
            }
            fun observeTool() {
                val failed = "error" in skill.output
                val result = ledgerAssistantTraceResult(call.tool, skill.output)
                val trace = skill.trace
                messages[messages.lastIndex] = LedgerAssistantMessage(
                    toolTrace = readTrace.copy(
                        status = if (failed) LedgerAssistantToolStatus.FAILED else LedgerAssistantToolStatus.COMPLETED,
                        result = if (trace == null) result else JsonObject(result.orEmpty() + trace),
                    ),
                    attachment = skill.attachment,
                )
            }
            observeTool()
            val commit = skill.commit
            if (commit == null) onReadMessages(messages.toList()) else {
                try {
                    checkNotNull(persistSkill)(commit, messages.toList())
                } catch (failure: LedgerAssistantScriptFailure) {
                    skill = LedgerAssistantSkillOutcome(buildJsonObject { put("error", failure.reason) })
                    observeTool()
                    onReadMessages(messages.toList())
                }
            }
            llm.writeSession {
                appendPrompt { toolResult(tool = call.tool, id = id, output = skill.output.toString()) }
            }
            true
        }
        edge(nodeStart forwardTo ask)
        edge(ask forwardTo handle)
        edge(handle forwardTo ask onCondition { it } transformed { Unit })
        edge(handle forwardTo nodeFinish onCondition { !it } transformed { Unit })
    }

    val agent = AIAgent(
        promptExecutor = executor,
        llmModel = assistantAgentModel,
        strategy = agentStrategy,
        toolRegistry = ToolRegistry {
            ledgerAssistantSkillToolNames.forEach { tool(LedgerAssistantHostTool(it)) }
        },
        maxIterations = 24,
    ) {
        install(Persistence) { enableAutomaticPersistence = false }
    }
    try {
        if (savedCheckpoint == null) {
            agent.run(Unit, sessionId = conversationId)
        } else {
            val saved = assistantCheckpointJson.decodeFromString<AgentCheckpointData>(savedCheckpoint)
            val checkpoint = AgentCheckpointData(
                checkpointId = saved.checkpointId,
                createdAt = saved.createdAt,
                messageHistory = saved.messageHistory,
                llmParams = saved.llmParams,
                version = saved.version,
                graphProperties = checkNotNull(saved.graphProperties),
                llmModel = saved.llmModel,
                tools = saved.tools,
            )
            Persistence.runFromCheckpoint(agent, Unit, checkpoint, sessionId = conversationId)
        }
        return LedgerAssistantRound(assistantCheckpointJson.encodeToString(checkNotNull(latest)), messages, draft)
    } finally {
        agent.close()
    }
}
