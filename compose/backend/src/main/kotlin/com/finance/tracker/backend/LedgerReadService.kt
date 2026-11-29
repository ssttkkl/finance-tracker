package com.finance.tracker.backend

import com.finance.tracker.backend.persistence.generated.tables.references.WORKSPACES
import com.finance.tracker.business.contracts.LEDGER_SNAPSHOT_PAGE_MAX_BYTES
import com.finance.tracker.business.contracts.LEDGER_CHANGES_MAX_BYTES
import com.finance.tracker.business.contracts.LedgerChangesDto
import com.finance.tracker.business.contracts.LedgerChangedRowDto
import com.finance.tracker.business.contracts.LedgerChangeVersionDto
import com.finance.tracker.business.contracts.LedgerSectionChangesDto
import com.finance.tracker.business.contracts.LedgerVersionDto
import com.finance.tracker.business.contracts.LedgerSnapshotDto
import com.finance.tracker.business.contracts.LedgerSnapshotReadPage
import com.finance.tracker.business.contracts.LedgerSnapshotSection
import com.finance.tracker.business.domain.CASH_RULES_VERSION
import java.sql.Connection
import java.time.Instant

internal class LedgerReadService(private val database: Database, now: () -> Instant = Instant::now,
    private val afterRead: () -> Unit = {}, private val afterSnapshotVersionRead: () -> Unit = {}) {
    private val reads = ReadServices(database, now)
    private fun same(expected: Principal, actual: Principal) {
        if (expected.userId != actual.userId || expected.workspaceId != actual.workspaceId) throw AccessFailure(true)
    }
    fun version(token: String?, request: Principal? = null): LedgerVersionDto =
        LedgerVersionDto(versionWithEvidence(token, request, includeEvidence = false).ledgerSeq)

    fun versionWithEvidence(token: String?, request: Principal?, includeEvidence: Boolean = true): LedgerChangeVersionDto {
        val (principal, version) = database.read { connection ->
            if (includeEvidence && database.ledgerChangeJournalEnabled)
                connection.transactionIsolation = Connection.TRANSACTION_REPEATABLE_READ
            val current = reads.context(connection, token, write = false)
            if (request != null) same(request, current)
            val table = WORKSPACES
            val workspace = requireNotNull(current.workspaceId)
            val value = connection.jooq(database.sqlite).select(table.LEDGER_SEQ).from(table)
                .where(table.ID.eq(workspace)).fetchOne(table.LEDGER_SEQ) ?: throw AccessFailure(true)
            val epoch = if (includeEvidence && database.ledgerChangeJournalEnabled)
                LedgerChangeJournal(connection, workspace).epoch().token else null
            current to LedgerChangeVersionDto(value.toString(), epoch)
        }
        afterRead()
        same(principal, reads.currentContext(token))
        return version
    }

    internal fun changes(
        token: String?, request: Principal, workspace: String, base: Long, target: Long,
        expectedEpoch: String, encoding: ReadPageEncoding,
    ): EncodedReadPage {
        val (principal, response) = database.read { connection ->
            if (!database.sqlite) connection.transactionIsolation = Connection.TRANSACTION_REPEATABLE_READ
            val current = reads.context(connection, token, write = false)
            same(request, current)
            if (current.workspaceId != workspace) throw AccessFailure(true)
            val version = connection.jooq(database.sqlite).select(WORKSPACES.LEDGER_SEQ).from(WORKSPACES)
                .where(WORKSPACES.ID.eq(workspace)).fetchOne(WORKSPACES.LEDGER_SEQ) ?: throw AccessFailure(true)
            if (version != target) readPageChanged()
            afterSnapshotVersionRead()
            val journal = if (database.ledgerChangeJournalEnabled) LedgerChangeJournal(connection, workspace) else null
            val epoch = journal?.epoch()
            val keys = if (epoch != null && epoch.token == expectedEpoch) journal?.changes(base, target, epoch.persisted) else null
            val changes = keys?.let { readChangedRows(LedgerSnapshotRepository(connection, workspace, database.sqlite), it) }
            current to LedgerChangesDto(workspace, base.toString(), version.toString(), CASH_RULES_VERSION, epoch?.token, changes)
        }
        val body = compatibleReadPageJson.encodeToString(response).encodeToByteArray()
        val bounded = if (body.size <= LEDGER_CHANGES_MAX_BYTES) body
            else compatibleReadPageJson.encodeToString(response.copy(changes = null)).encodeToByteArray()
        val bytes = encoding.encode(bounded, LEDGER_CHANGES_MAX_BYTES)
        afterRead()
        same(principal, reads.currentContext(token))
        return bytes
    }

    private fun readChangedRows(repository: LedgerSnapshotRepository, keys: List<LedgerChangeKey>): List<LedgerSectionChangesDto>? {
        var bytes = 0
        return keys.groupBy { it.section }.toSortedMap().map { (section, records) ->
            val rows = mutableListOf<LedgerChangedRowDto>()
            val deleted = mutableListOf<String>()
            for (key in records) {
                val upper = repository.changedRowUpperBytes(key)
                if (key.deleted) {
                    if (upper != null) return null
                    deleted += key.id
                    bytes += key.id.length + 4
                } else {
                    if (upper == null || upper > LEDGER_CHANGES_MAX_BYTES - bytes) return null
                    val row = repository.changedRow(key) ?: return null
                    bytes += row.toString().encodeToByteArray().size + 1
                    val position = repository.changedRowPosition(key) ?: return null
                    rows += LedgerChangedRowDto(position, row)
                }
                if (bytes > LEDGER_CHANGES_MAX_BYTES) return null
            }
            LedgerSectionChangesDto(section.wireName, rows.sortedBy { it.position }, deleted)
        }
    }

    fun snapshot(token: String?, request: Principal? = null): LedgerSnapshotDto {
        val (principal, snapshot) = database.read { connection ->
            if (!database.sqlite) connection.transactionIsolation = Connection.TRANSACTION_REPEATABLE_READ
            val current = reads.context(connection, token, write = false)
            if (request != null) same(request, current)
            val workspace = requireNotNull(current.workspaceId)
            val value = connection.jooq(database.sqlite).select(WORKSPACES.LEDGER_SEQ).from(WORKSPACES)
                .where(WORKSPACES.ID.eq(workspace)).fetchOne(WORKSPACES.LEDGER_SEQ) ?: throw AccessFailure(true)
            afterSnapshotVersionRead()
            current to LedgerSnapshotDto(workspace, value.toString(), CASH_RULES_VERSION, LedgerSnapshotRepository(connection, workspace, database.sqlite).facts())
        }
        afterRead()
        same(principal, reads.currentContext(token))
        return snapshot
    }

    internal fun snapshotPage(token: String?, request: Principal, page: ReadPageRequest, encoding: ReadPageEncoding): EncodedReadPage {
        val (principal, header, chunks) = database.read { connection ->
            if (!database.sqlite) connection.transactionIsolation = Connection.TRANSACTION_REPEATABLE_READ
            val current = reads.context(connection, token, write = false)
            same(request, current)
            val workspace = requireNotNull(current.workspaceId)
            if (workspace != page.workspace) throw AccessFailure(true)
            val version = connection.jooq(database.sqlite).select(WORKSPACES.LEDGER_SEQ).from(WORKSPACES)
                .where(WORKSPACES.ID.eq(workspace)).fetchOne(WORKSPACES.LEDGER_SEQ) ?: throw AccessFailure(true)
            if (page.pin != null && page.pin != version.toString()) readPageChanged()
            afterSnapshotVersionRead()
            val repository = LedgerSnapshotRepository(connection, workspace, database.sqlite)
            val chunks = page.readChunks(snapshotReadPageTargetBytes) { window ->
                val section = LedgerSnapshotSection.entries.singleOrNull { it.wireName == window.position.section }
                    ?: throw ReadPageFailure()
                repository.page(section, window)
            }
            val header = LedgerSnapshotReadPage(workspace, version.toString(), CASH_RULES_VERSION,
                repository.categoryDirectoryRevision(), chunks.first().headerChunk())
            Triple(current, header, chunks)
        }
        val bytes = encoding.encode(encodedReadPageBytes(header, chunks), LEDGER_SNAPSHOT_PAGE_MAX_BYTES, page.chunkPositions(chunks))
        afterRead()
        same(principal, reads.currentContext(token))
        return bytes
    }

}
