package com.dropit.core

import android.content.ContentResolver
import android.content.ContentValues
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.StatFs
import android.provider.MediaStore
import java.io.OutputStream

/**
 * Shared MediaStore sink for Android 10+ (API 29+) saving into `relativePath`
 * (defaults to `Download/DropIT` for TV; phone configures `Download` directly)
 * with `IS_PENDING = 1` until size and optional SHA-256 verification succeed.
 */
class MediaStoreSink(
    private val resolver: ContentResolver,
    private val relativePath: String = RELATIVE_PATH,
    private val extraCleanupPaths: List<String> = emptyList(),
) : FileSink {
    override fun availableFreeBytes(): Long {
        val dir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
        return StatFs(dir.path).availableBytes
    }

    override fun createPending(safeName: String, mimeType: String): PendingFileHandle {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            error("MediaStore Downloads requires Android 10+")
        }
        val values = ContentValues().apply {
            put(MediaStore.Downloads.DISPLAY_NAME, safeName)
            put(MediaStore.Downloads.MIME_TYPE, mimeType.ifBlank { "application/octet-stream" })
            put(MediaStore.Downloads.RELATIVE_PATH, relativePath)
            put(MediaStore.Downloads.IS_PENDING, 1)
        }
        val uri: Uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
            ?: error("MediaStore insert returned null")
        val out: OutputStream = resolver.openOutputStream(uri, "w") ?: run {
            runCatching { resolver.delete(uri, null, null) }
            error("Could not open MediaStore output stream")
        }

        return object : PendingFileHandle {
            override val outputStream: OutputStream = out
            override val finalName: String = safeName

            override fun commit(): ReceivedFileEntry {
                val finalizeValues = ContentValues().apply {
                    put(MediaStore.Downloads.IS_PENDING, 0)
                }
                val rows = resolver.update(uri, finalizeValues, null, null)
                if (rows <= 0) error("Failed to finalize MediaStore entry")

                var actualName = safeName
                var actualSize = 0L
                runCatching {
                    resolver.query(
                        uri,
                        arrayOf(MediaStore.Downloads.DISPLAY_NAME, MediaStore.Downloads.SIZE),
                        null,
                        null,
                        null,
                    )?.use { c ->
                        if (c.moveToFirst()) {
                            c.getString(0)?.takeIf { it.isNotBlank() }?.let { actualName = it }
                            if (!c.isNull(1)) actualSize = c.getLong(1)
                        }
                    }
                }
                return ReceivedFileEntry(
                    uriString = uri.toString(),
                    displayName = actualName,
                    size = actualSize,
                    mimeType = mimeType,
                    timestampMs = System.currentTimeMillis(),
                )
            }

            override fun abort() {
                runCatching { out.close() }
                runCatching { resolver.delete(uri, null, null) }
            }
        }
    }

    override fun cleanupStalePending(): Int {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return 0
        // MediaStore scopes delete() to entries created by this app's UID, and we match
        // exact relative paths (with/without trailing slash) so unrelated subfolders are untouched.
        val paths = (listOf(relativePath) + extraCleanupPaths)
            .map { it.trimEnd('/') }
            .distinct()
            .flatMap { listOf(it, "$it/") }
        if (paths.isEmpty()) return 0
        val placeholders = paths.joinToString(" OR ") { "${MediaStore.Downloads.RELATIVE_PATH} = ?" }
        val selection = "${MediaStore.Downloads.IS_PENDING} = 1 AND ($placeholders)"
        return runCatching {
            resolver.delete(MediaStore.Downloads.EXTERNAL_CONTENT_URI, selection, paths.toTypedArray())
        }.getOrDefault(0)
    }

    companion object {
        const val RELATIVE_PATH = "Download/DropIT"
        const val DOWNLOADS_ROOT = "Download"
    }
}
