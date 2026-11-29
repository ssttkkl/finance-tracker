package com.finance.tracker.backend

import java.math.BigInteger
import kotlinx.serialization.json.*

internal fun copyCashJsonContainers(value:JsonElement):JsonElement {
    val copied=java.util.IdentityHashMap<JsonElement,JsonElement>()
    fun copy(item:JsonElement):JsonElement {
        copied[item]?.let {return it}
        return when(item) {
            is JsonObject -> {
                val fields=linkedMapOf<String,JsonElement>()
                JsonObject(fields).also {result ->
                    copied[item]=result
                    for((key,child) in item) fields[key]=copy(child)
                }
            }
            is JsonArray -> {
                val children=mutableListOf<JsonElement>()
                JsonArray(children).also {result ->
                    copied[item]=result
                    for(child in item) children.add(copy(child))
                }
            }
            else ->item
        }
    }
    return copy(value)
}

/** Python JSON input compatibility for the legacy category-delete error contract. */
internal data class DecodedPythonJson(val value: JsonElement,private val stringRepresentations: java.util.IdentityHashMap<JsonElement,String>,
    private val rawStringSurrogates:java.util.IdentityHashMap<JsonElement,Set<Int>> = java.util.IdentityHashMap()) {
    fun stringRepresentation(value:JsonElement?):String?=value?.let {stringRepresentations[it]}
    fun stringRawSurrogates(value:JsonElement):Set<Int> = rawStringSurrogates[value].orEmpty()
    fun integerRepresentations(body:JsonObject):Map<String,String> = listOf("expected_revision","expected_category_revision","expected_usage_count").mapNotNull {field ->
        body[field]?.let {value ->stringRepresentations[value]?.let {field to it}}
    }.toMap()
}
internal fun categoryDeleteBody(text: String): JsonElement = PythonJsonInput(text).decode().value
internal fun categoryDeleteRequest(source:PythonJsonText):DecodedPythonJson=PythonJsonInput(source.text,source.rawSurrogates).decode()
internal fun strictCashJsonRequest(source:PythonJsonText):DecodedPythonJson=PythonJsonInput(source.text,source.rawSurrogates,
    rejectDuplicateKeys=true,rejectNonFiniteNumbers=true,maxDepth=128).decode()

private fun exactCashWriteSetInput(text: CharSequence) = PythonJsonInput(text,
    rejectDuplicateKeys = true, rejectNonFiniteNumbers = true, maxDepth = 128, preserveNumberLexemes = true)

internal fun exactCashWriteSetJson(text: CharSequence): JsonElement = exactCashWriteSetInput(text).decode().value

internal data class CashWriteSetJsonMetadata(val digest: String, val baseLedgerSeq: String?, val rulesVersion: String?)

internal fun exactCashWriteSetIndexedDigest(text: CharSequence, digest: CashWriteSetCanonicalDigest =
    CashWriteSetCanonicalDigest(CashImportProtocol.MAX_PLAN_INPUT_BYTES)): CashWriteSetJsonMetadata? =
    exactCashWriteSetInput(text).indexedDigest(digest)

private val inputJsonLiterals = listOf(
    "null" to JsonNull, "true" to JsonPrimitive(true), "false" to JsonPrimitive(false),
    "NaN" to JsonPrimitive(Double.NaN), "Infinity" to JsonPrimitive(Double.POSITIVE_INFINITY),
    "-Infinity" to JsonPrimitive(Double.NEGATIVE_INFINITY),
)
private val inputJsonNumber = Regex("-?(?:0|[1-9][0-9]*)(?:\\.[0-9]+)?(?:[eE][+-]?[0-9]+)?")

