package com.finance.tracker.business.domain

import com.finance.tracker.business.contracts.RawCashRow
import com.finance.tracker.business.contracts.StoredCashImportFile
import kotlin.io.encoding.Base64
import kotlin.test.*
import kotlinx.serialization.json.*

class CommonPlatformXlsxOriginalTest {
    private val compact = Json { encodeDefaults = true; ignoreUnknownKeys = true }

    private fun originalWechatFixture(): ByteArray {
        val case = Json.parseToJsonElement(PlatformXlsxOriginalVectors.json).jsonArray.map { it.jsonObject }.first {
            it.getValue("ok").jsonPrimitive.boolean && it.getValue("source").jsonPrimitive.content == "wechat" &&
                it.getValue("document").jsonObject.getValue("rows").jsonArray.any { row ->
                    row.jsonObject["payload"] != null && row.jsonObject["payload"] != JsonNull
                }
        }
        return Base64.decode(case.getValue("content").jsonPrimitive.content)
    }

    @Test fun wechatRowSegmentsKeepOriginalCaptureAndCoverage() {
        val bytes = originalWechatFixture()
        val raw = readLocalCashXlsxDocument(bytes)
        val last = raw.rows.last()
        val repeated = List(160) { index -> last.copy(position = last.position + index) }
        val documents = listOf(raw, raw.copy(rows = emptyList(), observedCount = 0),
            raw.copy(rows = raw.rows + RawCashRow(last.position + 1, null, "row_shape_invalid")),
            raw.copy(rows = repeated, observedCount = repeated.size))
        for (document in documents) {
            val filename = "rows[]-\"rows\":[]-𐐀.xlsx"
            val expected = compact.encodeToString(StoredCashImportFile.serializer(),
                captureCashStatement("fixed", filename, null, 9L, null, bytes, normalizeLocalCashStatement(document)))
            val parts = assertNotNull(captureWechatWorkbookParts("fixed", filename, null, 9L, null, bytes, document))
            if (document.rows.size == repeated.size) {
                assertTrue(parts.size > 3)
                assertTrue(parts.drop(1).dropLast(1).all { it.length <= 64 * 1024 })
            }
            assertEquals(expected, parts.joinToString(""))
            assertContentEquals(expected.encodeToByteArray(), parts.flatMap { it.encodeToByteArray().asIterable() }.toByteArray())
            assertEquals(compact.decodeFromString<StoredCashImportFile>(expected), decodeStoredCashImportFile(parts.joinToString("")))
        }
    }

    @Test fun oversizedFirstRowKeepsLaterProviderFailure() {
        val bytes = originalWechatFixture()
        val raw = readLocalCashXlsxDocument(bytes)
        val row = raw.rows.first { it.payload != null }
        val payload = checkNotNull(row.payload)
        val wide = row.copy(payload = payload + ("商品" to "x".repeat(65_536)))
        assertNull(captureWechatWorkbookParts("fixed", "statement.xlsx", null, null, null, ByteArray(4 * 1024 * 1024 + 1), raw))
        val wideDocument = raw.copy(rows = listOf(wide))
        assertNull(captureWechatWorkbookParts("fixed", "statement.xlsx", null, null, null, bytes, wideDocument))
        val invalid = wideDocument.copy(rows = wideDocument.rows + row.copy(position = wide.position + 1,
            payload = payload + ("交易单号" to "/")))
        val expected = assertFailsWith<StatementDocumentFailure> { normalizeLocalCashStatement(invalid) }
        val actual = assertFailsWith<StatementDocumentFailure> {
            captureWechatWorkbookParts("fixed", "statement.xlsx", null, null, null, bytes, invalid)
        }
        assertEquals("statement_unreadable", expected.code)
        assertEquals(expected.code, actual.code)
    }

    @Test fun supportedWorkbooksDetectTheirSourceWithoutAHint() {
        val cases = Json.parseToJsonElement(PlatformXlsxOriginalVectors.json).jsonArray
            .map { it.jsonObject }.filter { it.getValue("ok").jsonPrimitive.boolean }
        assertEquals(4, cases.size)
        for ((index, case) in cases.withIndex()) {
            val content = kotlin.io.encoding.Base64.decode(case.getValue("content").jsonPrimitive.content)
            val expected = readLocalCashXlsxDocument(content, case.getValue("source").jsonPrimitive.content)
            assertEquals(expected, readLocalCashXlsxDocument(content), "original workbook $index without a source hint")
        }
    }

