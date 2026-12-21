package com.finance.tracker.data

import kotlinx.datetime.IllegalTimeZoneException
import kotlinx.datetime.TimeZone

internal actual fun deviceTimeZoneExists(timeZoneId: String): Boolean =
    if (timeZoneId.isEmpty() || timeZoneId[0] == '+' || timeZoneId[0] == '-') false
    else try { TimeZone.of(timeZoneId); true } catch (_: IllegalTimeZoneException) { false }
