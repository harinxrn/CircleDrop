package com.dropit.core

import java.net.URL
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import java.util.ArrayDeque
import javax.net.ssl.HttpsURLConnection

/**
 * Pure security validator & rate limiter for plain-text clipboard sharing (v1).
 * Never logs clipboard contents, never persists to disk, never stores history.
 */
class ClipboardHandler(
    private val isTrustedSender: (String) -> Boolean,
    private val isBlockedSender: (String) -> Boolean,
    private val clockMs: () -> Long = { System.currentTimeMillis() },
    private val isBlocklistCorrupt: () -> Boolean = { false },
    private val onClipboardAccepted: (senderFingerprint: String, text: String) -> Unit,
) {
    private val lock = Any()
    private val buckets = HashMap<String, ArrayDeque<Long>>()

    fun handleIncoming(sourceIp: String, clientFingerprint: String?, body: ByteArray): ServerHttpReply {
        if (isBlocklistCorrupt()) {
            return ServerHttpReply.Text(403, "Forbidden", BlocklistCodec.CORRUPT_BLOCKLIST_MESSAGE)
        }
        val fp = clientFingerprint?.trim()?.takeIf { it.isNotEmpty() }
            ?: return ServerHttpReply.Text(401, "Unauthorized", "Pair securely to send clipboard.")
        if (isBlockedSender(fp)) {
            return ServerHttpReply.Text(403, "Forbidden", "Device is blocked. Pair again to send.")
        }
        if (!isTrustedSender(fp)) {
            return ServerHttpReply.Text(403, "Forbidden", "Pair securely to send clipboard.")
        }
        if (!allowRate(sourceIp)) {
            return ServerHttpReply.Text(429, "Too Many Requests", "Too many clipboard sends. Wait a minute and try again.")
        }
        val text = validateBytes(body)
            ?: return if (body.size > Protocol.MAX_CLIPBOARD_BYTES) {
                ServerHttpReply.Text(413, "Payload Too Large", "Clipboard text is too large (max 64 KB).")
            } else {
                ServerHttpReply.Text(400, "Bad Request", "Clipboard must be non-empty UTF-8 text.")
            }
        onClipboardAccepted(TlsPinning.normalizeHex(fp), text)
        return ServerHttpReply.Text(200, "OK", "OK")
    }

    private fun allowRate(ip: String): Boolean = synchronized(lock) {
        val now = clockMs()
        val q = buckets.getOrPut(ip) { ArrayDeque() }
        while (q.isNotEmpty() && now - q.first() >= RATE_WINDOW_MS) {
            q.removeFirst()
        }
        if (q.size >= RATE_LIMIT_MAX) return false
        q.addLast(now)
        true
    }

    companion object {
        const val RATE_LIMIT_MAX = 10
        const val RATE_WINDOW_MS = 60_000L

        fun validateBytes(body: ByteArray): String? {
            if (body.isEmpty() || body.size > Protocol.MAX_CLIPBOARD_BYTES) return null
            val decoder = Charsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
            val decoded = try {
                decoder.decode(ByteBuffer.wrap(body)).toString()
            } catch (_: CharacterCodingException) {
                return null
            }
            return if (decoded.trim().isEmpty()) null else decoded
        }
    }
}

object ClipboardClient {
    sealed class Result {
        data object Sent : Result()
        data class Error(val message: String, val blocked: Boolean = false) : Result()
    }

    fun sendText(
        ip: String,
        port: Int,
        receiverFingerprint: String,
        senderIdentity: DeviceCertIdentity,
        text: String,
        timeoutMs: Int = 5000,
    ): Result {
        val bytes = text.toByteArray(Charsets.UTF_8)
        if (bytes.isEmpty() || text.trim().isEmpty()) {
            return Result.Error("Nothing copied.")
        }
        if (bytes.size > Protocol.MAX_CLIPBOARD_BYTES) {
            return Result.Error("Clipboard text is too large (max 64 KB).")
        }
        var conn: HttpsURLConnection? = null
        return try {
            val url = URL("https://$ip:$port${Protocol.PATH_CLIPBOARD}")
            conn = (url.openConnection() as HttpsURLConnection).apply {
                requestMethod = "POST"
                doOutput = true
                connectTimeout = timeoutMs
                readTimeout = timeoutMs
                setFixedLengthStreamingMode(bytes.size)
                setRequestProperty("Content-Type", "text/plain; charset=utf-8")
                sslSocketFactory = senderIdentity.createClientSocketFactory(receiverFingerprint)
                hostnameVerifier = TlsPinning.ipBoundHostnameVerifier(ip)
            }
            conn.outputStream.use { it.write(bytes) }
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val body = HttpParser.readBoundedUtf8(stream, conn.contentLengthLong)
            when (code) {
                in 200..299 -> Result.Sent
                401 -> Result.Error("Pair securely to send clipboard.")
                403 if Protocol.isExplicitBlockedResponse(code, body) ->
                    Result.Error("That device removed this phone. Pair again to send.", blocked = true)
                403 -> Result.Error("Pair securely to send clipboard.")
                404, 405, 501 -> Result.Error("Clipboard isn't supported on that device.")
                413 -> Result.Error("Clipboard text is too large (max 64 KB).")
                429 -> Result.Error("Too many clipboard sends. Wait a minute and try again.")
                else -> Result.Error("Could not send clipboard.")
            }
        } catch (_: FingerprintMismatchException) {
            Result.Error("Device identity changed. Forget and re-pair it.")
        } catch (_: Exception) {
            Result.Error("Could not reach that device.")
        } finally {
            conn?.disconnect()
        }
    }
}
