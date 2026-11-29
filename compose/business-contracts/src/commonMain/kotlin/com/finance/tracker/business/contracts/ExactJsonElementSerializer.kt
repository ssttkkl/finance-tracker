package com.finance.tracker.business.contracts

import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.KSerializer
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder
import kotlinx.serialization.json.*

/** Keep JSON number tokens through HTTP and local persistence. */
object ExactJsonElementSerializer : KSerializer<JsonElement> {
    override val descriptor = JsonElement.serializer().descriptor

    override fun deserialize(decoder: Decoder): JsonElement {
        require(decoder is JsonDecoder)
        return decoder.decodeJsonElement()
    }

    override fun serialize(encoder: Encoder, value: JsonElement) {
        require(encoder is JsonEncoder)
        encoder.encodeJsonElement(rawNumbers(value))
    }

    private val number = Regex("-?(0|[1-9][0-9]*)(\\.[0-9]+)?([eE][+-]?[0-9]+)?")

    @OptIn(ExperimentalSerializationApi::class)
    private fun rawNumbers(value: JsonElement): JsonElement = when (value) {
        JsonNull -> JsonNull
        is JsonObject -> reuseObject(value)
        is JsonArray -> reuseArray(value)
        is JsonPrimitive -> if (value.isString || value.booleanOrNull != null) value else {
            require(number.matches(value.content)) { "invalid_json_number" }
            JsonUnquotedLiteral(value.content)
        }
    }

    private fun reuseObject(value: JsonObject): JsonObject {
        var changed: MutableMap<String, JsonElement>? = null
        for ((key, item) in value) {
            val normalized = rawNumbers(item)
            if (normalized !== item) {
                val copy = changed ?: value.toMutableMap().also { changed = it }
                copy[key] = normalized
            }
        }
        return changed?.let(::JsonObject) ?: value
    }

    private fun reuseArray(value: JsonArray): JsonArray {
        var changed: MutableList<JsonElement>? = null
        for ((index, item) in value.withIndex()) {
            val normalized = rawNumbers(item)
            if (normalized !== item) {
                val copy = changed ?: value.toMutableList().also { changed = it }
                copy[index] = normalized
            }
        }
        return changed?.let(::JsonArray) ?: value
    }
}

internal object ExactJsonObjectSerializer : KSerializer<JsonObject> {
    override val descriptor = JsonObject.serializer().descriptor
    override fun deserialize(decoder: Decoder): JsonObject = ExactJsonElementSerializer.deserialize(decoder).jsonObject
    override fun serialize(encoder: Encoder, value: JsonObject) = ExactJsonElementSerializer.serialize(encoder, value)
}
