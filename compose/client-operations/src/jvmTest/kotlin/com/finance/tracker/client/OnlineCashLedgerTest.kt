package com.finance.tracker.client

import com.finance.tracker.business.contracts.CashFiltersDto
import com.finance.tracker.business.contracts.CashPageRequestDto
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

class OnlineCashLedgerTest {
    private val input = CashPageRequestDto(
        filters = CashFiltersDto(counterparty = "门店", importTransactionIds = setOf("7", "9")),
        timezone = "Asia/Shanghai",
        startIndex = 0,
        limit = 20,
    )

    @Test
    fun relationResultDoesNotRequireARowProjection() = runBlocking {
        val input = com.finance.tracker.business.contracts.OnlineResultsRequestDto("receipt", "relation", "0", 1)
        val json = """{"receipt_id":"receipt","result_kind":"relation","next_after":null,"projection_version":5,
            "items":[{"result_id":"47","item_ref":"9007199254740993","outcome":"draft","transaction_id":null,
            "operation_ref":null,"account_id":null,"relation_id":"9007199254740993","code":null}],
            "projection_refs":[]}"""
        val page = CashLedgerCalls { ClientHttpResponse(200, json) }.onlineImportResults("t", "w", input)
        assertEquals("9007199254740993", page.items.single().relationId)
        assertEquals("draft", page.items.single().outcome)
    }

    @Test
    fun resultPageRejectsForeignReceiptCursorAndTargets() = runBlocking {
        val input = com.finance.tracker.business.contracts.OnlineResultsRequestDto("receipt","row","0",1)
        val json = """{"receipt_id":"receipt","result_kind":"row","next_after":"47","projection_version":5,
            "items":[{"result_id":"47","item_ref":"item","outcome":"draft","transaction_id":"9",
            "operation_ref":null,"account_id":null,"relation_id":null,"code":"account_missing"}],
            "projection_refs":[{"transaction_id":"9","projection_id":"cash-entry:entry"}]}"""
        suspend fun read(body:String, after:String = "0") =
            CashLedgerCalls { ClientHttpResponse(200,body) }.onlineImportResults("t","w",input.copy(after=after))
        assertEquals("47",read(json).nextAfter)
        for (bad in listOf(json.replaceFirst("47","48"),json.replaceFirst("row","relation"),
            json.replaceFirst("9","8"),json.replace("draft","duplicate"),json.replace("cash-entry:entry",""),
            json.replace("receipt_id","foreign_id"))) {
            assertFailsWith<ClientOperationFailure> { read(bad) }
        }
        assertFailsWith<ClientOperationFailure> { read(json,"47") }
        Unit
    }

