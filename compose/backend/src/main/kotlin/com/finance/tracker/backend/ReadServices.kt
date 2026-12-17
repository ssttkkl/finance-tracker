package com.finance.tracker.backend

import com.finance.tracker.business.contracts.*
import com.finance.tracker.business.domain.CategoryNode
import com.finance.tracker.business.domain.categoryNamePath
import com.finance.tracker.business.domain.orderedCategoryNodes
import com.finance.tracker.backend.persistence.generated.tables.references.*
import java.sql.Connection
import java.time.Instant
import java.time.LocalDateTime
import java.time.OffsetDateTime
import java.time.ZoneOffset

class AccessFailure(val forbidden: Boolean = false) : RuntimeException("access_denied")
data class Principal(
    val userId: String,
    val email: String,
    val workspaceId: String?,
    val role: Role? = null,
    val systemAdmin: Boolean = false,
)

fun bearerToken(header: String?): String? {
    if (header == null) return null
    val separator = header.indexOf(' ')
    if (separator < 0 || !header.substring(0, separator).equals("bearer", ignoreCase = true)) return null
    return header.substring(separator + 1).trim().takeIf { it.isNotEmpty() && ' ' !in it }
}

class ReadServices(
    private val database: Database,
    private val now: () -> Instant = Instant::now,
    private val systemAdmins: Set<String> = deploymentSystemAdmins,
) {
    internal fun session(connection: Connection, token: String?, lock: Boolean = false): Principal {
        if (token == null) throw AccessFailure()
        val sessions = USER_SESSIONS.`as`("s")
        val users = USERS.`as`("u")
        val expiry = sessions.EXPIRES_AT.coerce(String::class.java)
        val query = connection.jooq(database.sqlite).select(sessions.USER_ID, sessions.ACTIVE_WORKSPACE_ID, expiry, users.EMAIL)
            .from(sessions).join(users).on(users.ID.eq(sessions.USER_ID)).where(sessions.TOKEN_DIGEST.eq(tokenDigest(token)))
        val row = (if (lock && !database.sqlite) query.forUpdate().of(sessions) else query).fetchOne() ?: throw AccessFailure()
        requireActiveExpiry(row[expiry]!!)
        val email = row[users.EMAIL]!!
        return Principal(
            row[sessions.USER_ID]!!, email, row[sessions.ACTIVE_WORKSPACE_ID],
            systemAdmin = normalizeAdminEmail(email) in systemAdmins,
        )
    }

    private fun requireActiveExpiry(value:String) {
        val raw=value.replace(' ','T')
        val expiry=try {
            if(database.sqlite) LocalDateTime.parse(raw).toInstant(ZoneOffset.UTC) else OffsetDateTime.parse(raw).toInstant()
        } catch(_:java.time.DateTimeException) {throw StorageFailure("storage.schema")}
        if(!expiry.isAfter(now())) throw AccessFailure()
    }

    internal fun lockedContext(connection: Connection, token: String?, expectedWorkspace: String, write: Boolean): Principal =
        joinedContext(connection, token, expectedWorkspace, write, lock = true)

    internal fun importGrant(connection: Connection, token: String?, workspace: String): CashImportExecutionGrant {
        val principal = joinedContext(connection, token, workspace, write = true, lock = true, sharedLock = true)
        val sessionId = connection.jooq(database.sqlite).select(USER_SESSIONS.ID).from(USER_SESSIONS)
            .where(USER_SESSIONS.TOKEN_DIGEST.eq(tokenDigest(checkNotNull(token)))).fetchOne(USER_SESSIONS.ID)
            ?: throw AccessFailure()
        return CashImportExecutionGrant(principal.userId, workspace, sessionId)
    }

    internal fun importGrantContext(connection: Connection, grant: CashImportExecutionGrant, lock: Boolean): Principal =
        joinedContext(connection, null, grant.workspace, write = true, lock = lock, sessionId = grant.sessionId, sharedLock = true).also {
            if (it.userId != grant.user) throw AccessFailure(true)
        }

    internal fun cancelImportContext(connection: Connection, token: String?, workspace: String): Principal {
        val principal = joinedContext(connection, token, workspace, write = true, lock = true, sharedLock = true)
        requireCashImportMembership(connection, principal.userId, workspace, shared = true)
        return principal
    }

    internal fun requireCashImportMembership(connection: Connection, user: String, workspace: String, shared: Boolean) {
        val member = WORKSPACE_MEMBERSHIPS
        val query = connection.jooq(database.sqlite).select(member.ROLE).from(member)
            .where(member.WORKSPACE_ID.eq(workspace)).and(member.USER_ID.eq(user))
        val stored = when {
            database.sqlite -> query
            shared -> query.forShare()
            else -> query.forUpdate()
        }.fetchOne(member.ROLE)
        if (stored !in setOf("admin", "editor")) throw AccessFailure(true)
    }

    private fun joinedContext(connection: Connection, token: String?, expectedWorkspace: String?, write: Boolean, lock: Boolean,
        sessionId: String? = null, sharedLock: Boolean = false): Principal {
        if (token == null && sessionId == null) throw AccessFailure()
        val sessions = USER_SESSIONS.`as`("s")
        val users = USERS.`as`("u")
        val members = WORKSPACE_MEMBERSHIPS.`as`("m")
        val expiry = sessions.EXPIRES_AT.coerce(String::class.java)
        val query = connection.jooq(database.sqlite).select(sessions.USER_ID, sessions.ACTIVE_WORKSPACE_ID, expiry, users.EMAIL, members.ROLE)
            .from(sessions).join(users).on(users.ID.eq(sessions.USER_ID))
            .leftJoin(members).on(members.WORKSPACE_ID.eq(sessions.ACTIVE_WORKSPACE_ID)).and(members.USER_ID.eq(sessions.USER_ID))
            .where(if (sessionId == null) sessions.TOKEN_DIGEST.eq(tokenDigest(checkNotNull(token))) else sessions.ID.eq(sessionId))
        val row = when {
            !lock || database.sqlite -> query
            sharedLock -> query.forShare().of(sessions)
            else -> query.forUpdate().of(sessions)
        }.fetchOne() ?: throw AccessFailure()
        requireActiveExpiry(row[expiry]!!)
        val workspace = row[sessions.ACTIVE_WORKSPACE_ID] ?: throw AccessFailure(true)
        if (expectedWorkspace != null && workspace != expectedWorkspace) throw AccessFailure(true)
        val currentRole = row[members.ROLE]?.let(::role) ?: throw AccessFailure(true)
        if (write && !currentRole.canWrite) throw AccessFailure(true)
        return Principal(row[sessions.USER_ID]!!, row[users.EMAIL]!!, workspace, currentRole)
    }

    fun state(token: String?): SessionDto {
      if (token == null) throw AccessFailure()
      return database.read { connection ->
        state(connection, session(connection, token))
      }
    }

    internal fun state(connection: Connection, principal: Principal): SessionDto {
        val members = WORKSPACE_MEMBERSHIPS
        val spaces = WORKSPACES
        val workspaces = connection.jooq(database.sqlite).select(spaces.ID, spaces.NAME, members.ROLE).from(members)
            .join(spaces).on(spaces.ID.eq(members.WORKSPACE_ID)).where(members.USER_ID.eq(principal.userId)).orderBy(spaces.CREATED_AT)
            .fetch { WorkspaceDto(it[spaces.ID]!!, it[spaces.NAME]!!, role(it[members.ROLE]!!)) }
        val activeWorkspace = principal.workspaceId?.takeIf { id -> workspaces.any { it.id == id } }
        return SessionDto(UserDto(principal.email), activeWorkspace, workspaces, principal.systemAdmin)
    }

    /** 运维接口只需要有效会话与系统管理员身份，不要求属于任何工作区。 */
    fun requireAdminContext(token: String?): Principal {
        if (token == null) throw AccessFailure()
        return database.read { connection -> adminContext(connection, token) }
    }

    internal fun adminContext(connection: Connection, token: String?): Principal {
        val principal = session(connection, token)
        if (!principal.systemAdmin) throw AccessFailure(true)
        return principal
    }

    fun requireContext(token: String?, write: Boolean = false): Principal {
        if (token == null) throw AccessFailure()
        return database.read { connection -> context(connection, token, write) }
    }

    internal fun currentContext(token: String?): Principal {
        if (token == null) throw AccessFailure()
        return database.read { connection -> joinedContext(connection, token, null, write = false, lock = false) }
    }

    internal fun context(connection: Connection, token: String?, write: Boolean): Principal {
        val principal = session(connection, token)
        if (principal.workspaceId == null) throw AccessFailure(true)
        val members = WORKSPACE_MEMBERSHIPS
        val currentRole = connection.jooq(database.sqlite).select(members.ROLE).from(members)
            .where(members.WORKSPACE_ID.eq(principal.workspaceId)).and(members.USER_ID.eq(principal.userId))
            .fetchOne(members.ROLE)?.let(::role) ?: throw AccessFailure(true)
        if (write && !currentRole.canWrite) throw AccessFailure(true)
        return principal.copy(role = currentRole)
    }

    fun categories(token: String?): CategoryDirectory {
      if (token == null) throw AccessFailure()
      return database.read { connection ->
        // Re-read authorization on the same connection as the requested data.
        val principal = context(connection, token, false)
        val sql = connection.jooq(database.sqlite)
        val state = CASH_CATEGORY_STATES
        val revision = sql.select(state.REVISION).from(state).where(state.WORKSPACE_ID.eq(principal.workspaceId)).fetchOne(state.REVISION) ?: 0L
        val category = CASH_CATEGORIES
        val records = sql.select(category.ID, category.PARENT_ID, category.NAME, category.DESCRIPTION, category.DEPTH, category.SORT_ORDER)
            .from(category).where(category.WORKSPACE_ID.eq(principal.workspaceId)).fetch {
                CategoryItem(it[category.ID]!!, it[category.PARENT_ID], it[category.NAME]!!, it[category.DESCRIPTION],
                    emptyList(), it[category.DEPTH]!!.toInt(), it[category.SORT_ORDER]!!.toInt(), revision)
            }
        val items = records.associateBy { it.id }
        val nodes = records.map { CategoryNode(it.id, it.parentId, it.name, it.sortOrder) }
        val byId = nodes.associateBy { it.id }
        CategoryDirectory(revision, orderedCategoryNodes(nodes).map { node ->
            items.getValue(node.id).copy(path = categoryNamePath(node, byId))
        })
      }
    }

    private fun role(value: String): Role = when (value) {
        "admin" -> Role.ADMIN; "editor" -> Role.EDITOR; "viewer" -> Role.VIEWER
        else -> throw AccessFailure(true)
    }
}

typealias CategoryDirectory = com.finance.tracker.business.contracts.CategoryDirectoryDto
typealias CategoryItem = com.finance.tracker.business.contracts.CategoryDirectoryItemDto
