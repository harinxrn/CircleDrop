package com.dropit.core

import org.json.JSONObject
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.SocketTimeoutException
import java.net.URLEncoder
import java.net.UnknownHostException
import java.util.Locale
import javax.net.ssl.SSLHandshakeException

data class DiscoveredDevice(
    val ip: String,
    val port: Int,
    val alias: String,
    val deviceType: String,
    val fingerprint: String,
    val protocol: String,
    val announce: Boolean = false,
    val supportsAcceptPair: Boolean = false,
)

data class OutgoingFileSpec(
    val id: String,
    val fileName: String,
    val size: Long,
    val mimeType: String,
)

data class IncomingFileMeta(
    val id: String,
    val fileName: String,
    val size: Long,
    val fileType: String,
    val sha256: String?,
)

data class ParsedPrepareRequest(
    val senderAlias: String,
    val files: Map<String, IncomingFileMeta>,
)

data class PrepareSessionResponse(
    val sessionId: String,
    val fileTokens: Map<String, String>,
)

data class ParsedRegisterRequest(
    val alias: String,
    val deviceType: String?,
    val fingerprint: String,
    val port: Int,
    val protocol: String,
    val supportsAcceptPair: Boolean = false,
)

object Protocol {
    const val MULTICAST_ADDR = "224.0.0.167"
    const val DEFAULT_PORT = 53317
    const val VERSION = "2.0"
    const val PAIR_CAP_V1 = 1
    const val CLIPBOARD_CAP_V1 = 1
    const val MAX_CLIPBOARD_BYTES = 64 * 1024

    const val PATH_REGISTER = "/api/localsend/v2/register"
    const val PATH_INFO = "/api/localsend/v2/info"
    const val PATH_PREPARE_UPLOAD = "/api/localsend/v2/prepare-upload"
    const val PATH_UPLOAD = "/api/localsend/v2/upload"
    const val PATH_CANCEL = "/api/localsend/v2/cancel"

    const val PATH_PAIR_START = "/api/circledrop/v1/pair/start"
    const val PATH_PAIR_REVEAL = "/api/circledrop/v1/pair/reveal"
    const val PATH_PAIR_CONFIRM = "/api/circledrop/v1/pair/confirm"
    const val PATH_PAIR_STATUS = "/api/circledrop/v1/pair/status"
    const val PATH_CLIPBOARD = "/api/circledrop/v1/clipboard"

    fun buildAnnouncementJson(
        alias: String,
        fingerprint: String,
        port: Int = DEFAULT_PORT,
        deviceModel: String = "Android",
        deviceType: String = "mobile",
        announce: Boolean = true,
        supportsAcceptPair: Boolean = true,
        supportsClipboard: Boolean = false,
    ): String {
        return JSONObject().apply {
            put("alias", alias)
            put("version", VERSION)
            put("deviceModel", deviceModel)
            put("deviceType", deviceType)
            put("fingerprint", fingerprint)
            put("port", port)
            put("protocol", "https")
            put("download", false)
            put("announce", announce)
            if (supportsAcceptPair) put("cdPair", PAIR_CAP_V1)
            if (supportsClipboard) put("cdClipboard", CLIPBOARD_CAP_V1)
        }.toString()
    }

    fun buildRegisterJson(
        alias: String,
        fingerprint: String,
        port: Int = DEFAULT_PORT,
        deviceModel: String = "Android TV",
        deviceType: String = "desktop",
        supportsAcceptPair: Boolean = true,
        supportsClipboard: Boolean = false,
    ): String {
        return JSONObject().apply {
            put("alias", alias)
            put("version", VERSION)
            put("deviceModel", deviceModel)
            put("deviceType", deviceType)
            put("fingerprint", fingerprint)
            put("port", port)
            put("protocol", "https")
            put("download", false)
            if (supportsAcceptPair) put("cdPair", PAIR_CAP_V1)
            if (supportsClipboard) put("cdClipboard", CLIPBOARD_CAP_V1)
        }.toString()
    }

