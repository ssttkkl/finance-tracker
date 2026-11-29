package com.finance.tracker.backend

import com.finance.tracker.business.contracts.LEDGER_CHANGES_PATH
import com.finance.tracker.business.contracts.LedgerChangesDto
import com.finance.tracker.business.contracts.LedgerChangeVersionDto
import io.ktor.client.request.*
import io.ktor.client.statement.bodyAsText
import io.ktor.http.*
import io.ktor.server.testing.testApplication
import java.net.URI
import java.util.UUID
import kotlin.test.*
import kotlinx.serialization.json.*

class LedgerChangeHttpContractTest {
    @Test fun postgresProofReturnsExactFactRowsAndRejectsMissingOrStaleEvidence() {
        val url = System.getenv("FT_TEST_POSTGRES_URL")
        org.junit.Assume.assumeTrue("Explicit PostgreSQL test database required", url != null)
        require(URI(url!!.replaceFirst("postgresql+psycopg://", "postgresql://")).path.endsWith("_test"))
        val config = databaseConnectionConfig(mapOf("FT_DATABASE_URL" to url))
        val db = Database(config.jdbcUrl, config.user, config.password)
        db.bootstrapSchema()
        db.validateSchema()
        assertTrue(db.ledgerChangeJournalEnabled)
        val token = AuthenticationService(db).register("refresh-${UUID.randomUUID()}@example.invalid", "synthetic secure password").accessToken
        val workspace = WorkspaceService(db).create(token, "Refresh").activeWorkspaceId!!
        val account = AccountService(db).create(token, buildJsonObject {
            put("name", "Wallet"); put("type", "cash"); put("currencies", JsonArray(listOf(JsonPrimitive("CNY"))))
        }, "create-wallet").getValue("account").jsonObject.getValue("account_id").jsonPrimitive.content
        val command = """{"account_name":"Wallet","amount":"-10","currency":"CNY","occurred_at":"2026-11-19T00:00:00Z","record_type":"consumption","record_subtype":"not_applicable"}"""
        testApplication {
            application { financeModule(db, runCashImportWorker = false) }
            suspend fun negotiated() = compatibleReadPageJson.decodeFromString<LedgerChangeVersionDto>(
                client.get("/api/v1/ledger/version?changes=1") { bearerAuth(token); parameter("workspace_id", workspace) }.bodyAsText())
            suspend fun changes(base: String, target: String, epoch: String, workspaceId: String = workspace) =
                client.get(LEDGER_CHANGES_PATH) {
                    bearerAuth(token)
                    parameter("workspace_id", workspaceId)
                    parameter("base_ledger_seq", base)
                    parameter("ledger_seq", target)
                    parameter("epoch", epoch)
                }
            val base = negotiated()
            val epoch = assertNotNull(base.epoch)
            val legacy = client.get("/api/v1/ledger/version") { bearerAuth(token); parameter("workspace_id", workspace) }
            assertEquals(setOf("ledger_seq"), Json.parseToJsonElement(legacy.bodyAsText()).jsonObject.keys)

            suspend fun create() = client.post("/api/v1/cash-records/commands") {
                bearerAuth(token)
                contentType(ContentType.Application.Json)
                header("Idempotency-Key", "normal-record")
                header("X-FT-Workspace-ID", workspace)
                header("X-FT-Account-IDs", account)
                setBody(command)
            }
            assertEquals(HttpStatusCode.Created, create().status)
            val created = negotiated()
            assertEquals(base.ledgerSeq.toLong()+1, created.ledgerSeq.toLong())
            assertEquals(epoch, created.epoch)
            assertEquals(HttpStatusCode.Created, create().status)
            assertEquals(created, negotiated())
            val delta = compatibleReadPageJson.decodeFromString<LedgerChangesDto>(
                changes(base.ledgerSeq, created.ledgerSeq, epoch).bodyAsText())
            assertEquals(setOf("cash_transactions", "cash_transaction_components", "cash_entries", "cash_entry_members"),
                assertNotNull(delta.changes).map { it.section }.toSet())
            assertTrue(assertNotNull(delta.changes).all { it.deleted.isEmpty() && it.rows.single().position == 0 })
            assertEquals(HttpStatusCode.Conflict, changes(base.ledgerSeq, base.ledgerSeq, epoch).status)
            assertEquals(HttpStatusCode.Forbidden, changes(base.ledgerSeq, created.ledgerSeq, epoch, "wrong-workspace").status)

            db.write { connection -> db.captureLedgerChanges(connection, workspace) {
                connection.prepareStatement("UPDATE cash_transactions SET source_payload=?::json WHERE workspace_id=?").use { statement ->
                    statement.setString(1, """{"exact":[1e9999,-0,9007199254740993]}""")
                    statement.setString(2, workspace)
                    assertEquals(1, statement.executeUpdate())
                }
                connection.markLedgerChanged(workspace)
            } }
            val exact = negotiated()
            val exactDelta = compatibleReadPageJson.decodeFromString<LedgerChangesDto>(
                changes(created.ledgerSeq, exact.ledgerSeq, assertNotNull(exact.epoch)).bodyAsText())
            val exactValue = assertNotNull(exactDelta.changes).single().rows.single().value.jsonObject
            assertEquals(listOf("1e9999", "-0", "9007199254740993"),
                exactValue.getValue("source_payload").jsonObject.getValue("exact").jsonArray.map { it.jsonPrimitive.content })
            val full = client.get("/api/v1/ledger/snapshot") { bearerAuth(token); parameter("workspace_id", workspace) }
            assertEquals(Json.parseToJsonElement(full.bodyAsText()).jsonObject.getValue("facts").jsonObject
                .getValue("cash_transactions").jsonArray.single(), exactValue)

            db.write { connection ->
                connection.prepareStatement("DELETE FROM ledger_change_keys WHERE workspace_id=? AND ledger_seq=?").use {
                    it.setString(1, workspace); it.setLong(2, exact.ledgerSeq.toLong())
                    assertEquals(1, it.executeUpdate())
                }
            }
            for (provided in listOf("expired-epoch", epoch)) {
                val fallback = compatibleReadPageJson.decodeFromString<LedgerChangesDto>(
                    changes(created.ledgerSeq, exact.ledgerSeq, provided).bodyAsText())
                assertNull(fallback.changes)
                assertEquals(exact.ledgerSeq, fallback.ledgerSeq)
            }
            db.write { connection -> db.captureLedgerChanges(connection, workspace) {
                connection.prepareStatement("UPDATE cash_transactions SET delete_reason=repeat('x', 5000000) WHERE workspace_id=?").use {
                    it.setString(1, workspace)
                    assertEquals(1, it.executeUpdate())
                }
                connection.markLedgerChanged(workspace)
            } }
            val wide = negotiated()
            val widePatch = compatibleReadPageJson.decodeFromString<LedgerChangesDto>(
                changes(exact.ledgerSeq, wide.ledgerSeq, assertNotNull(wide.epoch)).bodyAsText())
            assertNull(widePatch.changes)
        }
    }
}
