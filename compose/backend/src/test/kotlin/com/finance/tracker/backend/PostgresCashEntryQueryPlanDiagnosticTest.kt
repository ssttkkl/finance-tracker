package com.finance.tracker.backend

import com.finance.tracker.backend.persistence.generated.tables.references.CASH_TRANSACTIONS
import com.finance.tracker.backend.persistence.generated.tables.references.TRANSACTION_RELATIONS
import com.finance.tracker.business.domain.CashSourceScope
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method
import java.lang.reflect.Proxy
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path
import java.sql.Connection
import java.sql.PreparedStatement
import java.sql.SQLException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.serialization.json.*
import org.jooq.impl.DSL
import org.junit.Assume.assumeTrue
import org.postgresql.PGConnection

/** Same prepared SQL and JDBC setters stay in the fixture process. Only sanitized plan numbers are written. */
internal class CashEntryPlanCapture {
    data class Binding(val method: Method, val arguments: Array<Any?>)
    data class Query(val sql: String, val bindings: List<Binding>, val position: Int)
    data class Timing(val positions: MutableList<Long> = mutableListOf(), var first: Query? = null, var last: Query? = null)

    private var phase: String? = null
    val observations = linkedMapOf<String, Timing>()
    var failure: String? = null
    var prepareThreshold: Int? = null
        private set
    var queryMode: String? = null
        private set

    fun <T> measure(phase: String, work: () -> T): Pair<T, Long> {
        this.phase = phase
        val start = System.nanoTime()
        try {
            val result = work()
            return result to System.nanoTime() - start
        } finally {
            this.phase = null
        }
    }

    private fun call(receiver: Any, method: Method, args: Array<out Any?>?): Any? =
        try {
            method.invoke(receiver, *(args ?: emptyArray()))
        } catch (exception: InvocationTargetException) {
            throw exception.targetException
        }

    fun wrap(connection: Connection): Connection {
        val driver = connection as PGConnection
        prepareThreshold = driver.prepareThreshold
        queryMode = driver.preferQueryMode.name
        return Proxy.newProxyInstance(Connection::class.java.classLoader, arrayOf(Connection::class.java)) { _, method, args ->
            val stage = phase
            val statement = call(connection, method, args)
            if (stage == null || method.name != "prepareStatement" || statement !is PreparedStatement) return@newProxyInstance statement
            val sql = args?.firstOrNull() as? String ?: return@newProxyInstance statement
            val normalized = sql.trimStart().lowercase()
            if (!(normalized.startsWith("select") || normalized.startsWith("with recursive") || normalized.startsWith("insert") || normalized.startsWith("update")))
                return@newProxyInstance statement
            val stack = Thread.currentThread().stackTrace
            fun has(methodName: String) = stack.any { it.methodName == methodName }
            val related = if (has("readContext")) "related" else "outer"
            val table = Regex("""\b(?:from|into|update)\s+"?([a-z_][a-z_0-9]*)"?""").find(normalized)?.groupValues?.get(1)
            val name = when {
                normalized.startsWith("with recursive") && (has("confirmedClosure") || has("legacyConfirmedClosure")) -> "$related.closure"
                has("graphRowsForTransactions") -> "$related.graph_rows"
                has("readCashFactRows") -> "$related.parents"
                has("cashSourceOrderKeys") -> "$related.ordering_keys"
                has("forTransactions") -> "$related.entry_read"
                stage == "facts" && table != null -> "facts.$table"
                normalized.startsWith("insert") && table != null -> "write.$table"
                stage == "reconcile" && table == "cash_transactions" -> "entry_sources"
                else -> "other"
            }.let { "$stage/$it" }
            val timings = observations.getOrPut(name) { Timing() }
            val bindings = linkedMapOf<Int, Binding>()
            Proxy.newProxyInstance(PreparedStatement::class.java.classLoader, arrayOf(PreparedStatement::class.java)) { _, action, values ->
                if (action.name.startsWith("set") && values != null && values.size >= 2 && values[0] is Int) {
                    bindings[values[0] as Int] = Binding(action, Array(values.size) { values[it] })
                } else if (action.name == "clearParameters") {
                    bindings.clear()
                }
                if (action.name !in setOf("execute", "executeQuery", "executeUpdate")) {
                    return@newProxyInstance call(statement, action, values)
                }
                val start = System.nanoTime()
                val outcome = try {
                    call(statement, action, values)
                } catch (error: SQLException) {
                    failure = "$name:${error.sqlState}"
                    throw error
                } finally {
                    timings.positions += System.nanoTime() - start
                }
                if (name in plannedQueries || (stage.startsWith("frontier/") && name.endsWith(".closure"))) {
                    val candidate = Query(sql, bindings.values.toList(), timings.positions.size)
                    if (timings.first == null) timings.first = candidate
                    timings.last = candidate
                }
                outcome
            }
        } as Connection
    }