    fun buildInfoJson(
        alias: String,
        fingerprint: String,
        deviceModel: String = "Android TV",
        deviceType: String = "desktop",
        supportsAcceptPair: Boolean = true,
        supportsClipboard: Boolean = false,
    ): String {
        return JSONObject().apply {
            put("alias", alias)
            put("version", VERSION)
            put("deviceModel", deviceModel)
            put("deviceType", deviceType)
            put("fingerprint", fingerprint)
            put("download", false)
            if (supportsAcceptPair) put("cdPair", PAIR_CAP_V1)
            if (supportsClipboard) put("cdClipboard", CLIPBOARD_CAP_V1)
        }.toString()
    }

    fun parseAnnouncement(
        json: String,
        senderIp: String,
        ownFingerprint: String,
        httpsOnly: Boolean = false,
        extraOwnFingerprints: Set<String> = emptySet(),
    ): DiscoveredDevice? {
        val obj = runCatching { JSONObject(json) }.getOrNull() ?: return null
        val fpRaw = obj.optString("fingerprint", "")
        if (!TlsPinning.isValidSha256Hex(fpRaw)) return null
        val fp = TlsPinning.normalizeHex(fpRaw)
        if (ownFingerprint.isNotEmpty() && TlsPinning.constantTimeHexEquals(fp, ownFingerprint)) {
            return null
        }
        if (extraOwnFingerprints.any { it.isNotEmpty() && TlsPinning.constantTimeHexEquals(fp, it) }) {
            return null
        }
        val port = obj.optInt("port", DEFAULT_PORT)
        if (port !in 1..65535) return null
        val alias = FileSanitizer.sanitizeDisplayText(obj.optString("alias", ""), "CircleDrop Device")
        val deviceType = obj.optString("deviceType", "desktop").ifBlank { "desktop" }
        val protocol = obj.optString("protocol", "https").lowercase(Locale.ROOT)
        if (httpsOnly && protocol != "https") return null
        if (protocol != "https" && protocol != "http") return null
        return DiscoveredDevice(
            ip = senderIp,
            port = port,
            alias = alias,
            deviceType = deviceType,
            fingerprint = TlsPinning.normalizeHex(fp),
            protocol = protocol,
            announce = obj.optBoolean("announce", false),
            supportsAcceptPair = obj.optInt("cdPair", 0) >= PAIR_CAP_V1,
        )
    }

    fun parseRegisterRequest(json: String): ParsedRegisterRequest? {
        val obj = runCatching { JSONObject(json) }.getOrNull() ?: return null
        val rawAlias = obj.optString("alias", "")
        if (rawAlias.isBlank()) return null
        val alias = FileSanitizer.sanitizeDisplayText(rawAlias, "").ifEmpty { return null }
        val port = obj.optInt("port", DEFAULT_PORT)
        if (port !in 1..65535) return null
        return ParsedRegisterRequest(
            alias = alias,
            deviceType = obj.optString("deviceType", "").ifBlank { null },
            fingerprint = obj.optString("fingerprint", ""),
            port = port,
            protocol = obj.optString("protocol", "https"),
            supportsAcceptPair = obj.optInt("cdPair", 0) >= PAIR_CAP_V1,
        )
    }

    fun parseInfoAcceptPair(json: String): Boolean {
        val obj = runCatching { JSONObject(json) }.getOrNull() ?: return false
        return obj.optInt("cdPair", 0) >= PAIR_CAP_V1
    }

    fun parseInfoAlias(json: String): String? {
        val obj = runCatching { JSONObject(json) }.getOrNull() ?: return null
        val raw = obj.optString("alias", "").ifBlank { return null }
        return FileSanitizer.sanitizeDisplayText(raw, "").ifEmpty { null }
    }

    fun buildPrepareUploadJson(
        senderAlias: String,
        senderModel: String,
        files: List<OutgoingFileSpec>,
    ): String {
        val info = JSONObject().apply {
            put("alias", senderAlias)
            put("version", VERSION)
            put("deviceModel", senderModel)
            put("deviceType", "mobile")
            put("fingerprint", "")
            put("port", DEFAULT_PORT)
            put("protocol", "https")
            put("download", false)
        }
        val filesObj = JSONObject()
        for (f in files) {
            filesObj.put(
                f.id,
                JSONObject().apply {
                    put("id", f.id)
                    put("fileName", f.fileName)
                    put("size", f.size)
                    put("fileType", f.mimeType.ifBlank { "application/octet-stream" })
                },
            )
        }
        return JSONObject().apply {
            put("info", info)
            put("files", filesObj)
        }.toString()
    }

