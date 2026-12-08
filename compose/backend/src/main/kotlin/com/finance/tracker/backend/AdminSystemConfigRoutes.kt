package com.finance.tracker.backend

import com.finance.tracker.business.contracts.SystemSettingUpdateDto
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.call
import io.ktor.server.request.receive
import io.ktor.server.response.respond
import io.ktor.server.response.respondText
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.put
import io.ktor.util.AttributeKey
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

internal const val ADMIN_SYSTEM_SETTINGS_PATH = "/api/v1/admin/system-settings"
internal const val ADMIN_ASSISTANT_TEST_PATH = "/api/v1/admin/assistant/test"
internal const val ADMIN_ASSISTANT_MODELS_PATH = "/api/v1/admin/assistant/models"

/** 实例级系统配置的运维入口；鉴权已在拦截器按系统管理员完成。 */
internal fun Route.adminSystemConfigRoutes(
    service: SystemConfigService,
    selfCheck: AssistantSelfCheck,
    principalKey: AttributeKey<Principal>,
) {
    get(ADMIN_SYSTEM_SETTINGS_PATH) {
        val group = call.request.queryParameters["group"]
        if (group != null && group != AssistantSetting.GROUP) {
            call.respondText(adminError("system_setting_group_unknown"), ContentType.Application.Json, HttpStatusCode.BadRequest)
            return@get
        }
        val principal = call.attributes[principalKey]
        val snapshot = runInterruptible(Dispatchers.IO) { service.snapshot() }
        requireSystemAdmin(principal)
        call.respond(snapshot)
    }
    put("$ADMIN_SYSTEM_SETTINGS_PATH/{key}") {
        val principal = call.attributes[principalKey]
        requireSystemAdmin(principal)
        val key = call.parameters["key"].orEmpty()
        val body = try {
            call.receive<SystemSettingUpdateDto>()
        } catch (_: SerializationException) {
            call.respondText(adminError("system_setting_invalid"), ContentType.Application.Json, HttpStatusCode.BadRequest)
            return@put
        }
        try {
            val updated = runInterruptible(Dispatchers.IO) { service.update(key, body, principal.email) }
            call.respond(updated)
        } catch (conflict: SystemSettingConflict) {
            call.respondText(adminError("system_setting_conflict"), ContentType.Application.Json, HttpStatusCode.Conflict)
        } catch (invalid: SystemSettingInvalid) {
            call.respondText(adminError(invalid.message ?: "system_setting_invalid"), ContentType.Application.Json, HttpStatusCode.BadRequest)
        }
    }
    post(ADMIN_ASSISTANT_TEST_PATH) {
        val principal = call.attributes[principalKey]
        requireSystemAdmin(principal)
        val connection = runInterruptible(Dispatchers.IO) { service.assistantConnection() }
        if (connection == null) {
            call.respondText(adminError("system_setting_assistant_unavailable"), ContentType.Application.Json, HttpStatusCode.BadRequest)
            return@post
        }
        call.respond(runInterruptible(Dispatchers.IO) { selfCheck.test(connection) })
    }
    get(ADMIN_ASSISTANT_MODELS_PATH) {
        val principal = call.attributes[principalKey]
        requireSystemAdmin(principal)
        val connection = runInterruptible(Dispatchers.IO) { service.assistantConnection() }
        if (connection == null) {
            call.respondText(adminError("system_setting_assistant_unavailable"), ContentType.Application.Json, HttpStatusCode.BadRequest)
            return@get
        }
        call.respond(runInterruptible(Dispatchers.IO) { selfCheck.models(connection) })
    }
}

/** 防御性复核：即使路由被别处挂载，也必须重新确认管理员身份。 */
private fun requireSystemAdmin(principal: Principal) {
    if (!principal.systemAdmin) throw AccessFailure(true)
    if (principal.email.isBlank()) throw AccessFailure(true)
}

private fun adminError(code: String): String = buildJsonObject {
    put("error", buildJsonObject { put("code", code) })
}.toString()
