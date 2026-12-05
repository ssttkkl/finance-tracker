package com.finance.tracker.data

import com.finance.tracker.business.contracts.LEDGER_ASSISTANT_HISTORY_BYTES
import com.finance.tracker.business.contracts.LEDGER_ASSISTANT_HISTORY_TOOL
import com.finance.tracker.business.contracts.LEDGER_ASSISTANT_PROVIDER_OVERFLOW
import com.finance.tracker.business.contracts.LedgerAssistantContextPolicy
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

private val toolRole = JsonPrimitive("tool")
private val userRole = JsonPrimitive("user")
private val resultReferencePattern = Regex("""\bresult:([a-zA-Z0-9-]+):([0-9]+)\b""")
private const val PRUNE_THRESHOLD = 8192
private const val PRUNE_HEAD = 4096
private const val PRUNE_TAIL = 1024
private const val RESULT_PAGE = 4096
private const val RESULT_DIRECTORY_PAGE = 20

@Serializable
internal data class LedgerAssistantContextProjection(
    val coveredMessages: Int = 0,
    val summary: String? = null,
    val prunedResults: Set<Int> = emptySet(),
)

internal class LedgerAssistantContext(
    private val conversationId: String,
    initial: LedgerAssistantContextProjection = LedgerAssistantContextProjection(),
) {
    var projection = initial
        private set
    private var history: List<JsonObject> = emptyList()
    private var lastUser = -1

    suspend fun project(
        full: List<JsonObject>,
        policy: LedgerAssistantContextPolicy,
        afterOverflow: Boolean = false,
        summarize: suspend (JsonArray) -> String,
    ): JsonArray {
        history = full
        lastUser = full.indexOfLast { it["role"] == userRole }
        val original = view(projection)
        val originalSize = original.sizeForContext()
        if (!afterOverflow && originalSize.fits(policy)) return JsonArray(original)

        val pruned = projection.prunedResults + (projection.coveredMessages until full.size).filter { index ->
            val text = toolText(full[index])
            text != null && text.prefixEnd(PRUNE_THRESHOLD) < text.length
        }
        var candidate = projection.copy(prunedResults = pruned)
        var window = view(candidate)
        var size = window.sizeForContext()
        for (attempt in 1..(if (afterOverflow) 1 else 2)) {
            if (!afterOverflow && size.fits(policy)) break
            val boundary = findBoundary(candidate, policy, afterOverflow) ?: break
            val summary = summarize(summaryInput(candidate, boundary))
            val condensed = candidate.copy(
                summary = summary,
                coveredMessages = boundary,
                prunedResults = candidate.prunedResults.filterTo(mutableSetOf()) { it >= boundary },
            )
            val shorter = view(condensed)
            val shorterSize = shorter.sizeForContext()
            if (!validSummary(summary, boundary) || !shorterSize.smallerThan(size)) {
                throw assistantContextTooLarge()
            }
            candidate = condensed
            window = shorter
            size = shorterSize
        }
        if (size.bytes > policy.maxHistoryBytes) throw assistantContextTooLarge()
        projection = candidate
        return JsonArray(window)
    }

    fun readResult(reference: String?, offset: Int): JsonObject {
        if (reference == null) return resultDirectory(offset)
        val prefix = "result:$conversationId:"
        val index = reference.takeIf { it.startsWith(prefix) }?.removePrefix(prefix)?.toIntOrNull()
        val item = index?.let(history::getOrNull)
        val text = item?.let(::toolText)
        if (text == null || offset !in 0..text.length ||
            (offset in 1 until text.length && text[offset].isLowSurrogate() && text[offset - 1].isHighSurrogate())
        ) return unknownResult()
        val remaining = text.substring(offset)
        val end = offset + remaining.prefixEnd(RESULT_PAGE)
        return buildJsonObject {
            put("result_ref", reference)
            put("text", text.substring(offset, end))
            if (end < text.length) put("next_offset", end)
        }
    }

    private fun resultDirectory(offset: Int): JsonObject {
        if (offset < 0) return unknownResult()
        val results = (history.lastIndex downTo 1).asSequence().mapNotNull { index ->
            if (toolText(history[index]) == null) return@mapNotNull null
            val name = toolName(history[index - 1])?.takeUnless { it == LEDGER_ASSISTANT_HISTORY_TOOL }
                ?: return@mapNotNull null
            index to name
        }.drop(offset).take(RESULT_DIRECTORY_PAGE + 1).toList()
        return buildJsonObject {
            put("results", JsonArray(results.take(RESULT_DIRECTORY_PAGE).map { (index, name) ->
                buildJsonObject {
                    put("result_ref", reference(index))
                    put("tool", name)
                }
            }))
            if (results.size > RESULT_DIRECTORY_PAGE) put("next_offset", offset + RESULT_DIRECTORY_PAGE)
        }
    }

    private fun unknownResult() = buildJsonObject { put("error", "unknown_result") }

    private fun validSummary(summary: String, boundary: Int): Boolean =
        summary.isNotBlank() && resultReferencePattern.findAll(summary).all { match ->
            val index = match.groupValues[2].toIntOrNull()
            match.groupValues[1] == conversationId && index != null && index in 0 until boundary && toolText(history[index]) != null
        }

    private fun view(state: LedgerAssistantContextProjection): List<JsonObject> = buildList {
        state.summary?.let { add(summaryMessage(it)) }
        if (lastUser in 0 until state.coveredMessages) add(history[lastUser])
        for (index in state.coveredMessages until history.size) {
            add(if (index in state.prunedResults) prunedResult(index) else history[index])
        }
    }

    private fun findBoundary(
        state: LedgerAssistantContextProjection,
        policy: LedgerAssistantContextPolicy,
        afterOverflow: Boolean,
    ): Int? {
        val activeStart = (lastUser downTo 0).firstOrNull { assistantStartsRound(history, it) } ?: 0
        val lastStep = if (history.lastOrNull()?.get("role") == toolRole) history.lastIndex - 1 else history.lastIndex
        val write = (activeStart..lastStep).firstOrNull { toolName(history[it]) == CREATE_ASSISTANT_TRANSACTION }
        // Keep the current write exchange and the newest model input intact.
        val lastSafe = minOf(lastStep, write ?: lastStep)
        val boundaries = (state.coveredMessages + 1..lastSafe).filter { index ->
            assistantStartsRound(history, index) ||
                (history[index]["role"] != userRole && history[index - 1]["role"] == toolRole)
        }
        if (boundaries.isEmpty()) return null
        val retainBytes = policy.maxHistoryBytes.toLong() * 16 / 100
        var retainFrom = boundaries.last()
        if (!afterOverflow) {
            val boundariesSet = boundaries.toSet()
            var retained = ContextSize(1, 0)
            for (index in history.lastIndex downTo boundaries.first()) {
                retained += projectedItem(index, state).sizeForContext()
                if (retained.bytes > retainBytes || (policy.retainTokens?.let { retained.tokens > it } == true)) break
                if (index in boundariesSet) retainFrom = index
            }
        }
        val boundariesSet = boundaries.toSet()
        // Leave room for source references and the compaction request wrapper.
        val sourceLimit = LEDGER_ASSISTANT_HISTORY_BYTES - 1024
        var source = state.summary?.let { summaryMessage(it).sizeForContext() } ?: ContextSize(1, 0)
        var boundary: Int? = null
        for (index in state.coveredMessages until retainFrom) {
            if (index in boundariesSet) boundary = index
            source += summaryItem(index, state).sizeForContext()
            if (source.bytes > sourceLimit) return boundary
        }
        return retainFrom
    }

    private fun summaryInput(state: LedgerAssistantContextProjection, boundary: Int) = JsonArray(buildList {
        state.summary?.let { add(summaryMessage(it)) }
        for (index in state.coveredMessages until boundary) add(summaryItem(index, state))
    })

    private fun projectedItem(index: Int, state: LedgerAssistantContextProjection) =
        if (index in state.prunedResults) prunedResult(index) else history[index]

    private fun summaryItem(index: Int, state: LedgerAssistantContextProjection): JsonObject {
        val item = projectedItem(index, state)
        return if (index !in state.prunedResults && toolText(item) != null) referencedResult(index, item) else item
    }

    private fun reference(index: Int) = "result:$conversationId:$index"

    private fun referencedResult(index: Int, item: JsonObject): JsonObject = JsonObject(
        item + ("content" to JsonPrimitive("[${reference(index)}]\n${toolText(item)}")),
    )

    private fun prunedResult(index: Int): JsonObject {
        val original = history[index]
        val text = checkNotNull(toolText(original))
        val pruned = text.take(text.prefixEnd(PRUNE_HEAD)) +
            "\n\n[... tool result middle pruned. Full result: ${reference(index)} ...]\n\n" +
            text.substring(text.suffixStart(PRUNE_TAIL))
        return JsonObject(original + ("content" to JsonPrimitive(pruned)))
    }
}

