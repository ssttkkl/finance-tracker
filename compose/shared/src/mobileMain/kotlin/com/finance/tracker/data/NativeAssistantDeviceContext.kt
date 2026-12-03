package com.finance.tracker.data

import com.finance.tracker.core.getLocalTimeZoneId

internal actual fun ledgerAssistantDeviceTimeZone(): String? = getLocalTimeZoneId()
