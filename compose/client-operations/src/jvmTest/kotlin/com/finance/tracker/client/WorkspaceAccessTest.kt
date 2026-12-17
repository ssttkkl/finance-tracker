package com.finance.tracker.client

import com.finance.tracker.business.contracts.Role
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertFailsWith

class WorkspaceAccessTest {
    private val created = """{"user":{"id":"u","email":"test@example.invalid"},"active_workspace_id":"new",
        "workspaces":[{"id":"new","name":"家庭","role":"admin"},{"id":"old","name":"旅行","role":"editor"}],
        "id":"new","name":"家庭","role":"admin"}"""

    private val list = """{"workspace":{"id":"w","name":"家庭"},
        "members":[{"user_id":"owner","role":"admin","email":"owner@example.invalid","is_self":true,"created_at":"2026-12-01T12:00:00"},
                   {"user_id":"a/b","role":"viewer","email":"guest@example.invalid","is_self":false,"created_at":"2026-12-01T12:00:01"}]}"""
    private val members = list.dropLast(1) + ""","items":""" + list.substringAfter("\"members\":")
    private val updated = members.dropLast(1) + ""","user_id":"a/b","role":"viewer"}"""

    @Test
    fun memberWritesAlwaysIncludeTheOriginalWorkspace() = runBlocking {
        val requests = mutableListOf<ClientHttpRequest>()
        val access = ClientAccessOperations({
            requests += it
            ClientHttpResponse(200, if (it.method == "PUT") updated else """{"ok":true,"removed":"a/b"}""")
        }, { it.replace("/", "%2F") })
        assertFailsWith<ClientOperationFailure> { access.setRole("t", null, "a/b", Role.VIEWER) }
        assertFailsWith<ClientOperationFailure> { access.removeMember("t", "", "a/b") }
        assertEquals(0, requests.size)
        assertEquals(Role.VIEWER, access.setRole("t", "w", "a/b", Role.VIEWER).members.last().role)
        assertEquals(true, access.removeMember("t", "w", "a/b"))
        assertEquals(listOf("PUT", "DELETE"), requests.map { it.method })
        assertEquals(listOf("t", "t"), requests.map { it.token })
        for (request in requests) assertEquals("/api/v1/auth/members/a%2Fb?workspace_id=w", request.path)
        assertEquals("""{"role":"viewer"}""", (requests.first().body as ClientHttpBody.Json).text)
        assertEquals(null, requests.last().body)
    }

    @Test
    fun inconsistentMemberResponsesAreRejected() = runBlocking {
        var reply = members
        val access = ClientAccessOperations({ ClientHttpResponse(200, reply) }, { it })
        assertEquals("owner", access.members("t", "w").members.single { it.isSelf }.userId)
        assertEquals("workspace_conflict", assertFailsWith<ClientOperationFailure> { access.members("t", "other") }.code)
        for (bad in listOf(members.replace("true", "false"), members.replace("false", "true"), members.replace("a/b", "owner"))) {
            reply = bad
            assertEquals("protocol_error", assertFailsWith<ClientOperationFailure> { access.members("t", "w") }.code)
        }
        for (bad in listOf(updated.replaceFirst("viewer", "editor"), updated.replace("a/b", "other"), updated.replace("viewer", "editor"))) {
            reply = bad
            assertEquals("protocol_error", assertFailsWith<ClientOperationFailure> { access.setRole("t", "w", "a/b", Role.VIEWER) }.code)
        }
        for (bad in listOf("""{"ok":true,"removed":"other"}""", """{"ok":false,"removed":"a/b"}""")) {
            reply = bad
            assertEquals("protocol_error", assertFailsWith<ClientOperationFailure> { access.removeMember("t", "w", "a/b") }.code)
        }
    }

    private val invitation = """{"id":"i","token":"secret-invite","role":"viewer",
        "expires_in_days":7,"expires_at":"2027-01-01T00:00:00Z"}"""