private class PythonJsonInput(private val text:CharSequence,private val rawSurrogates:Set<Int> = emptySet(),
    private val rejectDuplicateKeys:Boolean=false,private val rejectNonFiniteNumbers:Boolean=false,private val maxDepth:Int?=null,private val preserveNumberLexemes:Boolean=false) {
    private val representations=java.util.IdentityHashMap<JsonElement,String>()
    private val rawSurrogatePositions=java.util.IdentityHashMap<JsonElement,Set<Int>>()
    private var lastStringSurrogates:Set<Int> = emptySet()
    private val fieldNames = if (preserveNumberLexemes) HashMap<String, String>() else null
    private fun points(start:Int,end:Int):Int=Character.codePointCount(text,start,end)+(start until end-1).count {
        text[it].isHighSurrogate() && text[it+1].isLowSurrogate() && (it in rawSurrogates || it+1 in rawSurrogates)
    }
    private var cursor=0
    private fun failure(message:String,at:Int=cursor):Nothing {
        var line=1
        var start=0
        for (index in 0 until at) if (text[index]=='\n') {
            line++
            start=index+1
        }
        val position=points(0,at)
        val column=points(start,at)+1
        throw CategoryFailure("$message: line $line column $column (char $position)")
    }
    private fun whitespace() {while(cursor<text.length && text[cursor] in " \t\r\n") cursor++}
    fun decode():DecodedPythonJson {
        whitespace();val result=value(0);whitespace()
        if(cursor!=text.length) failure("Extra data")
        return DecodedPythonJson(result,representations,rawSurrogatePositions)
    }
    private fun requireDepth(depth: Int) {
        if(maxDepth!=null && depth>maxDepth) failure("Maximum JSON depth exceeded")
    }
    private fun value(depth:Int, keep: Boolean = true):JsonElement {
        requireDepth(depth)
        if(cursor==text.length) failure("Expecting value")
        return when(text[cursor]) {
            '"' -> {
                val value = string(keep)
                if (!keep) JsonNull else JsonPrimitive(value).also {
                    if (!preserveNumberLexemes) representations[it]=pythonStringRepr(value,lastStringSurrogates)
                    if(lastStringSurrogates.isNotEmpty()) rawSurrogatePositions[it]=lastStringSurrogates.toSet()
                }
            }
            '{' -> {
                if (keep) obj(depth) else {
                    val keys = HashSet<String>()
                    objectFields({ !keys.add(it) }) { value(depth + 1, keep = false) }
                    JsonNull
                }
            }
            '[' -> {
                if (keep) array(depth) else {
                    arrayItems { value(depth + 1, keep = false) }
                    JsonNull
                }
            }
            else -> {
                for ((index, entry) in inputJsonLiterals.withIndex()) {
                    val (literal, result) = entry
                    if (text.startsWith(literal, cursor)) {
                        if (rejectNonFiniteNumbers && index >= 3) failure("Non-finite number")
                        cursor += literal.length
                        return result
                    }
                }
                val match = inputJsonNumber.matchAt(text, cursor) ?: failure("Expecting value")
                cursor = match.range.last + 1
                if (!keep) return JsonNull
                val number = match.value
                if(preserveNumberLexemes) exactNumber(number) else if(number.any {it in ".eE"}) {
                    val parsed=number.toDouble()
                    if(rejectNonFiniteNumbers && !parsed.isFinite()) failure("Non-finite number")
                    JsonPrimitive(parsed)
                } else {
                    val digits=number.length-if(number.startsWith('-')) 1 else 0
                    if(digits>4300) throw CategoryFailure("Exceeds the limit (4300 digits) for integer string conversion: value has $digits digits; use sys.set_int_max_str_digits() to increase the limit")
                    JsonPrimitive(BigInteger(number))
                }
            }
        }
    }
    @OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)
    private fun exactNumber(number: String): JsonPrimitive = JsonUnquotedLiteral(number)
    private inline fun objectFields(duplicate: (String) -> Boolean, read: (String) -> Unit) {
        cursor++;whitespace()
        if(cursor<text.length && text[cursor]=='}') {cursor++;return}
        while(true) {
            if(cursor==text.length || text[cursor]!='"') failure("Expecting property name enclosed in double quotes")
            val name = string()
            val key = fieldNames?.get(name) ?: name.also {
                if (name.length <= 96 && fieldNames != null && fieldNames.size < 128) fieldNames[name] = name
            }
            whitespace()
            if(rejectDuplicateKeys && duplicate(key)) failure("Duplicate object key")
            if(cursor==text.length || text[cursor]!=':') failure("Expecting ':' delimiter")
            cursor++;whitespace();read(key);whitespace()
            if(cursor<text.length && text[cursor]=='}') {cursor++;return}
            if(cursor==text.length || text[cursor]!=',') failure("Expecting ',' delimiter")
            cursor++;whitespace()
        }
    }
    private inline fun arrayItems(read: () -> Unit) {
        cursor++;whitespace()
        if(cursor<text.length && text[cursor]==']') {cursor++;return}
        while(true) {
            read();whitespace()
            if(cursor<text.length && text[cursor]==']') {cursor++;return}
            if(cursor==text.length || text[cursor]!=',') failure("Expecting ',' delimiter")
            cursor++;whitespace()
        }
    }
    private fun obj(depth:Int):JsonObject {
        val result = linkedMapOf<String, JsonElement>()
        objectFields(result::containsKey) { key -> result[key] = value(depth + 1) }
        return JsonObject(result)
    }
    private fun array(depth:Int):JsonArray {
        val result = mutableListOf<JsonElement>()
        arrayItems { result += value(depth + 1) }
        return JsonArray(result)
    }

    private data class MemberRange(val start: Int, val end: Int, val depth: Int,
        val fields: Map<String, MemberRange>? = null)

    private fun indexObject(depth: Int, root: Boolean): Map<String, MemberRange> {
        requireDepth(depth)
        val fields = linkedMapOf<String, MemberRange>()
        objectFields(fields::containsKey) { key ->
            val start = cursor
            val nested = if (root && key == "changes" && cursor < text.length && text[cursor] == '{') {
                indexObject(depth + 1, root = false)
            } else {
                value(depth + 1, keep = false)
                null
            }
            fields[key] = MemberRange(start, cursor, depth + 1, nested)
        }
        return fields
    }

    fun indexedDigest(digest: CashWriteSetCanonicalDigest): CashWriteSetJsonMetadata? {
        whitespace()
        val fields = if (cursor < text.length && text[cursor] == '{') indexObject(0, root = true) else {
            value(0, keep = false)
            null
        }
        whitespace()
        if (cursor != text.length) failure("Extra data")
        if (fields == null) return null

        // The complete grammar has passed. Preserve the canonical byte order without keeping the large arrays.
        var baseLedgerSeq: String? = null
        var rulesVersion: String? = null
        fun appendFields(members: Map<String, MemberRange>, root: Boolean) {
            digest.append("{")
            for ((index, key) in members.keys.sorted().withIndex()) {
                if (index > 0) digest.append(",")
                digest.quoted(key)
                digest.append(":")
                val range = members.getValue(key)
                val nested = range.fields
                if (nested != null) {
                    appendFields(nested, root = false)
                    continue
                }
                cursor = range.start
                if (text[cursor] == '[') {
                    var first = true
                    digest.append("[")
                    arrayItems {
                        if (!first) digest.append(",")
                        first = false
                        appendCanonicalCashWriteSetValue(value(range.depth + 1), digest, range.depth + 1)
                    }
                    digest.append("]")
                } else {
                    val member = value(range.depth)
                    appendCanonicalCashWriteSetValue(member, digest, range.depth)
                    if (root && member is JsonPrimitive && member.isString) when (key) {
                        "base_ledger_seq" -> baseLedgerSeq = member.content
                        "rules_version" -> rulesVersion = member.content
                    }
                }
                check(cursor == range.end)
            }
            digest.append("}")
        }
        appendFields(fields, root = true)
        return CashWriteSetJsonMetadata(digest.finish(), baseLedgerSeq, rulesVersion)
    }

    private fun string(keep: Boolean = true):String {
        if (preserveNumberLexemes) {
            var end = cursor + 1
            while (end < text.length) {
                val char = text[end]
                if (char == '"') {
                    val value = if (keep) text.substring(cursor + 1, end) else ""
                    cursor = end + 1
                    lastStringSurrogates = emptySet()
                    return value
                }
                if (char == '\\' || char.code < 32) break
                end++
            }
        }
        val start=cursor++
        val separate=mutableSetOf<Int>()
        val output = if (keep) StringBuilder() else null
        while(cursor<text.length) {
            val character=text[cursor++]
            when {
                character=='"' -> {lastStringSurrogates=separate;return output?.toString().orEmpty()}
                character.code<32 ->failure("Invalid control character at",cursor-1)
                character=='\\' -> {
                    if(cursor==text.length) failure("Unterminated string starting at",start)
                    when(val escape=text[cursor++]) {
                        '"','\\','/' ->output?.append(escape)
                        'b' ->output?.append('\b')
                        'f' ->output?.append('\u000c')
                        'n' ->output?.append('\n')
                        'r' ->output?.append('\r')
                        't' ->output?.append('\t')
                        'u' -> {
                            val at=cursor-1
                            val hex=text.substring(cursor,minOf(cursor+4,text.length))
                            if(hex.length!=4 || hex.any {it !in '0'..'9' && it !in 'a'..'f' && it !in 'A'..'F'}) failure("Invalid \\uXXXX escape",at)
                            output?.append(hex.toInt(16).toChar());cursor+=4
                        }
                        else ->failure("Invalid \\escape",cursor-2)
                    }
                }
                else -> {if(output!=null && cursor-1 in rawSurrogates) separate+=output.length;output?.append(character)}
            }
        }
        failure("Unterminated string starting at",start)
    }
}
