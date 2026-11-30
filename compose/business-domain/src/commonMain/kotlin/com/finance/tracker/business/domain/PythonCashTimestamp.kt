package com.finance.tracker.business.domain

import kotlin.time.Instant

/** Parse the existing Python ISO timestamp contract, truncating fractions to microseconds. */
fun parsePythonCashTimestamp(
    value: String,
    allowNaive: Boolean = false,
    separateSurrogates: Set<Int> = emptySet(),
    preserveZSeparator: Boolean = false,
): Instant {
    val input = if (allowNaive || preserveZSeparator) value else value.replace("Z", "+00:00")
    require(input.length >= if (allowNaive) 7 else 8)
    val separator = timestampDateEnd(input)
    require(separator <= input.length && (separator < input.length || allowNaive))
    val epochDay = timestampEpochDay(input.take(separator))
    if (separator == input.length) return Instant.fromEpochSeconds(epochDay * 86400)
    val width = if (input[separator].isHighSurrogate() && separator + 1 < input.length &&
        input[separator + 1].isLowSurrogate()) 2 else 1
    require(width != 2 || separator !in separateSurrogates && separator + 1 !in separateSurrogates)
    val rest = input.substring(separator + width)
    val offsetIndex = rest.indexOfFirst { it == '+' || it == '-' || it == 'Z' }
    require(offsetIndex >= 0 || allowNaive)
    val clockText = if (offsetIndex < 0) rest else rest.take(offsetIndex)
    val (seconds, micros) = timestampClock(clockText, local = true)
    val offset = if (offsetIndex < 0) "Z" else rest.substring(offsetIndex)
    val (offsetSeconds, offsetMicros) = if ((allowNaive || preserveZSeparator) && offset == "Z") {
        0L to 0
    } else {
        timestampClock(offset.substring(1), local = false)
    }
    require(offsetSeconds < 86400)
    val direction = if (offset.startsWith('-')) -1 else 1
    val instant = Instant.fromEpochSeconds(
        epochDay * 86400 + seconds - direction * offsetSeconds,
        micros * 1000L - if (offsetSeconds == 0L) 0L else direction * offsetMicros * 1000L,
    )
    if (instant.epochSeconds < -62135596800L || instant.epochSeconds >= 253402300800L) {
        if (allowNaive) throw ArithmeticException("date value out of range")
        throw IllegalArgumentException("invalid timestamp")
    }
    return instant
}

private fun timestampDateEnd(input: String): Int = when {
    input[4] == '-' && input[5] == 'W' -> {
        if (input.length > 8 && input[8] == '-') {
            require(input.length != 9)
            if (input.length > 10 && input[10] in '0'..'9') 8 else 10
        } else 8
    }
    input[4] == '-' -> 10
    input[4] == 'W' -> {
        var end = 7
        while (end < input.length && input[end] in '0'..'9') end++
        if (end < 9) end else if (end % 2 == 0) 7 else 8
    }
    else -> 8
}

private fun timestampEpochDay(text: String): Long {
    val calendar = text.matches(Regex("[0-9]{4}-[0-9]{2}-[0-9]{2}"))
    val week = text.matches(Regex("[0-9]{4}(?:-W[0-9]{2}(?:-[0-9])?|W[0-9]{2}[0-9]?)"))
    val basic = text.matches(Regex("[0-9]{8}"))
    require(calendar || week || basic)
    val year = text.take(4).toInt()
    require(year in 1..9999)
    if (week) {
        val compact = text.replace("-", "")
        val weekNumber = compact.substring(5, 7).toInt()
        val day = if (compact.length == 8) compact.last().digitToInt() else 1
        val jan1 = timestampCalendarDay(year, 1, 1)
        val jan1Weekday = (jan1 + 3).mod(7)
        val weeks = if (jan1Weekday == 3 || jan1Weekday == 2 && timestampLeapYear(year)) 53 else 52
        require(weekNumber in 1..weeks && day in 1..7)
        val jan4 = jan1 + 3
        val result = jan4 - (jan4 + 3).mod(7) + (weekNumber - 1) * 7 + day - 1
        require(result >= -719162L && result < 2932897L)
        return result
    }
    val compact = text.replace("-", "")
    return timestampCalendarDay(year, compact.substring(4, 6).toInt(), compact.substring(6, 8).toInt())
}

private const val daysBeforeEpoch = 719162L
private val monthStarts = intArrayOf(0, 31, 59, 90, 120, 151, 181, 212, 243, 273, 304, 334, 365)

private fun timestampYearStart(year: Int): Long {
    val previous = year - 1L
    return previous * 365 + previous.floorDiv(4) - previous.floorDiv(100) + previous.floorDiv(400) - daysBeforeEpoch
}

internal fun timestampCalendarDay(year: Int, month: Int, day: Int): Long {
    require(month in 1..12)
    val leap = if (timestampLeapYear(year)) 1 else 0
    val start = monthStarts[month - 1] + if (month > 2) leap else 0
    val end = monthStarts[month] + if (month >= 2) leap else 0
    require(day in 1..(end - start))
    return timestampYearStart(year) + start + day - 1
}