    @Test fun xlsxBytesKeepEveryOriginalDocumentAndFailure() {
        val cases = Json.parseToJsonElement(PlatformXlsxOriginalVectors.json).jsonArray
        assertEquals(8, cases.size)
        for ((index, raw) in cases.withIndex()) {
            val case = raw.jsonObject
            val content = kotlin.io.encoding.Base64.decode(case.getValue("content").jsonPrimitive.content)
            val source = case.getValue("source").jsonPrimitive.content
            val result = runCatching { readLocalCashXlsxDocument(content, source) }
            if (!case.getValue("ok").jsonPrimitive.boolean) {
                val failure = result.exceptionOrNull()
                assertIs<StatementDocumentFailure>(failure, "case $index")
                assertEquals(case.getValue("error").jsonPrimitive.content, failure.code, "case $index")
                continue
            }
            val document = result.getOrElse { throw AssertionError("case $index ${it::class.simpleName} ${it.message}", it) }
            val expected = case.getValue("document").jsonObject
            assertEquals(expected.getValue("source_type").jsonPrimitive.content, document.sourceType, "case $index")
            assertEquals(expected.getValue("table_key").jsonPrimitive.content, document.tableKey, "case $index")
            assertEquals(expected.getValue("parser_version").jsonPrimitive.content, document.parserVersion, "case $index")
            assertEquals(expected["account"]?.takeIf { it != JsonNull }?.jsonPrimitive?.contentOrNull,
                document.sourceAccountIdentifier, "case $index")
            assertEquals(expected["label"]?.takeIf { it != JsonNull }?.jsonPrimitive?.contentOrNull,
                document.sourceAccountLabel, "case $index")
            assertEquals(expected["nickname"]?.takeIf { it != JsonNull }?.jsonPrimitive?.contentOrNull,
                document.sourceNickname, "case $index")
            assertEquals(expected["declared"]?.takeIf { it != JsonNull }?.jsonPrimitive?.longOrNull,
                document.declaredCount, "case $index")
            assertEquals(expected.getValue("observed").jsonPrimitive.int, document.observedCount, "case $index")
            assertEquals(expected.getValue("rows").jsonArray.size, document.rows.size, "case $index")
            for ((position, item) in expected.getValue("rows").jsonArray.withIndex()) {
                val row = item.jsonObject
                val actual = document.rows[position]
                assertEquals(row.getValue("position").jsonPrimitive.int, actual.position, "case $index row $position")
                assertEquals(row["payload"]?.takeIf { it != JsonNull }?.jsonObject ?: JsonNull as JsonElement,
                    actual.payload?.let { JsonObject(it.mapValues { entry -> JsonPrimitive(entry.value) }) } ?: JsonNull,
                    "case $index row $position")
                assertEquals(row["error_code"]?.takeIf { it != JsonNull }?.jsonPrimitive?.contentOrNull,
                    actual.errorCode, "case $index row $position")
            }
            val coverage = expected.getValue("coverage").jsonObject
            assertEquals(coverage["start"]?.takeIf { it != JsonNull }?.jsonPrimitive?.contentOrNull,
                document.coverage.start, "case $index start")
            assertEquals(coverage["end"]?.takeIf { it != JsonNull }?.jsonPrimitive?.contentOrNull,
                document.coverage.end, "case $index end")
            assertEquals(coverage.getValue("complete").jsonPrimitive.boolean, document.coverage.complete, "case $index")
            assertEquals(coverage.getValue("evidence").jsonPrimitive.content, document.coverage.evidence, "case $index")
            assertEquals(coverage.getValue("strategy_version").jsonPrimitive.content, document.coverage.strategyVersion)
            assertEquals(coverage.getValue("start_inclusive").jsonPrimitive.boolean, document.coverage.startInclusive)
            assertEquals(coverage.getValue("end_inclusive").jsonPrimitive.boolean, document.coverage.endInclusive)
            assertEquals(coverage.getValue("time_precision").jsonPrimitive.content, document.coverage.timePrecision)
            assertEquals(coverage.getValue("filters").jsonObject, JsonObject(document.coverage.filters.mapValues { JsonPrimitive(it.value) }))
        }
    }
}
