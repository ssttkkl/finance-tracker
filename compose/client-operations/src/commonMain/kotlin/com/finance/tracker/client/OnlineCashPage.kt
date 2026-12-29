package com.finance.tracker.client

import com.finance.tracker.business.contracts.CashCurrentRecordDto
import com.finance.tracker.business.contracts.OnlineCashSourcesDto
import com.finance.tracker.business.contracts.CashCatalogDto
import com.finance.tracker.business.contracts.CashCurrentMembersDto
import kotlinx.serialization.KSerializer
import com.finance.tracker.business.contracts.CashPageDto
import com.finance.tracker.business.contracts.CashPageRequestDto
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.SerializationException
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.descriptors.StructureKind
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonTransformingSerializer

// 本地构造默认值不能代替服务端返回的流水状态、统计资格或汇总。
internal class OnlineSerializer<T : Any>(private val model: KSerializer<T>) : JsonTransformingSerializer<T>(model) {
    override fun transformDeserialize(element: JsonElement): JsonElement {
        checkRequired(model.descriptor, element)
        return element
    }

    @OptIn(ExperimentalSerializationApi::class)
    private fun checkRequired(type: SerialDescriptor, value: JsonElement) {
        when {
            type.kind == StructureKind.CLASS && value is JsonObject -> {
                for (index in 0 until type.elementsCount) {
                    val key = type.getElementName(index)
                    val field = type.getElementDescriptor(index)
                    val child = value[key]
                    if (child == null) {
                        if (!field.isNullable) throw SerializationException("Missing field $key")
                    } else {
                        checkRequired(field, child)
                    }
                }
            }
            type.kind == StructureKind.LIST && value is JsonArray -> {
                val item = type.getElementDescriptor(0)
                value.forEach { checkRequired(item, it) }
            }
        }
    }
}

private val OnlinePageSerializer = OnlineSerializer(CashPageDto.serializer())
private val OnlineCatalogSerializer = OnlineSerializer(CashCatalogDto.serializer())

internal fun readOnlineCashCatalog(response: ClientHttpResponse): CashCatalogDto {
    val result = readClientResponse(OnlineCatalogSerializer, response)
    val directory = result.categories
    if (directory.revision < 0 || directory.items.any { it.revision != directory.revision } ||
        result.accounts.any { it.currencies == null }
    ) throw ClientOperationFailure("protocol_error")
    return result
}

internal fun readOnlineCashPage(request: CashPageRequestDto, response: ClientHttpResponse): CashPageDto {
    val page = readClientResponse(OnlinePageSerializer, response)
    if (page.projectionVersion < 0 || page.items.any { it.projectionVersion != page.projectionVersion }) {
        throw ClientOperationFailure("protocol_error")
    }
    if (page.filters["import_receipt_id"] != request.filters.importReceiptId) throw ClientOperationFailure("protocol_error")
    if (request.filters.importReceiptId != null && (page.filters["confirmation_status"] != "pending" ||
            page.pendingRelationCount?.let { it in 0L..page.pendingItemCount } != true ||
            page.items.any { it.confirmationStatus != "pending" } ||
            page.totalCount?.let { it.toLong() != page.pendingItemCount } == true)) {
        throw ClientOperationFailure("protocol_error")
    }
    request.startIndex?.let { requested ->
        val total = page.totalCount ?: throw ClientOperationFailure("protocol_error")
        val start = minOf(requested, total)
        if (total < 0 || page.snapshot.isNullOrBlank() ||
            request.expectedSnapshot?.let { it != page.snapshot } == true ||
            page.startIndex != requested || page.itemsBefore != start ||
            page.items.size > total - start || page.itemsAfter != total - start - page.items.size
        ) throw ClientOperationFailure("protocol_error")
    }
    return page
}

internal fun readOnlineCashMembers(response: ClientHttpResponse): CashCurrentMembersDto {
    val group = readClientResponse(CashCurrentMembersDto.serializer(), response)
    val seen = mutableSetOf<Long>()
    if (group.projectionVersion < 0 || group.members.isEmpty()) throw ClientOperationFailure("protocol_error")
    for (member in group.members) {
        val id = member.transactionId.toLongOrNull()
        if (id == null || id <= 0 || id.toString() != member.transactionId || !seen.add(id) ||
            member.rowRevision < 1 || member.confirmationStatus !in setOf("pending", "confirmed")
        ) throw ClientOperationFailure("protocol_error")
    }
    return group
}

internal fun readOnlineCashSources(id: String, response: ClientHttpResponse): OnlineCashSourcesDto {
    val result = readClientResponse(OnlineSerializer(OnlineCashSourcesDto.serializer()), response)
    val projection = result.projection
    val seen = mutableSetOf<String>()
    if (projection.projectionId != id || result.projectionVersion < 0 ||
        projection.projectionVersion != result.projectionVersion || result.members.size != projection.memberCount ||
        result.members.any { member ->
            val numeric = member.id.toLongOrNull()
            numeric == null || numeric <= 0 || numeric.toString() != member.id || !seen.add(member.id) ||
                member.rowRevision < 1 || !validSourceFields(member.fields)
        } || projection.transactionId !in seen
    ) throw ClientOperationFailure("protocol_error")
    return result
}

private fun validSourceFields(fields: JsonObject): Boolean {
    fun text(key: String) = (fields[key] as? JsonPrimitive)?.isString == true
    val payload = fields["source_payload"]
    return (payload is JsonObject || payload === JsonNull) &&
        text("note") && text("counterparty") && text("counterparty_account") &&
        listOf("occurred_at", "amount", "currency").all { fields[it] === JsonNull || text(it) }
}

internal fun readOnlineCashRecord(id: String, response: ClientHttpResponse): CashCurrentRecordDto {
    val row = readClientResponse(OnlineSerializer(CashCurrentRecordDto.serializer()), response)
    val entry = row.entry ?: throw ClientOperationFailure("protocol_error")
    val ref = row.projectionRef
    if (row.transactionId != id || row.rowRevision < 1 || !validSourceFields(row.fields) ||
        row.state !in setOf("posted", "draft") || row.confirmationStatus !in setOf("pending", "confirmed") ||
        row.state == "draft" && row.confirmationStatus != "pending" ||
        entry.revision < 1 || entry.entryId.isBlank() || !validPublicFields(entry.fields) ||
        ref != null && (ref.transactionId != id || ref.projectionVersion < 0 || ref.projectionId.isBlank() ||
            ref.attentionCount < 0 || ref.projectionId != "cash-entry:" + entry.entryId)
    ) throw ClientOperationFailure("protocol_error")
    return row
}

private fun validPublicFields(fields: JsonObject): Boolean {
    fun text(key: String) = (fields[key] as? JsonPrimitive)?.isString == true
    val attributes = fields["counterparty_account_attrs"] as? JsonArray ?: return false
    return text("note") && text("counterparty") && text("counterparty_account") &&
        (fields["category_id"] === JsonNull || text("category_id")) &&
        attributes.all { it is JsonPrimitive && it.isString }
}
