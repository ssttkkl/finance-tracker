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

internal fun exactCashWriteSetJson(text: CharSequence): JsonElement = PythonJsonInput(text,
    rejectDuplicateKeys = true, rejectNonFiniteNumbers = true, maxDepth = 128, preserveNumberLexemes = true).decode().value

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
        if (text is CashWriteSetUtf8View) {
            val position = text.position(at)
            throw CategoryFailure("$message: line ${position.line} column ${position.column} (char ${position.points})")
        }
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
    private fun value(depth:Int):JsonElement {
        if(maxDepth!=null && depth>maxDepth) failure("Maximum JSON depth exceeded")
        if(cursor==text.length) failure("Expecting value")
        return when(text[cursor]) {
            '"' -> {val text=string();JsonPrimitive(text).also {
                if (!preserveNumberLexemes) representations[it]=pythonStringRepr(text,lastStringSurrogates)
                if(lastStringSurrogates.isNotEmpty()) rawSurrogatePositions[it]=lastStringSurrogates.toSet()
            }}
            '{' ->obj(depth)
            '[' ->array(depth)
            else -> {
                for ((index, entry) in inputJsonLiterals.withIndex()) {
                    val (literal, result) = entry
                    if (text.startsWith(literal, cursor)) {
                        if (rejectNonFiniteNumbers && index >= 3) failure("Non-finite number")
                        cursor += literal.length
                        return result
                    }
                }
                val number = inputJsonNumber.matchAt(text, cursor)?.value
                    ?: failure("Expecting value")
                cursor+=number.length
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
    private fun obj(depth:Int):JsonObject {
        cursor++;whitespace();val result=linkedMapOf<String,JsonElement>()
        if(cursor<text.length && text[cursor]=='}') {cursor++;return JsonObject(result)}
        while(true) {
            if(cursor==text.length || text[cursor]!='"') failure("Expecting property name enclosed in double quotes")
            val name = string()
            val key = fieldNames?.get(name) ?: name.also {
                if (name.length <= 96 && fieldNames != null && fieldNames.size < 128) fieldNames[name] = name
            }
            whitespace()
            if(rejectDuplicateKeys && key in result) failure("Duplicate object key")
            if(cursor==text.length || text[cursor]!=':') failure("Expecting ':' delimiter")
            cursor++;whitespace();result[key]=value(depth+1);whitespace()
            if(cursor<text.length && text[cursor]=='}') {cursor++;return JsonObject(result)}
            if(cursor==text.length || text[cursor]!=',') failure("Expecting ',' delimiter")
            cursor++;whitespace()
        }
    }
    private fun array(depth:Int):JsonArray {
        cursor++;whitespace();val result=mutableListOf<JsonElement>()
        if(cursor<text.length && text[cursor]==']') {cursor++;return JsonArray(result)}
        while(true) {
            result+=value(depth+1);whitespace()
            if(cursor<text.length && text[cursor]==']') {cursor++;return JsonArray(result)}
            if(cursor==text.length || text[cursor]!=',') failure("Expecting ',' delimiter")
            cursor++;whitespace()
        }
    }
    private fun string():String {
        if (preserveNumberLexemes) {
            var end = cursor + 1
            while (end < text.length) {
                val char = text[end]
                if (char == '"') {
                    val value = text.substring(cursor + 1, end)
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
        return buildString {
            while(cursor<text.length) {
                val character=text[cursor++]
                when {
                    character=='"' -> {lastStringSurrogates=separate;return@buildString}
                    character.code<32 ->failure("Invalid control character at",cursor-1)
                    character=='\\' -> {
                        if(cursor==text.length) failure("Unterminated string starting at",start)
                        when(val escape=text[cursor++]) {
                            '"','\\','/' ->append(escape)
                            'b' ->append('\b')
                            'f' ->append('\u000c')
                            'n' ->append('\n')
                            'r' ->append('\r')
                            't' ->append('\t')
                            'u' -> {
                                val at=cursor-1
                                val hex=text.substring(cursor,minOf(cursor+4,text.length))
                                if(hex.length!=4 || hex.any {it !in '0'..'9' && it !in 'a'..'f' && it !in 'A'..'F'}) failure("Invalid \\uXXXX escape",at)
                                append(hex.toInt(16).toChar());cursor+=4
                            }
                            else ->failure("Invalid \\escape",cursor-2)
                        }
                    }
                    else -> {if(cursor-1 in rawSurrogates) separate+=length;append(character)}
                }
            }
            failure("Unterminated string starting at",start)
        }
    }
}
