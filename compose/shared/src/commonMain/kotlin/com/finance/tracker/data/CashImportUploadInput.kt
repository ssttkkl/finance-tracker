package com.finance.tracker.data

import com.finance.tracker.domain.BoundedFileSource
import com.finance.tracker.domain.FileSource

// 使用普通类，避免默认 data class.toString 将密码或原文件字段带进诊断。
class CashImportUploadInput(
    val clientFileRef: String,
    val file: FileSource,
    val password: String? = null,
    val sourceHint: String? = null,
    val selectionOrder: Long? = null,
)

internal val localFileInputFailures = setOf("import_payload_invalid", "import_file_unsupported_type", "import_file_size_unavailable", "import_file_too_large", "import_file_read_failed", "cash_import_file_worker_failed")

internal class LocalImportFileReadFailure(cause: kotlinx.io.IOException) : Exception("import_file_read_failed", cause)
internal fun localImportFileSource(original: FileSource): FileSource =
    if (original is BoundedFileSource) LocalImportFileSource(original) else original

internal class LocalImportFileSource(val original: BoundedFileSource) : BoundedFileSource {
    override val name = original.name
    override val mediaType = original.mediaType
    override val size = original.size
    override val lastModifiedAtMillis = original.lastModifiedAtMillis
    override suspend fun read(): ByteArray = try { original.read() }
        catch (failure: kotlinx.io.IOException) { throw LocalImportFileReadFailure(failure) }
    override suspend fun readBounded(maxBytes: Int): ByteArray = try { original.readBounded(maxBytes) }
        catch (failure: kotlinx.io.IOException) { throw LocalImportFileReadFailure(failure) }
}
