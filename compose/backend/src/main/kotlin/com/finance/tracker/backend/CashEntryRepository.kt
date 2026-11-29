package com.finance.tracker.backend

import java.sql.Connection
import com.finance.tracker.backend.persistence.generated.tables.references.*
import org.jooq.Field
import org.jooq.Record
import org.jooq.Table
import org.jooq.impl.DSL
import java.util.UUID
import kotlinx.serialization.json.*

internal val commonCashFields = com.finance.tracker.business.domain.commonCashFields
internal typealias CashEntry = com.finance.tracker.business.domain.CashEntry<Long>
internal typealias CashEntryMember = com.finance.tracker.business.domain.CashEntryMember<Long>
internal typealias CashEntrySnapshot = com.finance.tracker.business.domain.CashRelationEntrySnapshot
internal data class CashSplitFieldDiff(val field:String,val current:JsonElement,val restored:JsonElement,val memberIds:List<Long>)

internal class CashEntryRepository(private val connection:Connection,private val workspace:String,private val sqlite:Boolean,
    private val nextEntryId:()->String={UUID.randomUUID().toString()}) {
    var autoFlush=true
    private val entries=linkedMapOf<String,CashEntry>()
    private val members=linkedMapOf<Long,CashEntryMember>()
    private val savedEntries=mutableMapOf<String,CashEntry>()
    private val savedMembers=mutableMapOf<Long,CashEntryMember>()
    private val expiredMembers=mutableSetOf<Long>()
    private val knownEntries=linkedMapOf<String,CashEntry>()
    private val knownMembers=linkedMapOf<Long,CashEntryMember>()
    private val sql = connection.jooq(sqlite)
    private val e = CASH_ENTRIES.`as`("e")
    private val m = CASH_ENTRY_MEMBERS.`as`("m")
    private val entryFields = listOf(e.ID, e.ROOT_TRANSACTION_ID, e.IDENTITY_TRANSACTION_ID, e.REVISION, e.CATEGORY_ID, e.NOTE, e.COUNTERPARTY,
        e.COUNTERPARTY_ACCOUNT, e.COUNTERPARTY_ACCOUNT_ATTRS, e.MANUAL_FIELDS, e.SPLIT_INHERIT)
    private val memberFields = listOf(m.TRANSACTION_ID, m.ENTRY_ID, m.STANDALONE_VALUES, m.STANDALONE_MANUAL_FIELDS)
    init {(connection as? CashSqlTransactionBoundary)?.let {it.cashBeforeSavepoint(::flush);it.cashOnSavepointRollback(::reloadAfterSavepointRollback)}}
    private fun textList(value: JsonElement) = value.jsonArray.map { check(it is JsonPrimitive && it.isString); it.content }
    private fun sorted(values:Collection<String>)=values.distinct().sortedWith(cashRelationStringOrder)
    private fun entry(row: Record): CashEntry? {
        val id = row[e.ID] ?: return null
        return entries.getOrPut(id) {
            CashEntry(id, row[e.ROOT_TRANSACTION_ID]!!, row[e.IDENTITY_TRANSACTION_ID]!!, row[e.REVISION]!!, buildJsonObject {
                put("category_id", row[e.CATEGORY_ID]?.let(::JsonPrimitive) ?: JsonNull); put("note", row[e.NOTE]!!); put("counterparty", row[e.COUNTERPARTY]!!)
                put("counterparty_account", row[e.COUNTERPARTY_ACCOUNT]!!); put("counterparty_account_attrs", row[e.COUNTERPARTY_ACCOUNT_ATTRS]!!)
            }, textList(row[e.MANUAL_FIELDS]!!), row[e.SPLIT_INHERIT]).also { savedEntries[id] = it.copy(); knownEntries[id] = it }
        }
    }
    private fun member(row: Record): CashEntryMember {
        val id = row[m.TRANSACTION_ID]!!
        fun loaded() = CashEntryMember(id, row[m.ENTRY_ID]!!, row[m.STANDALONE_VALUES]!!.jsonObject, textList(row[m.STANDALONE_MANUAL_FIELDS]!!))
        val current = members.getOrPut(id) { loaded().also { savedMembers[id] = it.copy(); knownMembers[id] = it } }
        if (expiredMembers.remove(id)) {
            val fresh = loaded(); current.entryId = fresh.entryId; current.standaloneValues = fresh.standaloneValues
            current.standaloneManualFields = fresh.standaloneManualFields; savedMembers[id] = current.copy()
        }
        return current
    }
    private fun reloadAfterSavepointRollback() {
        if (knownEntries.isEmpty() && knownMembers.isEmpty()) return
        entries.clear(); members.clear(); savedEntries.clear(); savedMembers.clear(); expiredMembers.clear()
        for (batch in knownEntries.keys.toList().chunked(400)) {
            sql.select(entryFields).from(e).where(e.WORKSPACE_ID.eq(workspace)).and(e.ID.`in`(batch)).fetch().forEach { row ->
                val id = row[e.ID]!!; val original = knownEntries.getValue(id); val fresh = entry(row)!!
                original.rootTransactionId = fresh.rootTransactionId; original.identityTransactionId = fresh.identityTransactionId
                original.revision = fresh.revision; original.values = fresh.values
                original.manualFields = fresh.manualFields; original.splitInherit = fresh.splitInherit
                entries[id] = original; savedEntries[id] = original.copy(); knownEntries[id] = original
            }
        }
        for (batch in knownMembers.keys.toList().chunked(400)) {
            sql.select(memberFields).from(m).where(m.WORKSPACE_ID.eq(workspace)).and(m.TRANSACTION_ID.`in`(batch)).fetch().forEach { row ->
                val id = row[m.TRANSACTION_ID]!!; val original = knownMembers.getValue(id); val fresh = member(row)
                original.entryId = fresh.entryId; original.standaloneValues = fresh.standaloneValues; original.standaloneManualFields = fresh.standaloneManualFields
                members[id] = original; savedMembers[id] = original.copy(); knownMembers[id] = original
            }
        }
    }
    fun expireMember(id:Long) {
        val current=members.getValue(id);val saved=savedMembers.getValue(id)
        current.entryId=saved.entryId;current.standaloneValues=saved.standaloneValues;current.standaloneManualFields=saved.standaloneManualFields
        expiredMembers+=id
    }
    fun forTransactions(identifiers:Collection<Long>):Pair<Map<Long,CashEntryMember>,Map<String,CashEntry>> {
        val ids=identifiers.distinct();if(ids.isEmpty()) return emptyMap<Long,CashEntryMember>() to emptyMap()
        if(autoFlush) flush()
        val found=linkedMapOf<Long,CashEntryMember>();val objects=linkedMapOf<String,CashEntry>()
        if (ids.size <= 400 && autoFlush) {
            var matches = true
            sql.select(memberFields + entryFields).from(m).leftJoin(e).on(e.WORKSPACE_ID.eq(workspace)).and(e.ID.eq(m.ENTRY_ID))
                .where(m.WORKSPACE_ID.eq(workspace)).and(m.TRANSACTION_ID.`in`(ids)).fetch().forEach { row ->
                    val member = member(row); found[member.transactionId] = member; val entry = entry(row)
                    if (entry == null || member.entryId != entry.id) matches = false
                    if (entry != null) objects[entry.id] = entry
                }
            if (matches) return found to objects
        } else for (batch in ids.chunked(400)) {
            sql.select(memberFields).from(m).where(m.WORKSPACE_ID.eq(workspace)).and(m.TRANSACTION_ID.`in`(batch)).fetch().forEach { row ->
                val member = member(row); found[member.transactionId] = member
            }
        }
        objects.clear()
        for (batch in found.values.map { it.entryId }.distinct().chunked(400)) {
            sql.select(entryFields).from(e).where(e.WORKSPACE_ID.eq(workspace)).and(e.ID.`in`(batch)).fetch().forEach { row ->
                val entry = entry(row)!!; objects[entry.id] = entry
            }
        }
        return found to objects
    }
    /** Select complete canonical groups, without consulting any derived projection dataset. */
    private fun forEntries(ids: Collection<String>): Pair<Map<Long, CashEntryMember>, Map<String, CashEntry>> {
        if (autoFlush) flush()
        val found = linkedMapOf<Long, CashEntryMember>()
        val objects = linkedMapOf<String, CashEntry>()
        for (batch in ids.distinct().chunked(400)) {
            sql.select(entryFields + memberFields).from(e).leftJoin(m)
                .on(m.WORKSPACE_ID.eq(e.WORKSPACE_ID)).and(m.ENTRY_ID.eq(e.ID))
                .where(e.WORKSPACE_ID.eq(workspace)).and(e.ID.`in`(batch)).fetch().forEach { row ->
                    val entry = checkNotNull(entry(row))
                    objects[entry.id] = entry
                    if (row[m.TRANSACTION_ID] != null) member(row).let { found[it.transactionId] = it }
                }
        }
        return found to objects
    }

    /** Include every old group member, including a parent being retired by this transaction. */
    fun completeGroupMembers(identifiers: Collection<Long>): Set<Long> {
        val (_, selected) = forTransactions(identifiers)
        return forEntries(selected.keys).first.keys.toSet()
    }

    /** A complete, live canonical selection for commands that must retain the user's exact scope. */
    fun selectedEntries(entryIds: Collection<String>): Pair<Map<Long, CashEntryMember>, Map<String, CashEntry>> {
        val ids = entryIds.toSet()
        val (selectedMembers, selectedEntries) = forEntries(ids)
        fun changed(): Nothing = throw CashPolicyError("entry_changed", emptyList())
        if (ids.isEmpty() || selectedEntries.keys != ids) changed()
        val groups = selectedMembers.values.groupBy { it.entryId }
        for (entry in selectedEntries.values) {
            val members = groups[entry.id].orEmpty().map { it.transactionId }.toSet()
            if (entry.rootTransactionId !in members || entry.identityTransactionId !in members) changed()
        }
        val fact = CASH_TRANSACTIONS
        val live = selectedMembers.keys.chunked(400).flatMap { batch ->
            sql.select(fact.ID).from(fact).where(fact.WORKSPACE_ID.eq(workspace)).and(fact.ID.`in`(batch))
                .and(fact.DELETED_AT.isNull).fetch(fact.ID)
        }.toSet()
        if (live != selectedMembers.keys) changed()
        return selectedMembers to selectedEntries
    }

    /** Existing public-edit rules, with bulk persistence for an explicitly selected set of entries. */
    fun setCategories(entryIds: Collection<String>, categoryId: String?): Pair<Int, Int> {
        val (selectedMembers, selectedEntries) = selectedEntries(entryIds)
        val groups = selectedMembers.values.groupBy { it.entryId }
        val touchedEntries = selectedEntries.values.filter { entry ->
            entryEdits.patch(entry, mapOf("category_id" to categoryId), entry.revision) { groups.getValue(entry.id) }
        }
        val touchedMembers = selectedMembers.values.filter { it != savedMembers.getValue(it.transactionId) }
        if (touchedEntries.isNotEmpty() || touchedMembers.isNotEmpty()) {
            connection.markLedgerChanged(workspace)
            fun batch(queries: List<org.jooq.Query>) {
                if (queries.isEmpty()) return
                val command = sql.batch(queries.first())
                for (query in queries) command.bind(*query.bindValues.toTypedArray())
                check(command.execute().all { it == 1 || it == java.sql.Statement.SUCCESS_NO_INFO }) {
                    "classification write lost a selected row"
                }
            }
            val entry = CASH_ENTRIES
            batch(touchedEntries.map { value -> sql.update(entry).set(entry.CATEGORY_ID, categoryId)
                .set(entry.MANUAL_FIELDS, JsonArray(value.manualFields.map(::JsonPrimitive))).set(entry.REVISION, value.revision)
                .where(entry.WORKSPACE_ID.eq(workspace)).and(entry.ID.eq(value.id)) })
            touchedEntries.forEach { savedEntries[it.id] = it.copy() }
            val member = CASH_ENTRY_MEMBERS
            batch(touchedMembers.map { value -> sql.update(member).set(member.STANDALONE_VALUES, value.standaloneValues)
                .set(member.STANDALONE_MANUAL_FIELDS, JsonArray(value.standaloneManualFields.map(::JsonPrimitive)))
                .where(member.WORKSPACE_ID.eq(workspace)).and(member.TRANSACTION_ID.eq(value.transactionId)) })
            touchedMembers.forEach { savedMembers[it.transactionId] = it.copy() }
        }
        return selectedEntries.size to selectedMembers.size
    }

    fun current(id:Long):CashEntry? {val (ms,es)=forTransactions(listOf(id));return ms[id]?.let {es[it.entryId]}}
    fun snapshot(ids:Collection<Long>):List<CashEntrySnapshot> {
        val (ms,es)=forTransactions(ids)
        fun canonical(value:JsonElement):JsonElement=when(value) {
            is JsonObject ->JsonObject(value.entries.sortedWith {a,b ->cashRelationStringOrder.compare(a.key,b.key)}.associate {it.key to canonical(it.value)})
            is JsonArray ->JsonArray(value.map(::canonical))
            else ->value
        }
        return ms.values.sortedBy {it.transactionId}.map {m ->val e=es.getValue(m.entryId)
            val payload=JsonArray(listOf(e.values,JsonArray(e.manualFields.map(::JsonPrimitive)),JsonPrimitive(e.identityTransactionId),
                m.standaloneValues,JsonArray(m.standaloneManualFields.map(::JsonPrimitive))))
            CashEntrySnapshot(m.transactionId,m.entryId,e.revision,tokenDigest(canonical(payload).toString()))
        }
    }
    fun flush() {
        val table = CASH_ENTRIES
        for (entry in entries.values) if (entry != savedEntries[entry.id]) {
            connection.markLedgerChanged(workspace)
            check(sql.update(table).set(table.ROOT_TRANSACTION_ID, entry.rootTransactionId)
                .set(table.IDENTITY_TRANSACTION_ID, entry.identityTransactionId).set(table.REVISION, entry.revision)
                .set(table.CATEGORY_ID, entry.values["category_id"]?.takeUnless { it == JsonNull }?.jsonPrimitive?.content)
                .set(table.NOTE, entry.values.getValue("note").jsonPrimitive.content).set(table.COUNTERPARTY, entry.values.getValue("counterparty").jsonPrimitive.content)
                .set(table.COUNTERPARTY_ACCOUNT, entry.values.getValue("counterparty_account").jsonPrimitive.content)
                .set(table.COUNTERPARTY_ACCOUNT_ATTRS, entry.values.getValue("counterparty_account_attrs"))
                .set(table.MANUAL_FIELDS, JsonArray(entry.manualFields.map(::JsonPrimitive))).set(table.SPLIT_INHERIT, entry.splitInherit)
                .where(table.WORKSPACE_ID.eq(workspace)).and(table.ID.eq(entry.id)).execute() == 1)
            savedEntries[entry.id] = entry.copy()
        }
        val member = CASH_ENTRY_MEMBERS
        for (value in members.values) if (value.transactionId !in expiredMembers && value != savedMembers[value.transactionId]) {
            connection.markLedgerChanged(workspace)
            check(sql.update(member).set(member.ENTRY_ID, value.entryId).set(member.STANDALONE_VALUES, value.standaloneValues)
                .set(member.STANDALONE_MANUAL_FIELDS, JsonArray(value.standaloneManualFields.map(::JsonPrimitive)))
                .where(member.WORKSPACE_ID.eq(workspace)).and(member.TRANSACTION_ID.eq(value.transactionId)).execute() == 1)
            savedMembers[value.transactionId] = value.copy()
        }
    }

    private fun sources(ids: Collection<Long>): Map<Long, com.finance.tracker.business.domain.CashEntrySource> {
        val result = linkedMapOf<Long, com.finance.tracker.business.domain.CashEntrySource>()
        val fact = CASH_TRANSACTIONS
        for (batch in ids.chunked(400)) {
            sql.select(fact.ID, fact.CATEGORY_ID, fact.NOTE, fact.COUNTERPARTY, fact.COUNTERPARTY_ACCOUNT, fact.COUNTERPARTY_ACCOUNT_ATTRS, fact.MANUAL_OVERRIDES)
                .from(fact).where(fact.WORKSPACE_ID.eq(workspace)).and(fact.ID.`in`(batch)).fetch().forEach { row ->
                    val values = buildJsonObject {
                        put("category_id", row[fact.CATEGORY_ID]?.let(::JsonPrimitive) ?: JsonNull); put("note", row[fact.NOTE]!!)
                        put("counterparty", row[fact.COUNTERPARTY]!!); put("counterparty_account", row[fact.COUNTERPARTY_ACCOUNT]!!)
                        put("counterparty_account_attrs", row[fact.COUNTERPARTY_ACCOUNT_ATTRS]!!)
                    }
                    val overrides = row[fact.MANUAL_OVERRIDES] ?: JsonNull
                    val keys = if (overrides == JsonNull) emptySet() else overrides.jsonObject.keys
                    result[row[fact.ID]!!] = com.finance.tracker.business.domain.CashEntrySource(values, keys intersect commonCashFields)
                }
        }
        return result
    }
    private fun entryInsertFields(entry: CashEntry): Map<Field<*>, Any?> = with(CASH_ENTRIES) {
        linkedMapOf(
            ID to entry.id,
            WORKSPACE_ID to workspace,
            ROOT_TRANSACTION_ID to entry.rootTransactionId,
            IDENTITY_TRANSACTION_ID to entry.identityTransactionId,
            REVISION to 1L,
            CATEGORY_ID to entry.values["category_id"]?.takeUnless { it == JsonNull }?.jsonPrimitive?.content,
            NOTE to entry.values.getValue("note").jsonPrimitive.content,
            COUNTERPARTY to entry.values.getValue("counterparty").jsonPrimitive.content,
            COUNTERPARTY_ACCOUNT to entry.values.getValue("counterparty_account").jsonPrimitive.content,
            COUNTERPARTY_ACCOUNT_ATTRS to entry.values.getValue("counterparty_account_attrs"),
            MANUAL_FIELDS to JsonArray(entry.manualFields.map(::JsonPrimitive)),
            SPLIT_INHERIT to null,
        )
    }

    private fun memberInsertFields(member: CashEntryMember): Map<Field<*>, Any?> = with(CASH_ENTRY_MEMBERS) {
        linkedMapOf(
            WORKSPACE_ID to workspace,
            TRANSACTION_ID to member.transactionId,
            ENTRY_ID to member.entryId,
            STANDALONE_VALUES to member.standaloneValues,
            STANDALONE_MANUAL_FIELDS to JsonArray(member.standaloneManualFields.map(::JsonPrimitive)),
        )
    }

    private fun rememberEntryInsert(entry: CashEntry) {
        entries[entry.id] = entry
        savedEntries[entry.id] = entry.copy()
        knownEntries[entry.id] = entry
    }

    private fun rememberMemberInsert(member: CashEntryMember) {
        savedMembers[member.transactionId] = member.copy()
    }

    private fun <T> insertReconciledRows(table: Table<*>, rows: List<T>, batch: Boolean,
        fields: (T) -> Map<Field<*>, Any?>, remember: (T) -> Unit): Int {
        if (!batch || rows.size < 2) {
            for (row in rows) {
                connection.markLedgerChanged(workspace)
                check(sql.insertInto(table).set(fields(row)).execute() == 1)
                remember(row)
            }
            return rows.size
        }

        val maximumRows = 64
        val maximumBytes = 512 * 1024
        val pending = ArrayList<Pair<T, Map<Field<*>, Any?>>>(maximumRows)
        var pendingBytes = 0L
        var statements = 0
        fun flushPending() {
            if (pending.isEmpty()) return
            connection.markLedgerChanged(workspace)
            val first = pending.first().second
            val affected = if (pending.size == 1) sql.insertInto(table).set(first).execute() else {
                val insert = sql.insertInto(table, first.keys)
                for ((_, values) in pending) insert.values(values.values)
                insert.execute()
            }
            check(affected == pending.size)
            statements++
            for ((row, _) in pending) remember(row)
            pending.clear()
            pendingBytes = 0L
        }

        for (row in rows) {
            val values = try {
                fields(row)
            } catch (failure: RuntimeException) {
                flushPending()
                throw failure
            }
            val bytes = cashSourceInsertWeight(values)
            if (pending.size == maximumRows || pendingBytes + bytes > maximumBytes) flushPending()
            pending.add(row to values)
            pendingBytes += bytes
            if (bytes > maximumBytes) flushPending()
        }
        flushPending()
        return statements
    }

    private val entryEdits = com.finance.tracker.business.domain.CashEntryEditRules(CashRecordPolicy)
    fun patch(identifier:Long,patch:Any?,expectedRevision:Long?):CashEntry {
        val entry=current(identifier) ?: throw CashPolicyError("entry_changed",emptyList())
        val changed = entryEdits.patch(entry, patch, expectedRevision) {
            sql.select(memberFields).from(m).where(m.WORKSPACE_ID.eq(workspace)).and(m.ENTRY_ID.eq(entry.id)).fetch(::member)
        }
        if(changed) flush()
        return entry
    }
    fun prepareSplit(ids:Collection<Long>,inherit:Any?) {
        val es=forTransactions(ids).second
        for(e in es.values) {
            if(e.manualFields.isNotEmpty() && inherit !is Boolean) throw CashPolicyError("inheritance_required",emptyList())
            e.splitInherit=if(inherit is Boolean) inherit else false
        };flush()
    }
    fun splitFieldDiffs(projections:List<CashProjection>):List<CashSplitFieldDiff> {
        val ids=projections.flatMap {it.storedMemberIds()}.toSet();val (ms,es)=forTransactions(ids);val source=sources(ids)
        val old=ms.values.groupBy {it.entryId}.mapValues {(_,rows) ->rows.map {it.transactionId}.toSet()};val result=mutableListOf<CashSplitFieldDiff>()
        for(p in projections) {
            val group=p.storedMemberIds().toSet();val root=p.primaryRecord.id.storedCashId();val restored=source.getValue(root).values.toMutableMap()
            ms[root]?.let {m ->m.standaloneManualFields.forEach {restored[it]=m.standaloneValues.getValue(it)}}
            for(id in group.mapNotNull {ms[it]?.entryId}.toSet()) {
                if(old.getValue(id).all {it in group}) continue
                val e=es.getValue(id)
                for(field in sorted(e.manualFields)) if(e.values.getValue(field)!=restored.getValue(field)) result+=CashSplitFieldDiff(field,e.values.getValue(field),restored.getValue(field),group.sorted())
            }
        };return result
    }
    private fun projectionForSource(id:Long):CashProjection {
        val fact = CASH_TRANSACTIONS
        val row = sql.select(fact.ID, fact.ACCOUNT_ID, fact.OCCURRED_AT, fact.AMOUNT, fact.CURRENCY, fact.COUNTERPARTY,
            fact.CATEGORY_ID, fact.NOTE, fact.SOURCE_TYPE, fact.RECORD_ID, fact.CASH_GRANULARITY, fact.STATE, fact.CREATED_AT,
            fact.RECORD_TYPE, fact.RECORD_SUBTYPE)
            .from(fact).where(fact.WORKSPACE_ID.eq(workspace)).and(fact.ID.eq(id)).fetchOne()
            ?: throw CashPolicyError("entry_changed", emptyList())
        val source = CashProjectionFact.create(row[fact.ID]!!, row[fact.ACCOUNT_ID], row[fact.OCCURRED_AT], row[fact.AMOUNT]?.text,
            row[fact.CURRENCY], row[fact.COUNTERPARTY]!!, row[fact.CATEGORY_ID], row[fact.NOTE]!!, row[fact.SOURCE_TYPE], row[fact.RECORD_ID]!!,
            cashGranularity = row[fact.CASH_GRANULARITY]!!, state = row[fact.STATE]!!, createdAt = row[fact.CREATED_AT],
            recordType = row[fact.RECORD_TYPE], recordSubtype = row[fact.RECORD_SUBTYPE])
        return buildCashProjections(listOf(source), emptyList()).projections.single()
    }
    fun applyEdit(id:Long,patch:Any?,revision:Long?):CashEntry {
        val entry=current(id)
        val expected=if(entry==null) {
            if(revision!=null) throw CashPolicyError("entry_changed",emptyList())
            reconcile(listOf(projectionForSource(id)));current(id)!!.revision
        } else revision
        return patch(id,patch,expected)
    }
    fun chooseCommon(ids:Collection<Long>,patch:Map<String,Any?>) {
        val flushRequired = entryEdits.chooseCommon(ids, patch, { category ->
            if (!sql.fetchExists(CASH_CATEGORIES, CASH_CATEGORIES.WORKSPACE_ID.eq(workspace).and(CASH_CATEGORIES.ID.eq(category))))
                throw CashPolicyError("category_unavailable", listOf("category_id"))
        }) { id ->
            var entry=current(id)
            if(entry==null) {reconcile(listOf(projectionForSource(id)));entry=current(id)!!}
            entry
        }
        if(flushRequired) flush()
    }
    fun removeMembers(ids:Collection<Long>) {
        val (ms,es)=forTransactions(ids)
        for (batch in ms.keys.chunked(400)) {
            connection.markLedgerChanged(workspace)
            check(sql.deleteFrom(CASH_ENTRY_MEMBERS).where(CASH_ENTRY_MEMBERS.WORKSPACE_ID.eq(workspace))
                .and(CASH_ENTRY_MEMBERS.TRANSACTION_ID.`in`(batch)).execute() == batch.size)
        }
        ms.keys.forEach {members.remove(it);savedMembers.remove(it);expiredMembers.remove(it)}
        es.values.forEach {it.revision=Math.addExact(it.revision,1)};flush()
        for (id in es.keys) deleteEmptyEntry(id)
    }
    /** Retire only complete, previously selected groups, without a per-entry update/delete loop. */
    fun removeCompleteEntries(entryIds: Collection<String>, expectedMembers: Set<Long>) {
        val ids = entryIds.toSet()
        val (ms, es) = forEntries(ids)
        if (es.keys != ids || ms.keys != expectedMembers) throw CashPolicyError("entry_changed", emptyList())
        // Preserve the existing member-removal overflow boundary before retiring the entries.
        es.values.forEach { Math.addExact(it.revision, 1L) }
        connection.markLedgerChanged(workspace)
        val memberCounts = ms.values.groupingBy { it.entryId }.eachCount()
        for (batch in ids.chunked(400)) {
            val count = batch.sumOf { memberCounts.getValue(it) }
            check(sql.deleteFrom(CASH_ENTRY_MEMBERS).where(CASH_ENTRY_MEMBERS.WORKSPACE_ID.eq(workspace))
                .and(CASH_ENTRY_MEMBERS.ENTRY_ID.`in`(batch)).execute() == count)
            check(sql.deleteFrom(CASH_ENTRIES).where(CASH_ENTRIES.WORKSPACE_ID.eq(workspace))
                .and(CASH_ENTRIES.ID.`in`(batch)).execute() == batch.size)
        }
        ms.keys.forEach { members.remove(it); savedMembers.remove(it); expiredMembers.remove(it) }
        ids.forEach { entries.remove(it); savedEntries.remove(it) }
    }
    private fun deleteEmptyEntry(id: String) {
        val entry = CASH_ENTRIES
        val member = CASH_ENTRY_MEMBERS
        val count = sql.deleteFrom(entry).where(entry.WORKSPACE_ID.eq(workspace)).and(entry.ID.eq(id))
            .andNotExists(DSL.selectOne().from(member).where(member.WORKSPACE_ID.eq(workspace)).and(member.ENTRY_ID.eq(id))).execute()
        if (count == 1) { entries.remove(id); savedEntries.remove(id) }
    }
    fun reconcile(projections:List<CashProjection>, timing: CashImportEntryTiming? = null,
        batchFreshInPostgres: Boolean = false):Map<String,CashEntry> {
        val ids=projections.flatMap {it.storedMemberIds()}.toSet();val (ms,es)=forTransactions(ids);val source=sources(ids)
        val reconciled = com.finance.tracker.business.domain.CashEntryReconciliationRules<java.math.BigInteger, Long>(
            { it.storedCashId() }, { it.longValueExact() }, nextEntryId,
            { member -> members[member.transactionId] = member; knownMembers[member.transactionId] = member }
        ).reconcile(projections, ms, es, source)
        val fresh = reconciled.newEntries; val freshMembers = reconciled.newMembers
        val batch = batchFreshInPostgres && !sqlite
        val parentStatements = traceCashImportEntry(timing, "entry_fresh_parents") {
            insertReconciledRows(CASH_ENTRIES, fresh, batch, ::entryInsertFields, ::rememberEntryInsert)
        }
        val memberStatements = traceCashImportEntry(timing, "entry_fresh_members") {
            insertReconciledRows(CASH_ENTRY_MEMBERS, freshMembers, batch, ::memberInsertFields, ::rememberMemberInsert)
        }
        timing?.insertCounts(fresh.size, freshMembers.size, parentStatements, memberStatements)
        flush();es.values.forEach {it.splitInherit=null};flush()
        for (id in es.keys-reconciled.entriesByProjection.values.map {it.id}.toSet()) deleteEmptyEntry(id)
        return reconciled.entriesByProjection
    }
}
