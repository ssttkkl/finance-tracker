package com.finance.tracker.backend

import java.sql.PreparedStatement
import java.time.Instant
import kotlinx.serialization.json.*
import org.jooq.Field
import org.jooq.Table

/** Insert only. The caller prepares every column and keeps the original workspace write fence. */
internal class CashSourceInsertBatch(private val context: CashSqlContext) {
    fun insert(table: Table<*>, rows: List<Map<Field<*>, Any?>>): LongArray {
        if (rows.isEmpty()) return LongArray(0)
        context.requireActive()
        val columns = rows.first().keys.toList()
        require(rows.all { it.keys == rows.first().keys })
        val names = columns.joinToString(", ") { it.name }
        val sourceValues = columns.joinToString(", ") { "input.${it.name}" }
        val row = columns.joinToString(", ", "(?::int, ", ")") { cast(it) }
        val values = rows.joinToString(", ") { row }
        // Both target names and column names come from the generated schema.
        val sql = """
            MERGE INTO public.${table.name} AS target
            USING (SELECT * FROM (VALUES $values) AS candidate_rows(request_ordinal, $names) ORDER BY request_ordinal) AS input
            ON FALSE
            WHEN NOT MATCHED THEN INSERT ($names) VALUES ($sourceValues)
            RETURNING input.request_ordinal, target.id
        """.trimIndent()
        context.connection.markLedgerChanged(context.workspace)
        return context.connection.prepareStatement(sql).use { statement ->
            var index = 1
            for ((ordinal, input) in rows.withIndex()) {
                statement.setInt(index++, ordinal)
                for (column in columns) statement.bind(index++, input[column])
            }
            val ids = LongArray(rows.size)
            val seen = BooleanArray(rows.size)
            statement.executeQuery().use { result ->
                while (result.next()) {
                    val ordinal = result.getInt(1)
                    check(ordinal in ids.indices && !seen[ordinal])
                    seen[ordinal] = true
                    ids[ordinal] = result.getLong(2)
                    check(!result.wasNull())
                }
            }
            check(seen.all { it })
            ids
        }
    }

    private fun cast(field: Field<*>): String = when (field.type) {
        String::class.java -> "?::text"
        Long::class.javaObjectType -> "?::bigint"
        Int::class.javaObjectType -> "?::integer"
        Boolean::class.javaObjectType -> "?::boolean"
        Instant::class.java -> "?::timestamptz"
        CashStoredDecimal::class.java -> "?::numeric"
        JsonElement::class.java -> "?::json"
        else -> error("Unsupported cash insert field type")
    }

    private fun PreparedStatement.bind(index: Int, value: Any?) {
        when (value) {
            null -> setObject(index, null)
            is String -> setString(index, value)
            is Long -> setLong(index, value)
            is Int -> setInt(index, value)
            is Boolean -> setBoolean(index, value)
            is Instant -> instant(index, value, sqlite = false)
            is CashStoredDecimal -> setString(index, value.text)
            is JsonElement -> setString(index, value.toString())
            else -> error("Unsupported cash insert value type")
        }
    }
}

internal fun cashSourceInsertWeight(fields: Map<Field<*>, Any?>): Long {
    fun jsonBytes(value: JsonElement): Long = when (value) {
        is JsonObject -> 2 + value.entries.sumOf { (key, child) -> 4L + 6L * key.length + jsonBytes(child) }
        is JsonArray -> 2 + value.sumOf { 1 + jsonBytes(it) }
        is JsonPrimitive -> if (value.isString) 2L + 6L * value.content.length else value.content.length.toLong()
    }
    return 1_024 + fields.values.sumOf { value ->
        when (value) {
            is String -> 3L * value.length
            is JsonElement -> jsonBytes(value)
            is CashStoredDecimal -> value.text.length.toLong()
            else -> 64L
        }
    }
}