    fun plans(connection: Connection, include: (String) -> Boolean = { true }): JsonObject = buildJsonObject {
        for ((name, timing) in observations) {
            if (!include(name)) continue
            val first = timing.first ?: continue
            val last = timing.last ?: first
            val selections = if (name.endsWith(".closure") && last.position != first.position) listOf(first, last) else listOf(first)
            put(name, buildJsonArray { for (query in selections) add(explain(connection, query)) })
        }
    }

    private fun explain(connection: Connection, query: Query): JsonObject {
        val guard = connection.setSavepoint()
        try {
            connection.createStatement().use { it.execute("SET LOCAL statement_timeout = '4s'") }
            val result = connection.prepareStatement("EXPLAIN (ANALYZE, BUFFERS, TIMING OFF, FORMAT JSON) " + query.sql).use { statement ->
                query.bindings.forEach { call(statement, it.method, it.arguments) }
                statement.executeQuery().use { rows ->
                    check(rows.next())
                    Json.parseToJsonElement(rows.getString(1)).jsonArray.single().jsonObject
                }
            }
            return buildJsonObject {
                put("batchPosition", query.position)
                put("parameters", query.bindings.size)
                put("planningMs", result.getValue("Planning Time"))
                put("executionMs", result.getValue("Execution Time"))
                put("plan", sanitized(result.getValue("Plan").jsonObject))
            }
        } catch (failure: SQLException) {
            connection.rollback(guard)
            return buildJsonObject {
                put("batchPosition", query.position)
                put("parameters", query.bindings.size)
                put("sqlState", failure.sqlState)
            }
        } finally {
            connection.createStatement().use { it.execute("SET LOCAL statement_timeout = '6s'") }
            connection.releaseSavepoint(guard)
        }
    }

    private fun sanitized(node: JsonObject): JsonObject = buildJsonObject {
        for (field in allowedPlanFields) node[field]?.let { put(field, it) }
        val rows = node["Actual Rows"]?.jsonPrimitive?.content?.toDoubleOrNull()
        val loops = node["Actual Loops"]?.jsonPrimitive?.content?.toLongOrNull()
        if (rows != null && loops != null) put("reportedRowsTimesLoops", rows * loops)
        if (loops != null) for (removed in listOf("Rows Removed by Filter", "Rows Removed by Join Filter", "Rows Removed by Index Recheck")) {
            node[removed]?.jsonPrimitive?.content?.toDoubleOrNull()?.let { put("$removed times loops", it * loops) }
        }
        node["Plans"]?.jsonArray?.let { put("Plans", JsonArray(it.map { child -> sanitized(child.jsonObject) })) }
    }

    companion object {
        private val plannedQueries = setOf(
            "projection/outer.closure", "projection/related.closure", "projection/outer.parents",
            "projection/related.graph_rows", "projection/related.ordering_keys",
            "pre_entry/outer.entry_read", "reconcile/outer.entry_read", "reconcile/entry_sources",
            "facts/facts.cash_source_bindings", "facts/facts.cash_entries", "facts/facts.cash_entry_members",
        )
        private val allowedPlanFields = setOf(
            "Node Type", "Relation Name", "Index Name", "Join Type", "Plan Rows", "Actual Rows", "Actual Loops",
            "Rows Removed by Filter", "Rows Removed by Join Filter", "Rows Removed by Index Recheck",
            "Shared Hit Blocks", "Shared Read Blocks", "Shared Dirtied Blocks", "Shared Written Blocks",
            "Temp Read Blocks", "Temp Written Blocks", "Local Hit Blocks", "Local Read Blocks",
        )
    }
}

class PostgresCashEntryQueryPlanDiagnosticTest {
    private val sample = mutableListOf<JsonObject>()
    private val seedSource = checkNotNull(javaClass.getResource("/cash-postwrite-plan-seed.sql")).readText().trim().split(Regex("\n;\n"))

