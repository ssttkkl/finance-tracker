package com.finance.tracker.business.domain

internal fun parseLocalCashIntegerText(raw: String): LedgerArithmeticValue {
    val negative = raw.startsWith('-')
    val offset = if (raw.startsWith('+') || negative) 1 else 0
    if (raw.length == offset) throw NumberFormatException("choice_generation_invalid")
    val digits = buildString(raw.length - offset) {
        for (index in offset until raw.length) {
            val char = raw[index]
            val start = decimalDigitStarts.firstOrNull { it <= 0xffff && char.code in it until it + 10 }
                ?: throw NumberFormatException("choice_generation_invalid")
            append(('0'.code + char.code - start).toChar())
        }
    }.trimStart('0').ifEmpty { "0" }
    return LedgerArithmeticValue.fromCanonical((if (negative && digits != "0") "-" else "") + digits)
}