    @Test
    fun issuingRequiresWorkspaceAndBindsTheRequestedRole() = runBlocking {
        val requests = mutableListOf<ClientHttpRequest>()
        val access = ClientAccessOperations({
            requests += it
            ClientHttpResponse(200, invitation)
        }, { it.replace("/", "%2F") })
        assertEquals("workspace_required", assertFailsWith<ClientOperationFailure> {
            access.createInvitation("t", null, Role.VIEWER)
        }.code)
        assertEquals(0, requests.size)
        val issued = access.createInvitation("t", "a/b", Role.VIEWER)
        assertEquals("secret-invite", issued.token)
        assertEquals(Role.VIEWER, issued.role)
        assertEquals(7, issued.expiresInDays)
        assertFalse(issued.toString().contains(issued.token))
        val request = requests.single()
        assertEquals("/api/v1/auth/invitations?workspace_id=a%2Fb", request.path)
        assertEquals("t", request.token)
        assertEquals("POST", request.method)
        assertEquals("""{"role":"viewer"}""", (request.body as ClientHttpBody.Json).text)
    }

    @Test
    fun issuedInvitationAcceptsBothServerTimeFormats() = runBlocking {
        for (time in listOf("2027-01-01T00:00:00", "2027-01-01T00:00:00.000001Z")) {
            val body = invitation.replace("2027-01-01T00:00:00Z", time)
            val access = ClientAccessOperations({ ClientHttpResponse(200, body) }, { it })
            assertEquals(7, access.createInvitation("t", "w", Role.VIEWER).expiresInDays)
        }
    }

    @Test
    fun malformedOrMismatchedInvitationIsNeverShared() = runBlocking {
        for (bad in listOf(
            invitation.replace("viewer", "editor"),
            invitation.replace("secret-invite", " "),
            invitation.replace(":7", ":0"),
            invitation.replace(":7", ":31"),
            invitation.replace(":7", ":1"),
            invitation.replace("2027-01-01T00:00:00Z", "invalid"),
            invitation.replace("2027-01-01T00:00:00Z", ""),
        )) {
            val access = ClientAccessOperations({ ClientHttpResponse(200, bad) }, { it })
            assertEquals("protocol_error", assertFailsWith<ClientOperationFailure> {
                access.createInvitation("t", "w", Role.VIEWER)
            }.code)
        }
    }

    @Test
    fun invitationRequiresANameAndAnInvitableRole() = runBlocking {
        val preview = """{"workspace":{"name":"家庭"},"role":"viewer","valid":true}"""
        for (invalid in listOf(preview.replace("家庭", " "), preview.replace("家庭", "\u0085"), preview.replace("viewer", "admin"))) {
            val access = ClientAccessOperations({ ClientHttpResponse(200, invalid) }, { it })
            assertEquals("protocol_error", assertFailsWith<ClientOperationFailure> { access.previewInvitation("a") }.code)
        }
        val control = preview.replace("家庭", "\\u001c")
        val access = ClientAccessOperations({ ClientHttpResponse(200, control) }, { it })
        assertEquals("\u001c", access.previewInvitation("a").workspace.name)
    }

    @Test
    fun acceptanceMustActivateAWorkspace() = runBlocking {
        val response = created.replace("\"active_workspace_id\":\"new\"", "\"active_workspace_id\":null")
        val access = ClientAccessOperations({ ClientHttpResponse(200, response) }, { it })
        assertEquals("protocol_error", assertFailsWith<ClientOperationFailure> { access.acceptInvitation("t", "a") }.code)
    }

    @Test
    fun invitationUsesOnePathSegmentAndOnlyAcceptSendsCredentials() = runBlocking {
        val requests = mutableListOf<ClientHttpRequest>()
        val preview = """{"workspace":{"name":"家庭"},"role":"editor","valid":true}"""
        val access = ClientAccessOperations({
            requests += it
            ClientHttpResponse(200, if (requests.size == 1) preview else created)
        }, { it.replace("/", "%2F") })
        assertEquals("家庭", access.previewInvitation("a/b").workspace.name)
        assertEquals("new", access.acceptInvitation("t", "a/b").activeWorkspaceId)
        val path = "/api/v1/auth/invitations/a%2Fb"
        assertEquals(listOf(path, "$path/accept"), requests.map { it.path })
        assertEquals(listOf(null, "t"), requests.map { it.token })
        assertEquals(listOf("GET", "POST"), requests.map { it.method })
        assertEquals(null, requests.first().body)
        assertEquals("null", (requests.last().body as ClientHttpBody.Json).text)
    }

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
