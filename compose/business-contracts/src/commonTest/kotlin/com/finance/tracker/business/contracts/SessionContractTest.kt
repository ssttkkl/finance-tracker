package com.finance.tracker.business.contracts

import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class SessionContractTest {
    @Test fun sessionPreservesExplicitNullAndEmptyWorkspaceList() {
        val json = Json { encodeDefaults = true; explicitNulls = true }
        val wire = """{"user":{"email":"example@example.invalid"},"active_workspace_id":null,"workspaces":[],"system_admin":false}"""
        assertEquals(wire, json.encodeToString(SessionDto(UserDto("example@example.invalid"))))
        assertEquals(SessionDto(UserDto("example@example.invalid")), json.decodeFromString<SessionDto>(wire))
    }

    /** 升级前的会话快照没有系统管理员标志，读回时按非管理员处理。 */
    @Test fun sessionsSavedBeforeTheSystemAdminFlagStillDecode() {
        val json = Json { ignoreUnknownKeys = true }
        val legacy = """{"user":{"email":"example@example.invalid"},"active_workspace_id":null,"workspaces":[]}"""
        assertEquals(SessionDto(UserDto("example@example.invalid")), json.decodeFromString<SessionDto>(legacy))
        assertFalse(json.decodeFromString<SessionDto>(legacy).systemAdmin)
    }

    @Test fun roleWireValuesAndWriteEligibilityStayCompatible() {
        assertFalse(Json.decodeFromString<Role>("\"viewer\"").canWrite)
        assertTrue(Json.decodeFromString<Role>("\"editor\"").canWrite)
        assertEquals("\"admin\"", Json.encodeToString(Role.ADMIN))
    }
}