    fun parsePrepareUploadRequest(json: String): ParsedPrepareRequest? {
        val obj = runCatching { JSONObject(json) }.getOrNull() ?: return null
        val info = obj.optJSONObject("info") ?: return null
        val alias = FileSanitizer.sanitizeDisplayText(info.optString("alias", ""), "Sender")
        val filesObj = obj.optJSONObject("files") ?: return null

        val files = LinkedHashMap<String, IncomingFileMeta>(filesObj.length())
        val keys = filesObj.keys()
        while (keys.hasNext()) {
            val key = keys.next()
            val item = filesObj.optJSONObject(key) ?: return null
            val id = item.optString("id", "")
            val fileName = item.optString("fileName", "")
            if (!item.has("size")) return null
            val rawSize = item.opt("size")
            if (rawSize !is Int && rawSize !is Long && rawSize !is Short && rawSize !is Byte && rawSize !is java.math.BigInteger) {
                return null
            }
            val size = (rawSize as Number).toLong()
            if (id.isEmpty() || id != key || fileName.isEmpty() || size < 0L) return null
            val fileType = item.optString("fileType", "application/octet-stream")
                .ifBlank { "application/octet-stream" }
            val sha = if (item.isNull("sha256")) {
                null
            } else {
                item.optString("sha256", "").ifBlank { null }
            }
            files[key] = IncomingFileMeta(
                id = id,
                fileName = fileName,
                size = size,
                fileType = fileType,
                sha256 = sha,
            )
        }
        return ParsedPrepareRequest(senderAlias = alias, files = files)
    }

    fun buildPrepareResponseJson(sessionId: String, fileTokens: Map<String, String>): String {
        val filesObj = JSONObject()
        for ((k, v) in fileTokens) {
            filesObj.put(k, v)
        }
        return JSONObject().apply {
            put("sessionId", sessionId)
            put("files", filesObj)
        }.toString()
    }

    fun parsePrepareResponse(json: String): PrepareSessionResponse {
        val obj = JSONObject(json)
        val sessionId = obj.getString("sessionId")
        val filesObj = obj.getJSONObject("files")
        val tokens = LinkedHashMap<String, String>()
        val keys = filesObj.keys()
        while (keys.hasNext()) {
            val k = keys.next()
            tokens[k] = filesObj.getString(k)
        }
        return PrepareSessionResponse(sessionId = sessionId, fileTokens = tokens)
    }

    fun urlEncode(value: String): String = URLEncoder.encode(value, "UTF-8")

    /**
     * Extracts a single percent-decoded query parameter without logging it.
     */
    fun queryParam(query: String?, key: String): String? {
        if (query.isNullOrEmpty()) return null
        for (pair in query.split('&')) {
            val eq = pair.indexOf('=')
            val k = if (eq >= 0) pair.substring(0, eq) else pair
            if (k == key) {
                val raw = if (eq >= 0) pair.substring(eq + 1) else ""
                return percentDecode(raw)
            }
        }
        return null
    }

    private fun percentDecode(s: String): String {
        val bytes = s.toByteArray(Charsets.UTF_8)
        val out = java.io.ByteArrayOutputStream(bytes.size)
        var i = 0
        while (i < bytes.size) {
            val b = bytes[i].toInt() and 0xFF
            if (b == '+'.code) {
                out.write(' '.code)
                i++
            } else if (b == '%'.code && i + 2 < bytes.size) {
                val hi = hexNibble(bytes[i + 1].toInt() and 0xFF)
                val lo = hexNibble(bytes[i + 2].toInt() and 0xFF)
                if (hi >= 0 && lo >= 0) {
                    out.write((hi shl 4) or lo)
                    i += 3
                } else {
                    out.write(b)
                    i++
                }
            } else {
                out.write(b)
                i++
            }
        }
        return String(out.toByteArray(), Charsets.UTF_8)
    }