internal fun assistantStartsRound(wire: List<JsonObject>, index: Int): Boolean =
    wire[index]["role"] == userRole && wire.getOrNull(index - 1)?.get("role") != toolRole

internal suspend fun <T> assistantRecoverExplicitOverflow(
    first: JsonArray,
    compact: suspend () -> JsonArray,
    infer: suspend (JsonArray) -> T,
): T = try {
    infer(first)
} catch (failure: ApiFailure) {
    if (failure.code != LEDGER_ASSISTANT_PROVIDER_OVERFLOW) throw failure
    val smaller = compact()
    if (!smaller.filterIsInstance<JsonObject>().sizeForContext().smallerThan(first.filterIsInstance<JsonObject>().sizeForContext())) {
        throw failure
    }
    infer(smaller)
}

private fun assistantContextTooLarge() = ApiFailure("assistant_context_too_large", 413)

private fun toolText(item: JsonObject): String? =
    (item["content"] as? JsonPrimitive)?.content?.takeIf { item["role"] == toolRole }

private fun toolName(item: JsonObject): String? {
    val call = (item["tool_calls"] as? JsonArray)?.singleOrNull() as? JsonObject
    val function = call?.get("function") as? JsonObject
    return (function?.get("name") as? JsonPrimitive)?.content
}

