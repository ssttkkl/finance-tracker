@file:OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)

package com.finance.tracker.backend

import com.finance.tracker.business.domain.CASH_RULES_VERSION
import com.finance.tracker.business.contracts.LedgerSnapshotSection
import com.finance.tracker.backend.persistence.generated.tables.references.WORKSPACES
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.OutputStream
import java.security.MessageDigest
import java.sql.Connection
import java.util.HexFormat
import java.util.UUID
import java.util.zip.GZIPOutputStream
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.encodeToStream

internal const val snapshotGenerationProbePath = "/api/v1/ledger/snapshot/generation-probe"
private const val probeBlockSize = 128 * 1024

@Serializable
internal data class SnapshotProbeSection(
    val name: String, val rows: Int, val bytes: Long, val blocks: Int, val sha256: String,
)
@Serializable
internal data class SnapshotProbeManifest(
    val workspace: String, val ledgerSeq: String, val epoch: String, val rules: String,
    val categoryDirectoryRevision: String, val generation: String, val sections: List<SnapshotProbeSection>,
)

internal class SnapshotGenerationProbe(private val database: Database) {
    private val reads = ReadServices(database, java.time.Instant::now)

    private fun checkScope(expected: Principal, actual: Principal, workspace: String) {
        if (actual.userId != expected.userId || actual.workspaceId != workspace || expected.workspaceId != workspace)
            throw AccessFailure(true)
    }

    private fun revision(connection: Connection, workspace: String, seq: String, epoch: String) {
        val actual = connection.jooq(false).select(WORKSPACES.LEDGER_SEQ).from(WORKSPACES)
            .where(WORKSPACES.ID.eq(workspace)).fetchOne(WORKSPACES.LEDGER_SEQ)
        if (actual?.toString() != seq || LedgerChangeJournal(connection, workspace).epoch().token != epoch) readPageChanged()
    }

    private fun current(token: String?, principal: Principal, workspace: String, seq: String, epoch: String,
        category: String? = null,
    ) {
        database.read { connection ->
            connection.transactionIsolation = Connection.TRANSACTION_REPEATABLE_READ
            checkScope(principal, reads.context(connection, token, write = false), workspace)
            revision(connection, workspace, seq, epoch)
            if (category != null && LedgerSnapshotRepository(connection, workspace, false).categoryDirectoryRevision() != category)
                readPageChanged()
        }
        checkScope(principal, reads.currentContext(token), workspace)
    }

    fun prepare(token: String?, principal: Principal, workspace: String, seq: String, epoch: String): Pair<SnapshotProbeManifest, Boolean> {
        current(token, principal, workspace, seq, epoch)
        val result = database.writeGuarded({ current(token, principal, workspace, seq, epoch) }) { connection ->
            connection.transactionIsolation = Connection.TRANSACTION_REPEATABLE_READ
            checkScope(principal, reads.context(connection, token, write = false), workspace)
            revision(connection, workspace, seq, epoch)
            val directory = LedgerSnapshotRepository(connection, workspace, false).categoryDirectoryRevision()
            existing(connection, workspace, seq, epoch)?.let {
                if (it.categoryDirectoryRevision != directory) readPageChanged()
                return@writeGuarded it to true
            }
            val generation = UUID.randomUUID().toString()
            connection.prepareStatement(
                "insert into ft_snapshot_probe.workspace_generations(workspace_id, ledger_seq, epoch, rules, generation) values (?,?,?,?,?)"
            ).use { query ->
                listOf(workspace, seq, epoch, CASH_RULES_VERSION, generation).forEachIndexed { i, v -> query.setString(i + 1, v) }
                query.executeUpdate()
            }
            val sections = LedgerSnapshotSection.entries.map { section ->
                writeSection(connection, workspace, generation, section)
            }
            // Acquire the version row only at publication. RR rejects a version advanced during construction.
            if (!connection.lockWorkspace(false, workspace)) throw AccessFailure(true)
            revision(connection, workspace, seq, epoch)
            val manifest = SnapshotProbeManifest(workspace, seq, epoch, CASH_RULES_VERSION, directory, generation, sections)
            connection.prepareStatement(
                "update ft_snapshot_probe.workspace_generations set manifest = ? where workspace_id = ? and generation = ?"
            ).use { query ->
                query.setString(1, Json.encodeToString(manifest))
                query.setString(2, workspace)
                query.setString(3, generation)
                check(query.executeUpdate() == 1)
            }
            manifest to false
        }
        current(token, principal, workspace, seq, epoch, result.first.categoryDirectoryRevision)
        return result
    }

