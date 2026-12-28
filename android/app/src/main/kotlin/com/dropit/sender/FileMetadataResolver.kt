package com.dropit.sender

import android.content.ContentResolver
import android.net.Uri
import android.provider.OpenableColumns
import com.dropit.core.FileSanitizer
import java.io.File

data class ResolvedFile(
    val uri: Uri,
    val fileName: String,
    val size: Long,
    val mimeType: String,
    val isTempFile: Boolean = false,
)

object FileMetadataResolver {
    /**
     * Resolves display name, MIME type, and exact byte size for a content:// or file:// URI.
     * When a provider does not report a valid size, counts the exact stream length once so
     * prepare-upload and Content-Length always declare the exact size.
     */
    fun resolve(resolver: ContentResolver, uri: Uri, index: Int, cacheDir: File? = null): ResolvedFile {
        if (uri.scheme == "file") {
            val f = File(requireNotNull(uri.path) { "Empty file URI path" })
            if (cacheDir == null || !ShareIntentParser.isStrictlyInsideSharedDir(cacheDir, f)) {
                error("Refusing to read external file URI")
            }
            return ResolvedFile(
                uri = uri,
                fileName = FileSanitizer.sanitizeOrFallback(f.name, "file_$index"),
                size = f.length(),
                mimeType = "text/plain",
                isTempFile = true,
            )
        }

        var displayName: String? = null
        var size: Long = -1L

        runCatching {
            resolver.query(
                uri,
                arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE),
                null,
                null,
                null,
            )?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val nameIdx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    if (nameIdx >= 0 && !cursor.isNull(nameIdx)) {
                        displayName = cursor.getString(nameIdx)
                    }
                    val sizeIdx = cursor.getColumnIndex(OpenableColumns.SIZE)
                    if (sizeIdx >= 0 && !cursor.isNull(sizeIdx)) {
                        size = cursor.getLong(sizeIdx)
                    }
                }
            }
        }

        if (size < 0L) {
            size = runCatching {
                resolver.openAssetFileDescriptor(uri, "r")?.use { afd ->
                    afd.length
                } ?: -1L
            }.getOrDefault(-1L)
        }

        if (size < 0L) {
            // Provider omitted size: compute exact byte length by streaming with a fixed buffer.
            val stream = resolver.openInputStream(uri)
                ?: error("Cannot open shared file for reading")
            size = stream.use { input ->
                val buf = ByteArray(64 * 1024)
                var total = 0L
                while (true) {
                    val n = input.read(buf)
                    if (n < 0) break
                    total += n
                }
                total
            }
        } else {
            // Verify readability upfront so incomplete browser files (e.g. "No filename found")
            // are skipped before prepare-upload instead of aborting the whole batch mid-transfer.
            val probe = resolver.openInputStream(uri)
                ?: error("Cannot open shared file for reading")
            probe.close()
        }

        val mime = runCatching { resolver.getType(uri) }.getOrNull()
            ?.takeIf { it.isNotBlank() }
            ?: "application/octet-stream"

        return ResolvedFile(
            uri = uri,
            fileName = FileSanitizer.sanitizeOrFallback(displayName, "file_$index"),
            size = size,
            mimeType = mime,
            isTempFile = false,
        )
    }
}
