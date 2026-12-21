package com.finance.tracker.data

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive

private const val CSV_LIMIT = 2 * 1024 * 1024
private val exactDecimal = Regex("-?(0|[1-9][0-9]*)(\\.[0-9]+)?")
private val formulaPrefixes = setOf('=', '+', '-', '@', '＝', '＋', '－', '＠')

internal fun stringifyLedgerAssistantCsv(rows: JsonArray): String {
    val result = buildString {
        for (row in rows) {
            val cells = row as? JsonArray ?: throw LedgerAssistantScriptFailure("invalid_csv_rows")
            if (cells.isEmpty()) throw LedgerAssistantScriptFailure("invalid_csv_rows")
            cells.forEachIndexed { index, cell ->
                if (index > 0) append(',')
                val value = when (cell) {
                    JsonNull -> ""
                    is JsonPrimitive -> cell.content
                    else -> throw LedgerAssistantScriptFailure("invalid_csv_rows")
                }
                if (value.length > CSV_LIMIT - length) throw LedgerAssistantScriptFailure("file_too_large")
                val significant = value.trimStart()
                val needsPrefix = (significant.firstOrNull() in formulaPrefixes && !exactDecimal.matches(value)) ||
                    value.firstOrNull() in setOf('\t', '\r', '\n')
                append('"')
                if (needsPrefix) append('\'')
                for (character in value) {
                    if (character == '"') append('"')
                    append(character)
                }
                append('"')
                if (length > CSV_LIMIT) throw LedgerAssistantScriptFailure("file_too_large")
            }
            append("\r\n")
        }
    }
    if (result.encodeToByteArray().size > CSV_LIMIT) throw LedgerAssistantScriptFailure("file_too_large")
    return result
}

internal fun parseLedgerAssistantCsv(text: String): JsonArray {
    if (text.length > CSV_LIMIT || text.encodeToByteArray().size > CSV_LIMIT) {
        throw LedgerAssistantScriptFailure("file_too_large")
    }
    val records = csvRecords(text.removePrefix("\uFEFF"))
    return JsonArray(records.map { row -> JsonArray(row.map(::JsonPrimitive)) })
}

private fun csvRecords(text: String): List<List<String>> {
    val records = mutableListOf<List<String>>()
    var index = 0
    while (index < text.length) {
        val cells = mutableListOf<String>()
        val field = StringBuilder()
        var quoted = false
        var afterQuote = false
        var finished = false
        while (index < text.length && !finished) {
            val char = text[index]
            if (quoted) {
                if (char == '"') {
                    if (index + 1 < text.length && text[index + 1] == '"') {
                        field.append('"'); index += 2; continue
                    }
                    quoted = false; afterQuote = true; index++; continue
                }
                field.append(char); index++; continue
            }
            if (afterQuote && char != ',' && char != '\n' && char != '\r')
                throw LedgerAssistantScriptFailure("invalid_csv")
            when (char) {
                '"' -> {
                    if (field.isNotEmpty()) field.append(char) else quoted = true
                    index++
                }
                ',' -> { cells += field.toString(); field.clear(); afterQuote = false; index++ }
                '\r', '\n' -> {
                    cells += field.toString()
                    index++
                    if (char == '\r' && text.getOrNull(index) == '\n') index++
                    finished = true
                }
                else -> { field.append(char); index++ }
            }
        }
        if (quoted) throw LedgerAssistantScriptFailure("invalid_csv")
        if (!finished) cells += field.toString()
        records += cells
    }
    return records
}
