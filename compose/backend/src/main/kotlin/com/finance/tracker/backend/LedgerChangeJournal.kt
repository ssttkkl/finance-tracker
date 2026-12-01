package com.finance.tracker.backend

import com.finance.tracker.business.contracts.LedgerSnapshotSection
import com.finance.tracker.business.domain.CASH_RULES_VERSION
import java.sql.Connection

internal fun <T> Database.captureLedgerChanges(
    connection: Connection, workspace: String, accountCreation: Boolean = false, operation: () -> T,
): T {
    if (!ledgerChangeJournalEnabled) return operation()
    val capturing = connection.prepareStatement("SELECT public.ledger_changes_begin(?)").use { statement ->
        statement.setString(1, workspace)
        statement.executeQuery().use { rows ->
            check(rows.next())
            rows.getBoolean(1)
        }
    }
    if (capturing && accountCreation) connection.createStatement().use {
        it.execute("SELECT set_config('ft.delta_account_creation', '1', true)")
    }
    val result = operation()
    if (capturing) connection.prepareStatement("SELECT public.ledger_changes_finish(?)").use { statement ->
        statement.setString(1, workspace)
        statement.execute()
    }
    return result
}

internal data class LedgerChangeKey(val section: LedgerSnapshotSection, val id: String, val deleted: Boolean)

internal data class LedgerChangeEpoch(val persisted: String, val token: String)

internal class LedgerChangeJournal(private val connection: Connection, private val workspace: String) {
    fun epoch(): LedgerChangeEpoch = connection.prepareStatement(
        "SELECT epoch::text, extract(epoch FROM pg_postmaster_start_time())::text FROM public.ledger_change_heads WHERE workspace_id=?",
    ).use { statement ->
        statement.setString(1, workspace)
        statement.executeQuery().use { rows ->
            if (!rows.next()) throw AccessFailure(true)
            val persisted = rows.getString(1)
            val token = tokenDigest("ledger-change-v1/${rows.getString(2)}/$persisted/$CASH_RULES_VERSION")
            LedgerChangeEpoch(persisted, token)
        }
    }

    fun changes(base: Long, target: Long, epoch: String): List<LedgerChangeKey>? {
        if (target <= base || target - base > retainedVersions) return null
        val expectedKeys = connection.prepareStatement(
            """
            SELECT count(*), coalesce(sum(row_count), 0)
            FROM public.ledger_change_versions
            WHERE workspace_id=? AND ledger_seq>? AND ledger_seq<=? AND epoch=?::uuid AND complete
            """.trimIndent(),
        ).use { statement ->
            statement.setString(1, workspace)
            statement.setLong(2, base)
            statement.setLong(3, target)
            statement.setString(4, epoch)
            statement.executeQuery().use { rows ->
                check(rows.next())
                val keys = rows.getLong(2)
                if (rows.getLong(1) == target - base && keys <= maxKeys) keys.toInt() else null
            }
        } ?: return null
        return connection.prepareStatement(
            """
            SELECT k.section, k.row_id, k.deleted, v.row_count,
                   count(*) OVER (PARTITION BY k.ledger_seq)
            FROM public.ledger_change_keys k
            JOIN public.ledger_change_versions v USING (workspace_id, ledger_seq)
            WHERE k.workspace_id=? AND k.ledger_seq>? AND k.ledger_seq<=?
            ORDER BY k.ledger_seq
            LIMIT 513
            """.trimIndent(),
        ).use { statement ->
            statement.setString(1, workspace)
            statement.setLong(2, base)
            statement.setLong(3, target)
            statement.executeQuery().use { rows ->
                val latest = linkedMapOf<Pair<LedgerSnapshotSection, String>, LedgerChangeKey>()
                var count = 0
                while (rows.next()) {
                    if (++count > expectedKeys || rows.getLong(4) != rows.getLong(5)) return null
                    val section = LedgerSnapshotSection.entries.single { it.wireName == rows.getString(1) }
                    val id = rows.getString(2)
                    latest[section to id] = LedgerChangeKey(section, id, rows.getBoolean(3))
                }
                latest.values.toList().takeIf { count == expectedKeys }
            }
        }
    }

    private companion object {
        const val retainedVersions = 64
        const val maxKeys = 512
    }
}
