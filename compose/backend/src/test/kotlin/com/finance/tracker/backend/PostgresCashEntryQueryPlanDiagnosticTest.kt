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
import java.sql.DriverManager
import java.sql.PreparedStatement
import java.sql.SQLException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlinx.serialization.json.*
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
                normalized.startsWith("with recursive") && normalized.contains("current_relation_closure") -> "$related.closure"
                has("graphRowsForTransactions") -> "$related.graph_rows"
                has("readWorkspaceParentsForClosure") -> "$related.scope_parents"
                has("ownsPostgresLedgerChangeHead") -> "$related.head"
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
                if (name in plannedQueries || stage.startsWith("fixed_point/") && name.endsWith(".closure") ||
                stage.startsWith("outer_scope/full_") && (name.endsWith(".closure") || name.endsWith(".scope_parents"))) {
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

    @Test fun onlyOwnedPostgresPostwriteContextCanReuseItsFullIncidentRows() {
        val reportPath = System.getenv("FT_PERF_ENTRY_PLAN_REPORT")
        assumeTrue("Dedicated relation diagnostic invocation required", reportPath != null)
        val base = URI(checkNotNull(System.getenv("FT_TEST_POSTGRES_URL")))
        check(base.host == "127.0.0.1" && base.path == "/ft_entry_plan_114_test")
        val uri = URI(base.scheme, base.userInfo, base.host, base.port, "/ft_entry_fixed_scope_test", null, null)
        val config = databaseConnectionConfig(mapOf("FT_DATABASE_URL" to uri.toString()))
        val capture = CashEntryPlanCapture()
        val database = Database(config.jdbcUrl, config.user, config.password, capture::wrap)
        database.bootstrapSchema()
        database.validateSchema()
        createWorkspace(database, "control")
        createWorkspace(database, "target")
        val outside = database.write { c ->
            check(c.lockWorkspace(false, "control"))
            seed(c, "control", 4, 2, 0).first()
        }
        val seeds = database.write { c ->
            check(c.lockWorkspace(false, "target"))
            seed(c, "target", 512, 252, 0).sorted()
        }
        val closed = seeds.take(502).toSet()
        val across = seeds.take(501).toSet()
        val results = linkedMapOf<String, JsonElement>()
        fun read(c: Connection, name: String, input: Set<Long>, fixedPoint: Boolean): CashRelationSqlContext {
            val reader = CashRelationReadRepository(CashSqlContext(c, "target", false))
            val stage = "fixed_point/$name"
            val (result, wall) = capture.measure(stage) {
                if (fixedPoint) reader.readConfirmedImportContext(input)
                else reader.readContext(input)
            }
            fun statements(suffix: String) = capture.observations.entries
                .filter { (key, _) -> key.startsWith("$stage/") && key.endsWith(suffix) }
                .flatMap { it.value.positions }
            val edges = statements(".graph_rows")
            results[name] = buildJsonObject {
                put("wallNanos", wall)
                put("recursiveQueries", statements(".closure").size)
                put("edgeQueries", edges.size)
                put("edgeJdbcNanos", edges.sum())
                put("members", result.transactionIds.size)
            }
            Files.writeString(Path.of(requireNotNull(reportPath)), JsonObject(results).toString())
            return result
        }
        fun recursive(name: String) = results.getValue(name).jsonObject.getValue("recursiveQueries").jsonPrimitive.int
        database.write { c ->
            check(c.lockWorkspace(false, "target"))
            c.markLedgerChanged("control")
            val expected = read(c, "old", closed, fixedPoint = false)
            assertEquals(closed.sorted(), expected.transactionIds.toList())
            assertEquals(2, recursive("old"))
            assertFailsWith<AssertionError> { assertEquals(0, recursive("old")) }
            assertTrue(expected == read(c, "other_scope", closed, fixedPoint = true), "context outside the written scope")
            assertEquals(2, recursive("other_scope"))
            val rolledBack = c.setSavepoint()
            c.markLedgerChanged("target")
            assertTrue(expected == read(c, "same_scope", closed, fixedPoint = true), "closed postwrite context")
            assertEquals(0, recursive("same_scope"))
            assertEquals(2, results.getValue("same_scope").jsonObject.getValue("edgeQueries").jsonPrimitive.int)
            val acrossResult = read(c, "crossing", across, fixedPoint = true)
            assertTrue(read(c, "old_crossing", across, fixedPoint = false) == acrossResult, "cross-boundary fallback context")
            assertEquals(closed, acrossResult.transactionIds)
            assertTrue(recursive("crossing") > 0)
            val repository = CashProjectionSourceRepository(CashSqlContext(c, "target", false))
            fun projection(name: String, afterWrite: Boolean, expectedRelatedQueries: Int): CashProjectionSources {
                val stage = "fixed_point/$name"
                val (sources, wall) = capture.measure(stage) {
                    if (afterWrite) repository.readConfirmedImportSources(closed, previousParentCount = 512)
                    else repository.readSourcesForFacts(repository.confirmedTransactionClosure(closed))
                }
                val counts = listOf("outer", "related").map { scope ->
                    capture.observations["$stage/$scope.closure"]?.positions?.size ?: 0
                }
                assertEquals(listOf(2, expectedRelatedQueries), counts)
                results[name] = buildJsonObject {
                    put("wallNanos", wall)
                    put("outerRecursiveQueries", counts[0])
                    put("innerRecursiveQueries", counts[1])
                    put("relations", sources.relations.size)
                }
                Files.writeString(Path.of(requireNotNull(reportPath)), JsonObject(results).toString())
                return sources
            }
            val originalProjection = projection("original_projection", afterWrite = false, expectedRelatedQueries = 2)
            val candidateProjection = projection("candidate_projection", afterWrite = true, expectedRelatedQueries = 0)
            assertEquals(251, candidateProjection.relations.size)
            assertTrue(originalProjection.facts == candidateProjection.facts && originalProjection.relations == candidateProjection.relations)
            c.rollback(rolledBack)
            c.releaseSavepoint(rolledBack)
            assertTrue(expected == read(c, "rolled_back", closed, fixedPoint = true), "context after savepoint rollback")
            assertEquals(2, recursive("rolled_back"))
            val foreign = assertFailsWith<CashRelationFailure> {
                read(c, "foreign", closed + outside, fixedPoint = true)
            }
            assertEquals("relation_endpoint_incomplete", foreign.code)
        }
        database.write { c ->
            check(c.lockWorkspace(false, "target"))
            c.markLedgerChanged("target")
            val state = checkNotNull(c.jooq(false).select(TRANSACTION_RELATIONS.ID)
                .from(TRANSACTION_RELATIONS).where(TRANSACTION_RELATIONS.WORKSPACE_ID.eq("target"))
                .orderBy(TRANSACTION_RELATIONS.ID).limit(1).fetchOne(TRANSACTION_RELATIONS.ID))
            DriverManager.getConnection(config.jdbcUrl, config.user, config.password).use { concurrent ->
                concurrent.createStatement().use { it.execute("SET lock_timeout = '250ms'") }
                val rejected = assertFailsWith<org.postgresql.util.PSQLException> {
                    concurrent.prepareStatement("UPDATE transaction_relations SET active=false WHERE id=?").use {
                        it.setLong(1, state)
                        it.executeUpdate()
                    }
                }
                assertEquals("55P03", rejected.sqlState)
                assertTrue(rejected.serverErrorMessage?.where?.contains("ledger_changes_barrier") == true)
            }
            assertEquals(1, c.jooq(false).update(CASH_TRANSACTIONS)
                .set(CASH_TRANSACTIONS.DELETED_AT, deletionTime).where(CASH_TRANSACTIONS.ID.eq(seeds[1])).execute())
            val softDeleteSeeds = across - seeds[0] + seeds[506]
            val oldSoftDelete = read(c, "old_soft_delete", softDeleteSeeds, fixedPoint = false)
            val softDelete = read(c, "soft_delete", softDeleteSeeds, fixedPoint = true)
            assertTrue(oldSoftDelete == softDelete, "context reachable through a soft-deleted seed")
            assertTrue(recursive("soft_delete") > 0)
            assertTrue(seeds[0] in softDelete.transactionIds)
            assertTrue(seeds[1] !in softDelete.activeTransactionIds)
            val closedSoftDelete = read(c, "closed_soft_delete", closed, fixedPoint = true)
            assertTrue(read(c, "old_closed_soft_delete", closed, fixedPoint = false) == closedSoftDelete, "closed context with a soft-deleted seed")
            assertEquals(0, recursive("closed_soft_delete"))
            assertEquals(1, c.jooq(false).update(TRANSACTION_RELATIONS)
                .set(TRANSACTION_RELATIONS.ACTIVE, false)
                .where(TRANSACTION_RELATIONS.WORKSPACE_ID.eq("target"))
                .and(TRANSACTION_RELATIONS.PRIMARY_TRANSACTION_ID.eq(seeds[500])).execute())
            val inactive = read(c, "inactive_boundary", across, fixedPoint = true)
            assertTrue(read(c, "old_inactive_boundary", across, fixedPoint = false) == inactive, "context with an inactive boundary edge")
            assertEquals(across, inactive.transactionIds)
            assertEquals(0, recursive("inactive_boundary"))
            results["blockedRawWriteInTrigger"] = JsonPrimitive(true)
            Files.writeString(Path.of(requireNotNull(reportPath)), JsonObject(results).toString())
        }
    }

    @Test fun comparesWholeWorkspaceClosureAgainstOriginalAtMaximumParentScale() {
        val output = System.getenv("FT_PERF_OUTER_PLAN_REPORT")
        assumeTrue("Dedicated relation diagnostic invocation required", output != null)
        val base = URI(checkNotNull(System.getenv("FT_TEST_POSTGRES_URL")))
        check(base.host == "127.0.0.1" && base.path == "/ft_entry_plan_114_test")
        val uri = URI(base.scheme, base.userInfo, base.host, base.port, "/ft_entry_outer_test", null, null)
        val config = databaseConnectionConfig(mapOf("FT_DATABASE_URL" to uri.toString()))
        val capture = CashEntryPlanCapture()
        val database = Database(config.jdbcUrl, config.user, config.password, capture::wrap)
        database.bootstrapSchema()
        database.validateSchema()
        createWorkspace(database, "control")
        createWorkspace(database, "target")
        val controlSize = 26000
        val largestHistorySeeds = database.write { c ->
            check(c.lockWorkspace(false, "control"))
            val account = scalar(c, "SELECT id FROM accounts WHERE workspace_id='control'").toLong()
            c.prepareStatement("""
                INSERT INTO cash_transactions (
                    workspace_id, account_id, occurred_at, amount, currency, created_at, record_type, record_subtype)
                SELECT 'control', ?, '2026-01-20T02:00Z', -12.40, 'CNY', '2026-01-20T02:00Z', 'consumption', 'not_applicable'
                FROM generate_series(1, ?)
            """.trimIndent()).use {
                it.setLong(1, account)
                it.setInt(2, controlSize)
                assertEquals(controlSize, it.executeUpdate())
            }
            query(c, "SELECT id FROM cash_transactions WHERE workspace_id='control' ORDER BY id LIMIT 510") { row ->
                buildJsonObject { put("id", row.getLong(1)) }
            }.mapTo(linkedSetOf()) { it.jsonObject.getValue("id").jsonPrimitive.long }
        }
        val report = linkedMapOf<String, JsonElement>()
        fun persist() = Files.writeString(Path.of(requireNotNull(output)), JsonObject(report.toMap()).toString())
        fun measure(c: Connection, name: String, seeds: Set<Long>, previous: Int?, expected: Set<Long>,
            recursiveQueries: Int, scopeReads: Int, workspace: String = "target") {
            val reader = CashRelationReadRepository(CashSqlContext(c, workspace, false))
            val stage = "outer_scope/$name"
            val (result, wall) = capture.measure(stage) {
                if (previous == null) reader.confirmedClosure(seeds)
                else reader.confirmedImportClosure(seeds, previous)
            }
            assertEquals(expected.sorted(), result.toList())
            fun queryTiming(suffix: String) = capture.observations["$stage/outer.$suffix"]?.positions.orEmpty()
            val recursion = queryTiming("closure")
            val narrow = queryTiming("scope_parents")
            val proof = queryTiming("head")
            report[name] = buildJsonObject {
                put("seeds", seeds.size)
                put("returned", result.size)
                put("recursiveQueries", recursion.size)
                put("scopeQueries", narrow.size)
                put("scopeJdbcNanos", narrow.sum())
                put("headQueries", proof.size)
                put("wallNanos", wall)
            }
            persist()
            assertEquals(recursiveQueries, recursion.size)
            assertEquals(scopeReads, narrow.size)
            if (scopeReads > 0) assertEquals(1, proof.size)
        }
        database.read { c ->
            check(c.lockWorkspace(false, "control"))
            c.markLedgerChanged("control")
            guardedStatements(c)
            measure(c, "large_history_small", largestHistorySeeds.take(2).toSet(), controlSize, largestHistorySeeds.take(2).toSet(), 1, 0, "control")
            measure(c, "large_history_partial", largestHistorySeeds, controlSize, largestHistorySeeds, 2, 0, "control")
        }
        database.read { c ->
            check(c.lockWorkspace(false, "target"))
            c.markLedgerChanged("target")
            val all = seed(c, "target", 12724, 2995, 386)
            val requested = all + largestHistorySeeds.first() + Long.MAX_VALUE
            guardedStatements(c)
            report["controlSize"] = JsonPrimitive(controlSize)
            report["beforePlanStatistics"] = statistics(c)
            measure(c, "full_original", requested, null, all, 26, 0)
            measure(c, "full_candidate", requested, 0, all, 0, 1)
            report["plans"] = capture.plans(c) { it.startsWith("outer_scope/full_") }
            persist()
        }
        val old = database.write { c ->
            check(c.lockWorkspace(false, "target"))
            seed(c, "target", 2, 1, 0).sorted()
        }
        database.read { c ->
            check(c.lockWorkspace(false, "target"))
            val absent = (Long.MAX_VALUE - 501..Long.MAX_VALUE).toSet()
            val requested = old.toSet() + absent
            measure(c, "unowned_head", requested, old.size, old.toSet(), 2, 0)
            val mark = c.setSavepoint()
            c.markLedgerChanged("target")
            measure(c, "small_existing_scope", requested, old.size, old.toSet(), 0, 1)
            c.rollback(mark)
            c.releaseSavepoint(mark)
            measure(c, "scope_after_rollback", requested, old.size, old.toSet(), 2, 0)
        }
        database.read { c ->
            check(c.lockWorkspace(false, "target"))
            c.markLedgerChanged("target")
            val new = seed(c, "target", 510, 0, 0, recordOffset = 2)
            assertEquals(1, c.jooq(false).update(CASH_TRANSACTIONS).set(CASH_TRANSACTIONS.DELETED_AT, deletionTime)
                .where(CASH_TRANSACTIONS.ID.eq(old.last())).execute())
            val all = new + old
            measure(c, "includes_soft_deleted", all, old.size, all, 0, 1)
            measure(c, "omits_other_endpoint", all - old.last(), old.size, all, 2, 1)
            val stage = "outer_scope/combined"
            val repository = CashRelationReadRepository(CashSqlContext(c, "target", false))
            val (combined, _) = capture.measure(stage) {
                repository.readConfirmedImportContext(repository.confirmedImportClosure(all, old.size))
            }
            assertEquals(all, combined.transactionIds)
            val heads = capture.observations.filterKeys { it.startsWith("$stage/") && it.endsWith(".head") }
                .values.sumOf { it.positions.size }
            assertEquals(2, heads)
            assertTrue(capture.observations.keys.none { it.startsWith("$stage/") && it.endsWith(".closure") })
            report["combinedHeadQueries"] = JsonPrimitive(heads)
            val invalid = assertFailsWith<CashRelationFailure> {
                CashRelationReadRepository(CashSqlContext(c, "target", false))
                    .confirmedImportClosure(all + 0L, old.size)
            }
            assertEquals("relation_data_invalid", invalid.code)
            DriverManager.getConnection(config.jdbcUrl, config.user, config.password).use { concurrent ->
                concurrent.createStatement().use { it.execute("SET lock_timeout = '250ms'") }
                val rejected = assertFailsWith<org.postgresql.util.PSQLException> {
                    concurrent.prepareStatement("UPDATE cash_transactions SET delete_reason='synthetic' WHERE id=?").use {
                        it.setLong(1, old.first())
                        it.executeUpdate()
                    }
                }
                assertEquals("55P03", rejected.sqlState)
                assertTrue(rejected.serverErrorMessage?.where?.contains("ledger_changes_barrier") == true)
            }
            report["blockedParentWriteInTrigger"] = JsonPrimitive(true)
            persist()
        }
    }

    @Test fun verifiesTheOuterAndInnerWriteFencesIndependently() {
        val output = System.getenv("FT_PERF_TWO_FENCES_REPORT")
        assumeTrue("Dedicated relation diagnostic invocation required", output != null)
        val base = URI(checkNotNull(System.getenv("FT_TEST_POSTGRES_URL")))
        check(base.host == "127.0.0.1" && base.path == "/ft_entry_plan_114_test")
        val uri = URI(base.scheme, base.userInfo, base.host, base.port, "/ft_entry_outer_two_fences_test", null, null)
        val config = databaseConnectionConfig(mapOf("FT_DATABASE_URL" to uri.toString()))
        val capture = CashEntryPlanCapture()
        val database = Database(config.jdbcUrl, config.user, config.password, capture::wrap)
        database.bootstrapSchema()
        database.validateSchema()
        createWorkspace(database, "target")
        val report = linkedMapOf<String, JsonElement>()
        val samples = mutableListOf<JsonObject>()
        fun persist() {
            report["samples"] = JsonArray(samples.toList())
            Files.writeString(Path.of(requireNotNull(output)), JsonObject(report.toMap()).toString())
        }
        fun times(stage: String, query: String) = capture.observations["$stage/$query"]?.positions.orEmpty()
        database.read { c ->
            check(c.lockWorkspace(false, "target"))
            val all = seed(c, "target", 512, 250, 0)
            val repository = CashRelationReadRepository(CashSqlContext(c, "target", false))
            val expected = repository.readContext(all)
            for (index in 0 until 8) {
                val candidates = if (index % 2 == 0) listOf(false, true) else listOf(true, false)
                for (useScopeProof in candidates) {
                    val stage = "two_fences/$index/$useScopeProof"
                    val (actual, window) = capture.measure(stage) {
                        val selection = if (useScopeProof) repository.confirmedImportClosure(all, previousParentCount = 0)
                            else repository.confirmedClosure(all)
                        repository.readConfirmedImportContext(selection)
                    }
                    val outerCte = times(stage, "outer.closure").size
                    val innerCte = times(stage, "related.closure").size
                    val outerHead = times(stage, "outer.head")
                    val innerHead = times(stage, "related.head")
                    assertTrue(expected == actual, "independent proof changed the confirmed context")
                    assertEquals(if (useScopeProof) 0 else 2, outerCte)
                    assertEquals(0, innerCte)
                    assertEquals(if (useScopeProof) 1 else 0, outerHead.size)
                    assertEquals(1, innerHead.size)
                    samples += buildJsonObject {
                        put("sample", index + 1)
                        put("outerOptimization", useScopeProof)
                        put("wallNanos", window)
                        put("outerCTE", outerCte)
                        put("innerCTE", innerCte)
                        put("outerHeadNanos", outerHead.sum())
                        put("innerHeadNanos", innerHead.single())
                    }
                    persist()
                }
            }
        }
        val persisted = database.write { c ->
            check(c.lockWorkspace(false, "target"))
            seed(c, "target", 512, 250, 0)
        }
        database.read { c ->
            check(c.lockWorkspace(false, "target"))
            val repository = CashRelationReadRepository(CashSqlContext(c, "target", false))
            val mark = c.setSavepoint()
            c.markLedgerChanged("target")
            // A small prior count only enables the experiment. All 512 stored IDs still have to be read.
            val (selected, _) = capture.measure("two_fences/before_rollback") {
                repository.confirmedImportClosure(persisted, previousParentCount = 0)
            }
            assertEquals(persisted.sorted(), selected.toList())
            assertFailsWith<UnsupportedOperationException> { (selected as MutableSet<Long>).remove(selected.first()) }
            assertEquals(1, times("two_fences/before_rollback", "outer.scope_parents").size)
            c.rollback(mark)
            c.releaseSavepoint(mark)
            val (fresh, _) = capture.measure("two_fences/after_rollback") { repository.readConfirmedImportContext(selected) }
            assertTrue(repository.readContext(selected) == fresh)
            assertEquals(1, times("two_fences/after_rollback", "related.head").size)
            assertEquals(2, times("two_fences/after_rollback", "related.closure").size)
            report["originalInnerAfterRollback"] = JsonPrimitive(true)
            persist()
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
