package com.finance.tracker.data

import java.time.ZoneId

internal actual fun deviceTimeZoneExists(timeZoneId: String): Boolean =
    timeZoneId in ZoneId.getAvailableZoneIds()
