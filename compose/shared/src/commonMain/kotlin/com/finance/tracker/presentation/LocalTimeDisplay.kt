package com.finance.tracker.presentation

import androidx.compose.runtime.Composable
import com.finance.tracker.core.*
import com.finance.tracker.domain.*

private val LOCAL_DATE_PATTERN = Regex("^(\\d{4})-(\\d{2})-(\\d{2})$")
private val LOCAL_TIME_PATTERN = Regex("^\\d{2}:\\d{2}$")
private const val MILLIS_PER_DAY = 86_400_000L
private const val UNIX_EPOCH_DAYS_FROM_CIVIL_EPOCH = 719_468L
private const val DAYS_PER_400_YEAR_ERA = 146_097L

internal data class LocalDateDisplayParts(val year: Int, val month: Int, val day: Int)
internal data class LocalDateTimeDisplayParts(val date: LocalDateDisplayParts, val time: String)

internal fun localDateTimeDisplayParts(instant: String?): LocalDateTimeDisplayParts? {
    if (instant == null) return null
    val date = localDateDisplayParts(getLocalDateForInstant(instant)) ?: return null
    val time = formatLocalDateTime(instant).substringAfter(' ', "")
    if (!LOCAL_TIME_PATTERN.matches(time)) return null
    return LocalDateTimeDisplayParts(date, time)
}

@Composable
internal fun localDateTimeDisplayLabel(instant: String?): String {
    val parts = localDateTimeDisplayParts(instant) ?: return localizedText("display_not_provided")
    return localizedText("display_date_time_full", parts.date.year, parts.date.month, parts.date.day, parts.time)
}

internal fun localMonthKey(instant: String?): String {
    if (instant == null) return "unknown"
    val date = LOCAL_DATE_PATTERN.matchEntire(getLocalDateForInstant(instant)) ?: return "unknown"
    if (!isValidLocalDate(date)) return "unknown"
    return "${date.groupValues[1]}-${date.groupValues[2]}"
}

internal fun localMonthDisplayParts(month: String): Pair<Int, Int>? {
    if (month == "unknown") return null
    val parts = month.split('-')
    if (parts.size != 2) return null
    val year = parts[0].toIntOrNull() ?: return null
    val monthNumber = parts[1].toIntOrNull()?.takeIf { it in 1..12 } ?: return null
    return year to monthNumber
}

@Composable
internal fun localMonthLabel(month: String): String {
    val (year, monthNumber) = localMonthDisplayParts(month) ?: return localizedText("display_time_not_provided")
    return localizedText("display_month", year, monthNumber)
}

internal fun localDateDisplayParts(value: String): LocalDateDisplayParts? {
    val match = LOCAL_DATE_PATTERN.matchEntire(value) ?: return null
    if (!isValidLocalDate(match)) return null
    return LocalDateDisplayParts(
        year = match.groupValues[1].toInt(),
        month = match.groupValues[2].toInt(),
        day = match.groupValues[3].toInt(),
    )
}

@Composable
internal fun isoDateDisplayLabel(value: String): String {
    val parts = localDateDisplayParts(value) ?: return ""
    return localizedText("display_date_full", parts.year, parts.month, parts.day)
}

internal fun localDateTimeSortKey(instant: String?): String {
    if (instant == null) return ""
    val date = getLocalDateForInstant(instant)
    val match = LOCAL_DATE_PATTERN.matchEntire(date) ?: return ""
    if (!isValidLocalDate(match)) return ""
    val time = formatLocalDateTime(instant).substringAfter(' ', "")
    return if (LOCAL_TIME_PATTERN.matches(time)) "$date $time" else "$date"
}

internal fun isoDateToUtcMillis(value: String): Long? {
    val match = LOCAL_DATE_PATTERN.matchEntire(value) ?: return null
    if (!isValidIsoDate(value)) return null
    val year = match.groupValues[1].toInt() - if (match.groupValues[2].toInt() <= 2) 1 else 0
    val month = match.groupValues[2].toInt()
    val day = match.groupValues[3].toInt()
    val era = year / 400
    val yearOfEra = year - era * 400
    val shiftedMonth = month + if (month > 2) -3 else 9
    val dayOfYear = (153 * shiftedMonth + 2) / 5 + day - 1
    val dayOfEra = yearOfEra * 365 + yearOfEra / 4 - yearOfEra / 100 + dayOfYear
    val daysFromEpoch = era.toLong() * DAYS_PER_400_YEAR_ERA + dayOfEra - UNIX_EPOCH_DAYS_FROM_CIVIL_EPOCH
    return daysFromEpoch * MILLIS_PER_DAY
}