    private fun existing(connection: Connection, workspace: String, seq: String, epoch: String): SnapshotProbeManifest? =
        connection.prepareStatement("""
            select manifest from ft_snapshot_probe.workspace_generations
            where workspace_id = ? and ledger_seq = ? and epoch = ? and rules = ?
        """.trimIndent()).use { query ->
            listOf(workspace, seq, epoch, CASH_RULES_VERSION).forEachIndexed { i, v -> query.setString(i + 1, v) }
            query.executeQuery().use { rows ->
                if (!rows.next()) null else Json.decodeFromString<SnapshotProbeManifest>(rows.getString(1))
            }
        }

    private fun writeSection(
        connection: Connection, workspace: String, generation: String, section: LedgerSnapshotSection,
    ): SnapshotProbeSection {
        val sectionDigest = MessageDigest.getInstance("SHA-256")
        var bytes = 0L
        var chunks = 0
        var rows = 0
        connection.prepareStatement("""
            insert into ft_snapshot_probe.section_blocks(workspace_id, digest, bytes, compressed)
            values (?,?,?,?) on conflict (workspace_id, digest) do nothing
        """.trimIndent()).use { store ->
            connection.prepareStatement("""
                insert into ft_snapshot_probe.generation_sections(workspace_id, generation, section, ordinal, digest)
                values (?,?,?,?,?)
            """.trimIndent()).use { reference ->
                val block = ProbeBlockOutput { raw, length ->
                    val rowDigest = MessageDigest.getInstance("SHA-256")
                    rowDigest.update(raw, 0, length)
                    val digest = HexFormat.of().formatHex(rowDigest.digest())
                    sectionDigest.update(raw, 0, length)
                    val compressed = ByteArrayOutputStream(length)
                    GZIPOutputStream(compressed).use { it.write(raw, 0, length) }
                    store.setString(1, workspace)
                    store.setString(2, digest)
                    store.setInt(3, length)
                    store.setBytes(4, compressed.toByteArray())
                    store.executeUpdate()
                    reference.setString(1, workspace)
                    reference.setString(2, generation)
                    reference.setInt(3, section.ordinal)
                    reference.setInt(4, chunks++)
                    reference.setString(5, digest)
                    reference.executeUpdate()
                    bytes += length
                }
                var previous: String? = null
                val repository = LedgerSnapshotRepository(connection, workspace, false) { value ->
                    val bucket = snapshotProbeBucket(section, value)
                    if (previous != null && previous != bucket) block.drain()
                    block.write(if (rows++ == 0) '['.code else ','.code)
                    Json.encodeToStream(JsonElement.serializer(), value, block)
                    previous = bucket
                }
                repository.probeSection(section)
                if (rows == 0) block.write('['.code)
                block.write(']'.code)
                block.drain()
            }
        }
        return SnapshotProbeSection(section.wireName, rows, bytes, chunks, HexFormat.of().formatHex(sectionDigest.digest()))
    }

    fun authorizeBody(token: String?, principal: Principal, workspace: String, seq: String, epoch: String, generation: String) {
        current(token, principal, workspace, seq, epoch)
        database.read { connection ->
            connection.transactionIsolation = Connection.TRANSACTION_REPEATABLE_READ
            checkScope(principal, reads.context(connection, token, write = false), workspace)
            revision(connection, workspace, seq, epoch)
            if (existing(connection, workspace, seq, epoch)?.generation != generation) readPageChanged()
        }
    }

    private data class Frame(val section: Int, val ordinal: Int, val hash: String, val rawBytes: Int, val compressed: ByteArray)

