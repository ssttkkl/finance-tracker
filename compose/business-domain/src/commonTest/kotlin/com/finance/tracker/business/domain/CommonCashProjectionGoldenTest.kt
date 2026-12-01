package com.finance.tracker.business.domain

import kotlin.time.Instant
import kotlinx.serialization.json.*
import kotlin.test.*

private typealias Fact=CashProjectionFact<Long,Instant>
private typealias Relation=CashProjectionRelation<Long>
private typealias Projection=CashProjection<Long,Instant>
private typealias Build=CashProjectionBuild<Long,Instant>
// Fixture value adapter only; production native Unicode and timestamp input adapters stay unchanged.
private val projectionFixtureValues=CashProjectionValues<Long,Instant>({it>0L},{runCatching {formatPythonCashTimestamp(it)}.isSuccess},{it.uppercase()})
private val rules=CashProjectionRules(projectionFixtureValues) {it.toString()}
internal object CommonProjectionGoldenCodec {
    private fun JsonObject.text(key: String): String?=this[key]?.takeUnless {it==JsonNull}?.jsonPrimitive?.content
    private fun JsonObject.time(key: String)=text(key)?.let(::parsePythonCashTimestamp)
    private fun JsonObject.id(key: String)=text(key)?.toLong()
    private fun JsonObject.fact()=CashProjectionFact.create(projectionFixtureValues,getValue("id").jsonPrimitive.long,id("account_id"),time("occurred_at"),text("amount"),text("currency"),
        text("counterparty")!!,text("category_id"),text("note")!!,text("source_type"),text("record_id")!!,id("funding_relation_id"),text("cash_granularity") ?: "atomic",
        text("state") ?: "posted",time("created_at"),this["needs_attention"]?.jsonPrimitive?.boolean ?: false,
        text("record_type"),text("record_subtype"),this["stable_source_key"]?.takeUnless {it==JsonNull}?.jsonArray?.map {it.jsonPrimitive.content} ?: emptyList(),
        text("record_origin") ?: "legacy")
    private fun JsonObject.relation(): Relation {
        val key=this["refund_allocation_key"]?.takeUnless {it==JsonNull}?.jsonArray?.let {it[0].jsonPrimitive.content to it[1].jsonPrimitive.content}
        return CashProjectionRelation.create(projectionFixtureValues,getValue("id").jsonPrimitive.long,text("kind")!!,id("primary_fact_id")!!,id("secondary_fact_id")!!,
            text("status") ?: "accepted",text("applied_amount"),key)
    }
    private fun value(input: Any?): JsonElement=when(input) {
        null ->JsonNull
        is CashAmount ->buildJsonObject {put("negative",input.representation.negative);put("coefficient",input.representation.coefficient);put("exponent",input.representation.exponent)}
        is LedgerArithmeticValue ->Json.parseToJsonElement(input.toPlainString())
        is Instant ->JsonPrimitive(input.epochSeconds*1_000_000+input.nanosecondsOfSecond/1000)
        is String ->JsonPrimitive(input)
        is Boolean ->JsonPrimitive(input)
        is Number ->JsonPrimitive(input)
        is Pair<*,*> ->JsonArray(listOf(value(input.first),value(input.second)))
        is List<*> ->JsonArray(input.map(::value))
        else ->error("unsupported_projection_golden_value")
    }
    private fun fields(vararg pairs: Pair<String,Any?>)=JsonObject(pairs.associate {(key,item) ->key to value(item)})
    private fun fact(item: CashProjectionFact<*,*>)=fields("id" to item.id,"account_id" to item.accountId,"occurred_at" to item.occurredAt,
        "amount" to item.amount,"currency" to item.currency,"counterparty" to item.counterparty,"category_id" to item.categoryId,"note" to item.note,
        "source_type" to item.sourceType,"record_id" to item.recordId,"funding_relation_id" to item.fundingRelationId,"cash_granularity" to item.cashGranularity,
        "state" to item.state,"created_at" to item.createdAt,"needs_attention" to item.needsAttention,
        "record_type" to item.recordType,"record_subtype" to item.recordSubtype,"stable_source_key" to item.stableSourceKey,
        "record_origin" to item.recordOrigin)
    private fun relation(item: CashProjectionRelation<*>)=fields("id" to item.id,"kind" to item.kind,"primary_fact_id" to item.primaryFactId,
        "secondary_fact_id" to item.secondaryFactId,"status" to item.status,"applied_amount" to item.appliedAmount,"refund_allocation_key" to item.refundAllocationKey)
    private fun projection(item: CashProjection<*,*>): JsonObject = JsonObject(fields("projection_id" to item.projectionId,"net_amount" to item.netAmount,
        "economic_type" to item.economicType?.value,"visible" to item.visible,"hidden_reason" to item.hiddenReason,"business_label" to item.businessLabel,
        "member_ids" to item.memberIds,"compositions" to item.compositions,"funding_relation_id" to item.fundingRelationId,"state" to item.state,
        "statistics_eligible" to item.statisticsEligible,"attention_count" to item.attentionCount,"occurred_at" to item.occurredAt,"sort_at" to item.sortAt,
        "confirmation_status" to item.confirmationStatus,"economic_root_ids" to item.economicRootIds)+mapOf("primary_record" to fact(item.primaryRecord),
        "members" to JsonArray(item.members.map {(member,roles) ->JsonArray(listOf(fact(member),value(roles)))}),"relations" to JsonArray(item.relations.map(::relation))))
    fun readFact(row: JsonObject)=row.fact()
    fun readRelation(row: JsonObject)=row.relation()
    fun <I:Comparable<I>,T:Comparable<T>> snapshot(result: CashProjectionBuild<I,T>)=buildJsonObject {
        put("projections",JsonArray(result.projections.map(::projection)));put("rules_version",result.rulesVersion);put("member_ids",value(result.memberIds.sorted()))
    }
}