    @Test fun capturesOriginalPostwritePlansBeforeCommit() {
        val destination = System.getenv("FT_PERF_ENTRY_PLAN_REPORT")
        assumeTrue("Dedicated plan diagnostic invocation required", destination != null)
        val base = URI(checkNotNull(System.getenv("FT_TEST_POSTGRES_URL")))
        check(base.host == "127.0.0.1" && base.path == "/ft_entry_plan_114_test")
        val prefix = "/ft_entry_plan_"
        for ((total, pairs) in listOf(114 to 49, 1274 to 300, 12724 to 2995)) {
            val uri = URI(base.scheme, base.userInfo, base.host, base.port, "$prefix${total}_test", null, null)
            val config = databaseConnectionConfig(mapOf("FT_DATABASE_URL" to uri.toString()))
            val probe = CashEntryPlanCapture()
            val db = Database(config.jdbcUrl, config.user, config.password, probe::wrap)
            db.bootstrapSchema()
            db.validateSchema()
            val report = linkedMapOf<String, JsonElement>()
            report["parents"] = JsonPrimitive(total)
            report["pairs"] = JsonPrimitive(pairs)
            fun persist() = Files.writeString(Path.of(requireNotNull(destination)), JsonArray(sample + JsonObject(report)).toString())
            try {
                db.read { connection ->
                    assertEquals(uri.path.drop(1), scalar(connection, "SELECT current_database()"))
                    assertEquals("0", scalar(connection, "SELECT count(*) FROM cash_transactions"))
                }
                createWorkspace(db, "control")
                createWorkspace(db, "target")
                db.write { connection ->
                    check(connection.lockWorkspace(false, "control"))
                    connection.markLedgerChanged("control")
                    val controlIds = seed(connection, "control", 3000, 0, 0)
                    val context = CashSqlContext(connection, "control", false)
                    val sources = CashProjectionSourceRepository(context).readSourcesForFacts(controlIds)
                    context.entries.reconcile(buildCashProjections(sources.facts, sources.relations).projections, batchFreshInPostgres = true)
                }
                report["committedBackground"] = JsonPrimitive(3000)
                val expectedBindings = total * 3 + total * 386 / 12724
                db.write { connection ->
                    check(connection.lockWorkspace(false, "target"))
                    report["postgres"] = JsonPrimitive(scalar(connection, "SHOW server_version_num"))
                    report["planCacheMode"] = JsonPrimitive(scalar(connection, "SHOW plan_cache_mode"))
                    report["workMem"] = JsonPrimitive(scalar(connection, "SHOW work_mem"))
                    report["driverPrepareThreshold"] = JsonPrimitive(checkNotNull(probe.prepareThreshold))
                    report["driverQueryMode"] = JsonPrimitive(checkNotNull(probe.queryMode))
                    report["driver"] = JsonPrimitive(connection.metaData.driverVersion)
                    report["beforeSeedStatistics"] = statistics(connection)
                    connection.markLedgerChanged("target")
                    val ids = seed(connection, "target", total, pairs, expectedBindings - total * 3)
                    report["afterSeedStatistics"] = statistics(connection)
                    persist()
                    guardedStatements(connection)
                    val context = CashSqlContext(connection, "target", false)
                    val repository = CashProjectionSourceRepository(context)
                    val (projections, projectionTime) = probe.measure("projection") {
                        val closure = repository.confirmedTransactionClosure(ids)
                        assertEquals(ids, closure)
                        val inputs = repository.readSourcesForFacts(closure)
                        assertEquals(ids, inputs.facts.mapTo(linkedSetOf()) { it.id.longValueExact() })
                        assertEquals(pairs, inputs.relations.size)
                        buildCashProjections(inputs.facts, inputs.relations).projections
                    }
                    report["projectionNs"] = JsonPrimitive(projectionTime)
                    assertEquals(total - pairs, projections.size)
                    val entryIds = projections.flatMap { it.storedMemberIds() }.toSet()
                    val (unchanged, preEntryTime) = probe.measure("pre_entry") { context.entries.forTransactions(entryIds) }
                    assertTrue(unchanged.first.isEmpty() && unchanged.second.isEmpty())
                    report["preEntryReadNs"] = JsonPrimitive(preEntryTime)
                    val preEntry = probe.plans(connection) { it == "pre_entry/outer.entry_read" }
                    assertTrue(preEntry.isNotEmpty())
                    report["preEntryUncommittedPlans"] = preEntry
                    persist()
                    val (_, reconcileTime) = probe.measure("reconcile") {
                        context.entries.reconcile(projections, batchFreshInPostgres = true)
                    }
                    report["reconcileNs"] = JsonPrimitive(reconcileTime)
                    val preQuery = checkNotNull(probe.observations["pre_entry/outer.entry_read"]?.first)
                    val actualQuery = checkNotNull(probe.observations["reconcile/outer.entry_read"]?.first)
                    assertEquals(preQuery.sql, actualQuery.sql)
                    assertEquals(preQuery.bindings.map { it.method.name to it.arguments.toList() },
                        actualQuery.bindings.map { it.method.name to it.arguments.toList() })
                    report["preEntryBindsMatch"] = JsonPrimitive(true)
                    val (facts, factsTime) = probe.measure("facts") {
                        LedgerSnapshotRepository(connection, "target", false).facts()
                    }
                    report["factsNs"] = JsonPrimitive(factsTime)
                    assertEquals(ids, facts.cashTransactions.mapTo(linkedSetOf()) { it.id.toLong() })
                    assertEquals(total, facts.cashTransactionComponents.size)
                    assertEquals(expectedBindings, facts.cashSourceBindings.size)
                    assertEquals(total, facts.cashEntryMembers.size)
                    assertEquals(total - pairs, facts.cashEntries.size)
                    assertEquals(pairs, facts.transactionRelations.size)
                    assertTrue(facts.cashTransactions.all { it.currency == "CNY" && it.amount!!.toBigDecimal().compareTo((-12.40).toBigDecimal()) == 0 })
                    report["scopedBindingRows"] = JsonPrimitive(expectedBindings)
                    report["preparedDuringActual"] = prepared(connection)
                    report["queries"] = timings(probe)
                    persist()
                    val postEntry = probe.plans(connection) {
                        it != "reconcile/outer.entry_read" && it != "pre_entry/outer.entry_read"
                    }
                    assertTrue("projection/outer.closure" in postEntry && "projection/related.closure" in postEntry)
                    report["uncommittedPlans"] = postEntry
                    persist()
                }
                if (total == 12724) {
                    db.read { connection ->
                        guardedStatements(connection)
                        report["committedStatistics"] = statistics(connection)
                        report["committedPlans"] = probe.plans(connection)
                    }
                    db.write { connection ->
                        guardedStatements(connection)
                        for (table in planTables) connection.createStatement().use { it.execute("ANALYZE $table") }
                    }
                    db.read { connection ->
                        guardedStatements(connection)
                        report["analyzedStatistics"] = statistics(connection)
                        report["analyzedPlans"] = probe.plans(connection)
                    }
                }
                persist()
                sample += JsonObject(report.toMap())
            } catch (failure: Throwable) {
                report["failedType"] = JsonPrimitive(failure.javaClass.simpleName)
                probe.failure?.let { report["failedQuery"] = JsonPrimitive(it) }
                report["queries"] = timings(probe)
                persist()
                throw failure
            }
        }
    }