    @Test
    fun importReceiptMustBelongToThisCommandOrItsResolvedSession() = runBlocking {
        val command = com.finance.tracker.business.contracts.ConfirmOnlineImportDto("s","p",3)
        val json = """{"session_id":"s","plan_id":"p","session_revision":3,"operation_kind":"import_confirm",
            "receipt_id":"receipt","created_at":"2026-01-01T00:00:00Z","ledger_seq":"5","committed":true,
            "status":"completed","commit_outcome":{"has_new_failures":false,"has_business_writes":true,"reason_codes":[]},
            "posted_count":2,"draft_count":1,"duplicate_count":0,"skipped_count":0,"updated_count":0,"deferred_count":0}"""
        fun calls(body:String) = CashLedgerCalls {
            assertEquals("original",it.headers["idempotency-key"])
            assertEquals("w",it.headers["x-ft-workspace-id"])
            ClientHttpResponse(200,body)
        }
        suspend fun confirm(body:String) = calls(body).confirmOnlineImport("t","w","original",command)
        suspend fun resolve(body:String) = calls(body).resolveOnlineImport("t","w","original",command)
        val other = json.replace(""":"p"""",""":"later"""").replace("revision\":3","revision\":5")
        assertEquals("receipt",confirm(json).receiptId)
        val changesOnly = json.replace("posted_count\":2", "posted_count\":0").replace("draft_count\":1", "draft_count\":0")
        assertFailsWith<ClientOperationFailure> { confirm(changesOnly) }
        assertEquals(1, confirm(changesOnly.replace("updated_count\":0", "updated_count\":1")).updatedCount)
        assertEquals(1, confirm(changesOnly.replace("deferred_count\":0", "deferred_count\":1")).deferredCount)
        for (bad in listOf(other,json.replace("completed","unexpected"),json.replace("true","false"),json.replace("count\":2","count\":-1"),
            json.replace("import_confirm","account_create"),json.replace("seq\":\"5\"","seq\":\"-1\""))) {
            assertFailsWith<ClientOperationFailure> { confirm(bad) }
        }
        for (status in listOf("failed", "no_changes", "partial")) {
            val invalid = json.replace("completed", status)
            assertFailsWith<ClientOperationFailure> { confirm(invalid) }
            assertFailsWith<ClientOperationFailure> { resolve("""{"status":"committed","receipt":$invalid}""") }
        }
        val settled = """{"status":"committed","receipt":$other}"""
        assertEquals("later",resolve(settled).receipt?.planId)
        assertFailsWith<ClientOperationFailure> { resolve(settled.replace("committed","retryable")) }
        assertFailsWith<ClientOperationFailure> { resolve("""{"status":"committed","receipt":null}""") }
        assertFailsWith<ClientOperationFailure> { resolve(settled.replace("session_id\":\"s","session_id\":\"other")) }
        Unit
    }

    @Test
    fun detailRejectsForeignItemsOrFabricatedComponents() = runBlocking {
        val request = com.finance.tracker.business.contracts.OnlineDetailRequestDto("s","p","item")
        val json = """{"session_id":"s","plan_id":"p",
            "item":{"preview_item_id":"item","row_ref":"r","file_ref":"file","confirmation_status":"confirmed",
            "anticipated_state":"posted","statistics_eligible":true,"occurred_at":"2026-01-03T00:00:00Z",
            "record_type":"consumption","record_subtype":"not_applicable","amount":"-3","currency":"CNY",
            "counterparty":"店","note":"餐费","accounts":["零钱"],"issue_codes":[],"net_amount":null,"is_update":false,
            "category_id":null},
            "source_note":"来源说明","source_counterparty":"原交易方",
            "entry":{"edit_ref":"edit","editable_fields":["note"],"counterparty_account":"","counterparty_account_attrs":[],"note":"餐费","counterparty":"店","category_id":null},
            "relations":[],"changes":[],"planned_action":"create_posted","allowed_actions":["apply","defer"],"editable_fields":[],"source_type":"wechat","source_payload":{"订单":"0001"},
            "account_id":"42","components":[{"source_account_ref":"src","ordinal":0,"label":"零钱","account_id":"42",
            "amount":"-3","currency":"CNY"}]}"""
        suspend fun read(body:String) = CashLedgerCalls { ClientHttpResponse(200,body) }.onlinePlanDetail("t","w",request)
        assertEquals("edit",read(json).entry.editRef)
        val mixed = json.substringBefore(""""account_id":"42","components"""")
            .replace("wechat","alipay").replace("confirmed","pending")
            .replace("create_posted","save_draft").replace("posted","draft")
            .replace(""""statistics_eligible":true""", """"statistics_eligible":false""")
            .replace(""""issue_codes":[]""", """"issue_codes":["account_missing"]""") +
            """"account_id":null,"components":[{"source_account_ref":"src","ordinal":0,"label":"余额","account_id":"42",
            "amount":"-1","currency":"CNY"},{"source_account_ref":null,"ordinal":1,"label":"","account_id":null,
            "amount":"-2","currency":"CNY"}]}"""
        assertNull(read(mixed).components.last().sourceAccountRef)
        for (bad in listOf(
            mixed.replace("alipay","wechat"),
            mixed.replace(""""source_account_ref":"src"""",""""source_account_ref":null"""),
            mixed.replace(""""source_account_ref":null""",""""source_account_ref":""""""),
            json.replace(""""source_account_ref":"src"""",""""source_account_ref":null""")
        )) assertFailsWith<ClientOperationFailure> { read(bad) }
        val pending = json.replace("confirmed", "pending").replace(""""issue_codes":[]""", """"issue_codes":["relation_pending"]""")
        val peer = """{"suggestion_id":"pair","kind":"refund_offset","action":"defer","is_primary":true,"merged_refund":null,
            "peer":{"folded_source":null,"row_ref":"other","transaction_id":null,"account_id":"42","currency":"CNY",
            "amount":"3","occurred_at":"2026-01-03T01:00:00Z","counterparty":"店","note":""}}"""
        val linked = pending.replace(""""relations":[]""", """"relations":[$peer]""")
        val partial = peer.replace(""""amount":"3"""", """"amount":"1"""")
        val second = partial.replace("pair", "pair2").replace("other", "other2")
        val multiple = linked.replace(peer, "$partial,$second")
        assertEquals(2, read(multiple).relations.size)
        for (bad in listOf(multiple.replace("pair2","pair"), multiple.replace("other2","other"),
            multiple.replace("refund_offset","transfer_pair"), multiple.replace("defer","accept"))) {
            assertFailsWith<ClientOperationFailure> { read(bad) }
        }
        val excluded = json.replace(""""statistics_eligible":true""", """"statistics_eligible":false""")
        assertFailsWith<ClientOperationFailure> { read(excluded) }
        val accepted = excluded.replace(""""net_amount":null""", """"net_amount":"0"""")
            .replace(""""relations":[]""", """"relations":[${peer.replace("defer","accept")}]""")
        val source = """{"edit_ref":"edit2","source_note":"退货","source_counterparty":"商店","source_payload":{"订单":"0002"}}"""
        val combined = accepted.replace(""""folded_source":null""", """"folded_source":$source""")
        assertEquals("edit2", read(combined).relations.single().peer?.foldedSource?.editRef)
        val expense = """{"folded_source":null,"row_ref":null,"transaction_id":"91","account_id":"42",
            "amount":"-3","currency":"CNY","occurred_at":"2026-01-03T00:00:00Z","counterparty":"店","note":""}"""
        val refund = expense.replace("91","92").replace("-3","3")
        val merged = """{"relation_id":"90","expense":$expense,"refund":$refund}"""
        fun joint(body: String, value: String) = body.replace(""""merged_refund":null""", """"merged_refund":$value""")
        assertEquals("90", read(joint(combined, merged)).relations.single().mergedRefund?.relationId)
        for (bad in listOf(merged.replace("91","92"), merged.replace("42","43"),
            merged.replace("CNY","USD"), merged.replace("-3","-4"))) {
            assertFailsWith<ClientOperationFailure> { read(joint(combined, bad)) }
        }
        val returnedPeer = """{"suggestion_id":"bank","kind":"payment_mirror","action":"defer",
            "is_primary":false,"merged_refund":$merged,"peer":$expense}"""
        val alreadyReturned = linked.replace(peer, returnedPeer)
        assertEquals("92", read(alreadyReturned).relations.single().mergedRefund?.refund?.transactionId)
        val prior = """"row_ref":null,"transaction_id":"91""""
        fun currentRow(ref: String) = """"row_ref":"$ref","transaction_id":null"""
        val refreshed = alreadyReturned.replace(prior, currentRow("updated"))
        assertEquals("updated", read(refreshed).relations.single().mergedRefund?.expense?.rowRef)
        assertFailsWith<ClientOperationFailure> { read(refreshed.replaceFirst("updated","foreign")) }
        for (bad in listOf(alreadyReturned.replaceFirst("91","98"), alreadyReturned.replace("92","91"),
            alreadyReturned.replace("defer","accept"), alreadyReturned.replaceFirst(""""amount":"3"""",""""amount":"4""""),
            alreadyReturned.replace("payment_mirror","refund_offset"))) {
            assertFailsWith<ClientOperationFailure> { read(bad) }
        }
        val peerFields = """"account_id":"42","currency":"CNY""""
        for (bad in listOf(peerFields.replace("42","43"), peerFields.replace("CNY","USD"))) {
            assertFailsWith<ClientOperationFailure> { read(joint(combined.replace(peerFields, bad), merged)) }
        }
        assertFailsWith<ClientOperationFailure> { read(joint(linked, merged)) }
        val mirror = combined.replace("refund_offset", "payment_mirror").replace(""""amount":"3"""", """"amount":"-3"""")
            .replace(""""net_amount":"0"""", """"net_amount":"-3"""")
            .replace(""""statistics_eligible":false""", """"statistics_eligible":true""")
        assertEquals("payment_mirror", read(mirror).relations.single().kind)
        fun withSuggestion(body: String, extra: String) = body.replace("confirmed","pending")
            .replace(""""issue_codes":[]""", """"issue_codes":["relation_pending"]""")
            .replace(""""relations":[""", """"relations":[$extra,""")
        val otherRefund = peer.replace("pair", "later").replace("other", "third")
        val otherPayment = otherRefund.replace("refund_offset", "payment_mirror")
            .replace(""""amount":"3"""", """"amount":"-3"""")
        val pendingRefund = withSuggestion(mirror, otherRefund)
        val pendingPayment = withSuggestion(combined, otherPayment)
        val returnedItem = accepted.replace("consumption", "refund")
            .replace(""""amount":"-3"""", """"amount":"3"""")
            .replace(peer.replace("defer", "accept"), otherPayment.replace("payment_mirror", "refund_offset")
                .replace("defer", "accept").replace("is_primary\":true", "is_primary\":false"))
        val matchingRefund = peer.replace("refund_offset", "payment_mirror")
            .replace(""""kind":""", """"review_together":true,"kind":""")
        val pendingGroup = withSuggestion(returnedItem, matchingRefund)
        assertEquals("refund", read(pendingGroup).item.recordType)
        assertFailsWith<ClientOperationFailure> { read(pendingGroup.replace("review_together\":true","review_together\":false")) }
        assertFailsWith<ClientOperationFailure> { read(pendingGroup.replace("is_primary\":false","is_primary\":true")) }
        val jointPayment = returnedPeer.replace("\"is_primary\":false", "\"is_primary\":true,\"review_together\":true")
        val jointPreview = withSuggestion(combined, jointPayment)
        assertEquals("92", read(jointPreview).relations.first().mergedRefund?.refund?.transactionId)
        assertFailsWith<ClientOperationFailure> { read(withSuggestion(combined, returnedPeer)) }
        assertFailsWith<ClientOperationFailure> { read(jointPreview.replace("defer","accept")) }
        assertFailsWith<ClientOperationFailure> { read(jointPreview.replace("payment_mirror","refund_offset")) }
        assertEquals("-3", read(pendingRefund).item.netAmount)
        fun withSourceTime(body: String) = body.replace(""""source_type":"wechat"""",
            """"source_type":"icbc_credit","source_occurred_at":"2026-01-03T00:00:02Z"""")
        val reversed = pendingRefund.replace(""""action":"accept","is_primary":true""",
            """"action":"accept","is_primary":false""")
        val paidAt = withSourceTime(reversed).replace("01-03T01:00:00Z", "01-03T00:00:00Z")
        assertEquals("2026-01-03T00:00:02Z", read(paidAt).sourceOccurredAt)
        assertFailsWith<ClientOperationFailure> { read(withSourceTime(reversed)) }
        assertFailsWith<ClientOperationFailure> { read(withSourceTime(pendingRefund)) }
        assertFailsWith<ClientOperationFailure> { read(withSourceTime(json)) }
        assertEquals("0", read(pendingPayment).item.netAmount)
        assertEquals(2, read(linked.replace(peer, "$otherPayment,$peer")).relations.size)
        assertEquals(2, read(reversed).relations.size)
        for (bad in listOf(withSuggestion(mirror, otherPayment), withSuggestion(combined, otherRefund),
            pendingPayment.replace("defer","accept"), pendingRefund.replace("defer","accept"),
            pendingPayment.replace("third","other"), pendingRefund.replace("later","pair"),
            pendingRefund.replace("refund_offset","transfer_pair"),
            pendingRefund.replace(""""amount":"3"""", """"amount":"-3""""),
            pendingRefund.replace(""""amount":"3"""", """"amount":"4""""),
            pendingRefund.replace(""""folded_source":null""", """"folded_source":$source"""),
            pendingPayment.replace(""""amount":"-3","occurred_at"""", """"amount":"-2","occurred_at""""))) {
            assertFailsWith<ClientOperationFailure> { read(bad) }
        }
        assertEquals("payment_mirror", read(mirror.replace(""""net_amount":"-3"""", """"net_amount":"-3.00"""")).relations.single().kind)
        for (bad in listOf(mirror.replace(""""net_amount":"-3"""", """"net_amount":"-99""""),
            mirror.replace(""""net_amount":"-3"""", """"net_amount":"-0""""),
            mirror.replace(""""amount":"-3","occurred_at"""", """"amount":"-4","occurred_at""""),
            mirror.replaceFirst(""""account_id":"42"""", """"account_id":"77""""),
            mirror.replace("consumption", "transfer_out"))) {
            assertFailsWith<ClientOperationFailure> { read(bad) }
        }
        assertFailsWith<ClientOperationFailure> { read(mirror.replace(""""amount":"-3"""", """"amount":"3"""")) }
        assertFailsWith<ClientOperationFailure> { read(mirror.replace(""""net_amount":"-3"""", """"net_amount":"0"""")) }
        assertFailsWith<ClientOperationFailure> { read(combined.replace("edit2","edit")) }
        assertFailsWith<ClientOperationFailure> { read(combined.replace("accept","defer")) }
        assertEquals("accept", read(accepted).relations.single().action)
        assertFailsWith<ClientOperationFailure> { read(accepted.replace(""""net_amount":"0"""", """"net_amount":"1"""")) }
        assertFailsWith<ClientOperationFailure> { read(accepted.replace(""""net_amount":"0"""", """"net_amount":null""")) }
        assertFailsWith<ClientOperationFailure> { read(accepted.replace("confirmed","pending")) }
        assertFailsWith<ClientOperationFailure> { read(accepted.replace("refund_offset","transfer_pair")) }
        assertFailsWith<ClientOperationFailure> { read(accepted.replace("accept","defer")) }
        assertEquals("other", read(linked).relations.single().peer?.rowRef)
        for (bad in listOf(pending, linked.replace("pending\"", "confirmed\""),
            linked.replace("other", "r"), linked.replace("other", " "),
            linked.replace(""""transaction_id":null""", """"transaction_id":"42""""),
            linked.replace("defer", "accept"))) {
            assertFailsWith<ClientOperationFailure> { read(bad) }
        }
        val update = json.replace("create_posted", "update_posted")
            .replace(""""statistics_eligible":true""", """"statistics_eligible":false""")
            .replace(""""is_update":false""", """"is_update":true""")
            .replace("""["note"]""", "[]")
        assertFailsWith<ClientOperationFailure> { read(update) }
        val changes = """[{"field":"counterparty","source_field":null,"before":"","after":"店"}]"""
        val changed = update.replace(""""changes":[]""", """"changes":$changes""")
        assertEquals("店", read(changed).changes.single().after)
        val accountChange = changed.replace(""""field":"counterparty"""", """"field":"counterparty_account"""")
            .replace(""""before":"","after":"店"""", """"before":"0123","after":""""")
        assertEquals("0123", read(accountChange).changes.single().before)
        assertFailsWith<ClientOperationFailure> { read(accountChange.replace(""""source_field":null""", """"source_field":"支付方式"""")) }
        assertFailsWith<ClientOperationFailure> { read(accountChange.replace(""""field":"counterparty_account"""", """"field":"unrelated"""")) }
        val currentOffset = changed.replace("confirmed","pending")
            .replace(""""issue_codes":[]""", """"issue_codes":["relation_pending"]""")
            .replace(""""relations":[]""", """"relations":[$returnedPeer]""")
            .replaceFirst(prior, currentRow("r")).replace(prior, currentRow("bank"))
        assertEquals("r", read(currentOffset).relations.single().mergedRefund?.expense?.rowRef)
        assertFailsWith<ClientOperationFailure> { read(currentOffset.replaceFirst(currentRow("r"), currentRow("wrong"))) }
        assertFailsWith<ClientOperationFailure> { read(changed.replace("\"before\":\"\"", "\"before\":\"店\"")) }
        assertEquals(listOf("apply","defer"),read(json).allowedActions)
        for (bad in listOf(json.replace("ordinal\":0","ordinal\":1"),json.replace("apply","defer"),json.replace("apply","keep_existing"),
            json.replace("edit_ref","other"),json.replace("""["note"]""","""["amount"]"""),json.replaceFirst("42","99"),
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
        val json = """{"session_id":"s","plan_id":"p","timezone":"UTC","all":$group,"confirmed":{"count":0,"months":[]},"pending":$group,"can_commit":true,"duplicate_count":1,"skipped_count":0,"updated_count":0,"deferred_count":0,"posted_count":0,"draft_count":1,"folded_count":0}"""
        suspend fun read(body:String) = CashLedgerCalls { ClientHttpResponse(200,body) }.onlinePlanSummary("t","w",input)
        assertEquals(1,read(json).all.count)
        val folded = """{"session_id":"s","plan_id":"p","timezone":"UTC","all":$group,"confirmed":$group,"pending":{"count":0,"months":[]},"can_commit":true,"duplicate_count":0,"skipped_count":0,"updated_count":0,"deferred_count":0,"posted_count":2,"draft_count":0,"folded_count":1}"""
        assertEquals(1, read(folded).all.count)
        assertFailsWith<ClientOperationFailure> { read(folded.replace("""folded_count":1""","""folded_count":2""")) }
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
            "counterparty":"商店","note":"咖啡","accounts":["零钱"],"issue_codes":[],"net_amount":null,"is_update":false,
            "category_id":null}]}"""
        suspend fun page(json:String) = CashLedgerCalls { ClientHttpResponse(200,json) }.onlinePlanItems("t","w",items)
        assertEquals("-28",page(body).items.single().amount)
        val blank = body.replace("expense","").replace("ordinary","")
        val draft = blank.replace("confirmed","pending").replace("posted","draft")
            .replace("true","false").replace("issue_codes\":[]","issue_codes\":[\"incomplete_record\"]")
        suspend fun pending(value: String) = CashLedgerCalls { ClientHttpResponse(200,value) }
            .onlinePlanItems("t","w",items.copy(confirmationStatus = "pending"))
        assertEquals("",pending(draft).items.single().recordType)
        assertFailsWith<ClientOperationFailure> { page(blank) }
        assertFailsWith<ClientOperationFailure> { pending(draft.replace("incomplete_record","account_missing")) }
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
        fun position(kind: String?, number: Int?): String {
            val value = kind?.let { "\"$it\"" }
            return detail.replace("\"message\"", "\"position_kind\":$value,\"row_number\":$number,\"message\"")
        }
        for (kind in listOf("csv_record", "worksheet_row")) {
            val row = processing(position(kind, 5)).items.single()
            assertEquals(kind, row.positionKind)
            assertEquals(5, row.rowNumber)
        }
        assertEquals(processing(detail), processing(position(null, null)))
        for (bad in listOf(position(null, 3), position("csv_record", null),
            position("worksheet_row", 0), position("csv_record", -1), position("batch_index", 2))) {
            assertFailsWith<ClientOperationFailure> { processing(bad) }
        }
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
        val ticket = """{"job_id":"50a4a154-5c93-42ef-b6b4-fc25f25f66d8"}"""
        var calls = 0
        val queued = CashLedgerCalls { request ->
            assertEquals("token", request.token)
            assertEquals("w", request.headers["x-ft-workspace-id"])
            if (calls++ > 0) {
                assertEquals("/api/v1/cash-import/preview-jobs", request.path)
                assertEquals(ticket, (request.body as ClientHttpBody.Json).text)
            }
            if (calls < 3) ClientHttpResponse(202, ticket) else ClientHttpResponse(200, body)
        }
        assertEquals("new", queued.createOnlinePlan("token","w",input).planId)
        assertEquals(3, calls)
        var invalidCalls = 0
        val invalid = CashLedgerCalls {
            ClientHttpResponse(202, if (invalidCalls++ == 0) ticket else ticket.replace("50a4","50a5"))
        }
        assertEquals("protocol_error", assertFailsWith<ClientOperationFailure> {
            invalid.createOnlinePlan("token","w",input)
        }.code)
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
            "files":[{"file_ref":"a","client_file_ref":"local","source_type":"alipay","recognized_row_count":1,"status":"ready","issue_code":null}],
            "source_accounts":[{"source_account_ref":"s","source_type":"alipay","display_name":"余额","currencies":["CNY"],
            "row_count":1,"suggested_account_id":"2","expected_account_revision":1,"basis":"confirmed_mapping","selection_recorded":false,"selected_account_id":null,"selected_account_revision":null}],
            "can_preview":true,"last_plan_id":null,"row_choices":[],"entry_choices":[]}"""
        suspend fun load(json: String) = CashLedgerCalls { request ->
            assertEquals("/api/v1/cash-import/context", request.path)
            assertEquals("POST", request.method)
            assertEquals("w", request.headers["x-ft-workspace-id"])
            ClientHttpResponse(200, json)
        }.importContext("token", "w", com.finance.tracker.business.contracts.ImportContextRequestDto("session"))
        assertEquals("2", load(body).sourceAccounts.single().suggestedAccountId)
        for (invalid in listOf(body.replace("ready","failed"), body.replace("ready","unknown"),
            body.replace("issue_code\":null","issue_code\":\"import_password_required\""))) {
            assertFailsWith<ClientOperationFailure> { load(invalid) }
        }
        val row = """{"row_ref":"r","action":"apply","patch":{}}"""
        val planned = body.replace("last_plan_id\":null","last_plan_id\":\"p\"")
        val part = """{"ordinal":0,"amount":null,"account_id":null,"currency":"CNY","label":null}"""
        val splitRow = row.replace("{}", """{"components":[$part,${part.replace(":0",":1")}]}""")
        val split = planned.replace("row_choices\":[]","row_choices\":[$splitRow]")
        assertEquals("r",load(split).rowChoices.single().rowRef)
        for (bad in listOf(split.replace("label","extra"),split.replace("label\":null","label\":true"),
            split.replace("label\":null","source_account_ref\":2"))) {
            assertFailsWith<ClientOperationFailure> { load(bad) }
        }
        val malformedRow = row.replace("{}", """{"components":false}""")
        val malformedEntry = """{"edit_ref":"e","patch":{"note":123}}"""
        for (bad in listOf(planned.replace("row_choices\":[]","row_choices\":[$malformedRow]"),
            planned.replace("entry_choices\":[]","entry_choices\":[$malformedEntry]"),
            body.replace("row_choices\":[]","row_choices\":[$row]"),
            planned.replace("row_choices\":[]","row_choices\":[$row,$row]"),
            planned.replace("row_choices\":[]","row_choices\":[$row]").replace("apply","other"))) {
            assertFailsWith<ClientOperationFailure> { load(bad) }
        }
        val noSource = body.substringBefore("\"source_accounts\":") +
            "\"source_accounts\":[],\"can_preview\":true,\"last_plan_id\":null,\"row_choices\":[],\"entry_choices\":[]}"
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
    fun pendingPageMustMatchItsReceipt() = runBlocking {
        val body = input.copy(filters = CashFiltersDto(confirmationStatus = "pending", importReceiptId = "receipt"))
        val response = """{"items":[],"projection_version":4,"page_size":20,
            "filters":{"import_receipt_id":"receipt","confirmation_status":"pending"},
            "filter_options":{"categories":[],"currencies":[],"economic_types":[]},
            "monthly_summaries":[],"pending_relation_count":0,"pending_item_count":0,"month_positions":[],"start_index":0,
            "items_before":0,"items_after":0,"total_count":0,"snapshot":"new"}"""
        suspend fun read(json: String) = CashLedgerCalls { ClientHttpResponse(200, json) }.cashPage("t", "w", body)
        assertEquals(0, read(response).totalCount)
        val relationCount = """"pending_relation_count":0,"""
        for (bad in listOf(response.replace("\"receipt\"", "\"other\""),
            response.replace(relationCount, ""),
            response.replace(relationCount, relationCount.replace("0", "-1")),
            response.replace(relationCount, relationCount.replace("0", "1")),
            response.replace("\"import_receipt_id\":\"receipt\",", ""),
            response.replace("pending\"", "confirmed\""),
            response.replace("count\":0,\"month_positions", "count\":1,\"month_positions"))) {
            assertFailsWith<ClientOperationFailure> { read(bad) }
        }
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
