package com.finance.tracker.data

import com.finance.tracker.domain.LedgerAssistantToolStatus
import ai.koog.agents.core.tools.ToolDescriptor
import ai.koog.prompt.Prompt
import ai.koog.prompt.executor.model.PromptExecutor
import ai.koog.prompt.llm.LLModel
import ai.koog.prompt.message.Message
import ai.koog.prompt.message.MessagePart
import ai.koog.prompt.message.ResponseMetaInfo
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.time.Clock

class LedgerAssistantAgentTest {
    @Test
    fun resumesScriptDraftWithOriginalCallWithoutReplayingScript() = runTest {
        for (status in listOf("saved", "cancelled")) {
            val question = "记一笔 36 元午饭"
            val proposed = buildJsonObject { put("amount", "36.00") }
            val first = ScriptedPromptExecutor {
                MessagePart.Tool.Call("script-draft", "run_script", """{"skill_id":"ledger-record","resource":"draft.js"}""")
            }
            val prepared = runLedgerAssistantAgent(
                first, "script-chat", null, LedgerAssistantContinuation(question),
                executeSkill = { _, _, _ -> LedgerAssistantSkillOutcome(JsonObject(emptyMap()), proposedDraft = proposed) },
            )
            assertEquals("script-draft", prepared.draft?.toolCallId)
            assertEquals(proposed, prepared.draft?.fields)
            assertEquals(LedgerAssistantToolStatus.WAITING, prepared.messages.single().toolTrace?.status)
            val input = "  改成 35 元\n".takeIf { status == "cancelled" }
            val resumed = ScriptedPromptExecutor { messages ->
                val sent = messages.flatMap(::assistantWireMessages)
                assertEquals(JsonPrimitive("script-draft"), sent[2]["tool_call_id"])
                assertEquals(JsonPrimitive("""{"status":"$status"}"""), sent[2]["content"])
                if (input != null) assertEquals(JsonPrimitive(input), sent[3]["content"])
                MessagePart.Text("已收到处理结果")
            }
            val done = runLedgerAssistantAgent(
                resumed, "script-chat", prepared.checkpoint,
                LedgerAssistantContinuation(input, "script-draft", buildJsonObject { put("status", status) }),
                executeSkill = { _, _, _ -> error("A resolved draft must never replay its script") },
            )
            assertEquals(1, resumed.calls)
            assertNull(done.draft)
        }
    }

    @Test
    fun restoresCancelledCallBeforeOriginalInputInOneRequest() = runTest {
        val original = ScriptedPromptExecutor { messages ->
            assertEquals(listOf("午饭 38 元"), messages.textParts())
            MessagePart.Tool.Call("call-1", "run_script", """{"skill_id":"ledger-record","resource":"draft.js"}""")
        }
        val prepared = runLedgerAssistantAgent(original, "chat-1", null, LedgerAssistantContinuation("午饭 38 元")) { _, _, _ ->
            LedgerAssistantSkillOutcome(JsonObject(emptyMap()), proposedDraft = buildJsonObject { put("amount","38") })
        }
        assertEquals(1, original.calls)
        assertEquals("call-1", prepared.draft?.toolCallId)
        val trace = prepared.messages.single().toolTrace
        assertEquals(prepared.draft?.localId, trace?.draftId)
        assertEquals(LedgerAssistantToolStatus.WAITING, trace?.status)
        assertEquals(JsonPrimitive("38"), trace?.parameters?.get("amount"))
        val correction = "  改成 36 元\n"
        val continuation = ScriptedPromptExecutor { messages ->
            val ordered = messages.flatMap(::assistantWireMessages)
            assertEquals(JsonPrimitive("tool"), ordered[2]["role"])
            assertEquals(JsonPrimitive("call-1"), ordered[2]["tool_call_id"])
            assertEquals(JsonPrimitive("""{"status":"cancelled"}"""), ordered[2]["content"])
            assertEquals(JsonPrimitive(correction), ordered[3]["content"])
            MessagePart.Text("请继续核对")
        }
        val delivered = runLedgerAssistantAgent(
            continuation, "chat-1", prepared.checkpoint,
            LedgerAssistantContinuation(correction, "call-1", buildJsonObject { put("status", "cancelled") }),
        ) { _, _, _ -> error("The cancelled script must not run again") }
        assertEquals(1, continuation.calls)
        assertEquals("请继续核对", delivered.messages.single().reply)
        assertNull(delivered.draft)
    }

    @Test
    fun removedWriteToolCannotStartConfirmation() {
        val call = buildJsonObject {
            put("id", "old")
            put("type", "function")
            put("function", buildJsonObject {
                put("name", "create_transaction")
                put("arguments", "{}")
            })
        }
        kotlin.test.assertFailsWith<ApiFailure> {
            assistantResponse(buildJsonObject {
                put("role", "assistant")
                put("tool_calls", JsonArray(listOf(call)))
            })
        }
    }

    @Test
    fun retainsReadTracesInOrderWithSafeResults() = runTest {
        val executor = ScriptedPromptExecutor { messages ->
            when (messages.flatMap { it.parts }.count { it is MessagePart.Tool.Result }) {
                0 -> MessagePart.Tool.Call("read-1", "read_skill", """{"skill_id":"ft-api","credentials":"private"}""")
                1 -> MessagePart.Tool.Call("read-2", "run_script", """{"resource":"missing","prompt":"private"}""")
                else -> MessagePart.Text("Done")
            }
        }
        val snapshots = mutableListOf<List<LedgerAssistantMessage>>()
        val round = runLedgerAssistantAgent(executor, "chat-3", null, LedgerAssistantContinuation("Review"), { snapshots.add(it) }) { _, tool, _ ->
            LedgerAssistantSkillOutcome(if (tool == "read_skill") {
                buildJsonObject { put("skill_id", "ft-api"); put("text", "private") }
            } else buildJsonObject { put("error", "skill_resource_not_found") })
        }
        val observed = snapshots.last().mapNotNull { it.toolTrace }
        assertEquals(listOf("read_skill", "run_script"), observed.map { it.tool })
        assertEquals(
            listOf(LedgerAssistantToolStatus.RUNNING, LedgerAssistantToolStatus.COMPLETED,
                LedgerAssistantToolStatus.RUNNING, LedgerAssistantToolStatus.FAILED),
            snapshots.map { it.last().toolTrace?.status },
        )
        assertEquals(observed, round.messages.mapNotNull { it.toolTrace })
        assertEquals(setOf("skill_id"), observed[0].parameters.keys)
        assertEquals(setOf("skill_id"), observed[0].result?.keys)
        assertEquals(setOf("resource"), observed[1].parameters.keys)
        assertEquals(setOf("error"), observed[1].result?.keys)
    }
}

private class ScriptedPromptExecutor(
    private val response: (List<Message>) -> MessagePart.ResponsePart,
) : PromptExecutor() {
    var calls = 0
        private set

    override suspend fun execute(prompt: Prompt, model: LLModel, tools: List<ToolDescriptor>): Message.Assistant {
        calls += 1
        return Message.Assistant(response(prompt.messages), ResponseMetaInfo(Clock.System.now()))
    }

    override fun executeStreaming(prompt: Prompt, model: LLModel, tools: List<ToolDescriptor>) =
        error("Unexpected streaming")

    override suspend fun moderate(prompt: Prompt, model: LLModel) = error("Unexpected moderation")

    override fun close() = Unit
}

private fun List<Message>.textParts(): List<String> =
    flatMap { it.parts }.filterIsInstance<MessagePart.Text>().map { it.text }
