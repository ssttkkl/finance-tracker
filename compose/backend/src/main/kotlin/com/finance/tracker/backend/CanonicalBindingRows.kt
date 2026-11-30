package com.finance.tracker.backend

import com.finance.tracker.business.contracts.CashImportReceiptSection
import com.finance.tracker.business.contracts.CashWriteSetIdentityDto
import com.finance.tracker.business.contracts.CashWriteSetResultDto
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.SerializationException
import kotlinx.serialization.descriptors.PrimitiveKind
import kotlinx.serialization.json.Json

internal class CanonicalBindingRows private constructor(val rows: List<String>) {
    class Candidate private constructor(private val targetBytes: Int) {
        private val rows = ArrayList<String>()
        private var bytes = emptyResultBytes

        fun append(row: String): Boolean {
            val added = row.length + if (rows.isEmpty()) 0 else 1
            if (row.length >= targetBytes - pageEnvelopeReserveBytes ||
                added > CashImportProtocol.MAX_PLAN_INPUT_BYTES - bytes || !matchesIdentity(row)
            ) return false
            rows.add(row)
            bytes += added
            return true
        }

        fun complete(): CanonicalBindingRows = CanonicalBindingRows(rows)

        companion object {
            fun forSection(section: CashImportReceiptSection, targetBytes: Int): Candidate? =
                if (section == CashImportReceiptSection.SOURCE_BINDINGS && compatibleIdentitySerializer) Candidate(targetBytes)
                else null
        }
    }
}

private const val identityPrefix = "{\"id\":\""
private const val identitySeparator = "\",\"revision\":\""
private const val identitySuffix = "\"}"
private const val maxDigits = 19

private fun matchesIdentity(row: String): Boolean {
    val fixedWidth = identityPrefix.length + identitySeparator.length + identitySuffix.length
    if (row.length !in (fixedWidth + 2)..(fixedWidth + 2 * maxDigits) ||
        !row.startsWith(identityPrefix) || !row.endsWith(identitySuffix)
    ) return false
    val separator = row.indexOf(identitySeparator, identityPrefix.length)
    return positiveLong(row, identityPrefix.length, separator) &&
        positiveLong(row, separator + identitySeparator.length, row.length - identitySuffix.length)
}

private fun positiveLong(row: String, start: Int, end: Int): Boolean {
    val length = end - start
    if (length !in 1..maxDigits || row[start] !in '1'..'9') return false
    for (index in start + 1 until end) if (row[index] !in '0'..'9') return false
    if (length < maxDigits) return true
    return try { java.lang.Long.parseLong(row, start, end, 10) > 0 }
    catch (_: NumberFormatException) { false }
}

private val emptyResultBytes = Json.encodeToString(CashWriteSetResultDto(
    emptyList(), emptyList(), emptyList(), emptyList(), emptyList(), emptyList(), emptyList(), emptyList(),
)).encodeToByteArray().size

@OptIn(ExperimentalSerializationApi::class)
private val compatibleIdentitySerializer: Boolean by lazy {
    val serializer = CashWriteSetIdentityDto.serializer()
    val shape = serializer.descriptor
    val result = CashWriteSetResultDto.serializer().descriptor
    val sections = listOf("transactions", "source_bindings", "issues", "statement_account_mappings",
        "relations", "entries", "resolved_issue_ids", "retired_entry_ids")
    if (result.elementsCount != sections.size || sections.indices.any { result.getElementName(it) != sections[it] } ||
        result.getElementDescriptor(1).getElementDescriptor(0) != shape
    ) return@lazy false
    if (shape.serialName != "com.finance.tracker.business.contracts.CashWriteSetIdentityDto" || shape.elementsCount != 2 ||
        shape.getElementName(0) != "id" || shape.getElementName(1) != "revision" ||
        (0 until 2).any { index ->
            val field = shape.getElementDescriptor(index)
            shape.isElementOptional(index) || field.isNullable || field.kind != PrimitiveKind.STRING ||
                field.serialName != "ReceiptStoredInteger"
        }
    ) return@lazy false
    val max = Long.MAX_VALUE.toString()
    try {
        compatibleReadPageJson.encodeToString(serializer, CashWriteSetIdentityDto("1", max)) ==
            "${identityPrefix}1${identitySeparator}${max}$identitySuffix" &&
            compatibleReadPageJson.encodeToString(serializer, CashWriteSetIdentityDto(max, "1")) ==
            "$identityPrefix$max${identitySeparator}1$identitySuffix"
    } catch (_: SerializationException) {
        false
    }
}