    // Load at most eight frames under RR, release the read transaction, then check current authority before writing.
    fun writeBody(token: String?, principal: Principal, workspace: String, seq: String, epoch: String,
        generation: String, reuse: Set<Int>, output: OutputStream, afterGroup: (Int) -> Unit = {}) {
        val frames = DataOutputStream(output)
        var lastSection = -1
        var lastBlock = -1
        var emittedGroups = 0
        while (true) {
            val group = database.read { connection ->
                connection.transactionIsolation = Connection.TRANSACTION_REPEATABLE_READ
                checkScope(principal, reads.context(connection, token, write = false), workspace)
                revision(connection, workspace, seq, epoch)
                val manifest = existing(connection, workspace, seq, epoch)
                if (manifest?.generation != generation ||
                    manifest.categoryDirectoryRevision != LedgerSnapshotRepository(connection, workspace, false).categoryDirectoryRevision())
                    readPageChanged()
                val excluded = reuse.sorted().joinToString(",")
                val excludeReused = if (excluded.isEmpty()) "" else "and refs.section not in ($excluded)"
                val framesInGroup = connection.prepareStatement("""
                    select refs.section, refs.ordinal, block.digest, block.bytes, block.compressed
                    from ft_snapshot_probe.generation_sections refs
                    join ft_snapshot_probe.section_blocks block on block.workspace_id = refs.workspace_id and block.digest = refs.digest
                    where refs.workspace_id = ? and refs.generation = ? and (refs.section, refs.ordinal) > (?, ?) $excludeReused
                    order by refs.section, refs.ordinal limit 8
                """.trimIndent()).use { query ->
                    query.setString(1, workspace)
                    query.setString(2, generation)
                    query.setInt(3, lastSection)
                    query.setInt(4, lastBlock)
                    query.executeQuery().use { result ->
                        buildList {
                            while (result.next()) {
                                val rawBytes = result.getInt(4)
                                val compressed = result.getBytes(5)
                                check(rawBytes in 1..probeBlockSize && compressed.size in 1..probeBlockSize + 256)
                                add(Frame(result.getInt(1), result.getInt(2), result.getString(3), rawBytes, compressed))
                            }
                        }
                    }
                }
                framesInGroup to manifest.categoryDirectoryRevision
            }
            current(token, principal, workspace, seq, epoch, group.second)
            val ready = group.first
            if (ready.isEmpty()) break
            for (frame in ready) {
                frames.writeInt(frame.section)
                frames.writeInt(frame.ordinal)
                frames.writeInt(frame.rawBytes)
                frames.writeInt(frame.compressed.size)
                frames.write(HexFormat.of().parseHex(frame.hash))
                frames.write(frame.compressed)
            }
            frames.flush()
            afterGroup(++emittedGroups)
            lastSection = ready.last().section
            lastBlock = ready.last().ordinal
        }
        frames.writeInt(-1)
        frames.flush()
    }
}

internal fun snapshotProbeBucket(section: LedgerSnapshotSection, row: JsonElement): String {
    val fields = (row as JsonObject)
    val key = if (section == LedgerSnapshotSection.CASH_ENTRY_MEMBERS) "transaction_id" else "id"
    val id = (fields[key] as? JsonPrimitive)?.content
    val numeric = id?.toLongOrNull()?.takeIf { it > 0 }
    return if (numeric != null) "n:" + ((numeric - 1) / 64)
    else if (id != null) "s:" + (if (id.isEmpty()) "" else Character.codePointAt(id, 0).toString())
    else "p:" + listOf("source_type", "parser_version", "document_key", "page_number").joinToString(":") { fields[it].toString() }
}

internal class ProbeBlockOutput(private val publish: (ByteArray, Int) -> Unit) : OutputStream() {
    private val buffer = ByteArray(probeBlockSize)
    private var used = 0

    override fun write(byte: Int) {
        buffer[used++] = byte.toByte()
        if (used == buffer.size) drain()
    }

    override fun write(source: ByteArray, start: Int, length: Int) {
        var offset = start
        val end = start + length
        while (offset < end) {
            val size = minOf(end - offset, buffer.size - used)
            source.copyInto(buffer, used, offset, offset + size)
            used += size
            offset += size
            if (used == buffer.size) drain()
        }
    }

    fun drain() {
        if (used > 0) publish(buffer, used)
        used = 0
    }
}
