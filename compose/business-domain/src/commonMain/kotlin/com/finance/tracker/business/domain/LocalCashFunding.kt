package com.finance.tracker.business.domain

import kotlinx.serialization.json.*

/** Scan locally normalized statement files without a server or a platform-supplied rule adapter. */
fun scanLocalCashFunding(files: List<ParsedImportFile>): CashFundingScan = localCashFundingScan.scan(files)

internal val localCashFundingScan by lazy { newLocalCashFundingScan(::copyLocalCashFields) }
private val localOperationFundingFields = financialCashFields + setOf("record_type", "record_subtype")
private val localFundingScanForOperations by lazy {
    newLocalCashFundingScan { row -> row.filterKeys { it in localOperationFundingFields } }
}

internal fun scanLocalCashFundingForOperations(files: List<ParsedImportFile>): CashFundingScan {
    if (files.none { it.document?.rows is OwnedCashCaptureRows }) return localFundingScanForOperations.scan(files)
    val shapes = OwnedCashProjectionShapes()
    return newLocalCashFundingScan { row ->
        if (row is OwnedCaptureFields) shapes.project(row, row.keys.filter { it in localOperationFundingFields })
        else row.filterKeys { it in localOperationFundingFields }
    }.scan(files)
}

private fun newLocalCashFundingScan(copyFields: (Map<String, Any?>) -> Map<String, Any?>) =
    CashFundingScanRules(
        { LedgerArithmeticValue.fromCashAmount(exactCashAmount(it)).toPlainString() },
        ::normalizeCashNfc,
        LocalCashSourceAccountMapping::parseAlipayPaymentComponents,
        LocalCashSourceAccountMapping::normalizeAlipayComponent,
        LocalCashSourceAccountMapping::normalizeWechatPaymentIdentity,
        ::localSourceStringDigest,
        copyFields,
    )

/** Normalized documents contain acyclic JSON containers and immutable scalar values. */
@Suppress("UNCHECKED_CAST")
internal fun copyLocalCashFields(fields: Map<String, Any?>): Map<String, Any?> =
    copyLocalCashValue(fields) as Map<String, Any?>

/** Resolve choices from their JSON boundary, preserving integer revisions on JS and Wasm. */
fun resolveLocalCashFunding(scan: CashFundingScan, selections: JsonElement?, accounts: JsonElement?): List<CashFundingResolution> =
    localCashFundingResolution.resolve(scan, decodeLocalCashValue(selections), decodeLocalCashValue(accounts))

private val localCashFundingResolution by lazy {
    CashFundingResolutionRules(
        object : CashFundingAmountValues<LedgerArithmeticValue> {
            override fun parse(text: String) = LedgerArithmeticValue.fromCashAmount(exactCashAmount(text))
            override fun absolute(value: LedgerArithmeticValue) = value.abs()
            override fun negate(value: LedgerArithmeticValue) = value.negate()
            override fun total(values: List<LedgerArithmeticValue>) = values.fold(LedgerArithmeticValue.ZERO) { sum, value -> sum.add(value, 80) }
            override fun compare(left: LedgerArithmeticValue, right: LedgerArithmeticValue) = left.compareTo(right)
            override fun sign(value: LedgerArithmeticValue) = value.signum
            override fun plain(value: LedgerArithmeticValue) = value.toPlainString()
        },
        // Full posting validation; no process-wide success cache or test-only no-op validator.
        { LocalCashFundingPosting::validate },
        ::copyLocalCashFields,
        { value -> value is JsonPrimitive && !value.isString && localCashInteger.matches(value.content) &&
            !value.content.startsWith('-') && value.content.any { it != '0' } },
        ::SourceJsonInteger,
    )
}