    @Test fun comparesSetBasedClosureWithOriginalUnderDefaultPostgresPlans() {
        val output = System.getenv("FT_PERF_ENTRY_PLAN_REPORT")
        assumeTrue("Dedicated closure diagnostic invocation required", output != null)
        val base = URI(checkNotNull(System.getenv("FT_TEST_POSTGRES_URL")))
        check(base.host == "127.0.0.1" && base.path == "/ft_entry_plan_114_test")
        val report = linkedMapOf<String, JsonElement>()
        for (mode in listOf("fresh", "history")) {
            val uri = URI(base.scheme, base.userInfo, base.host, base.port, "/ft_entry_plan_${mode}_test", null, null)
            val config = databaseConnectionConfig(mapOf("FT_DATABASE_URL" to uri.toString()))
            val capture = CashEntryPlanCapture()
            val database = Database(config.jdbcUrl, config.user, config.password, capture::wrap)
            database.bootstrapSchema()
            database.validateSchema()
            createWorkspace(database, "control")
            createWorkspace(database, "target")
            val outside = database.write { connection ->
                check(connection.lockWorkspace(false, "control"))
                connection.markLedgerChanged("control")
                val ids = seed(connection, "control", 3000, 0, 0)
                val context = CashSqlContext(connection, "control", false)
                val sources = CashProjectionSourceRepository(context).readSourcesForFacts(ids)
                context.entries.reconcile(buildCashProjections(sources.facts, sources.relations).projections, batchFreshInPostgres = true)
                ids
            }
            val history = if (mode == "history") database.write { connection ->
                check(connection.lockWorkspace(false, "target"))
                connection.markLedgerChanged("target")
                seed(connection, "target", 12000, 5900, 0)
            } else emptySet()
            val data = linkedMapOf<String, JsonElement>()
            val cases = mutableListOf<JsonObject>()
            fun persist() {
                data["timings"] = JsonArray(cases.toList())
                data["jdbc"] = timings(capture)
                report[mode] = JsonObject(data.toMap())
                Files.writeString(Path.of(requireNotNull(output)), JsonObject(report).toString())
            }
            try {
                database.write { connection ->
                    check(connection.lockWorkspace(false, "target"))
                    connection.markLedgerChanged("target")
                    data["beforeSeedStatistics"] = statistics(connection)
                    val ids = if (mode == "fresh") seed(connection, "target", 12724, 2995, 386).toList()
                        else seed(connection, "target", 1274, 0, 0, recordOffset = 12000).toList()
                    data["afterSeedStatistics"] = statistics(connection)
                    data["database"] = JsonPrimitive(scalar(connection, "SHOW server_version_num"))
                    data["planCacheMode"] = JsonPrimitive(scalar(connection, "SHOW plan_cache_mode"))
                    data["workMem"] = JsonPrimitive(scalar(connection, "SHOW work_mem"))
                    data["driver"] = JsonPrimitive(connection.metaData.driverVersion)
                    data["committedOutsideWorkspace"] = JsonPrimitive(outside.size)
                    data["driverPrepareThreshold"] = JsonPrimitive(checkNotNull(capture.prepareThreshold))
                    data["driverQueryMode"] = JsonPrimitive(checkNotNull(capture.queryMode))
                    data["oldTransactionsInSameWorkspace"] = JsonPrimitive(history.size)
                    val context = CashSqlContext(connection, "target", false)
                    val repository = CashRelationReadRepository(context)
                    guardedStatements(connection)
                    fun compare(name: String, seeds: Set<Long>, expected: Set<Long>, repetitions: Int = 1, reverse: Boolean = false) {
                        for (index in 0 until repetitions) {
                            val candidateFirst = (index % 2 == 0) == reverse
                            val arms = if (candidateFirst) listOf("candidate", "original") else listOf("original", "candidate")
                            for (arm in arms) {
                                val stage = "frontier/$name/$arm"
                                val (result, nanos) = capture.measure(stage) {
                                    if (arm == "candidate") repository.confirmedClosure(seeds) else legacyConfirmedClosure(context, seeds)
                                }
                                assertEquals(expected.sorted(), result.toList(), "$name/$arm absolute ordered closure")
                                assertTrue(result.none { it in outside })
                                cases.add(buildJsonObject {
                                    put("case", name)
                                    put("arm", arm)
                                    put("pair", index + 1)
                                    put("seeds", seeds.size)
                                    put("returned", result.size)
                                    put("nanos", nanos)
                                })
                                persist()
                            }
                        }
                    }
                    if (mode == "fresh") {
                        compare("all", ids.toSet(), ids.toSet())
                        compare("related", ids.take(5990).toSet(), ids.take(5990).toSet(), reverse = true)
                    } else {
                        val chain = ids.subList(10, 138)
                        val hub = ids[300]
                        val spokes = ids.subList(301, 365)
                        val acrossBatch = ids[550]
                        val unrelated = ids[1100]
                        val chainLinks = chain.zipWithNext() + (chain[2] to chain.first()) + (chain.last() to acrossBatch)
                        addClosureEdges(connection, chainLinks + spokes.map { hub to it }, "confirmed", true)
                        addClosureEdges(connection, listOf(chain.first() to unrelated), "confirmed", false)
                        addClosureEdges(connection, listOf(chain.last() to unrelated), "draft", true)
                        addClosureEdges(connection, listOf(hub to unrelated), "ignored", true)
                        addClosureEdges(connection, listOf(hub to null), "draft", true)
                        val detached = setOf(ids.last(), history.last(), unrelated)
                        compare("small_detached", detached, detached, repetitions = 12)
                        compare("wrong_scope_and_absent", setOf(outside.first(), Long.MAX_VALUE), emptySet(), reverse = true)
                        compare("long_chain", setOf(acrossBatch), chain.toSet() + acrossBatch, reverse = true)
                        compare("fanout_from_leaf", setOf(spokes.last()), spokes.toSet() + hub)
                        val atBoundary = (ids.take(500) + acrossBatch).toSet()
                        compare("cross_batch", atBoundary, atBoundary, reverse = true)
                    }
                    data["prepared"] = query(connection, """
                        SELECT CASE WHEN position('from_node' IN statement) > 0 THEN 'candidate' ELSE 'original' END AS arm,
                               count(*), coalesce(sum(generic_plans),0), coalesce(sum(custom_plans),0)
                        FROM pg_prepared_statements
                        WHERE position('current_relation_closure' IN statement) > 0
                        GROUP BY 1 ORDER BY 1
                    """.trimIndent()) { row ->
                        buildJsonObject {
                            put("arm", row.getString(1))
                            put("named", row.getLong(2))
                            put("generic", row.getLong(3))
                            put("custom", row.getLong(4))
                        }
                    }
                    persist()
                    data["plans"] = capture.plans(connection)
                    persist()
                }
            } catch (failure: Throwable) {
                data["failedType"] = JsonPrimitive(failure.javaClass.simpleName)
                capture.failure?.let { data["failedQuery"] = JsonPrimitive(it) }
                persist()
                throw failure
            }
        }
    }

