package com.dropit.core

/**
 * Redacts sensitive values from diagnostic logs so fingerprints, usernames,
 * full paths, query secrets, PINs, tokens, and pairing nonces are never emitted.
 */
object LogRedactor {
    private val LONG_HEX_REGEX = Regex("[0-9a-fA-F]{64,}")
    private val QUERY_SECRET_REGEX = Regex("""(?i)\b(pin|token|sessionId|nonce)=[^&\s,;)'"]+""")
    private val WIN_USER_PATH_REGEX = Regex("""(?i)([A-Z]:\\Users\\)[^\\/\s"'),]+""")
    private val UNIX_USER_PATH_REGEX = Regex("""(/(?:Users|home)/)[^/\s"'),]+""")
    private val ANDROID_EXT_PATH_REGEX = Regex("""/storage/emulated/\d+/[^\s"'),]+""")

    fun redact(message: String): String {
        var out = QUERY_SECRET_REGEX.replace(message) { "${it.groupValues[1]}=<redacted>" }
        out = WIN_USER_PATH_REGEX.replace(out) { "${it.groupValues[1]}<user>" }
        out = UNIX_USER_PATH_REGEX.replace(out) { "${it.groupValues[1]}<user>" }
        out = ANDROID_EXT_PATH_REGEX.replace(out, "<storage-path>")
        out = LONG_HEX_REGEX.replace(out) { "${it.value.take(8)}..." }
        return out
    }

    /** Returns only the exception class name so raw messages cannot leak paths or user data. */
    fun safeExceptionLabel(error: Throwable): String =
        error.javaClass.simpleName.ifBlank { "Exception" }
}
