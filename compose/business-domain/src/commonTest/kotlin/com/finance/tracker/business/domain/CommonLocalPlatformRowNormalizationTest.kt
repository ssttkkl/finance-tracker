package com.finance.tracker.business.domain

import com.finance.tracker.business.contracts.CashStatementDocument
import com.finance.tracker.business.contracts.CashSourceCoverage
import com.finance.tracker.business.contracts.RawCashRow

import kotlin.test.*
import kotlinx.serialization.json.*

class CommonLocalPlatformRowNormalizationTest {
    private fun cases(): JsonArray = Json.parseToJsonElement(LocalPlatformRowOriginalVectors.json).jsonArray

    private fun toJson(value: Any?): JsonElement = when (value) {
        null -> JsonNull
        is String -> JsonPrimitive(value)
        is Boolean -> JsonPrimitive(value)
        is Int -> JsonPrimitive(value)
        is Long -> JsonPrimitive(value)
        is Number -> JsonPrimitive(value.toString())
        is List<*> -> JsonArray(value.map(::toJson))
        is Map<*, *> -> JsonObject(value.entries.associate { it.key.toString() to toJson(it.value) })
        else -> JsonPrimitive(value.toString())
    }

    private fun JsonObject.toAny(): Any? = entries.associate { it.key to it.value.toAny() }
    private fun JsonElement.toAny(): Any? = when (this) {
        JsonNull -> null
        is JsonPrimitive -> when {
            isString -> content
            booleanOrNull != null -> boolean
            intOrNull != null -> int
            longOrNull != null -> long
            else -> content
        }
        is JsonArray -> map { it.toAny() }
        is JsonObject -> toAny()
    }

    @Test fun platformRowsMatchPython() {
        val cases = cases()
        assertEquals(11, cases.size)
        for (case in cases) {
            val item = case.jsonObject
            val name = item.getValue("name").jsonPrimitive.content
            val document = documentFor(item, name)
            val result = runCatching { localCashStatementRules.normalizePlatformDocument(document) }
            if (!item.getValue("ok").jsonPrimitive.boolean) {
                val failure = result.exceptionOrNull()
                assertIs<StatementDocumentFailure>(failure, name)
                assertEquals(item.getValue("error").jsonPrimitive.content, failure.code, name)
                continue
            }
            val parsed = result.getOrElse { throw AssertionError("$name ${it.message}", it) }
            val expected = item.getValue("document").jsonObject
            assertEquals(expected.getValue("source_type").jsonPrimitive.content, parsed.sourceType, name)
            assertEquals(expected.getValue("table_key").jsonPrimitive.content, parsed.tableKey, name)
            assertEquals(expected.getValue("parser_version").jsonPrimitive.content, parsed.parserVersion, name)
            assertEquals(expected["declared"]?.takeIf { it != JsonNull }?.jsonPrimitive?.longOrNull, parsed.declaredCount, name)
            assertEquals(expected.getValue("observed").jsonPrimitive.int, parsed.observedCount, name)
            val coverage = expected.getValue("coverage").jsonObject
            assertEquals(coverage.getValue("complete").jsonPrimitive.boolean, parsed.coverage.complete, name)
            assertEquals(coverage.getValue("evidence").jsonPrimitive.content, parsed.coverage.evidence, name)
            assertEquals(coverage["start"]?.takeIf { it != JsonNull }?.jsonPrimitive?.contentOrNull, parsed.coverage.start, name)
            assertEquals(coverage["end"]?.takeIf { it != JsonNull }?.jsonPrimitive?.contentOrNull, parsed.coverage.end, name)
            assertEquals(coverage.getValue("start_inclusive").jsonPrimitive.boolean, parsed.coverage.startInclusive, name)
            assertEquals(coverage.getValue("end_inclusive").jsonPrimitive.boolean, parsed.coverage.endInclusive, name)
            assertEquals(expected.getValue("rows").jsonArray.size, parsed.rows.size, name)
            for ((index, raw) in expected.getValue("rows").jsonArray.withIndex()) {
                val row = raw.jsonObject
                val actual = parsed.rows[index]
                assertEquals(row.getValue("position").jsonPrimitive.int, actual.position, "$name row $index")
                assertEquals(row["fields"]?.takeIf { it != JsonNull }?.jsonObject ?: JsonNull,
                    toJson(actual.fields), "$name row $index fields")
                assertEquals(row.getValue("payment_method").jsonPrimitive.content, actual.paymentMethod, "$name row $index")
                assertEquals(row["provider_id"]?.takeIf { it != JsonNull }?.jsonPrimitive?.contentOrNull,
                    actual.providerId, "$name row $index")
                assertEquals(row.getValue("issue_codes").jsonArray.map { it.jsonPrimitive.content }, actual.issueCodes,
                    "$name row $index")
                assertEquals(row["error_code"]?.takeIf { it != JsonNull }?.jsonPrimitive?.contentOrNull,
                    actual.errorCode, "$name row $index")
                assertEquals(row.getValue("disposition").jsonPrimitive.content, actual.disposition, "$name row $index")
                assertEquals(row.getValue("source_explanation").jsonObject, toJson(actual.sourceExplanation),
                    "$name row $index explanation")
            }
        }
    }

