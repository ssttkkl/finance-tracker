package com.finance.tracker.data

import androidx.compose.ui.text.intl.Locale
import com.finance.tracker.core.cashLedgerPlatformTimeZoneExists
import kotlinx.serialization.Serializable

@Serializable
internal data class LedgerAssistantDeviceContext(
    val languageTag: String?,
    val timeZoneId: String?,
    val roundToken: String? = null,
    val roundId: String? = null,
)

internal fun currentLedgerAssistantDeviceContext(): LedgerAssistantDeviceContext {
    val language = Locale.current.toLanguageTag().takeIf { it.isNotBlank() && it != "und" }
    val zone = ledgerAssistantDeviceTimeZone()?.takeIf {
        it == "UTC" || runCatching { cashLedgerPlatformTimeZoneExists(it) }.getOrDefault(false)
    }
    return LedgerAssistantDeviceContext(language, zone)
}

internal expect fun ledgerAssistantDeviceTimeZone(): String?
