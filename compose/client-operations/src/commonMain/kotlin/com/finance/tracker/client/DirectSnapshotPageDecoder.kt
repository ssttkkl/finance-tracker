@file:OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)

package com.finance.tracker.client

import com.finance.tracker.business.contracts.LedgerSnapshotReadPage
import com.finance.tracker.business.contracts.ReadPageChunk
import com.finance.tracker.business.contracts.ReadPageFragment
import com.finance.tracker.business.contracts.ReadPagePosition
import kotlinx.serialization.DeserializationStrategy
import kotlinx.serialization.KSerializer
import kotlinx.serialization.SerializationException
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.nullable
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.encoding.CompositeDecoder
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder
import kotlinx.serialization.encoding.decodeStructure
import kotlinx.serialization.json.JsonDecoder
import kotlinx.serialization.json.JsonElement

internal data class StagedSnapshotRows(val count: Int, val publish: () -> Unit)

internal data class StagedSnapshotChunk(val header: ReadPageChunk, val rows: StagedSnapshotRows)

internal data class StagedSnapshotPage(
    val workspace: String,
    val ledgerSeq: String,
    val rules: String,
    val categoryRevision: String,
    val chunk: StagedSnapshotChunk,
    val more: List<StagedSnapshotChunk>,
)

internal class DirectSnapshotPageDecoder(
    sections: List<String>,
    firstSection: String,
    rows: (String) -> DeserializationStrategy<StagedSnapshotRows>,
) : DeserializationStrategy<StagedSnapshotPage> {
    override val descriptor: SerialDescriptor = LedgerSnapshotReadPage.serializer().descriptor
    private val firstIndex = sections.indexOf(firstSection)
    private val first = ChunkDecoder(rows(firstSection))
    private val more = ListSerializer(object : DecodeOnly<StagedSnapshotChunk>(ReadPageChunk.serializer().descriptor) {
        private var index = firstIndex + 1
        override fun deserialize(decoder: Decoder): StagedSnapshotChunk {
            val section = sections.getOrNull(index++) ?: unsupportedPage()
            return ChunkDecoder(rows(section)).deserialize(decoder)
        }
    })

    override fun deserialize(decoder: Decoder): StagedSnapshotPage = decoder.decodeStructure(descriptor) {
        var fields = 0
        var workspace: String? = null
        var ledgerSeq: String? = null
        var rules: String? = null
        var categoryRevision: String? = null
        var chunk: StagedSnapshotChunk? = null
        var remaining: List<StagedSnapshotChunk> = emptyList()
        while (true) {
            val index = decodeElementIndex(descriptor)
            if (index == CompositeDecoder.DECODE_DONE) break
            fields = rememberField(fields, index)
            when (descriptor.getElementName(index)) {
                "workspace_id" -> workspace = decodeStringElement(descriptor, index)
                "ledger_seq" -> ledgerSeq = decodeStringElement(descriptor, index)
                "rules_version" -> rules = decodeStringElement(descriptor, index)
                "category_directory_revision" -> categoryRevision = decodeStringElement(descriptor, index)
                "chunk" -> chunk = decodeSerializableElement(descriptor, index, first)
                "more_chunks" -> remaining = decodeSerializableElement(descriptor, index, more)
                else -> unsupportedPage()
            }
        }
        StagedSnapshotPage(workspace ?: unsupportedPage(), ledgerSeq ?: unsupportedPage(), rules ?: unsupportedPage(),
            categoryRevision ?: unsupportedPage(), chunk ?: unsupportedPage(), remaining)
    }
}

private class ChunkDecoder(
    private val rowDecoder: DeserializationStrategy<StagedSnapshotRows>,
) : DeserializationStrategy<StagedSnapshotChunk> {
    override val descriptor: SerialDescriptor = ReadPageChunk.serializer().descriptor

    override fun deserialize(decoder: Decoder): StagedSnapshotChunk = decoder.decodeStructure(descriptor) {
        var fields = 0
        var position: ReadPagePosition? = null
        var total: Int? = null
        var rows: StagedSnapshotRows? = null
        var fragment: ReadPageFragment? = null
        var next: ReadPagePosition? = null
        while (true) {
            val index = decodeElementIndex(descriptor)
            if (index == CompositeDecoder.DECODE_DONE) break
            fields = rememberField(fields, index)
            when (descriptor.getElementName(index)) {
                "position" -> position = decodeSerializableElement(descriptor, index, ReadPagePosition.serializer())
                "total" -> total = decodeIntElement(descriptor, index)
                "items" -> rows = decodeSerializableElement(descriptor, index, rowDecoder)
                "fragment" -> fragment = decodeSerializableElement(descriptor, index, ReadPageFragment.serializer().nullable)
                "next" -> next = decodeSerializableElement(descriptor, index, ReadPagePosition.serializer().nullable)
                else -> unsupportedPage()
            }
        }
        if (fields != (1 shl descriptor.elementsCount) - 1) unsupportedPage()
        StagedSnapshotChunk(ReadPageChunk(position ?: unsupportedPage(), total ?: unsupportedPage(), emptyList(), fragment, next),
            rows ?: unsupportedPage())
    }
}

internal fun <T> snapshotRowList(row: KSerializer<T>, typed: Boolean): KSerializer<List<T>> =
    ListSerializer(if (typed) typedSnapshotRow(row) else object : DecodeOnly<T>(JsonElement.serializer().descriptor) {
        override fun deserialize(decoder: Decoder): T {
            val json = decoder as JsonDecoder
            return clientJson.decodeFromJsonElement(row, json.decodeJsonElement())
        }
    })

private fun <T> typedSnapshotRow(row: KSerializer<T>): KSerializer<T> =
    object : DecodeOnly<T>(row.descriptor) {
        override fun deserialize(decoder: Decoder): T = row.deserialize(UniqueSnapshotRowDecoder(decoder))
    }

/** Duplicate keys must be resolved by the original tree decoder, including an invalid first value. */
private class UniqueSnapshotRowDecoder(private val input: Decoder) : Decoder by input {
    override fun beginStructure(descriptor: SerialDescriptor): CompositeDecoder {
        val structure = input.beginStructure(descriptor)
        return object : CompositeDecoder by structure {
            private var fields = 0

            override fun decodeElementIndex(descriptor: SerialDescriptor): Int {
                val index = structure.decodeElementIndex(descriptor)
                if (index != CompositeDecoder.DECODE_DONE) fields = rememberField(fields, index)
                return index
            }
        }
    }
}

private abstract class DecodeOnly<T>(override val descriptor: SerialDescriptor) : KSerializer<T> {
    override fun serialize(encoder: Encoder, value: T): Nothing = error("Snapshot rows are decode-only")
}

private fun rememberField(fields: Int, index: Int): Int {
    if (index !in 0..30) unsupportedPage()
    val bit = 1 shl index
    if (fields and bit != 0) unsupportedPage()
    return fields or bit
}

private fun unsupportedPage(): Nothing = throw SerializationException("Unsupported direct snapshot page")
