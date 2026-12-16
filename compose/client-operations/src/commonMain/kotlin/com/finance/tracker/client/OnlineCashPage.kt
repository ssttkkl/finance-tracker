package com.finance.tracker.client

import com.finance.tracker.business.contracts.CashPageDto
import com.finance.tracker.business.contracts.CashPageRequestDto
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.SerializationException
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.descriptors.StructureKind
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonTransformingSerializer

// 本地构造默认值不能代替服务端返回的流水状态、统计资格或汇总。
private object OnlinePageSerializer : JsonTransformingSerializer<CashPageDto>(CashPageDto.serializer()) {
    override fun transformDeserialize(element: JsonElement): JsonElement {
        checkRequired(CashPageDto.serializer().descriptor, element)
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

internal fun readOnlineCashPage(request: CashPageRequestDto, response: ClientHttpResponse): CashPageDto {
    val page = readClientResponse(OnlinePageSerializer, response)
    if (page.projectionVersion < 0 || page.items.any { it.projectionVersion != page.projectionVersion }) {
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
