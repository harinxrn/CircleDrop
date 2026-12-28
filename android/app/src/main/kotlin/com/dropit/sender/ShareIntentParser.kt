package com.dropit.sender

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import com.dropit.core.Protocol
import java.io.File

object ShareIntentParser {
    const val SHARED_SUBDIR = "shared"
    const val MAX_SHARED_TEXT_BYTES = 10 * 1024 * 1024 // 10 MB
    const val STALE_TEMP_AGE_MS = 24L * 60L * 60L * 1000L // 24 hours

    /** Only accept content:// URIs from external share intents (never external file://). */
    fun isAllowedExternalScheme(scheme: String?): Boolean =
        scheme != null && scheme.equals("content", ignoreCase = true)

    /**
     * Checks that [candidate]'s canonical path is strictly inside `<cacheDir>/shared`.
     * Rejects cacheDir itself, sibling-prefix directories (e.g. `shared2`), `..` escapes,
     * and symlinks resolving outside `cacheDir/shared`.
     */
    fun isStrictlyInsideSharedDir(cacheDir: File, candidate: File): Boolean {
        return runCatching {
            val sharedRoot = File(cacheDir, SHARED_SUBDIR).canonicalFile
            val target = candidate.canonicalFile
            if (target == sharedRoot) return@runCatching false
            val prefix = sharedRoot.path.trimEnd(File.separatorChar) + File.separatorChar
            target.path.startsWith(prefix)
        }.getOrDefault(false)
    }

    /** Returns true iff the UTF-8 byte length of [text] is within [MAX_SHARED_TEXT_BYTES]. */
    fun isSharedTextWithinLimit(text: String): Boolean {
        // Fast upper bound: each UTF-16 char encodes to at most 3 UTF-8 bytes (surrogate pairs to 4 for 2 chars).
        if (text.length <= MAX_SHARED_TEXT_BYTES / 3) return true
        if (text.length > MAX_SHARED_TEXT_BYTES) return false
        var bytes = 0
        var i = 0
        while (i < text.length) {
            val cp = text.codePointAt(i)
            bytes += when {
                cp <= 0x7F -> 1
                cp <= 0x7FF -> 2
                cp <= 0xFFFF -> 3
                else -> 4
            }
            if (bytes > MAX_SHARED_TEXT_BYTES) return false
            i += Character.charCount(cp)
        }
        return true
    }

    /** Filters a list of `(scheme, payload)` items, keeping only allowed external `content://` entries. */
    fun <T> filterExternalItems(items: List<Pair<String?, T>>): List<T> =
        items.filter { (scheme, _) -> isAllowedExternalScheme(scheme) }.map { it.second }

    /**
     * History path choice: temp shared-text files are deleted immediately after upload, so store
     * an empty path rather than a dangling path pointing at a deleted file.
     */
    fun historyPathFor(isTempFile: Boolean, uriString: String): String =
        if (isTempFile) "" else uriString

    /**
     * Sweeps only stale regular files strictly inside `<cacheDir>/shared` older than [maxAgeMs].
     * Never touches fresh files or anything outside `<cacheDir>/shared`.
     */
    fun sweepStaleSharedFiles(
        cacheDir: File,
        nowMs: Long = System.currentTimeMillis(),
        maxAgeMs: Long = STALE_TEMP_AGE_MS,
    ): Int {
        val sharedDir = File(cacheDir, SHARED_SUBDIR)
        if (!sharedDir.isDirectory) return 0
        val children = sharedDir.listFiles() ?: return 0
        var deleted = 0
        for (child in children) {
            if (!isStrictlyInsideSharedDir(cacheDir, child)) continue
            if (!child.isFile) continue
            if (nowMs - child.lastModified() > maxAgeMs) {
                if (runCatching { child.delete() }.getOrDefault(false)) deleted++
            }
        }
        return deleted
    }

    /**
     * Extracts safe shared URIs from ACTION_SEND / ACTION_SEND_MULTIPLE.
     * - Rejects external `file://` URIs (mixed shares keep valid `content://` and text items).
     * - Shared text/links are capped at 10 MB and saved inside `cacheDir/shared`.
     */
    fun extractUris(context: Context, intent: Intent?): List<Uri> {
        if (intent == null) return emptyList()
        return when (intent.action) {
            Intent.ACTION_SEND -> {
                val out = ArrayList<Uri>()
                val streamUri = getParcelableUri(intent, Intent.EXTRA_STREAM)
                if (streamUri != null && isAllowedExternalScheme(streamUri.scheme)) {
                    out.add(streamUri)
                }
                if (out.isEmpty()) {
                    val clipUris = extractSafeClipDataUris(intent)
                    if (clipUris.isNotEmpty()) {
                        out.addAll(clipUris)
                    } else {
                        val text = intent.getCharSequenceExtra(Intent.EXTRA_TEXT)?.toString()
                        if (!text.isNullOrBlank()) {
                            writeSharedTextFile(context, text)?.let(out::add)
                        }
                    }
                }
                out
            }
            Intent.ACTION_SEND_MULTIPLE -> {
                val streamList = getParcelableUriList(intent, Intent.EXTRA_STREAM).orEmpty()
                    .filter { isAllowedExternalScheme(it.scheme) }
                if (streamList.isNotEmpty()) {
                    streamList
                } else {
                    val clipUris = extractSafeClipDataUris(intent)
                    if (clipUris.isNotEmpty()) {
                        clipUris
                    } else {
                        val text = intent.getCharSequenceExtra(Intent.EXTRA_TEXT)?.toString()
                        if (!text.isNullOrBlank()) listOfNotNull(writeSharedTextFile(context, text)) else emptyList()
                    }
                }
            }
            else -> emptyList()
        }
    }

    private fun extractSafeClipDataUris(intent: Intent): List<Uri> {
        val clip = intent.clipData ?: return emptyList()
        val out = ArrayList<Uri>(clip.itemCount)
        for (i in 0 until clip.itemCount) {
            val u = clip.getItemAt(i).uri ?: continue
            if (isAllowedExternalScheme(u.scheme)) out.add(u)
        }
        return out
    }

    private fun writeSharedTextFile(context: Context, text: String): Uri? {
        if (!isSharedTextWithinLimit(text)) return null
        val dir = File(context.cacheDir, SHARED_SUBDIR).apply { mkdirs() }
        val baseName = Protocol.textShareFileName(text)
        val file = File(dir, "${System.currentTimeMillis()}_$baseName")
        val tmp = File(dir, "${file.name}.tmp")
        return try {
            tmp.writeText(text, Charsets.UTF_8)
            if (!tmp.renameTo(file)) {
                tmp.delete()
                return null
            }
            Uri.fromFile(file)
        } catch (_: Exception) {
            runCatching { tmp.delete() }
            runCatching { file.delete() }
            null
        }
    }

    @Suppress("DEPRECATION")
    private fun getParcelableUri(intent: Intent, key: String): Uri? {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent.getParcelableExtra(key, Uri::class.java)
        } else {
            intent.getParcelableExtra(key)
        }
    }

    @Suppress("DEPRECATION")
    private fun getParcelableUriList(intent: Intent, key: String): ArrayList<Uri>? {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent.getParcelableArrayListExtra(key, Uri::class.java)
        } else {
            intent.getParcelableArrayListExtra(key)
        }
    }
}