private fun timestampLeapYear(year: Int): Boolean = year % 4 == 0 && (year % 100 != 0 || year % 400 == 0)

private fun timestampClock(text: String, local: Boolean): Pair<Long, Int> {
    val fractionIndex = text.indexOfFirst { it == '.' || it == ',' }
    val main = if (fractionIndex < 0) text else text.take(fractionIndex)
    val fraction = if (fractionIndex < 0) "" else text.substring(fractionIndex + 1).also {
        require(it.isNotEmpty() && it.all { char -> char in '0'..'9' })
    }
    val parts = if (':' in main) main.split(':') else {
        require(main.length in setOf(2, 4, 6))
        main.chunked(2)
    }
    require(parts.size in 1..3 && parts.all { it.length == 2 && it.all { char -> char in '0'..'9' } })
    val hour = parts[0].toInt()
    val minute = parts.getOrNull(1)?.toInt() ?: 0
    val second = parts.getOrNull(2)?.toInt() ?: 0
    if (local) require(hour <= 23 && minute <= 59 && second <= 59)
    return (hour * 3600L + minute * 60L + second) to fraction.take(6).padEnd(6, '0').toInt()
}

/** UTC text used by stable source and relation keys, with fixed six-digit nonzero microseconds. */
fun formatPythonCashTimestamp(value: Instant): String {
    val date=timestampDateText(value.epochSeconds.floorDiv(86400L), pythonDateBounds)
    val second=value.epochSeconds.mod(86400L)
    val micro=value.nanosecondsOfSecond/1000
    return date+"T"+(second/3600).toString().padStart(2,'0')+":"+(second/60%60).toString().padStart(2,'0')+":"+(second%60).toString().padStart(2,'0')+
        (if(micro==0) "" else "."+micro.toString().padStart(6,'0'))+"+00:00"
}

private class TimestampDateBounds(firstYear: Int, afterLastYear: Int) {
    val first = timestampYearStart(firstYear)
    val endExclusive = timestampYearStart(afterLastYear)
}

private val pythonDateBounds = TimestampDateBounds(1, 10000)
private val candidateDateBounds = TimestampDateBounds(0, 10001)
private val bankDateBounds = TimestampDateBounds(-1, 10001)
private val workbookDateBounds = TimestampDateBounds(-10_000_000, 10_000_000)

internal fun formatCashCandidateDay(day: Long): String = timestampDateText(day, candidateDateBounds)

internal fun formatBankCoverageDay(day: Long): String = timestampDateText(day, bankDateBounds)

// Raw workbook serials retain the original Java numeric narrowing, even outside business timestamp years.
internal fun formatCashWorkbookDay(day: Long): String = timestampDateText(day, workbookDateBounds)

private fun timestampDateText(day: Long, bounds: TimestampDateBounds): String {
    require(day >= bounds.first && day < bounds.endExclusive)
    val cycles: Int
    var remaining: Int
    // Within the bank date bounds, the Gregorian ordinal is in -731..3652424.
    if (day >= bankDateBounds.first && day < bankDateBounds.endExclusive) {
        val ordinal = day.toInt() + daysBeforeEpoch.toInt()
        cycles = ordinal.floorDiv(146097)
        remaining = ordinal.mod(146097)
    } else {
        val ordinal = day + daysBeforeEpoch
        cycles = ordinal.floorDiv(146097L).toInt()
        remaining = ordinal.mod(146097L).toInt()
    }
    // The last year in the 400-year cycle is a leap year.
    val centuries = minOf(remaining / 36524, 3)
    remaining -= centuries * 36524
    val fourYears = remaining / 1461
    remaining -= fourYears * 1461
    val years = minOf(remaining / 365, 3)
    val year = 1 + cycles * 400 + centuries * 100 + fourYears * 4 + years
    val yearDay = remaining - years * 365
    val leap = if (timestampLeapYear(year)) 1 else 0
    var month = 1
    while (month < 12 && yearDay >= monthStarts[month] + (if (month >= 2) leap else 0)) month++
    val date = yearDay - monthStarts[month - 1] - (if (month > 2) leap else 0) + 1
    val yearText = when {
        year < 0 -> "-" + (-year).toString().padStart(4, '0')
        year >= 10000 -> "+$year"
        else -> year.toString().padStart(4, '0')
    }
    return "$yearText-${month.toString().padStart(2, '0')}-${date.toString().padStart(2, '0')}"
}

internal fun shiftCashCandidateDay(day:String,offset:Int):String {
    val parts=day.removePrefix("+").split('-')
    require(parts.size==3)
    val epochDay=timestampCalendarDay(parts[0].toInt(),parts[1].toInt(),parts[2].toInt())
    return formatCashCandidateDay(epochDay+offset)
}