    private fun legacyConfirmedClosure(context: CashSqlContext, ids: Set<Long>): Set<Long> {
        val result = sortedSetOf<Long>()
        val relation = TRANSACTION_RELATIONS
        for (batch in ids.sorted().chunked(500)) {
            val seeds = batch.filter { it !in result }
            if (seeds.isEmpty()) continue
            val reached = DSL.table(DSL.name("current_relation_closure")).`as`("reached")
            val node = DSL.field(DSL.name("reached", "node"), Long::class.java)
            val initial = DSL.select(CASH_TRANSACTIONS.ID).from(CASH_TRANSACTIONS)
                .where(CASH_TRANSACTIONS.WORKSPACE_ID.eq(context.workspace)).and(CASH_TRANSACTIONS.ID.`in`(seeds))
            val name = DSL.name("current_relation_closure").fields("node")
            val neighbours = DSL.lateral(DSL.select(relation.SECONDARY_TRANSACTION_ID.`as`("node")).from(relation)
                .where(relation.WORKSPACE_ID.eq(context.workspace)).and(relation.ACTIVE.isTrue).and(relation.STATE.eq(DSL.inline("confirmed")))
                .and(relation.PRIMARY_TRANSACTION_ID.eq(node)).and(relation.SECONDARY_TRANSACTION_ID.isNotNull)
                .unionAll(DSL.select(relation.PRIMARY_TRANSACTION_ID).from(relation)
                    .where(relation.WORKSPACE_ID.eq(context.workspace)).and(relation.ACTIVE.isTrue).and(relation.STATE.eq(DSL.inline("confirmed")))
                    .and(relation.SECONDARY_TRANSACTION_ID.eq(node)).and(relation.PRIMARY_TRANSACTION_ID.isNotNull)).offset(0)).`as`("neighbours")
            val recursive = DSL.select(neighbours.field("node", Long::class.java)).from(reached).join(neighbours).on(DSL.trueCondition())
            val closure = name.`as`(initial.union(recursive))
            context.sql.withRecursive(closure).select(closure.field("node", Long::class.java)).from(closure).fetch().forEach { result += it.value1()!! }
        }
        return result
    }