    private fun hexNibble(b: Int): Int = when (b) {
        in '0'.code..'9'.code -> b - '0'.code
        in 'a'.code..'f'.code -> b - 'a'.code + 10
        in 'A'.code..'F'.code -> b - 'A'.code + 10
        else -> -1
    }

    fun textShareFileName(text: String): String {
        val trimmed = text.trim()
        return if (trimmed.startsWith("http://") || trimmed.startsWith("https://")) {
            val host = trimmed
                .removePrefix("https://")
                .removePrefix("http://")
                .substringBefore('/')
                .substringBefore('?')
                .replace(Regex("[^A-Za-z0-9.-]"), "_")
                .take(40)
                .trim('_')
            if (host.isNotEmpty()) "link-$host.txt" else "link.txt"
        } else {
            "text.txt"
        }
    }

    fun parseManualEndpoint(input: String): Pair<String, Int>? {
        val trimmed = input.trim()
        if (trimmed.isEmpty()) return null
        val (host, portStr) = if (trimmed.contains(':')) {
            val parts = trimmed.split(':')
            if (parts.size != 2) return null
            parts[0].trim() to parts[1].trim()
        } else {
            trimmed to DEFAULT_PORT.toString()
        }
        if (host.isEmpty() || host.contains('/') || host.contains(' ')) return null
        val port = portStr.toIntOrNull() ?: return null
        if (port !in 1..65535) return null
        return host to port
    }

    fun formatBytes(bytes: Long): String {
        val b = bytes.coerceAtLeast(0L).toDouble()
        val gib = 1024.0 * 1024.0 * 1024.0
        val mib = 1024.0 * 1024.0
        val kib = 1024.0
        return when {
            b >= gib -> String.format(Locale.US, "%.2f GiB", b / gib)
            b >= mib -> String.format(Locale.US, "%.2f MiB", b / mib)
            b >= kib -> String.format(Locale.US, "%.1f KiB", b / kib)
            else -> "$bytes B"
        }
    }

    fun formatSpeedMbPerSec(bytesPerSec: Double): String {
        val mbs = (bytesPerSec.coerceAtLeast(0.0)) / (1024.0 * 1024.0)
        return String.format(Locale.US, "%.1f MB/s", mbs)
    }

    /**
     * Returns true ONLY for an explicit receiver-side "device is blocked" response
     * (HTTP 403 with "device is blocked" in the body). Never matches busy (409),
     * paused/cancelled (403), wrong PIN (401), rate limit (429), or network errors.
     */
    fun isExplicitBlockedResponse(code: Int, bodyHint: String): Boolean =
        code == 403 && "device is blocked" in bodyHint.lowercase(Locale.ROOT)

    fun messageForHttpStatus(code: Int, bodyHint: String = ""): String {
        val lower = bodyHint.lowercase(Locale.ROOT)
        return when (code) {
            401 -> "Wrong PIN. Enter the current 6-digit PIN from the receiver."
            403 -> when {
                "cancel" in lower -> "Transfer was cancelled."
                "blocked" in lower -> "This device is blocked on the receiver. Pair again to send."
                else -> "Receiver rejected the transfer (receiving may be paused)."
            }
            409 -> "Receiver is busy with another transfer. Try again in a moment."
            422 -> "File checksum mismatch. The transfer was rejected."
            429 -> "Too many tries. Wait 5 minutes and try again."
            500 -> if ("space" in lower || "disk" in lower) {
                "Not enough free disk space on the receiver."
            } else {
                "Receiver reported a server error (500)."
            }
            else -> "Unexpected error from receiver (HTTP $code)."
        }
    }

    fun messageForException(t: Throwable): String {
        var cur: Throwable? = t
        while (cur != null) {
            if (cur is FingerprintMismatchException) {
                return cur.message ?: "Device certificate fingerprint changed. Nothing was sent."
            }
            cur = cur.cause
        }
        return when (t) {
            is SSLHandshakeException -> "Secure connection failed (certificate did not match paired device)."
            is UnknownHostException,
            is ConnectException,
            is NoRouteToHostException,
            is SocketTimeoutException,
            -> "Device is unreachable. Make sure both devices are on the same Wi-Fi and CircleDrop is running."
            else -> "Transfer interrupted: ${t.message ?: t.javaClass.simpleName}"
        }
    }
}
