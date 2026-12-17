package com.finance.tracker.client

import com.finance.tracker.business.contracts.CashFiltersDto
import com.finance.tracker.business.contracts.CashPageRequestDto
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class OnlineCashLedgerTest {
    private val input = CashPageRequestDto(
        filters = CashFiltersDto(counterparty = "门店", importTransactionIds = setOf("7", "9")),
        timezone = "Asia/Shanghai",
        startIndex = 0,
        limit = 20,
    )

    @Test
    fun detailRejectsForeignItemsOrFabricatedComponents() = runBlocking {
        val request = com.finance.tracker.business.contracts.OnlineDetailRequestDto("s","p","item")
        val json = """{"session_id":"s","plan_id":"p",
            "item":{"preview_item_id":"item","row_ref":"r","file_ref":"file","confirmation_status":"confirmed",
            "anticipated_state":"posted","statistics_eligible":true,"occurred_at":"2026-01-03T00:00:00Z",
            "record_type":"consumption","record_subtype":"not_applicable","amount":"-3","currency":"CNY",
            "counterparty":"店","note":"餐费","accounts":["零钱"],"issue_codes":[]},
            "entry":{"edit_ref":"edit","note":"餐费","counterparty":"店","category_id":null},
            "planned_action":"create_posted","source_type":"wechat","source_payload":{"订单":"0001"},
            "account_id":"42","components":[{"source_account_ref":"src","label":"零钱","account_id":"42",
            "amount":"-3","currency":"CNY"}]}"""
        suspend fun read(body:String) = CashLedgerCalls { ClientHttpResponse(200,body) }.onlinePlanDetail("t","w",request)
        assertEquals("edit",read(json).entry.editRef)
        for (bad in listOf(json.replace("edit_ref","other"),json.replaceFirst("42","99"),
            json.replace("create_posted","save_draft"),json.replace("0001","x").replace("""{"订单":"x"}""","{}"),
            json.replaceFirst("CNY","USD"),json.replaceFirst("-3","-4"))) {
            assertFailsWith<ClientOperationFailure> { read(bad) }
        }
        Unit
    }

    @Test
    fun summaryRejectsAnotherPlanOrInconsistentCounts() = runBlocking {
        val input = com.finance.tracker.business.contracts.OnlineSummaryRequestDto("s","p","UTC")
        val group = """{"count":1,"months":[{"month":"2026-05","currencies":[]}]}"""
        val json = """{"session_id":"s","plan_id":"p","timezone":"UTC","all":$group,"confirmed":{"count":0,"months":[]},"pending":$group,"duplicate_count":1,"skipped_count":0}"""
        suspend fun read(body:String) = CashLedgerCalls { ClientHttpResponse(200,body) }.onlinePlanSummary("t","w",input)
        assertEquals(1,read(json).all.count)
        for (bad in listOf(json.replace("UTC","Asia/Shanghai"),json.replace("plan_id","other_id"),
            json.replace(",\"currencies\":[]",""),json.replace("\"plan_id\":\"p\"","\"plan_id\":\"q\""),
            json.replaceFirst("1","2"),json.replace("2026-05","2026-13"))) {
            assertFailsWith<ClientOperationFailure> { read(bad) }
        }
        Unit
    }

    @Test
    fun previewPagesRejectMismatchedRowsAndIncompleteWindows() = runBlocking {
        val items = com.finance.tracker.business.contracts.OnlineItemsRequestDto("s","p",1,null,0,"confirmed")
        val skipped = com.finance.tracker.business.contracts.OnlineProcessingRequestDto("s","p",1,null)
        val prefix = """{"session_id":"s","plan_id":"p","start_index":0,"total_count":1,"next_cursor":null,"items":["""
        val body = prefix + """{"preview_item_id":"i","row_ref":"r","file_ref":"f","confirmation_status":"confirmed",
            "anticipated_state":"posted","statistics_eligible":true,"occurred_at":"2025-01-01T08:00:00Z",
            "record_type":"expense","record_subtype":"ordinary","amount":"-28","currency":"CNY",
            "counterparty":"商店","note":"咖啡","accounts":["零钱"],"issue_codes":[]}]}"""
        suspend fun page(json:String) = CashLedgerCalls { ClientHttpResponse(200,json) }.onlinePlanItems("t","w",items)
        assertEquals("-28",page(body).items.single().amount)
        for (bad in listOf(body.replace("\"p\"", "\"q\""),body.replace("confirmed","pending"),
            body.replace("count\":1","count\":2"),body.replace("posted","draft"),body.replace("index\":0","index\":1"))) {
            assertEquals("protocol_error",assertFailsWith<ClientOperationFailure> {page(bad)}.code)
        }
        val tail = prefix.replace("index\":0", "index\":1") + "]}"
        assertFailsWith<ClientOperationFailure> {
            CashLedgerCalls { ClientHttpResponse(200,tail) }.onlinePlanItems("t","w",items.copy(cursor = "next", startIndex = null))
        }
        val detail = prefix + """{"row_ref":"r","file_ref":"f","planned_action":"skip","code":"conflict","message":"订单不一致"}]}"""
        suspend fun processing(json:String) = CashLedgerCalls { ClientHttpResponse(200,json) }.onlinePlanProcessing("t","w",skipped)
        assertEquals("skip",processing(detail).items.single().plannedAction)
        assertFailsWith<ClientOperationFailure> { processing(detail.replace("skip","create_posted")) }
        Unit
    }

    @Test
    fun onlinePlanMustAdvanceOnlyTheRequestedSession() = runBlocking {
        val input = com.finance.tracker.business.contracts.CreateOnlinePlanDto("session",3,"old",emptyList())
        val body = """{"session_id":"session","session_revision":4,"plan_id":"new","expires_at":"expiry",
            "posted_count":1,"draft_count":0,"processing_count":2}"""
        suspend fun plan(json:String) = CashLedgerCalls { request ->
            assertEquals("/api/v1/cash-import/plans", request.path)
            assertEquals("POST", request.method)
            assertEquals("w", request.headers["x-ft-workspace-id"])
            ClientHttpResponse(200, json)
        }.createOnlinePlan("token","w",input)
        assertEquals("new",plan(body).planId)
        for (bad in listOf(body.replace(":4",":3"),body.replace("new","old"),body.replace("new",""),
            body.replace("session\"", "foreign\""),body.replace(":1",":3"),body.replace(":0",":-1"))) {
            assertEquals("protocol_error", assertFailsWith<ClientOperationFailure> { plan(bad) }.code)
        }
    }

    @Test
    fun cancelImportVerifiesClosedSession() = runBlocking {
        val body = """{"session_id":"original","session_revision":4,"state":"closed"}"""
        suspend fun cancel(json: String) = CashLedgerCalls { request ->
            assertEquals("/api/v1/cash-import/cancel", request.path)
            assertEquals("POST", request.method)
            assertEquals("w", request.headers["x-ft-workspace-id"])
            assertEquals("""{"session_id":"original"}""", (request.body as ClientHttpBody.Json).text)
            ClientHttpResponse(200, json)
        }.cancelImport("token", "w", com.finance.tracker.business.contracts.ImportContextRequestDto("original"))
        assertEquals(4L, cancel(body).sessionRevision)
        for (bad in listOf(body.replace("original", "other"), body.replace("4", "0"), body.replace("closed", "open"))) {
            assertEquals("protocol_error", assertFailsWith<ClientOperationFailure> { cancel(bad) }.code)
        }
    }

    @Test
    fun importContextRejectsAnotherSessionAndBrokenAccountReferences() = runBlocking {
        val body = """{"session_id":"session","session_revision":2,"expires_at":"2026-12-17T01:00:00Z","state":"open",
            "files":[{"file_ref":"a","client_file_ref":"local","source_type":"alipay","recognized_row_count":1}],
            "source_accounts":[{"source_account_ref":"s","source_type":"alipay","display_name":"余额","currencies":["CNY"],
            "row_count":1,"suggested_account_id":"2","expected_account_revision":1,"basis":"confirmed_mapping","selection_recorded":false,"selected_account_id":null}],
            "can_preview":true,"last_plan_id":null}"""
        suspend fun load(json: String) = CashLedgerCalls { request ->
            assertEquals("/api/v1/cash-import/context", request.path)
            assertEquals("POST", request.method)
            assertEquals("w", request.headers["x-ft-workspace-id"])
            ClientHttpResponse(200, json)
        }.importContext("token", "w", com.finance.tracker.business.contracts.ImportContextRequestDto("session"))
        assertEquals("2", load(body).sourceAccounts.single().suggestedAccountId)
        val noSource = body.substringBefore("\"source_accounts\":") +
            "\"source_accounts\":[],\"can_preview\":true,\"last_plan_id\":null}"
        assertEquals(true, load(noSource).canPreview)
        for (bad in listOf(body.replace("\"session\"", "\"foreign\""), body.replace("revision\":2", "revision\":0"),
            body.replace("revision\":1", "revision\":null"), body.replace("\"s\"", "\"\""))) {
            assertEquals("protocol_error", assertFailsWith<ClientOperationFailure> { load(bad) }.code)
        }
    }

    @Test
    fun catalogRequiresCompleteOptionsAndConsistentRevisions() = runBlocking {
        val item = """{"id":"a","parent_id":null,"description":null,"name":"餐饮","ancestors":[],"depth":1,"sort_order":0,"revision":3}"""
        val body = """{"accounts":[],"options":{"record_types":[],"relation_types":[]},
            "categories":{"revision":3,"items":[$item]}}"""
        suspend fun load(json: String) = CashLedgerCalls { request ->
            assertEquals("/api/v1/cash-ledger/catalog", request.path)
            assertEquals("GET", request.method)
            assertEquals("w", request.headers["x-ft-workspace-id"])
            assertEquals(null, request.body)
            ClientHttpResponse(200, json)
        }.cashCatalog("token", "w")
        assertEquals("餐饮", load(body).categories.items.single().name)
        for (bad in listOf(body.replace("record_types", "typo"), body.replaceFirst("revision\":3", "revision\":2"))) {
            assertEquals("protocol_error", assertFailsWith<ClientOperationFailure> { load(bad) }.code)
        }
    }

    @Test
    fun groupRejectsInvalidVersionsAndIncompleteOrAmbiguousMembers() = runBlocking {
        val item = """{"transaction_id":"2","row_revision":3,"confirmation_status":"confirmed"}"""
        fun body(rows: String, version: Int = 1) = """{"projection_version":$version,"members":[$rows]}"""
        for (bad in listOf(body(""), body(item, -1), body("$item,$item"), body(item.replace("confirmed","unknown")),
            body(item.replace(":3", ":0")), body(item.replace("\"2\"", "\"not-an-id\"")))) {
            val api = CashLedgerCalls { ClientHttpResponse(200, bad) }
            assertEquals("protocol_error", assertFailsWith<ClientOperationFailure> {
                api.cashMembers("token", "w", com.finance.tracker.business.contracts.CashMembersRequestDto("cash-entry:test"))
            }.code)
        }
    }

    @Test
    fun requestAndExactResponse() = runBlocking {
        val api = CashLedgerCalls { request ->
            assertEquals("/api/v1/cash-ledger/page", request.path)
            assertEquals("POST", request.method)
            assertEquals("w", request.headers["x-ft-workspace-id"])
            assertEquals("token", request.token)
            val body = request.body as ClientHttpBody.Json
            assertEquals(input, clientJson.decodeFromString<CashPageRequestDto>(body.text))
            ClientHttpResponse(
                200,
                """{"projection_version":9007199254740993,"items":[],"page_size":20,"filters":{},
                    "filter_options":{"categories":[],"currencies":[],"economic_types":[]},
                    "monthly_summaries":[{"month":"2026-10","currencies":[{"currency":"CNY",
                    "income":"199999999999999999999.999999999999999998","expense":"0"}]}],
                    "pending_item_count":0,"month_positions":[],"start_index":0,"total_count":0,
                    "items_before":0,"items_after":0,"snapshot":"scope"}""",
            )
        }
        val result = api.cashPage("token", "w", input)
        assertEquals(9007199254740993L, result.projectionVersion)
        assertEquals("scope", result.snapshot)
        assertEquals("199999999999999999999.999999999999999998", result.monthlySummaries.single().currencies.single().income)
    }

    @Test
    fun retainRequestedOffsetWhenLedgerShrinks() = runBlocking {
        val response = """{"items":[],"projection_version":4,"page_size":20,"filters":{},
            "filter_options":{"categories":[],"currencies":[],"economic_types":[]},
            "monthly_summaries":[],"pending_item_count":0,"month_positions":[],"start_index":42,
            "items_before":2,"items_after":0,"total_count":2,"snapshot":"new"}"""
        val api = CashLedgerCalls { ClientHttpResponse(200, response) }
        assertEquals(42, api.cashPage("token", "w", input.copy(startIndex = 42)).startIndex)
        assertFailsWith<ClientOperationFailure> { api.cashPage("token", "w", input) }
        Unit
    }

    @Test
    fun rejectIncompleteOrMixedPages() = runBlocking {
        val row = """{"projection_id":"cash-entry:3","occurred_at":null,"counterparty":"","note":"",
            "amount":"2","currency":"CNY","economic_type":"income","composition":[],"member_count":1,
            "accepted_relation_summary":[],"source_types":[],"record_id":"id","visible":true,
            "state":"posted","statistics_eligible":true,"attention_count":0,"confirmation_status":"confirmed",
            "projection_version":3,"transaction_id":"1","attention_codes":[],"component_accounts":[]}"""
        val page = """{"items":[$row],"projection_version":3,"page_size":20,"filters":{},
            "filter_options":{"categories":[],"currencies":[],"economic_types":[]},
            "monthly_summaries":[],"pending_item_count":0,"month_positions":[],"start_index":0,
            "items_before":0,"items_after":0,"total_count":1,"snapshot":"scope"}"""
        suspend fun read(json: String) = CashLedgerCalls { ClientHttpResponse(200, json) }
            .cashPage("token", "w", input.copy(expectedSnapshot = "scope"))
        assertEquals("posted", read(page).items.single().state)
        for (bad in listOf(
            page.replace("scope", "changed"),
            page.replace(""","snapshot":"scope"""", ""),
            page.replaceFirst(""""projection_version":3,""", ""),
            page.replaceFirst(""""projection_version":3""", """"projection_version":2"""),
            page.replace(""","component_accounts":[]""", ""),
            page.replace(""""state":"posted",""", ""),
            page.replace(""""statistics_eligible":true,""", ""),
            page.replace(""""confirmation_status":"confirmed",""", ""),
        )) {
            assertEquals("protocol_error", assertFailsWith<ClientOperationFailure> { read(bad) }.code)
        }
    }

    @Test
    fun errorsRemainDistinct() = runBlocking {
        val incomplete = """{"projection_version":1,"items":[],"page_size":20,"filters":{},
            "filter_options":{"categories":[],"currencies":[],"economic_types":[]},
            "monthly_summaries":[{"month":"2026-10"}],"pending_item_count":0,"month_positions":[],
            "start_index":0,"items_before":0,"items_after":0,"total_count":0,"snapshot":"scope"}"""
        for ((response, code) in listOf(
            ClientHttpResponse(200, incomplete) to "protocol_error",
            ClientHttpResponse(409, """{"error":{"code":"read_snapshot_changed"}}""") to "read_snapshot_changed",
            ClientHttpResponse(200, """{"projection_version":1}""") to "protocol_error",
        )) {
            val failure = assertFailsWith<ClientOperationFailure> {
                CashLedgerCalls { response }.cashPage("token", "w", input)
            }
            assertEquals(code, failure.code)
        }
        assertFailsWith<ClientNetworkUnavailable> {
            CashLedgerCalls { throw ClientNetworkUnavailable() }.cashPage("token", "w", input)
        }
        Unit
    }
}
