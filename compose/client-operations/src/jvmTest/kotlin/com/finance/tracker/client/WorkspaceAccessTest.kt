package com.finance.tracker.client

import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class WorkspaceAccessTest {
    private val created = """{"user":{"id":"u","email":"test@example.invalid"},"active_workspace_id":"new",
        "workspaces":[{"id":"new","name":"家庭","role":"admin"},{"id":"old","name":"旅行","role":"editor"}],
        "id":"new","name":"家庭","role":"admin"}"""

    @Test
    fun managementRequiresTheOriginalWorkspaceAndMatchingResult() = runBlocking {
        var calls = 0
        val access = ClientAccessOperations({
            calls++
            ClientHttpResponse(200, created)
        }, { it })
        assertFailsWith<ClientOperationFailure> { access.deleteWorkspace("t", null, "家庭") }
        assertFailsWith<ClientOperationFailure> { access.renameWorkspace("t", "", "家庭") }
        assertEquals(0, calls)
        assertFailsWith<ClientOperationFailure> { access.renameWorkspace("t", "old", "家庭") }
        assertFailsWith<ClientOperationFailure> { access.deleteWorkspace("t", "new", "家庭") }
        assertFailsWith<ClientOperationFailure> { access.renameWorkspace("t", "new", "旅行") }
        assertEquals(3, calls)
    }

    @Test
    fun renamedWorkspaceUsesServerWhitespace() = runBlocking {
        val access = ClientAccessOperations({ ClientHttpResponse(200, created) }, { it })
        val result = access.renameWorkspace("t", "new", "\u0085 家庭 \u0085")
        assertEquals("new", result.activeWorkspaceId)
        assertFailsWith<ClientOperationFailure> { access.renameWorkspace("t", "new", "\u001c家庭") }
        Unit
    }

    @Test
    fun deletionRemovesOnlyTheRequestedWorkspace() = runBlocking {
        val next = """{"user":{"id":"u","email":"test@example.invalid"},"active_workspace_id":"old",
            "workspaces":[{"id":"old","name":"旅行","role":"editor"}],"deleted":"a/b"}"""
        var response = next
        val access = ClientAccessOperations({
            assertEquals("/api/v1/auth/workspace?workspace_id=a%2Fb", it.path)
            assertEquals("DELETE", it.method)
            assertEquals("""{"name":" 家庭 "}""", (it.body as ClientHttpBody.Json).text)
            ClientHttpResponse(200, response)
        }, { it.replace("/", "%2F") })
        assertEquals("old", access.deleteWorkspace("t", "a/b", " 家庭 ").activeWorkspaceId)
        response = next.replace("a/b", "old")
        assertFailsWith<ClientOperationFailure> { access.deleteWorkspace("t", "a/b", " 家庭 ") }
        response = next.replace("old", "a/b")
        assertFailsWith<ClientOperationFailure> { access.deleteWorkspace("t", "a/b", " 家庭 ") }
        Unit
    }

    @Test
    fun creationMustActivateTheCreatedWorkspace() = runBlocking {
        for (bad in listOf(
            created.replace("\"active_workspace_id\":\"new\"", "\"active_workspace_id\":\"old\""),
            created.replace("\"id\":\"new\",\"name\":\"家庭\",\"role\":\"admin\"}", "\"id\":\"other\",\"name\":\"家庭\",\"role\":\"admin\"}"),
            created.substringBeforeLast(",") + "}",
        )) {
            val access = ClientAccessOperations({ ClientHttpResponse(200, bad) }, { it })
            assertEquals("protocol_error", assertFailsWith<ClientOperationFailure> {
                access.createWorkspace("token", "家庭")
            }.code)
        }
    }

    @Test
    fun createAndSelectUseTheCurrentSession() = runBlocking {
        val requests = mutableListOf<ClientHttpRequest>()
        val access = ClientAccessOperations({
            requests += it
            ClientHttpResponse(200, if (requests.size == 1) created else created.replace("new", "team/one"))
        }, { it.replace("/", "%2F") })
        assertEquals("new", access.createWorkspace("t", "家庭").activeWorkspaceId)
        assertEquals("team/one", access.selectWorkspace("t", "team/one").activeWorkspaceId)
        assertEquals(listOf("/api/v1/auth/workspaces", "/api/v1/auth/workspaces/team%2Fone/select"), requests.map { it.path })
        assertEquals(listOf("""{"name":"家庭"}""", "null"), requests.map { (it.body as ClientHttpBody.Json).text })
        assertEquals(listOf("t", "t"), requests.map { it.token })
        assertEquals(listOf("POST", "POST"), requests.map { it.method })
    }
}
