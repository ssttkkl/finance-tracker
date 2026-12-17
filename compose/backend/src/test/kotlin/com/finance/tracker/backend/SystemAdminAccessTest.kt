package com.finance.tracker.backend

import com.finance.tracker.business.contracts.Role
import java.nio.file.Files
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** 系统管理员身份与工作区角色正交，且运维通道不要求属于任何工作区。 */
internal class SystemAdminAccessTest {

    private val now = Instant.parse("2026-12-08T10:00:00Z")

    @Test
    fun parsesDeploymentWhitelist() {
        assertEquals(emptySet(), configuredSystemAdmins(emptyMap()))
        assertEquals(emptySet(), configuredSystemAdmins(mapOf("FT_ADMIN_EMAILS" to "  ,  ")))
        assertEquals(
            setOf("ops@example.com", "owner@example.com"),
            configuredSystemAdmins(mapOf("FT_ADMIN_EMAILS" to " Ops@Example.com , owner@example.com ,Ops@example.com")),
        )
        assertFailsWith<IllegalArgumentException> {
            configuredSystemAdmins(mapOf("FT_ADMIN_EMAILS" to "not-an-email"))
        }
        assertFailsWith<IllegalArgumentException> {
            configuredSystemAdmins(mapOf("FT_ADMIN_EMAILS" to "ops @example.com"))
        }
    }

    @Test
    fun whitelistedUserIsAdminAndOthersAreNot() {
        withDatabase { database ->
            val authentication = AuthenticationService(database, now = { now })
            val admin = authentication.register("Ops@Example.com", "admin-password")
            val member = authentication.register("member@example.com", "member-password")
            val services = ReadServices(database, now = { now }, systemAdmins = setOf("ops@example.com"))

            assertEquals("ops@example.com", services.requireAdminContext(admin.accessToken).email)
            assertFailsWith<AccessFailure> {
                services.requireAdminContext(member.accessToken)
            }.let { assertTrue(it.forbidden) }
            assertFailsWith<AccessFailure> { services.requireAdminContext(null) }
        }
    }

    @Test
    fun adminDoesNotNeedAWorkspaceButOrdinaryCallsStillDo() {
        withDatabase { database ->
            val authentication = AuthenticationService(database, now = { now })
            val registered = authentication.register("ops@example.com", "admin-password")
            val services = ReadServices(database, now = { now }, systemAdmins = setOf("ops@example.com"))

            database.write { connection ->
                connection.createStatement().use { statement ->
                    statement.executeUpdate(
                        "UPDATE user_sessions SET active_workspace_id = NULL WHERE id IS NOT NULL",
                    )
                }
            }

            val principal = services.requireAdminContext(registered.accessToken)
            assertTrue(principal.systemAdmin)
            assertEquals(null, principal.workspaceId)
            assertFailsWith<AccessFailure> {
                services.requireContext(registered.accessToken)
            }.let { assertTrue(it.forbidden) }
        }
    }

    @Test
    fun sessionReportsTheAdminFlag() {
        withDatabase { database ->
            val authentication = AuthenticationService(database, now = { now })
            val admin = authentication.register("ops@example.com", "admin-password")
            val member = authentication.register("member@example.com", "member-password")
            val services = ReadServices(database, now = { now }, systemAdmins = setOf("ops@example.com"))

            assertTrue(sessionState(database, services, admin.accessToken!!).systemAdmin)
            assertFalse(sessionState(database, services, member.accessToken!!).systemAdmin)
        }
    }

    @Test
    fun workspaceAdminRoleAloneGrantsNoOperationsAccess() {
        withDatabase { database ->
            val authentication = AuthenticationService(database, now = { now })
            val owner = authentication.register("owner@example.com", "owner-password")
            WorkspaceService(database, now = { now }).create(owner.accessToken, "Owner workspace")
            val services = ReadServices(database, now = { now }, systemAdmins = emptySet())

            val principal = services.requireContext(owner.accessToken)
            assertEquals(Role.ADMIN, principal.role)
            assertFalse(principal.systemAdmin)
            assertFailsWith<AccessFailure> {
                services.requireAdminContext(owner.accessToken)
            }.let { assertTrue(it.forbidden) }
        }
    }

    private fun sessionState(database: Database, services: ReadServices, token: String) =
        database.read { connection -> services.state(connection, services.session(connection, token)) }

    private fun withDatabase(block: (Database) -> Unit) {
        val directory = Files.createTempDirectory("ft-system-admin-")
        val database = Database("jdbc:sqlite:${directory.resolve("system_admin_test.db")}").also { it.bootstrapSchema() }
        block(database)
    }
}
