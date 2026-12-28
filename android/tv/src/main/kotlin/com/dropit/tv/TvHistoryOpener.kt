package com.dropit.tv

import com.dropit.core.HistoryEntry
import java.io.File
import java.util.Locale

sealed class HistoryOpenTarget {
    data class ContentUri(val uriString: String, val mimeType: String) : HistoryOpenTarget()
    data class Unavailable(val message: String) : HistoryOpenTarget()
}

/**
 * Resolves TV History entries strictly to safe `content://` URIs.
 * Never returns raw `file://` URIs (avoids FileUriExposedException on Android N+).
 */
object TvHistoryOpener {
    fun resolveMimeType(fileName: String, storedMime: String): String {
        val ext = fileName.substringAfterLast('.', "").lowercase(Locale.ROOT)
        val byExt = when (ext) {
            "apk" -> "application/vnd.android.package-archive"
            "jpg", "jpeg" -> "image/jpeg"
            "png" -> "image/png"
            "webp" -> "image/webp"
            "gif" -> "image/gif"
            "mp4" -> "video/mp4"
            "mkv" -> "video/x-matroska"
            "mov" -> "video/quicktime"
            "webm" -> "video/webm"
            "mp3" -> "audio/mpeg"
            "wav" -> "audio/wav"
            "m4a" -> "audio/mp4"
            "ogg" -> "audio/ogg"
            "flac" -> "audio/flac"
            "pdf" -> "application/pdf"
            "txt", "log", "csv" -> "text/plain"
            "zip" -> "application/zip"
            else -> null
        }
        return when {
            ext == "apk" -> "application/vnd.android.package-archive"
            storedMime.isNotBlank() && storedMime != "*/*" && storedMime != "application/octet-stream" -> storedMime
            byExt != null -> byExt
            else -> "*/*"
        }
    }

    fun resolve(
        entry: HistoryEntry,
        fileExists: (File) -> Boolean = { it.isFile },
        lookupMediaStoreUri: (File) -> String? = { null },
        createFileProviderUri: (File) -> String? = { null },
    ): HistoryOpenTarget {
        val raw = entry.pathOrUri.trim()
        if (raw.isEmpty()) {
            return HistoryOpenTarget.Unavailable("${entry.fileName} is no longer available.")
        }
        val mime = resolveMimeType(entry.fileName, entry.mimeType)

        if (raw.startsWith("content://", ignoreCase = true)) {
            return HistoryOpenTarget.ContentUri(raw, mime)
        }
        if (raw.startsWith("file://", ignoreCase = true)) {
            return HistoryOpenTarget.Unavailable("${entry.fileName} cannot be opened safely.")
        }

        val file = File(raw)
        if (!fileExists(file)) {
            return HistoryOpenTarget.Unavailable("${entry.fileName} is no longer available.")
        }

        val mediaUri = lookupMediaStoreUri(file)?.takeIf { it.startsWith("content://", ignoreCase = true) }
        if (mediaUri != null) {
            return HistoryOpenTarget.ContentUri(mediaUri, mime)
        }

        val providerUri = createFileProviderUri(file)?.takeIf { it.startsWith("content://", ignoreCase = true) }
        if (providerUri != null) {
            return HistoryOpenTarget.ContentUri(providerUri, mime)
        }

        return HistoryOpenTarget.Unavailable("${entry.fileName} is no longer available.")
    }
}