    @Test fun fusedAlipayEvidenceUsesTheCompleteEnrichedDescription() {
        val refund = "😀".repeat(78) + "退款" + "尾"
        val transfer = "转出到银行卡余额宝"
        val funds = "字".repeat(80 - transfer.length) + transfer + "尾"
        val rows = listOf(
            RawCashRow(1, alipayPayload("1001", refund)),
            RawCashRow(2, alipayPayload("1002", funds)),
            RawCashRow(3, alipayPayload("1003", "")),
            RawCashRow(4, alipayPayload("1004", "关闭").apply {
                put("收/支", "收入")
                put("交易状态", "交易关闭")
                put("收/付款方式", "")
            }),
        )
        val document = alipayDocument(rows)
        val bytes = byteArrayOf(1, 2, 3)
        val original = normalizeLocalCashStatement(document)
        assertEquals("alipay_desc", original.rows[0].sourceExplanation["_refund_signal"])
        assertEquals("余额宝", original.rows[1].paymentMethod)
        assertEquals("unpaid_closed", original.rows[3].errorCode)
        val capture = captureCashStatement("test", "alipay.csv", null, 5L, null, bytes, original)
        val fused = assertNotNull(streamPrepareCashStatement("test", "alipay.csv", null, 5L, null, bytes, document))
        val encoded = fused.pieces.joinToString("")
        assertEquals(Json { encodeDefaults = true }.encodeToString(capture), encoded)
        val decoded = decodeStoredCashImportFile(encoded).toParsedImportFile()
        assertEquals(buildLocalCashImportContextFiles(listOf(decoded)).single(), fused.preparation.view.getOrThrow())
        assertEquals(localCashFundingScan.groupsForPreparation(decoded).map { it.copy(rowRefs = emptyList()) to it.rowRefs.size },
            fused.preparation.funding.getOrThrow())
    }

    @Test fun publicObserverCanChangeTheLaterAlipayEvidenceWithoutChangingItsNativeSnapshot() {
        val cells = alipayPayload("1001", "原商品")
        val document = alipayDocument(listOf(RawCashRow(1, cells)))
        var observed = false
        val result = localCashStatementRules.normalizePlatformDocument(document) { _, native ->
            assertEquals("原商品", (native["_source_payload"] as Map<*, *>)["商品说明"])
            assertFalse("_alipay_counterparty" in native)
            cells["商品说明"] = "退款"
            observed = true
        }
        assertTrue(observed)
        assertEquals("alipay_desc", result.rows.single().sourceExplanation["_refund_signal"])
    }

    private fun alipayPayload(id: String, description: String) = linkedMapOf(
        "交易时间" to "2026-01-02 10:00:00", "交易分类" to "交通出行", "交易对方" to "先骑后付",
        "商品说明" to description, "收/支" to "支出", "金额" to "12.34",
        "收/付款方式" to "余额", "交易状态" to "交易成功", "交易订单号" to id, "商家订单号" to "",
    )

    private fun alipayDocument(rows: List<RawCashRow>) = CashStatementDocument(
        "alipay", "csv:0", "platform-document-v1", rows, null, null,
        CashSourceCoverage(null, null, false, "", emptyMap(), "platform-coverage-v1"), null, rows.size,
    )

    private fun documentFor(item: JsonObject, name: String): CashStatementDocument {
        val input = item["input"]?.takeIf { it != JsonNull }?.jsonObject
        val source = input?.getValue("source_type")?.jsonPrimitive?.content
            ?: if (name == "unsupported") "ccb_debit" else error("missing source")
        val rows = input?.getValue("rows")?.jsonArray?.map { raw ->
            val row = raw.jsonObject
            val payload = row["payload"]?.takeIf { it != JsonNull }?.jsonObject?.entries
                ?.associate { it.key to it.value.jsonPrimitive.content }
            RawCashRow(row.getValue("position").jsonPrimitive.int, payload,
                row["error_code"]?.takeIf { it != JsonNull }?.jsonPrimitive?.contentOrNull)
        }.orEmpty()
        val coverage = input?.getValue("coverage")?.jsonObject
        return CashStatementDocument(source, "csv:0", "platform-document-v1", rows, null, null,
            CashSourceCoverage(
                coverage?.get("start")?.takeIf { it != JsonNull }?.jsonPrimitive?.contentOrNull,
                coverage?.get("end")?.takeIf { it != JsonNull }?.jsonPrimitive?.contentOrNull,
                coverage?.getValue("complete")?.jsonPrimitive?.boolean ?: true,
                coverage?.getValue("evidence")?.jsonPrimitive?.content.orEmpty(),
                coverage?.getValue("filters")?.jsonObject?.entries?.associate { it.key to it.value.jsonPrimitive.content }
                    ?: mapOf("export_type" to "all"),
                coverage?.getValue("strategy_version")?.jsonPrimitive?.content ?: "platform-coverage-v1",
                coverage?.getValue("start_inclusive")?.jsonPrimitive?.boolean ?: true,
                coverage?.getValue("end_inclusive")?.jsonPrimitive?.boolean ?: false,
                coverage?.getValue("time_precision")?.jsonPrimitive?.content ?: "second"),
            input?.get("declared")?.takeIf { it != JsonNull }?.jsonPrimitive?.longOrNull,
            input?.getValue("observed")?.jsonPrimitive?.int ?: 0)
    }

}