    private fun addClosureEdges(connection: Connection, links: List<Pair<Long, Long?>>, state: String, active: Boolean) {
        connection.prepareStatement("""
            INSERT INTO transaction_relations (
                workspace_id, kind, primary_transaction_id, secondary_transaction_id, primary_component_id,
                secondary_component_id, anchor_transaction_id, anchor_component_id, primary_role, secondary_role, state,
                active, applied_amount)
            SELECT p.workspace_id, 'refund_offset', p.cash_transaction_id, s.cash_transaction_id, p.id, s.id,
                   p.cash_transaction_id, p.id, 'expense', CASE WHEN s.id IS NOT NULL THEN 'refund' END,
                   ?, ?, 1.00
            FROM cash_transaction_components p
            LEFT JOIN cash_transaction_components s ON s.workspace_id=p.workspace_id AND s.cash_transaction_id=?
            WHERE p.workspace_id='target' AND p.cash_transaction_id=?
        """.trimIndent()).use { insert ->
            for ((primary, secondary) in links) {
                insert.setString(1, state)
                insert.setBoolean(2, active)
                if (secondary == null) insert.setNull(3, java.sql.Types.BIGINT) else insert.setLong(3, secondary)
                insert.setLong(4, primary)
                assertEquals(1, insert.executeUpdate())
            }
        }
    }

