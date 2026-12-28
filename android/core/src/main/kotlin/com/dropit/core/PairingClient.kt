package com.dropit.core

import org.json.JSONObject
import java.net.URL
import java.security.SecureRandom
import javax.net.ssl.HttpsURLConnection

data class ActiveOutgoingPair(
    val ip: String,
    val port: Int,
    val receiverFingerprint: String,
    val receiverAlias: String,
    val pairId: String,
    val compareCode: String,
    val expiresInSec: Int,
)

/**
 * Sender-side client for CircleDrop commit-then-reveal two-way accept pairing over mTLS.
 */
object PairingClient {
    fun startAndReveal(
        ip: String,
        port: Int,
        receiverFingerprint: String,
        senderIdentity: DeviceCertIdentity,
        senderAlias: String,
        timeoutMs: Int = 5000,
    ): ActiveOutgoingPair {
        val nonceBytes = ByteArray(PairingManager.NONCE_BYTES).also { SecureRandom().nextBytes(it) }
        val senderNonceHex = TlsPinning.bytesToHexUpper(nonceBytes)
        val senderCommit = TlsPinning.sha256HexUpper(nonceBytes)

        val normSenderAlias = senderAlias.trim().take(PairingManager.MAX_ALIAS_LEN).ifEmpty { "Device" }
        val startBody = JSONObject().apply {
            put("version", Protocol.PAIR_CAP_V1)
            put("senderAlias", normSenderAlias)
            put("senderCommit", senderCommit)
        }.toString()

        val (startCode, startResp) = postJson(
            ip, port, Protocol.PATH_PAIR_START, startBody,
            receiverFingerprint, senderIdentity, timeoutMs,
        )
        if (startCode !in 200..299) {
            throw PairingHttpException(startCode, startResp)
        }
        val startJson = JSONObject(startResp)
        val pairId = startJson.getString("pairId")
        val receiverNonceHex = startJson.getString("receiverNonce")
        val receiverAlias = startJson.optString("receiverAlias", "Device")
            .trim()
            .take(PairingManager.MAX_ALIAS_LEN)
            .ifEmpty { "Device" }
        if (!TlsPinning.isValidSha256Hex(receiverNonceHex)) {
            throw IllegalStateException("Receiver returned invalid nonce")
        }

        val revealBody = JSONObject().apply {
            put("pairId", pairId)
            put("senderNonce", senderNonceHex)
        }.toString()
        val (revCode, revResp) = postJson(
            ip, port, Protocol.PATH_PAIR_REVEAL, revealBody,
            receiverFingerprint, senderIdentity, timeoutMs,
        )
        if (revCode !in 200..299) {
            throw PairingHttpException(revCode, revResp)
        }
        val revJson = JSONObject(revResp)
        val expiresIn = revJson.optInt("expiresInSec", 60)

        val compareCode = PairingManager.deriveCompareCode(
            senderFingerprint = senderIdentity.fingerprint,
            receiverFingerprint = receiverFingerprint,
            senderNonceHex = senderNonceHex,
            receiverNonceHex = receiverNonceHex,
            senderAlias = normSenderAlias,
            receiverAlias = receiverAlias,
        )
        return ActiveOutgoingPair(
            ip = ip,
            port = port,
            receiverFingerprint = TlsPinning.normalizeHex(receiverFingerprint),
            receiverAlias = receiverAlias,
            pairId = pairId,
            compareCode = compareCode,
            expiresInSec = expiresIn,
        )
    }

    fun confirm(
        pair: ActiveOutgoingPair,
        senderIdentity: DeviceCertIdentity,
        accept: Boolean,
        timeoutMs: Int = 5000,
    ): String {
        val body = JSONObject().apply {
            put("pairId", pair.pairId)
            put("action", if (accept) "confirm" else "cancel")
        }.toString()
        val (code, resp) = postJson(
            pair.ip, pair.port, Protocol.PATH_PAIR_CONFIRM, body,
            pair.receiverFingerprint, senderIdentity, timeoutMs,
        )
        if (code !in 200..299) throw PairingHttpException(code, resp)
        return JSONObject(resp).optString("status", "pending")
    }

    fun pollStatus(
        pair: ActiveOutgoingPair,
        senderIdentity: DeviceCertIdentity,
        timeoutMs: Int = 4000,
    ): String {
        val url = URL("https://${pair.ip}:${pair.port}${Protocol.PATH_PAIR_STATUS}?pairId=${pair.pairId}")
        var conn: HttpsURLConnection? = null
        try {
            conn = (url.openConnection() as HttpsURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = timeoutMs
                readTimeout = timeoutMs
                sslSocketFactory = senderIdentity.createClientSocketFactory(pair.receiverFingerprint)
                hostnameVerifier = TlsPinning.ipBoundHostnameVerifier(pair.ip)
            }
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val body = HttpParser.readBoundedUtf8(stream, conn.contentLengthLong)
            if (code !in 200..299) throw PairingHttpException(code, body)
            return JSONObject(body).optString("status", "pending")
        } finally {
            conn?.disconnect()
        }
    }

    private fun postJson(
        ip: String,
        port: Int,
        path: String,
        jsonBody: String,
        receiverFingerprint: String,
        senderIdentity: DeviceCertIdentity,
        timeoutMs: Int,
    ): Pair<Int, String> {
        val bytes = jsonBody.toByteArray(Charsets.UTF_8)
        val url = URL("https://$ip:$port$path")
        var conn: HttpsURLConnection? = null
        try {
            conn = (url.openConnection() as HttpsURLConnection).apply {
                requestMethod = "POST"
                doOutput = true
                connectTimeout = timeoutMs
                readTimeout = timeoutMs
                setFixedLengthStreamingMode(bytes.size)
                setRequestProperty("Content-Type", "application/json")
                sslSocketFactory = senderIdentity.createClientSocketFactory(receiverFingerprint)
                hostnameVerifier = TlsPinning.ipBoundHostnameVerifier(ip)
            }
            conn.outputStream.use { it.write(bytes) }
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val body = HttpParser.readBoundedUtf8(stream, conn.contentLengthLong)
            return code to body
        } finally {
            conn?.disconnect()
        }
    }
}

class PairingHttpException(val code: Int, val detail: String) : Exception(
    when (code) {
        409 -> "Another pairing request is open on that device. Try again in a moment."
        429 -> "Too many pairing requests. Wait a minute and try again."
        401 -> "Could not verify device identity. Make sure both apps are updated."
        403 -> "Pairing request was rejected."
        404 -> "Pairing session expired."
        else -> "Pairing failed. Try again or use PIN."
    },
)
