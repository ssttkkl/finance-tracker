package com.finance.tracker.backend

import com.finance.tracker.backend.persistence.generated.tables.references.USERS
import com.finance.tracker.backend.persistence.generated.tables.references.USER_SESSIONS
import io.ktor.client.request.*
import io.ktor.client.statement.bodyAsText
import io.ktor.http.*
import io.ktor.server.testing.testApplication
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.serialization.json.*
import org.junit.runner.RunWith
import org.junit.runners.Parameterized

@RunWith(Parameterized::class)
class PasswordWorkingBlocksHttpTest(private val backend: String) {
    companion object {
        @JvmStatic
        @Parameterized.Parameters(name = "{0}")
        fun backends() = listOf(arrayOf("sqlite"), arrayOf("postgres"))
    }

    @Test fun concurrentLoginsPreserveIdentityAndRejection() = withCashWriteSetTestWorkspace(backend) { db, _, _ ->
        val first = "${UUID.randomUUID()}@example.invalid"
        val second = "${UUID.randomUUID()}@example.invalid"
        val password = "a-synthetic-🪲-credential"
        try {
            testApplication {
                application { financeModule(db, runCashImportWorker = false) }
                suspend fun credentials(action: String, email: String, value: String) = client.post("/api/v1/auth/$action") {
                    contentType(ContentType.Application.Json)
                    setBody(buildJsonObject { put("email", email); put("password", value) }.toString())
                }
                fun token(json: String) = Json.parseToJsonElement(json).jsonObject.getValue("access_token").jsonPrimitive.content
                for (email in listOf(first, second)) {
                    val registered = credentials("register", email, password)
                    assertTrue(registered.status.isSuccess())
                    assertTrue(token(registered.bodyAsText()).isNotEmpty())
                }
                val sessions = coroutineScope {
                    listOf(first, second).map { email -> async { credentials("login", email, password) } }
                        .map { login -> login.await().let { assertEquals(HttpStatusCode.OK, it.status); token(it.bodyAsText()) } }
                }
                assertNotEquals(sessions[0], sessions[1])
                for ((index, email) in listOf(first, second).withIndex()) {
                    val response = client.get("/api/v1/auth/session") { bearerAuth(sessions[index]) }
                    assertEquals(HttpStatusCode.OK, response.status)
                    val body = Json.parseToJsonElement(response.bodyAsText()).jsonObject
                    assertEquals(email, body.getValue("user").jsonObject.getValue("email").jsonPrimitive.content)
                }
                val wrong = credentials("login", first, "wrong synthetic password")
                val unknown = credentials("login", "${UUID.randomUUID()}@example.invalid", password)
                assertEquals(HttpStatusCode.Unauthorized, wrong.status)
                assertEquals(wrong.status, unknown.status)
                assertEquals(wrong.bodyAsText(), unknown.bodyAsText())
            }
        } finally {
            db.write { c ->
                val sql = c.jooq(db.sqlite)
                val users = sql.select(USERS.ID).from(USERS).where(USERS.EMAIL.`in`(first, second))
                sql.deleteFrom(USER_SESSIONS).where(USER_SESSIONS.USER_ID.`in`(users)).execute()
                sql.deleteFrom(USERS).where(USERS.EMAIL.`in`(first, second)).execute()
            }
        }
    }
}
