package com.finance.tracker.data

import com.finance.tracker.business.contracts.AccountReferenceDto
import com.finance.tracker.business.contracts.CashFiltersDto
import com.finance.tracker.business.contracts.CashMonthlyCurrencySummaryDto
import com.finance.tracker.business.contracts.CashMonthlySummaryDto
import com.finance.tracker.business.contracts.CashPageDto
import com.finance.tracker.business.contracts.CashProjectionDto
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.jsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class LedgerAssistantScriptLedgerTest {
    @Test
    fun onlineReadErrorsPreserveScriptContractAndAccessRejection() = runTest {
        val reader = Reader()
        val host = LedgerAssistantScriptLedger(reader, "workspace") {}
        val args = JsonArray(listOf(JsonObject(emptyMap()), JsonNull))
        reader.failure = ApiFailure("projection_not_found", 404)
        assertEquals("transaction_not_found", assertFailsWith<LedgerAssistantScriptFailure> {
            host.read("ft.transactions.get", JsonArray(listOf(JsonPrimitive("missing"))))
        }.reason)
        reader.failure = ApiFailure("invalid_filter", 400)
        assertEquals("invalid_arguments", assertFailsWith<LedgerAssistantScriptFailure> {
            host.read("ft.transactions.list", args)
        }.reason)
        reader.failure = ApiFailure("read_snapshot_changed", 409)
        assertEquals("ledger_changed", assertFailsWith<LedgerAssistantScriptFailure> {
            host.read("ft.transactions.list", args)
        }.reason)
        reader.failure = ApiFailure("workspace_access_denied", 403)
        assertFailsWith<ApiFailure> { host.read("ft.transactions.list", args) }
    }

    @Test
    fun checksVersionBeforeReturningReadsAndBeforeCommitting() = runTest {
        val reader = Reader()
        val host = LedgerAssistantScriptLedger(reader, "workspace") {}
        val filter = Json.parseToJsonElement("""[{"currency":"CNY","time_zone_id":"Asia/Shanghai"}]""") as JsonArray
        val result = host.read("ft.transactions.summarize", filter).jsonObject
        assertEquals(JsonPrimitive("9007199254740993"), result["ledger_seq"])
        assertEquals(Json.parseToJsonElement("""[{"month":"2026-11","currencies":[{"currency":"CNY","income":"0","expense":"-88.000"}]}]"""), result["months"])
        val accounts = host.read("ft.accounts.list", JsonArray(emptyList())) as JsonArray
        assertEquals(JsonPrimitive("9007199254740993"), accounts.single().jsonObject["id"])
        reader.version++
        assertEquals("ledger_changed", assertFailsWith<LedgerAssistantScriptFailure> { host.checkVersion() }.reason)
        assertEquals("ledger_changed", assertFailsWith<LedgerAssistantScriptFailure> {
            host.read("ft.transactions.summarize", filter)
        }.reason)
    }


    @Test
    fun preservesOnlineRowsAndMonthlyTotalsAcrossCurrencies() = runTest {
        val totals = mapOf("CNY" to "-80", "USD" to "-12.34", "JPY" to "-900")
        val reader = Reader()
        val inApp = CashPageDto(reader.version, items = totals.entries.mapIndexed { index, (code, amount) ->
            CashProjectionDto("entry-$index", "2026-04-05T12:00:00Z", amount = amount,
                currency = code, economicType = "expense", recordId = "$index", transactionId = "$index")
        }, monthlySummaries = listOf(CashMonthlySummaryDto("2026-04", totals.map { (code, amount) ->
            CashMonthlyCurrencySummaryDto(code, "0", amount)
        })))
        reader.response = inApp
        val host = LedgerAssistantScriptLedger(reader, "workspace") {}
        val filter = Json.parseToJsonElement("""[{"time_zone_id":"Asia/Shanghai"}]""") as JsonArray
        val summary = host.read("ft.transactions.summarize", filter).jsonObject
        assertEquals(Json.encodeToJsonElement(inApp.monthlySummaries), summary["months"])
        assertEquals("2026-04", inApp.monthlySummaries.single().month)
        assertEquals(mapOf("CNY" to "-80", "USD" to "-12.34", "JPY" to "-900"),
            inApp.monthlySummaries.single().currencies.associate { it.currency to it.expense })
        val page = host.read("ft.transactions.list", JsonArray(filter + JsonNull)).jsonObject
        val expected = inApp.items.map { it.projectionId to it.amount }
        val actual = (page["items"] as JsonArray).map {
            val row = it.jsonObject
            (row["projection_id"] as JsonPrimitive).content to (row["amount"] as JsonPrimitive).content
        }
        assertEquals(3, actual.size)
        assertEquals(expected, actual)
    }

    private class Reader : AssistantLedgerReader {
        var response: CashPageDto? = null
        var failure: ApiFailure? = null
        var version = 9_007_199_254_740_993L
        override suspend fun ledgerVersion() = version
        override suspend fun page(
            filters: CashFiltersDto,
            timeZoneId: String?,
            cursor: String?,
            startIndex: Int?,
            expectedLedgerSeq: Long?,
            limit: Int,
        ): CashPageDto {
            failure?.let { throw it }
            assertEquals("Asia/Shanghai", timeZoneId)
            response?.let { return it }
            assertEquals("CNY", filters.currency)
            return CashPageDto(version, monthlySummaries = listOf(
                CashMonthlySummaryDto("2026-11", listOf(CashMonthlyCurrencySummaryDto("CNY", "0", "-88.000"))),
            ))
        }

        override suspend fun currentGroup(projectionId: String): Nothing = throw checkNotNull(failure)
        override suspend fun record(transactionId: String) = error("no record read")
        override suspend fun sourceRecords(projectionId: String) = error("no source record read")
        override suspend fun accounts() = listOf(AccountReferenceDto(version, "Test", "cash"))
        override suspend fun categories() = error("no directory read")
        override suspend fun options() = error("no options read")
    }
}
