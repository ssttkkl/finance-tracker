package com.finance.tracker.backend

import com.finance.tracker.business.domain.sha256Hex
import java.security.MessageDigest
import java.security.SecureRandom
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.Base64
import java.util.Locale
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

internal data class AssistantDeviceContext(
    val language: String?,
    val zone: ZoneId?,
    val roundToken: String?,
    val roundId: String?,
) {
    fun systemText(date: LocalDate?): String = buildString {
        language?.let {
            append(" The app language is ").append(it)
            append(". Use it by default for replies and generated files; follow any explicit language request.")
        }
        if (zone != null && date != null) {
            append(" The current device time zone is ").append(zone.id)
            append(" and the local date for this round is ").append(date)
            append(". Interpret relative dates and query date bounds in this zone by default. ")
            append("If the user specifies a different zone, use it instead.")
        }
    }
}

private val assistantLanguageShape = Regex("[A-Za-z]{2,8}(?:-[A-Za-z0-9]{1,8}){0,7}")
internal class InvalidAssistantRoundContext : IllegalArgumentException()

private val assistantRoundIdShape = Regex("[A-Za-z0-9_-]{16,64}")
private val assistantZones = ZoneId.getAvailableZoneIds()

internal fun parseAssistantDeviceContext(value: JsonObject): AssistantDeviceContext {
    if (value.keys.any { it !in setOf("language_tag", "time_zone_id", "round_token", "round_id") }) throw InvalidAssistantInference()
    fun text(key: String, limit: Int): String? = value[key]?.let {
        (it as? JsonPrimitive)?.takeIf { item -> item.isString && item.content.length <= limit }?.content
            ?: throw InvalidAssistantInference()
    }
    val language = text("language_tag", 72)?.takeIf(assistantLanguageShape::matches)?.let {
        runCatching { Locale.Builder().setLanguageTag(it).build().toLanguageTag() }.getOrNull()?.takeUnless { it == "und" }
    }
    val zone = text("time_zone_id", 128)?.takeIf { it == "UTC" || it in assistantZones }?.let(ZoneId::of)
    val token = text("round_token", 96)
    val roundId = text("round_id", 64)
    if (roundId != null && !assistantRoundIdShape.matches(roundId)) throw InvalidAssistantInference()
    if (token != null && (zone == null || roundId == null)) throw InvalidAssistantRoundContext()
    return AssistantDeviceContext(language, zone, token, roundId)
}

internal class AssistantRoundTokens(private val secret: ByteArray = ByteArray(32).also(SecureRandom()::nextBytes)) {
    fun resolve(
        device: AssistantDeviceContext,
        principal: Principal,
        now: Instant,
        lastUserMessage: String?,
    ): Pair<LocalDate, String?>? {
        val zone = device.zone ?: return null
        if (device.roundId == null || lastUserMessage == null) {
            if (device.roundToken != null) throw InvalidAssistantRoundContext()
            return now.atZone(zone).toLocalDate() to null
        }
        val question = sha256Hex(lastUserMessage)
        val reference = device.roundToken?.let { token ->
            val stamp = token.substringBefore('.').toLongOrNull() ?: throw InvalidAssistantRoundContext()
            val original = runCatching { Instant.ofEpochSecond(stamp) }.getOrElse { throw InvalidAssistantRoundContext() }
            if (original.isAfter(now) || !MessageDigest.isEqual(
                    token.toByteArray(), sign(stamp, device, principal, question).toByteArray(),
                )
            ) throw InvalidAssistantRoundContext()
            original
        } ?: now
        return reference.atZone(zone).toLocalDate() to sign(reference.epochSecond, device, principal, question)
    }

    private fun sign(seconds: Long, device: AssistantDeviceContext, principal: Principal, question: String): String {
        val mac = Mac.getInstance("HmacSHA256").apply { init(SecretKeySpec(secret, "HmacSHA256")) }
        val data = listOf("ledger-assistant-round-v1", seconds, principal.userId, principal.workspaceId, device.zone?.id.orEmpty(), device.language.orEmpty(), device.roundId, question)
            .joinToString("\u0000")
        return "$seconds.${Base64.getUrlEncoder().withoutPadding().encodeToString(mac.doFinal(data.toByteArray()))}"
    }
}
