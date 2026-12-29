package com.finance.tracker.data

import io.github.vinceglb.filekit.PlatformFile
import io.github.vinceglb.filekit.source
import io.github.vinceglb.filekit.lastModified
import io.github.vinceglb.filekit.exceptions.FileKitException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.withContext

internal actual fun platformImportFileLastModifiedAtMillis(file: PlatformFile): Long? = try {
    file.lastModified().toEpochMilliseconds().takeIf { it > 0 }
} catch (_: FileKitException) {
    null
} catch (_: IllegalStateException) {
    null
}

internal actual suspend fun readPlatformImportFileBounded(file: PlatformFile, maxBytes: Int): ByteArray =
    withContext(Dispatchers.IO) { readBoundedImportSource(file.source(), maxBytes) }