    private fun guardedStatements(connection: Connection) {
        connection.createStatement().use { it.execute("SET LOCAL statement_timeout = '6s'") }
    }

    private fun timings(probe: CashEntryPlanCapture): JsonObject = buildJsonObject {
        for ((stage, timing) in probe.observations) if (timing.positions.isNotEmpty()) put(stage, buildJsonObject {
            put("statements", timing.positions.size)
            put("jdbcNanos", timing.positions.sum())
            put("maxStatementNanos", timing.positions.max())
        })
    }

    private fun prepared(c: Connection): JsonArray = query(c, """
        SELECT CASE WHEN position('current_relation_closure' in statement) > 0 THEN 'closure' ELSE 'other' END AS category,
               count(*), coalesce(sum(generic_plans),0), coalesce(sum(custom_plans),0)
        FROM pg_prepared_statements GROUP BY 1 ORDER BY 1
    """.trimIndent()) { row ->
        buildJsonObject {
            put("category", row.getString(1))
            put("preparedStatements", row.getLong(2))
            put("genericPlans", row.getLong(3))
            put("customPlans", row.getLong(4))
        }
    }

    private fun statistics(c: Connection): JsonArray = query(c, """
        SELECT c.relname, c.reltuples::bigint, c.relpages,
               pg_relation_size(s.relid), s.n_live_tup, s.last_analyze IS NOT NULL, s.last_autoanalyze IS NOT NULL
        FROM pg_class c JOIN pg_stat_user_tables s ON c.oid = s.relid
        WHERE c.relname IN (${planTables.joinToString { "'$it'" }}) ORDER BY c.relname
    """.trimIndent()) { row ->
        buildJsonObject {
            put("table", row.getString(1)); put("estimatedRows", row.getLong(2)); put("estimatedPages", row.getInt(3))
            put("heapBytes", row.getLong(4)); put("statLiveRows", row.getLong(5))
            put("analyzed", row.getBoolean(6)); put("autoanalyzed", row.getBoolean(7))
        }
    }

    private fun createWorkspace(db: Database, workspace: String) {
        db.write { c ->
            deletionInsert(c, db, "workspaces", linkedMapOf("id" to workspace, "name" to "Synthetic SQL plan", "created_at" to deletionTime))
        }
        deletionAccount(db, workspace)
    }

    private fun seed(c: Connection, workspace: String, rows: Int, pairs: Int, additionalBindings: Int, recordOffset: Int = 0): Set<Long> {
        require(workspace == "control" || workspace == "target")
        val account = scalar(c, "SELECT id FROM accounts WHERE workspace_id = '$workspace'").toLong()
        val args = listOf(
            listOf(workspace, account, pairs * 2, recordOffset, rows),
            emptyList(), emptyList(),
            listOf(requireNotNull(CashSourceScope.sourceTransactionScopeKey("alipay")), additionalBindings),
            listOf(pairs * 2),
        )
        assertEquals(args.size, seedSource.size)
        for ((index, statement) in seedSource.withIndex()) {
            c.prepareStatement(statement).use { command ->
                args[index].forEachIndexed { param, value -> command.setObject(param + 1, value) }
                command.execute()
            }
        }
        return c.createStatement().use { command ->
            command.executeQuery("SELECT id FROM plan_input ORDER BY id").use { result ->
                buildSet { while (result.next()) add(result.getLong(1)) }
            }
        }
    }

    private fun scalar(c: Connection, sql: String) = c.createStatement().use { command ->
        command.executeQuery(sql).use { row -> check(row.next()); row.getString(1) }
    }

    private fun query(c: Connection, sql: String, row: (java.sql.ResultSet) -> JsonObject): JsonArray = c.createStatement().use { command ->
        command.executeQuery(sql).use { result -> buildJsonArray { while (result.next()) add(row(result)) } }
    }

    private companion object {
        val planTables = listOf("cash_transactions", "cash_transaction_components", "transaction_relations",
            "cash_source_bindings", "cash_entries", "cash_entry_members")
    }
}
