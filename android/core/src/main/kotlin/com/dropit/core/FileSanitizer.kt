package com.dropit.core

import java.util.Locale

/**
 * Shared filename sanitisation and non-overwrite naming rules,
 * ported from the DropIT Windows receiver (src/sanitize.rs).
 */
object FileSanitizer {
    const val MAX_FILENAME_BYTES = 200
    private const val PART_SUFFIX = ".dropit-part"

    private val RESERVED_NAMES = setOf(
        "CON", "PRN", "AUX", "NUL", "CONIN$", "CONOUT$", "CLOCK$",
        "COM0", "COM1", "COM2", "COM3", "COM4", "COM5", "COM6", "COM7", "COM8", "COM9",
        "LPT0", "LPT1", "LPT2", "LPT3", "LPT4", "LPT5", "LPT6", "LPT7", "LPT8", "LPT9",
    )

    fun isBidiFormatChar(ch: Char): Boolean =
        ch in '\u202A'..'\u202E' ||
            ch in '\u2066'..'\u2069' ||
            ch == '\u200E' ||
            ch == '\u200F' ||
            ch == '\u061C'

    /**
     * Strips Unicode bidi override/isolate and control characters from untrusted
     * display text (aliases, History labels) while preserving normal Unicode such as Malayalam.
     */
    fun sanitizeDisplayText(raw: String?, fallback: String = "Device"): String {
        if (raw == null) return fallback
        val cleaned = buildString(raw.length) {
            for (ch in raw) {
                if (!isBidiFormatChar(ch) && ch.code >= 0x20 && ch.code != 0x7F && ch.code !in 0x80..0x9F) {
                    append(ch)
                }
            }
        }.trim()
        return cleaned.ifEmpty { fallback }
    }

    fun sanitizeFilename(raw: String?): String? {
        if (raw == null) return null
        val withoutNul = raw.filter { it != '\u0000' && !isBidiFormatChar(it) }
        val lastSegment = withoutNul
            .split('/', '\\')
            .lastOrNull { it.isNotEmpty() }
            ?: return null

        if (lastSegment == "." || lastSegment == "..") return null

        val isDrivePrefix = lastSegment.length >= 2 &&
            (lastSegment[0] in 'A'..'Z' || lastSegment[0] in 'a'..'z') &&
            lastSegment[1] == ':'
        val stripped = if (isDrivePrefix) lastSegment.substring(2) else lastSegment

        if (stripped.isEmpty() ||
            stripped == "." ||
            stripped == ".." ||
            stripped.none { it.code >= 0x20 && it.code != 0x7F && it.code !in 0x80..0x9F && it != ' ' && it != '.' }
        ) return null

        val cleaned = buildString(stripped.length) {
            for (ch in stripped) {
                if (ch.code < 0x20 || ch.code == 0x7F || ch.code in 0x80..0x9F || ch in "<>:\"/\\|?*") {
                    append('_')
                } else {
                    append(ch)
                }
            }
        }

        val trimmed = cleaned.trimStart(' ').trimEnd('.', ' ')
        if (trimmed.isEmpty() || trimmed == "." || trimmed == "..") return null

        var name = trimmed
        if (isReservedWindowsName(name)) {
            name = "_$name"
        }

        if (name.toByteArray(Charsets.UTF_8).size > MAX_FILENAME_BYTES) {
            name = truncatePreservingExt(name, MAX_FILENAME_BYTES)
                .trimEnd('.', ' ')
            if (name.isEmpty()) return null
        }

        if (name.lowercase(Locale.ROOT).endsWith(PART_SUFFIX)) {
            name += ".file"
        }

        return name
    }

    fun sanitizeOrFallback(raw: String?, fallback: String = "file"): String =
        sanitizeFilename(raw) ?: fallback

    private fun isReservedWindowsName(name: String): Boolean {
        val stem = name.substringBefore('.').trimEnd(' ')
        return stem.uppercase(Locale.ROOT) in RESERVED_NAMES
    }

    fun splitStemExt(name: String): Pair<String, String> {
        val idx = name.lastIndexOf('.')
        return if (idx > 0) {
            name.substring(0, idx) to name.substring(idx)
        } else {
            name to ""
        }
    }

    private fun truncatePreservingExt(name: String, maxBytes: Int): String {
        val (stem, ext) = splitStemExt(name)
        val extBytes = ext.toByteArray(Charsets.UTF_8).size
        if (ext.isEmpty() || extBytes >= maxBytes / 2) {
            return truncateUtf8(name, maxBytes)
        }
        val keep = (maxBytes - extBytes).coerceAtLeast(1)
        val truncatedStem = truncateUtf8(stem, keep).trimEnd('.', ' ')
        return "$truncatedStem$ext"
    }

    private fun truncateUtf8(s: String, maxBytes: Int): String {
        val bytes = s.toByteArray(Charsets.UTF_8)
        if (bytes.size <= maxBytes) return s
        var len = maxBytes
        // Back up past UTF-8 continuation bytes (10xxxxxx).
        while (len > 0 && (bytes[len].toInt() and 0xC0) == 0x80) {
            len--
        }
        return String(bytes, 0, len, Charsets.UTF_8)
    }

    /**
     * Picks the first non-existing filename using "name (1).ext", "name (2).ext", ...
     */
    fun nextAvailableName(safeName: String, exists: (String) -> Boolean): String {
        if (!exists(safeName)) return safeName
        val (stem, ext) = splitStemExt(safeName)
        val extBytes = ext.toByteArray(Charsets.UTF_8).size
        for (i in 1..10_000) {
            val suffix = " ($i)"
            val suffixBytes = suffix.toByteArray(Charsets.UTF_8).size
            val maxStem = (MAX_FILENAME_BYTES - suffixBytes - extBytes).coerceAtLeast(1)
            val trimmedStem = truncateUtf8(stem, maxStem).trimEnd('.', ' ')
            val candidate = "$trimmedStem$suffix$ext"
            if (!exists(candidate)) return candidate
        }
        error("Could not allocate unique filename after 10000 attempts")
    }
}
