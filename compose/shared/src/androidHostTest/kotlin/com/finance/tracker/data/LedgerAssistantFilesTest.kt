package com.finance.tracker.data

import app.cash.sqldelight.db.QueryResult
import app.cash.sqldelight.db.SqlDriver
import app.cash.sqldelight.db.SqlPreparedStatement
import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

class LedgerAssistantFilesTest {
    @Test
    fun projectionCanReopenAnExistingLocalDatabaseWithoutChangingLegacyConversationJson() = runTest {
        JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY).use { driver ->
            driver.execute(null, """
                CREATE TABLE local_ledger_assistant_conversations (
                    id TEXT PRIMARY KEY NOT NULL, updated_at TEXT NOT NULL, revision INTEGER NOT NULL, data TEXT NOT NULL
                )
            """.trimIndent(), 0).await()
            val initial = LedgerAssistantConversation("legacy", "2026-11-28T00:00:00Z")
            driver.execute(null, "INSERT INTO local_ledger_assistant_conversations VALUES (?, ?, 0, ?)", 3) {
                bindString(0, initial.id)
                bindString(1, initial.updatedAt)
                bindString(2, Json.encodeToString(initial))
            }.await()
            val store = SqlLedgerAssistantConversations.open(driver)
            assertEquals(initial, store.list().single())
            val next = initial.copy(revision = 1, contextProjection = LedgerAssistantContextProjection(2, "Earlier conversation"))
            assertTrue(store.swap(initial, next))
            val reopened = SqlLedgerAssistantConversations.open(driver)
            assertEquals(next, reopened.list().single())
            val legacyJson = driver.executeQuery(null, "SELECT data FROM local_ledger_assistant_conversations", { cursor ->
                check(cursor.next().value)
                QueryResult.Value(checkNotNull(cursor.getString(0)))
            }, 0).await()
            assertFalse("contextProjection" in legacyJson)
            val editedByLegacy = next.copy(revision = 2, titleOverride = "Old app edited")
            driver.execute(null, "UPDATE local_ledger_assistant_conversations SET revision = 2, data = ?", 1) {
                bindString(0, Json.encodeToString(editedByLegacy))
            }.await()
            assertEquals(editedByLegacy.copy(contextProjection = null), reopened.list().single())
        }
    }

    @Test
    fun fileChangesAndReceiptsAreAtomicAndConversationScoped() = runTest {
        JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY).use { driver ->
            val store = SqlLedgerAssistantConversations.open(driver)
            val initial = LedgerAssistantConversation("report", "2026-11-28T00:00:00Z")
            assertTrue(store.swap(null, initial))
            val file = newLedgerAssistantTemporaryFile("报表.csv", "\"月份\",\"-88\"\r\n")
            val next = initial.copy(revision = 1)
            val receipt = LedgerAssistantFileReceipt("call-1", "fingerprint", JsonObject(emptyMap()))
            assertTrue(store.commitSkillRun(initial, next, emptySet(), listOf(file), receipt, 100L))
            assertEquals(file.text, store.readSkillFile(initial.id, file.metadata.id, 100L)?.text)
            assertNull(store.readSkillFile("other", file.metadata.id, 100L))
            assertEquals(receipt, store.skillReceipt(initial.id, "call-1"))
            assertFalse(store.commitSkillRun(initial, next, setOf(file.metadata.id), emptyList(),
                receipt.copy(callId = "stale-call"), 101L))
            assertNull(store.skillReceipt(initial.id, "stale-call"))
            assertEquals(file.text, store.readSkillFile(initial.id, file.metadata.id, 101L)?.text)
            assertTrue(store.delete(next))
            assertNull(store.readSkillFile(initial.id, file.metadata.id, 102L))
            assertNull(store.skillReceipt(initial.id, "call-1"))
        }
    }
    @Test
    fun immutableAttachmentSurvivesTemporaryExpiryAndReopening() = runTest {
        JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY).use { driver ->
            val store = SqlLedgerAssistantConversations.open(driver)
            val initial = LedgerAssistantConversation("report", "2026-11-28T00:00:00Z")
            assertTrue(store.swap(null, initial))
            val file = newLedgerAssistantTemporaryFile("表格.csv", "=1+1,88")
            val deadline = 100L + LEDGER_ASSISTANT_ATTACHMENT_TTL_MS
            val frozen = LedgerAssistantFileContent(
                file.metadata.copy(id = "attachment", attached = true, expiresAtMs = deadline), file.text,
            )
            val next = initial.copy(revision = 1, messages = listOf(LedgerAssistantMessage(attachment = frozen.metadata)))
            val receipt = LedgerAssistantFileReceipt("publish", "fingerprint", JsonObject(emptyMap()))
            assertTrue(store.commitSkillRun(initial, next, emptySet(), listOf(file, frozen), receipt, 100L))
            val reopened = SqlLedgerAssistantConversations.open(driver)
            val afterExpiry = 100L + LEDGER_ASSISTANT_FILE_TTL_MS
            assertEquals(2, reopened.skillFiles(initial.id, afterExpiry - 1).size)
            assertEquals(file.text, reopened.readSkillFile(initial.id, file.metadata.id, afterExpiry)?.text)
            val renewedTemporaryDeadline = afterExpiry - 1 + LEDGER_ASSISTANT_FILE_TTL_MS
            assertEquals(listOf(frozen.metadata), reopened.skillFiles(initial.id, renewedTemporaryDeadline))
            assertNull(reopened.readSkillFile(initial.id, file.metadata.id, renewedTemporaryDeadline))
            assertEquals(frozen.metadata, reopened.list().single().messages.single().attachment)
            assertEquals(listOf(frozen.metadata), reopened.skillFiles(initial.id, deadline - 1))
            val stillAvailable = checkNotNull(reopened.readSkillFile(initial.id, "attachment", deadline - 1))
            assertEquals(frozen.metadata, stillAvailable.metadata)
            assertEquals("\"'=1+1\",\"88\"\r\n", stillAvailable.text)
            val replay = receipt.copy(callId = "repeat", result = JsonObject(mapOf("attachment_id" to JsonPrimitive("attachment"))))
            val updated = next.copy(revision = 2)
            assertTrue(reopened.commitSkillRun(next, updated, emptySet(), emptyList(), replay, deadline - 1))
            assertEquals("file_expired", assertFailsWith<LedgerAssistantScriptFailure> {
                reopened.commitSkillRun(updated, updated.copy(revision = 3), emptySet(), emptyList(),
                    replay.copy(callId = "expired"), deadline)
            }.reason)
            assertNull(reopened.skillReceipt(initial.id, "expired"))
            assertNull(reopened.readSkillFile(initial.id, "attachment", deadline))
            assertTrue(reopened.skillFiles(initial.id, deadline).isEmpty())
            assertNull(reopened.readSkillFile(initial.id, "attachment", deadline - 1))
            assertEquals(frozen.metadata, reopened.list().single().messages.single().attachment)
        }
    }

    @Test
    fun readingDirectoryWithoutRenewalLeavesExpiryUntilACommittedRun() = runTest {
        JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY).use { driver ->
            val store = SqlLedgerAssistantConversations.open(driver)
            val initial = LedgerAssistantConversation("report", "2026-11-28T00:00:00Z")
            assertTrue(store.swap(null, initial))
            val file = newLedgerAssistantTemporaryFile("report.txt", "content")
            val attachment = LedgerAssistantFileContent(file.metadata.copy(id = "attachment", attached = true), file.text)
            val saved = initial.copy(revision = 1)
            val receipt = LedgerAssistantFileReceipt("create", "fingerprint", JsonObject(emptyMap()))
            val createdAt = 100L
            val temporaryDeadline = createdAt + LEDGER_ASSISTANT_FILE_TTL_MS
            val attachmentDeadline = createdAt + LEDGER_ASSISTANT_ATTACHMENT_TTL_MS
            assertTrue(store.commitSkillRun(initial, saved, emptySet(), listOf(file, attachment), receipt, createdAt))
            val snapshot = store.skillFiles(initial.id, temporaryDeadline - 1, renewTemporaryFiles = false)
            assertEquals(file.metadata.id, snapshot.single { !it.attached }.id)
            assertNull(store.readSkillFile(initial.id, file.metadata.id, temporaryDeadline))
            val next = saved.copy(revision = 2)
            assertTrue(store.commitSkillRun(saved, next, emptySet(), emptyList(),
                receipt.copy(callId = "renew"), temporaryDeadline - 1, renewTemporaryFiles = true))
            val renewed = store.skillFiles(initial.id, temporaryDeadline, renewTemporaryFiles = false)
            assertEquals(file.metadata.id, renewed.single { !it.attached }.id)
            val renewedDeadline = temporaryDeadline - 1 + LEDGER_ASSISTANT_FILE_TTL_MS
            assertEquals(file.text, store.readSkillFile(initial.id, file.metadata.id, renewedDeadline - 1)?.text)
            assertNull(store.readSkillFile(initial.id, file.metadata.id, renewedDeadline))
            assertEquals(attachmentDeadline, renewed.single { it.attached }.expiresAtMs)
        }
    }

    @Test
    fun transactionRejectsExpiredOrChangedSourceAndRollsBackAfterSwap() = runTest {
        JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY).use { driver ->
            var ledgerVersion = 1L
            val store = SqlLedgerAssistantConversations.open(driver) { ledgerVersion }
            val initial = LedgerAssistantConversation("report", "2026-11-28T00:00:00Z")
            assertTrue(store.swap(null, initial))
            val file = newLedgerAssistantTemporaryFile("report.txt", "private")
            val saved = initial.copy(revision = 1)
            val receipt = LedgerAssistantFileReceipt("run", "fingerprint", JsonObject(emptyMap()))
            assertTrue(store.commitSkillRun(initial, saved, emptySet(), listOf(file), receipt, 10L, expectedLedgerVersion = 1L))
            val next = saved.copy(revision = 2)
            val attachment = LedgerAssistantFileContent(file.metadata.copy(id = "sent", attached = true), file.text)
            val send = receipt.copy(callId = "send")
            ledgerVersion++
            assertEquals("ledger_changed", assertFailsWith<LedgerAssistantScriptFailure> {
                store.commitSkillRun(saved, next, emptySet(), listOf(attachment), send, 11L, expectedLedgerVersion = 1L)
            }.reason)
            assertEquals("file_expired", assertFailsWith<LedgerAssistantScriptFailure> {
                store.commitSkillRun(saved, next, emptySet(), listOf(attachment), send, 10L + LEDGER_ASSISTANT_FILE_TTL_MS,
                    requiredSource = file.metadata.id)
            }.reason)
            assertFailsWith<Exception> {
                store.commitSkillRun(saved, next, emptySet(), listOf(attachment, attachment), send, 11L)
            }
            assertEquals(listOf(saved), store.list())
            assertNull(store.readSkillFile(initial.id, "sent", 11L))
            assertNull(store.skillReceipt(initial.id, "send"))
        }
    }

    @Test
    fun sqliteFullLeavesNoPartialAttachmentOrReceiptAndCanRetry() = runTest {
        JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY).use { driver ->
            var insertError: Int? = null
            val observedDriver = object : SqlDriver by driver {
                override fun execute(
                    identifier: Int?, sql: String, parameters: Int,
                    binders: (SqlPreparedStatement.() -> Unit)?,
                ): QueryResult<Long> = try {
                    driver.execute(identifier, sql, parameters, binders)
                } catch (failure: java.sql.SQLException) {
                    if (sql.trimStart().startsWith("INSERT INTO local_ledger_assistant_attachments")) {
                        insertError = failure.errorCode
                    }
                    throw failure
                }
            }
            val store = SqlLedgerAssistantConversations.open(observedDriver)
            val initial = LedgerAssistantConversation("report", "2026-11-28T00:00:00Z")
            assertTrue(store.swap(null, initial))
            val pages = driver.executeQuery(null, "PRAGMA page_count", { rows ->
                check(rows.next().value)
                QueryResult.Value(checkNotNull(rows.getLong(0)))
            }, 0).value
            driver.execute(null, "PRAGMA max_page_count = ${pages + 4}", 0)
            val file = newLedgerAssistantTemporaryFile("report.txt", "账".repeat(100_000))
            val attachment = LedgerAssistantFileContent(file.metadata.copy(attached = true), file.text)
            val next = initial.copy(revision = 1, messages = listOf(LedgerAssistantMessage(attachment = attachment.metadata)))
            val receipt = LedgerAssistantFileReceipt("send", "fixture", JsonObject(emptyMap()))
            assertFailsWith<java.sql.SQLException> {
                store.commitSkillRun(initial, next, emptySet(), listOf(attachment), receipt, 100L)
            }
            assertEquals(13, insertError, "SQLite must report SQLITE_FULL at the attachment insert")
            assertEquals(listOf(initial), store.list())
            assertNull(store.readSkillFile(initial.id, attachment.metadata.id, 100L))
            assertNull(store.skillReceipt(initial.id, receipt.callId))
            driver.execute(null, "PRAGMA max_page_count = ${pages + 1024}", 0)
            assertTrue(store.commitSkillRun(initial, next, emptySet(), listOf(attachment), receipt, 100L))
            assertEquals(attachment.text, store.readSkillFile(initial.id, attachment.metadata.id, 100L)?.text)
            assertEquals(listOf(next), store.list())
            assertEquals(receipt, store.skillReceipt(initial.id, receipt.callId))
        }
    }

}
