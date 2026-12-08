package com.finance.tracker.core

expect fun instantForLocalDateTime(value: String, timeZoneId: String): String?

internal expect fun localMinuteForInstant(value: String, timeZoneId: String): String?
