package com.finance.tracker.domain

typealias AllocationBalance = com.finance.tracker.business.domain.AllocationBalance

fun isExactDecimalString(value: String): Boolean = com.finance.tracker.business.domain.isExactDecimalString(value)

private val filterAmountPattern = Regex("""([+-]?)([0-9]+)(?:[.]([0-9]+))?(?:[eE]([+-]?[0-9]+))?""")

internal fun isFilterAmount(value: String): Boolean = filterAmountText(value) != null

/** 先检查位数，再为演示账本生成有限长度的十进制文本。在线请求保留用户原文。 */
internal fun filterAmountText(value: String): String? {
    val match = filterAmountPattern.matchEntire(value) ?: return null
    val (sign, whole, fraction, exponent) = match.destructured
    val power = if (exponent.isEmpty()) 0L else exponent.toLongOrNull() ?: return null
    if (power < fraction.length - 18L) return null
    val digits = (whole + fraction).trimStart('0')
    val shift = power - fraction.length
    if (shift > 999_999_999_999_999_999L) return null
    if (digits.isEmpty()) return "0"
    if (shift > 20L - digits.length) return null
    val point = digits.length + shift.toInt()
    return sign + when {
        point <= 0 -> "0." + "0".repeat(-point) + digits
        point >= digits.length -> digits.padEnd(point, '0')
        else -> digits.take(point) + "." + digits.drop(point)
    }
}

fun allocationBalance(targetValue: String, values: List<String>): AllocationBalance =
    com.finance.tracker.business.domain.allocationBalance(targetValue, values)