class CommonCashProjectionGoldenTest {
    @Test fun representativeRetainsJsonTextOrderingAndExactLargeIdentifiers() {
        val id=9007199254740993L
        fun fact(value:Long,time:String)=CashProjectionFact.create(projectionFixtureValues,value,1L,
            Instant.parse(time),"-10.00","CNY","",null,"","alipay","r$value")
        val earlier=fact(id,"2026-10-01T00:00:00Z")
        val later=fact(id+1,"2026-10-01T00:00:00.001Z")
        val relation=CashProjectionRelation.create(projectionFixtureValues,1L,"payment_mirror",id,id+1)
        val row=rules.build(listOf(earlier,later),listOf(relation)).projections.single()
        // Preserve existing JSON lexical ordering: '.' precedes 'Z', regardless of chronology.
        assertEquals(id+1,row.primaryRecord.id)
        assertEquals(listOf(id+1,id),row.memberIds)
        assertEquals(CashAmount.parse("-10.00"),row.netAmount)
        assertEquals(listOf(id,id+1),row.economicRootIds)
    }
    @Test fun isolatedMixedMembersMatchObservedAndPublicGroupProjection() {
        val time = Instant.parse("2026-10-01T00:00:00Z")
        fun fact(id: Long, amount: String?, funding: Long? = null, draft: Boolean = false, attention: Boolean = false) =
            CashProjectionFact.create(projectionFixtureValues, id, 1L, if (draft) null else time,
                amount, if (draft) null else "CNY", "", null, "", "alipay", "r$id",
                fundingRelationId = funding, state = if (draft) "draft" else "posted", createdAt = time,
                needsAttention = attention)
        val facts = listOf(fact(1, "-10.000"), fact(2, "-10.000"), fact(3, "-0.000"),
            fact(4, "-0.000", 88L, attention = true), fact(5, "9999999999999999.0000000001"),
            fact(6, null, draft = true), fact(7, "12.3400", 89L))
        val relation = CashProjectionRelation.create(projectionFixtureValues, 88L, "payment_mirror", 1L, 2L)
        val visited = mutableListOf<List<Long>>()
        val observed = rules.build(facts, listOf(relation)) { group, links ->
            assertFalse(group is MutableList<*>)
            assertFalse(links is MutableList<*>)
            visited.add(group)
        }
        val result = rules.build(facts, listOf(relation))
        assertEquals(observed, result)
        assertEquals(listOf(listOf(1L, 2L), listOf(3L), listOf(4L), listOf(5L), listOf(7L)), visited)
        val byId = facts.associateBy { it.id }
        fun projection(id: Long) = result.projections.single { it.projectionId == "cash:$id" }
        for (id in listOf(3L, 4L, 5L, 7L)) {
            val actual = projection(id)
            assertEquals(rules.validateGroup(listOf(id), byId, emptyList()), actual)
            assertFalse(actual.memberIds is MutableList<*>)
            assertFalse(actual.members is MutableList<*>)
            assertFalse(actual.members.single().second is MutableList<*>)
            assertFalse(actual.relations is MutableList<*>)
            assertFalse(actual.compositions is MutableList<*>)
        }
        assertFalse(projection(3).visible)
        assertEquals("balance_adjustment", projection(3).hiddenReason)
        assertTrue(projection(4).visible)
        assertEquals("bank_security_transfer", projection(4).businessLabel)
        assertEquals("pending", projection(4).confirmationStatus)
        assertEquals(CashAmount.parse("9999999999999999.0000000001"), projection(5).netAmount)
        assertFalse(projection(6).statisticsEligible)
        val bad = CashProjectionRelation.create(projectionFixtureValues, 89L, "payment_mirror", 5L, 6L)
        assertEquals("projection.invalid_relation", assertFailsWith<CashProjectionDomainFailure> {
            rules.build(facts, listOf(relation, bad)) { _, _ -> error("validated endpoint must win") }
        }.code)
        assertEquals("projection.invalid_fact", assertFailsWith<CashProjectionDomainFailure> {
            rules.build(facts + facts.first(), listOf(relation, bad))
        }.code)
    }

