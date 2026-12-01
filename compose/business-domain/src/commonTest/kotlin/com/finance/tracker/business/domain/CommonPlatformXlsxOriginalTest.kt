package com.finance.tracker.business.domain

import kotlin.test.*
import kotlinx.serialization.json.*

class CommonPlatformXlsxOriginalTest {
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

    @Test fun fusedWorkbookCaptureKeepsTheOriginalBytesFundingAndFailureOrder() {
        val writer = Json { encodeDefaults = true }
        val examples = Json.parseToJsonElement(PlatformXlsxOriginalVectors.json).jsonArray
            .map { it.jsonObject }.filter { it.getValue("ok").jsonPrimitive.boolean }
        for (example in examples) {
            val bytes = kotlin.io.encoding.Base64.decode(example.getValue("content").jsonPrimitive.content)
            val document = readLocalCashXlsxDocument(bytes, example.getValue("source").jsonPrimitive.content)
            val fused = assertNotNull(streamPrepareCashStatement("fixture", "账单.xlsx", null, 5L, null, bytes, document))
            val original = captureCashStatement("fixture", "账单.xlsx", null, 5L, null, bytes, normalizeLocalCashStatement(document))
            val text = fused.pieces.joinToString("")
            assertEquals(writer.encodeToString(original), text)
            val verified = decodeStoredCashImportFile(text).toParsedImportFile()
            assertEquals(buildLocalCashImportContextFiles(listOf(verified)).single(), fused.preparation.view.getOrThrow())
            assertEquals(localCashFundingScan.groupsForPreparation(verified).map { it.copy(rowRefs = emptyList()) to it.rowRefs.size },
                fused.preparation.funding.getOrThrow())

            if (document.sourceType == "alipay" && document.rows.isNotEmpty()) {
                val last = document.rows.last()
                val invalid = document.copy(rows = document.rows + last.copy(payload = last.payload.orEmpty() - "交易订单号"))
                val expected = assertFailsWith<StatementDocumentFailure> { normalizeLocalCashStatement(invalid) }
                val failed = assertFailsWith<StatementDocumentFailure> {
                    streamPrepareCashStatement("fixture", "账单.xlsx", null, 5L, null, bytes, invalid)
                }
                assertEquals(expected.code, failed.code)
                val first = document.rows.first()
                val wide = first.copy(payload = first.payload.orEmpty() + ("备注" to "宽".repeat(70_000)))
                val wideThenInvalid = invalid.copy(rows = listOf(wide) + invalid.rows.drop(1))
                assertNull(streamPrepareCashStatement("fixture", "账单.xlsx", null, 5L, null, bytes, wideThenInvalid))
                assertEquals(expected.code, assertFailsWith<StatementDocumentFailure> {
                    normalizeLocalCashStatement(wideThenInvalid)
                }.code)
            }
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