private fun summaryMessage(text: String) = buildJsonObject {
    put("role", "user")
    put("content", "Conversation checkpoint. Use this earlier context as background. Verify ledger facts against tools or referenced results.\n\n" +
        "<compacted-summary>\n$text\n</compacted-summary>")
}

private data class ContextSize(val bytes: Long, val tokens: Long) {
    operator fun plus(other: ContextSize) = ContextSize(bytes + other.bytes, tokens + other.tokens)
    fun fits(policy: LedgerAssistantContextPolicy): Boolean =
        bytes <= policy.maxHistoryBytes && (policy.triggerTokens?.let { tokens <= it } ?: true)
    fun smallerThan(other: ContextSize): Boolean = bytes < other.bytes && tokens <= other.tokens
}

private fun JsonObject.sizeForContext(): ContextSize {
    val serialized = toString()
    val bytes = serialized.encodeToByteArray().size.toLong() + 1
    val ascii = serialized.count { it.code < 128 }.toLong()
    val nonAscii = serialized.length - ascii
    return ContextSize(bytes, (ascii + 3) / 4 + nonAscii + 4)
}

private fun List<JsonObject>.sizeForContext(): ContextSize =
    fold(ContextSize(if (isEmpty()) 2 else 1, 0)) { size, item -> size + item.sizeForContext() }

private fun String.prefixEnd(codePoints: Int): Int {
    var end = codePoints.coerceAtMost(length)
    var index = 0
    while (index < end && end < length) {
        if (this[index].isHighSurrogate() && this[index + 1].isLowSurrogate()) end++
        index++
    }
    return end
}

private fun String.suffixStart(codePoints: Int): Int {
    var start = (length - codePoints).coerceAtLeast(0)
    var index = lastIndex
    while (index >= start && start > 0) {
        if (this[index].isLowSurrogate() && this[index - 1].isHighSurrogate()) start--
        index--
    }
    return start
}