internal fun isoDateFromUtcMillis(value: Long): String {
    val epochDays = floorDivide(value, MILLIS_PER_DAY)
    val civilDays = epochDays + UNIX_EPOCH_DAYS_FROM_CIVIL_EPOCH
    val era = floorDivide(civilDays, DAYS_PER_400_YEAR_ERA)
    val dayOfEra = (civilDays - era * DAYS_PER_400_YEAR_ERA).toInt()
    val yearOfEra = (dayOfEra - dayOfEra / 1460 + dayOfEra / 36524 - dayOfEra / 146096) / 365
    var year = yearOfEra + era.toInt() * 400
    val dayOfYear = dayOfEra - (365 * yearOfEra + yearOfEra / 4 - yearOfEra / 100)
    val monthPrime = (5 * dayOfYear + 2) / 153
    val day = dayOfYear - (153 * monthPrime + 2) / 5 + 1
    val month = monthPrime + if (monthPrime < 10) 3 else -9
    if (month <= 2) year++
    return year.toString().padStart(4, '0') + "-" + month.toString().padStart(2, '0') + "-" + day.toString().padStart(2, '0')
}

/** 把 UTC 毫秒转成 ISO 瞬时字符串，交给平台按本地时区显示。 */
internal fun isoInstantFromUtcMillis(value: Long): String {
    val dayMillis = value - floorDivide(value, MILLIS_PER_DAY) * MILLIS_PER_DAY
    val hour = (dayMillis / 3_600_000).toString().padStart(2, '0')
    val minute = (dayMillis % 3_600_000 / 60_000).toString().padStart(2, '0')
    return isoDateFromUtcMillis(value) + "T" + hour + ":" + minute + ":00Z"
}

@Composable
internal fun localDateTimeLabelFromMillis(value: Long): String =
    localDateTimeDisplayLabel(isoInstantFromUtcMillis(value))

internal fun isValidLocalDateTime(value: String): Boolean {
    if (value.length != 16 || value[10] != 'T' || !isValidIsoDate(value.take(10))) return false
    val time = value.substring(11)
    if (!LOCAL_TIME_PATTERN.matches(time)) return false
    val hour = time.substring(0, 2).toIntOrNull() ?: return false
    val minute = time.substring(3, 5).toIntOrNull() ?: return false
    return hour in 0..23 && minute in 0..59
}

internal fun localDateTimeWithDate(value: String, date: String, allowEmpty: Boolean): String =
    if (allowEmpty && date.isEmpty()) "" else "${date}T${value.substringAfter('T', "").take(5)}"

internal fun localDateTimeWithTime(value: String, time: String, allowEmpty: Boolean): String =
    if (allowEmpty && time.isEmpty()) "" else "${value.substringBefore('T')}T$time"

internal fun displaySignedSummaryAmount(direction: String, amount: String): String {
    val absolute = displayDecimalAbs(amount) ?: amount.removePrefix("+").removePrefix("-")
    if (displayDecimalSign(amount) == 0) return "0"
    return "${if (direction == "income") "+" else "-"}$absolute"
}

private fun isValidLocalDate(match: MatchResult): Boolean = isValidIsoDate(match.value)

private fun floorDivide(value: Long, divisor: Long): Long {
    val quotient = value / divisor
    return if (value % divisor < 0) quotient - 1 else quotient
}

internal fun isValidIsoDate(value: String): Boolean = parseIsoDate(value) != null

private fun parseIsoDate(value: String): Triple<Int, Int, Int>? {
    if (value.length != 10 || value[4] != '-' || value[7] != '-') return null
    val year = value.substring(0, 4).toIntOrNull() ?: return null
    val month = value.substring(5, 7).toIntOrNull() ?: return null
    val day = value.substring(8, 10).toIntOrNull() ?: return null
    if (year !in 1..9999 || month !in 1..12 || day !in 1..daysInMonth(year, month)) return null
    return Triple(year, month, day)
}

private fun daysInMonth(year: Int, month: Int): Int = when (month) {
    2 -> if (year % 4 == 0 && (year % 100 != 0 || year % 400 == 0)) 29 else 28
    4, 6, 9, 11 -> 30
    else -> 31
}
