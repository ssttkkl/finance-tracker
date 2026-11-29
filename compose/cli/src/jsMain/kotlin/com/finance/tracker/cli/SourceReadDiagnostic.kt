package com.finance.tracker.cli

import com.finance.tracker.business.domain.*
import com.finance.tracker.client.diagnosticSourceRead
import kotlinx.serialization.json.*

internal fun runSourceReadDiagnostic() {
    val mode = process.env.FT_SOURCE_READ_MODE as String
    val input = process.env.FT_SOURCE_READ_INPUT as String
    val control = process.env.FT_SOURCE_READ_CONTROL as? String ?: "none"
    val count = (process.env.FT_SOURCE_READ_PAGE_COUNT as String).toInt()
    val state = process.env.FT_CLI_STATE_DIR as String
    val fs = process.getBuiltinModule("node:fs")
    val buffer = process.getBuiltinModule("node:buffer").Buffer
    val hash = process.getBuiltinModule("node:crypto").createHash("sha256")
    val clock: dynamic = js("globalThis.performance")
    val start = clock.now() as Double
    var storedRead = 0
    var storedWrite = 0
    var inputBytes = 0
    val stages = linkedMapOf<String, JsonElement>()
    var cancelledForMatching = false
    fun stage(name: String, rows: Int) {
        val usage = process.memoryUsage()
        if (name == "authenticated" && control == "cancel-match") cancelledForMatching = true
        stages[name] = buildJsonObject {
            put("ms", (clock.now() as Double) - start)
            put("rss", usage.rss as Double)
            put("heap_used", usage.heapUsed as Double)
            put("external", usage.external as Double)
            put("array_buffers", usage.arrayBuffers as Double)
            put("max_rss", (process.resourceUsage().maxRSS as Double) * 1024)
            put("rows", rows)
        }
    }
    fun bytes(text: String): Int = (buffer.byteLength(text) as Number).toInt()
    fun readPage(index: Int): String = (fs.readFileSync("$input/$index.json", "utf8") as String).also {
        inputBytes += bytes(it)
    }
    val bankFields = mapOf("amount" to "-20.00", "currency" to "CNY", "occurred_at" to "2026-08-15T02:00:00Z",
        "record_type" to "consumption", "record_subtype" to "not_applicable")
    val proof = decodeStoredCashSourceCoverage(Json.parseToJsonElement(
        """{"start":"2026-08-01T00:00:00Z","end":"2026-09-01T00:00:00Z","document_key":"${"d".repeat(64)}","page_total":2,"page_fingerprints":{"1":"${"e".repeat(64)}"}}"""))
    val regular = decodeStoredCashSourceCoverage(JsonNull)
    val files = listOf(
        ParsedImportFile("first", "a".repeat(64), "parsed", ParsedCashDocument("ccb_debit", "csv", "p",
            listOf(ParsedCashRow(1, bankFields)), "scope", null, regular, 1, 1)),
        ParsedImportFile("second", "b".repeat(64), "parsed", ParsedCashDocument("ccb_debit", "csv", "p",
            listOf(ParsedCashRow(2, bankFields)), "scope", null, regular, 1, 1)),
        ParsedImportFile("document", "f".repeat(64), "parsed", ParsedCashDocument("icbc_credit", "pdf", "p",
            listOf(ParsedCashRow(1, bankFields, documentPosition = "p1:t1:r1")), "scope", null, proof, 1, 1)),
        ParsedImportFile("platform", "c".repeat(64), "parsed", ParsedCashDocument("wechat", "csv", "p",
            listOf(ParsedCashRow(1, bankFields, providerId = "4200001234567890123456789012")), "scope", null, regular, 1, 1)),
    )
    var cancelled = false
    fun active() {
        if (cancelled || cancelledForMatching) throw IllegalStateException("diagnostic_cancelled")
    }
    val store = if (mode == "bounded") openDiagnosticSourceStore() else null
    val workset = if (mode == "bounded") store.openImportWorkset("synthetic.review.generation.27") else null
    val adapter = if (mode == "bounded") object : CashImportReviewWorkspace {
        private var next = 0
        override fun write(text: String): Int = next.also {
            workset.write(it, text)
            storedWrite += bytes(text)
            next++
        }

        override fun read(block: Int): String = (workset.read(block) as String).also { storedRead += bytes(it) }
    } else null
    val bounded = adapter?.let { BoundedSourceReadDiagnostic(it, ::active) }
    fun tempPath(): String {
        val names = fs.readdirSync(state).unsafeCast<Array<String>>()
        return "$state/${names.single { it.startsWith(".cash-review-") }}/blocks"
    }
    var diskBytes = 0
    var fileRead = 0
    var fileWritten = 0
    var result: PreparedCashSourcePlan? = null
    var failed: String? = null
    stage("start", 0)
    try {
        result = diagnosticSourceRead(::readPage, count, files, bounded, ::active, ::stage) {
            val path = tempPath()
            diskBytes = (fs.statSync(path).size as Number).toInt()
            when (control) {
                "cancel" -> cancelled = true
                "tamper" -> {
                    val fd = fs.openSync(path, "r+")
                    try {
                        val byte = buffer.alloc(1)
                        fs.readSync(fd, byte, 0, 1, diskBytes - 1)
                        byte[0] = (byte[0] as Int) xor 1
                        fs.writeSync(fd, byte, 0, 1, diskBytes - 1)
                    } finally {
                        fs.closeSync(fd)
                    }
                }
            }
        }
    } catch (error: Throwable) {
        if (control == "tamper" && error.message?.contains("auth", ignoreCase = true) == true) failed = "authentication"
        else failed = error.message ?: error::class.simpleName
    } finally {
        if (mode == "bounded") {
            val io = workset.diagnosticStats()
            fileRead = (io.read as Number).toInt()
            fileWritten = (io.written as Number).toInt()
            workset.close()
            store.close(false)
        }
    }
    stage("finished", result?.records?.size ?: 0)
    val leftovers = if (mode == "bounded") fs.readdirSync(state).unsafeCast<Array<String>>()
        .count { it.startsWith(".cash-review-") } else 0
    result?.let {
        for (value in listOf(it.rows.rows, it.rows.documentEvidence, it.rows.documentCoverages,
            it.rows.fileMetadata, it.records, it.plan, it.evidence)) hash.update(value.toString())
    }
    println(buildJsonObject {
        put("mode", mode)
        put("error", failed?.let { message ->
            val category = when {
                message in setOf("authentication", "diagnostic_cancelled", "protocol_error", "source_binding_ambiguous",
                    "invalid source coverage") -> message
                "timestamp" in message -> "invalid_timestamp"
                "number" in message || "long" in message.lowercase() -> "invalid_number"
                else -> "other_failure"
            }
            JsonPrimitive(category)
        } ?: JsonNull)
        put("input_bytes", inputBytes)
        put("read_bytes", storedRead)
        put("written_bytes", storedWrite)
        put("disk_bytes", diskBytes)
        put("ciphertext_written", fileWritten)
        put("ciphertext_read", fileRead)
        put("leftovers", leftovers)
        put("indexed", bounded?.indexedRows ?: 0)
        put("max_block_rows", bounded?.maximumRowsPerBlock ?: 0)
        put("max_hydrated_rows", bounded?.maximumHydratedRows ?: 0)
        put("result_transactions", bounded?.retainedResultTransactions ?: (result?.records?.size ?: 0))
        put("proof", if (result != null) JsonPrimitive(hash.digest("hex") as String) else JsonNull)
        put("record_ids", JsonArray(result?.records.orEmpty().map { JsonPrimitive(it.transactionId) }))
        put("action_counts", buildJsonObject {
            result?.plan?.rows?.groupingBy { it.action }?.eachCount()?.forEach { (action, count) -> put(action, count) }
        })
        put("reasons", JsonArray(result?.plan?.rows.orEmpty().map { JsonPrimitive(it.reason) }))
        put("document_complete", result?.let { value ->
            CashSourceDocuments.documentCompleteness(value.evidence).values.singleOrNull() == true
        } ?: false)
        put("document_pages", JsonArray(result?.evidence.orEmpty().flatMap { it.coverage.pageFingerprints.keys }.map(::JsonPrimitive)))
        put("ordinals", JsonArray(result?.records.orEmpty().flatMap { record ->
            (record.fields["components"] as List<*>).map { JsonPrimitive((it as Map<*, *>)["ordinal"].toString()) }
        }))
        put("aliases", result?.records?.sumOf { it.bindingKeys.size } ?: 0)
        put("stages", JsonObject(stages))
    })
}