    @Test fun closedConfirmedGroupsReuseOnlyTheSameValidatedFacts() {
        val time = Instant.parse("2026-10-02T00:00:00Z")
        fun fact(id: Long, amount: String) = CashProjectionFact.create(projectionFixtureValues, id, 1L,
            time, amount, "CNY", "", null, "", "alipay", "r$id", createdAt = time)
        val left = fact(12, "-10.00")
        val right = fact(20, "-10.00")
        val isolated = fact(1, "5.00")
        val edge = CashProjectionRelation.create(projectionFixtureValues, 1L, "payment_mirror", 12L, 20L)
        val all = listOf(right, left, isolated)
        val checked = rules.build(listOf(left, right), listOf(edge))
        val resolved = rules.buildWithCheckedGroups(all, checked)
        assertEquals(rules.build(all, listOf(edge)), resolved)
        assertSame(checked.projections.single(), resolved.projections.last())
        val replacement = fact(20, "-11.00")
        assertEquals("projection.invalid_relation", assertFailsWith<CashProjectionDomainFailure> {
            rules.buildWithCheckedGroups(listOf(left, replacement, isolated), checked)
        }.code)
        assertEquals("projection.invalid_fact", assertFailsWith<CashProjectionDomainFailure> {
            rules.buildWithCheckedGroups(all + isolated, checked)
        }.code)
    }

    @Test fun wholeProjectionResultsAndErrorsMatchPythonAcrossGraphsAndDraftStates() {
        val rows=Json.parseToJsonElement(CashProjectionOriginalVectors.json).jsonArray
        assertEquals(2592,rows.size)
        val failures=mutableListOf<String>()
        for((index,raw) in rows.withIndex()) {
            val row=raw.jsonObject
            val actual=try {
                val result=rules.build(row.getValue("facts").jsonArray.map {CommonProjectionGoldenCodec.readFact(it.jsonObject)},row.getValue("relations").jsonArray.map {CommonProjectionGoldenCodec.readRelation(it.jsonObject)})
                buildJsonObject {put("result",CommonProjectionGoldenCodec.snapshot(result))}
            } catch(failure: CashProjectionFailure) {buildJsonObject {put("error",failure.code)}}
            val expected=JsonObject(row.filterKeys {it in setOf("error","result")})
            if(expected!=actual) failures.add("case $index expected=$expected actual=$actual")
        }
        assertTrue(failures.isEmpty(),"${failures.size} projection mismatches: ${failures.take(3)}")
    }
}
