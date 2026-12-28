package com.dropit.core

import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

data class PendingPairRequest(
    val pairId: String,
    val senderFingerprint: String,
    val senderAlias: String,
    val compareCode: String,
    val expiresAtMs: Long,
)

data class TrustedSenderRecord(
    val fingerprint: String,
    val alias: String,
    val pairedAtMs: Long,
    val lastSeenMs: Long? = null,
)

/**
 * Commit-then-reveal two-way accept pairing state machine (v1).
 *
 * Security invariants enforced:
 * - Every endpoint requires a live mTLS `clientFingerprint` (401 if absent).
 * - `reveal`, `confirm`, `cancel`, and `status` require identical `(clientFingerprint, sourceIp)`
 *   as `start` (403 otherwise).
 * - Only one pending pairing session may exist at once; a new `start` returns 409 and never
 *   replaces the active dialog.
 * - Unrevealed `start` expires after 5 seconds (`REVEAL_TIMEOUT_MS`).
 * - Revealed pending pairing expires after 60 seconds (`PAIR_TIMEOUT_MS`).
 * - `confirm` and receiver `Accept` are rejected until reveal verification succeeds.
 * - Trust is stored only when BOTH `senderConfirmed` AND `receiverAccepted` are true.
 * - Finished terminal results remain readable by the same `(clientFingerprint, sourceIp)` via
 *   `status` until expiry, and cannot be changed or reused.
 * - Compare code binds both fingerprints, both nonces, AND both aliases with canonical
 *   big-endian uint32 length-prefixed encoding.
 */
class PairingManager(
    private val receiverFingerprint: String,
    private val receiverAliasProvider: () -> String,
    private val clockMs: () -> Long = { System.currentTimeMillis() },
    private val onRequestChanged: (PendingPairRequest?) -> Unit = {},
    private val onTrustEstablished: (fingerprint: String, alias: String) -> Unit = { _, _ -> },
) {
    private val lock = ReentrantLock()
    private val rng = SecureRandom()

    private enum class SessionState { AWAITING_REVEAL, REVEALED, ACCEPTED, REJECTED, CANCELLED, EXPIRED }

    private class PairSession(
        val pairId: String,
        val senderFingerprint: String,
        val sourceIp: String,
        val senderAlias: String,
        val receiverAlias: String,
        val senderCommitHex: String,
        val receiverNonceHex: String,
        var state: SessionState = SessionState.AWAITING_REVEAL,
        var senderNonceHex: String? = null,
        var compareCode: String? = null,
        var senderConfirmed: Boolean = false,
        var receiverAccepted: Boolean = false,
        var expiresAtMs: Long,
        var trustRecorded: Boolean = false,
    )

    private class RateBucket(
        val timestampsMs: ArrayDeque<Long> = ArrayDeque(),
    ) {
        fun prune(now: Long) {
            while (timestampsMs.isNotEmpty() && now - timestampsMs.first() >= RATE_WINDOW_MS) {
                timestampsMs.removeFirst()
            }
        }

        fun canAllow(now: Long, limit: Int): Boolean {
            prune(now)
            return timestampsMs.size < limit
        }

        fun record(now: Long) {
            timestampsMs.addLast(now)
        }

        fun isEmpty(): Boolean = timestampsMs.isEmpty()
    }

    internal fun perIpBucketCountForTest(): Int = lock.withLock { perIpBuckets.size }

    private fun prunePerIpLocked(now: Long) {
        val it = perIpBuckets.entries.iterator()
        while (it.hasNext()) {
            val bucket = it.next().value
            bucket.prune(now)
            if (bucket.isEmpty()) it.remove()
        }
    }

    private var active: PairSession? = null
    private val finished = LinkedHashMap<String, PairSession>()
    private val perIpBuckets = HashMap<String, RateBucket>()
    private val globalBucket = RateBucket()

    fun currentPendingRequest(): PendingPairRequest? {
        val now = clockMs()
        var notifyClear = false
        val result = lock.withLock {
            if (expireActiveIfNeededLocked(now)) {
                notifyClear = true
            }
            val s = active
            if (s != null && s.state == SessionState.REVEALED) s.toUiRequest() else null
        }
        if (notifyClear) onRequestChanged(null)
        return result
    }

    fun handleStart(
        sourceIp: String,
        clientFingerprint: String?,
        body: ByteArray,
    ): ServerHttpReply {
        val senderFp = requireClientFp(clientFingerprint)
            ?: return ServerHttpReply.Text(401, "Unauthorized", "Client certificate required")
        if (TlsPinning.constantTimeHexEquals(senderFp, receiverFingerprint)) {
            return ServerHttpReply.Text(400, "Bad Request", "Cannot pair with self")
        }

        val obj = runCatching { JSONObject(String(body, Charsets.UTF_8)) }.getOrNull()
            ?: return ServerHttpReply.Text(400, "Bad Request", "Invalid JSON")
        val version = obj.optInt("version", 0)
        if (version != Protocol.PAIR_CAP_V1) {
            return ServerHttpReply.Text(400, "Bad Request", "Unsupported pairing version")
        }
        val senderCommit = obj.optString("senderCommit", "")
        if (!TlsPinning.isValidSha256Hex(senderCommit)) {
            return ServerHttpReply.Text(400, "Bad Request", "Invalid commitment")
        }
        val senderAlias = obj.optString("senderAlias", "").trim().take(MAX_ALIAS_LEN).ifBlank { "Device" }

        val now = clockMs()
        var expiredActive = false
        val reply = lock.withLock {
            pruneFinishedLocked(now)
            prunePerIpLocked(now)
            if (expireActiveIfNeededLocked(now)) expiredActive = true

            // Check active slot and per-IP quota BEFORE consuming global quota.
            if (active != null) {
                return@withLock ServerHttpReply.Text(409, "Conflict", "Another pairing request is already open.")
            }
            val ipBucket = perIpBuckets.getOrPut(sourceIp) { RateBucket() }
            if (!ipBucket.canAllow(now, MAX_START_PER_IP)) {
                return@withLock ServerHttpReply.Text(429, "Too Many Requests", "Too many pairing requests. Try again shortly.")
            }
            if (!globalBucket.canAllow(now, MAX_START_GLOBAL)) {
                return@withLock ServerHttpReply.Text(429, "Too Many Requests", "Too many pairing requests. Try again shortly.")
            }
            ipBucket.record(now)
            globalBucket.record(now)

            val pairId = randomHex(PAIR_ID_BYTES)
            val receiverNonce = randomHex(NONCE_BYTES)
            val receiverAlias = receiverAliasProvider().trim().take(MAX_ALIAS_LEN).ifBlank { "Device" }
            val session = PairSession(
                pairId = pairId,
                senderFingerprint = senderFp,
                sourceIp = sourceIp,
                senderAlias = senderAlias,
                receiverAlias = receiverAlias,
                senderCommitHex = TlsPinning.normalizeHex(senderCommit),
                receiverNonceHex = receiverNonce,
                expiresAtMs = now + REVEAL_TIMEOUT_MS,
            )
            active = session
            ServerHttpReply.Json(
                200,
                "OK",
                JSONObject().apply {
                    put("pairId", pairId)
                    put("receiverNonce", receiverNonce)
                    put("receiverAlias", receiverAlias)
                    put("expiresInSec", (REVEAL_TIMEOUT_MS / 1000L).toInt())
                }.toString(),
            )
        }
        if (expiredActive) onRequestChanged(null)
        return reply
    }

    fun handleReveal(
        sourceIp: String,
        clientFingerprint: String?,
        body: ByteArray,
    ): ServerHttpReply {
        val senderFp = requireClientFp(clientFingerprint)
            ?: return ServerHttpReply.Text(401, "Unauthorized", "Client certificate required")
        val obj = runCatching { JSONObject(String(body, Charsets.UTF_8)) }.getOrNull()
            ?: return ServerHttpReply.Text(400, "Bad Request", "Invalid JSON")
        val pairId = obj.optString("pairId", "")
        val senderNonceHex = obj.optString("senderNonce", "")
        if (pairId.isBlank() || !TlsPinning.isValidSha256Hex(senderNonceHex)) {
            return ServerHttpReply.Text(400, "Bad Request", "Invalid reveal payload")
        }

        val now = clockMs()
        var notifyReq: PendingPairRequest? = null
        var notifyChanged = false

        val reply = lock.withLock {
            pruneFinishedLocked(now)
            if (expireActiveIfNeededLocked(now)) {
                notifyChanged = true
                notifyReq = null
            }
            val s = active
            if (s == null || !TlsPinning.constantTimeEquals(s.pairId, pairId)) {
                val done = finished[pairId]
                if (done != null) {
                    if (!matchesBinding(done, senderFp, sourceIp)) {
                        return@withLock ServerHttpReply.Text(403, "Forbidden", "Pairing session mismatch")
                    }
                    return@withLock ServerHttpReply.Text(409, "Conflict", "Pairing session already finished")
                }
                return@withLock ServerHttpReply.Text(404, "Not Found", "Pairing session not found")
            }
            if (!matchesBinding(s, senderFp, sourceIp)) {
                return@withLock ServerHttpReply.Text(403, "Forbidden", "Pairing session mismatch")
            }
            if (s.state != SessionState.AWAITING_REVEAL) {
                return@withLock ServerHttpReply.Text(409, "Conflict", "Reveal already processed")
            }

            val normNonce = TlsPinning.normalizeHex(senderNonceHex)
            val nonceBytes = hexToBytes(normNonce)
                ?: return@withLock ServerHttpReply.Text(400, "Bad Request", "Invalid nonce encoding")
            val actualCommit = TlsPinning.sha256HexUpper(nonceBytes)
            if (!TlsPinning.constantTimeHexEquals(actualCommit, s.senderCommitHex)) {
                finishLocked(s, SessionState.REJECTED, now)
                notifyChanged = true
                notifyReq = null
                return@withLock ServerHttpReply.Text(400, "Bad Request", "Commitment mismatch")
            }

            val code = deriveCompareCode(
                senderFingerprint = s.senderFingerprint,
                receiverFingerprint = receiverFingerprint,
                senderNonceHex = normNonce,
                receiverNonceHex = s.receiverNonceHex,
                senderAlias = s.senderAlias,
                receiverAlias = s.receiverAlias,
            )
            s.senderNonceHex = normNonce
            s.compareCode = code
            s.state = SessionState.REVEALED
            s.expiresAtMs = now + PAIR_TIMEOUT_MS
            notifyChanged = true
            notifyReq = s.toUiRequest()

            ServerHttpReply.Json(
                200,
                "OK",
                JSONObject().apply {
                    put("status", "pending")
                    put("expiresInSec", (PAIR_TIMEOUT_MS / 1000L).toInt())
                }.toString(),
            )
        }
        if (notifyChanged) onRequestChanged(notifyReq)
        return reply
    }

    fun handleConfirm(
        sourceIp: String,
        clientFingerprint: String?,
        body: ByteArray,
    ): ServerHttpReply {
        val senderFp = requireClientFp(clientFingerprint)
            ?: return ServerHttpReply.Text(401, "Unauthorized", "Client certificate required")
        val obj = runCatching { JSONObject(String(body, Charsets.UTF_8)) }.getOrNull()
            ?: return ServerHttpReply.Text(400, "Bad Request", "Invalid JSON")
        val pairId = obj.optString("pairId", "")
        val action = obj.optString("action", "")
        if (pairId.isBlank() || (action != "confirm" && action != "cancel")) {
            return ServerHttpReply.Text(400, "Bad Request", "Invalid confirm request")
        }

        val now = clockMs()
        var notifyChanged = false
        var notifyReq: PendingPairRequest? = null
        var trustToSave: Pair<String, String>? = null

        val reply = lock.withLock {
            pruneFinishedLocked(now)
            if (expireActiveIfNeededLocked(now)) {
                notifyChanged = true
                notifyReq = null
            }
            val s = active
            if (s == null || !TlsPinning.constantTimeEquals(s.pairId, pairId)) {
                val done = finished[pairId]
                if (done != null) {
                    if (!matchesBinding(done, senderFp, sourceIp)) {
                        return@withLock ServerHttpReply.Text(403, "Forbidden", "Pairing session mismatch")
                    }
                    return@withLock ServerHttpReply.Text(409, "Conflict", "Pairing session already finished")
                }
                return@withLock ServerHttpReply.Text(404, "Not Found", "Pairing session not found")
            }
            if (!matchesBinding(s, senderFp, sourceIp)) {
                return@withLock ServerHttpReply.Text(403, "Forbidden", "Pairing session mismatch")
            }

            if (action == "cancel") {
                finishLocked(s, SessionState.CANCELLED, now)
                notifyChanged = true
                notifyReq = null
                return@withLock statusJson(SessionState.CANCELLED, 0)
            }

            // Explicit rule: reject confirm until reveal is verified!
            if (s.state != SessionState.REVEALED) {
                return@withLock ServerHttpReply.Text(409, "Conflict", "Reveal not yet verified")
            }
            s.senderConfirmed = true
            if (s.receiverAccepted) {
                finishLocked(s, SessionState.ACCEPTED, now)
                if (!s.trustRecorded) {
                    s.trustRecorded = true
                    trustToSave = s.senderFingerprint to s.senderAlias
                }
                notifyChanged = true
                notifyReq = null
                return@withLock statusJson(SessionState.ACCEPTED, 0)
            }
            val rem = ((s.expiresAtMs - now) / 1000L).coerceAtLeast(0L).toInt()
            statusJson(SessionState.REVEALED, rem)
        }
        trustToSave?.let { (fp, alias) -> onTrustEstablished(fp, alias) }
        if (notifyChanged) onRequestChanged(notifyReq)
        return reply
    }

    fun handleStatus(
        sourceIp: String,
        clientFingerprint: String?,
        query: String?,
    ): ServerHttpReply {
        val senderFp = requireClientFp(clientFingerprint)
            ?: return ServerHttpReply.Text(401, "Unauthorized", "Client certificate required")
        val pairId = Protocol.queryParam(query, "pairId").orEmpty()
        if (pairId.isBlank()) {
            return ServerHttpReply.Text(400, "Bad Request", "Missing pairId")
        }

        val now = clockMs()
        var expiredActive = false
        val reply = lock.withLock {
            pruneFinishedLocked(now)
            if (expireActiveIfNeededLocked(now)) expiredActive = true

            val s = active?.takeIf { TlsPinning.constantTimeEquals(it.pairId, pairId) }
                ?: finished[pairId]
                ?: return@withLock ServerHttpReply.Text(404, "Not Found", "Pairing session not found")

            if (!matchesBinding(s, senderFp, sourceIp)) {
                return@withLock ServerHttpReply.Text(403, "Forbidden", "Pairing session mismatch")
            }
            val rem = ((s.expiresAtMs - now) / 1000L).coerceAtLeast(0L).toInt()
            statusJson(s.state, rem)
        }
        if (expiredActive) onRequestChanged(null)
        return reply
    }

    /**
     * Explicit receiver-side Accept action.
     * Returns false if there is no revealed pending pairing (rejects Accept before reveal!).
     */
    fun acceptPending(pairId: String? = null): Boolean {
        val now = clockMs()
        var trustToSave: Pair<String, String>? = null
        var clearUi = false
        val ok = lock.withLock {
            pruneFinishedLocked(now)
            if (expireActiveIfNeededLocked(now)) {
                clearUi = true
                return@withLock false
            }
            val s = active ?: return@withLock false
            if (pairId != null && !TlsPinning.constantTimeEquals(s.pairId, pairId)) return@withLock false
            // Explicit rule: reject Accept until reveal is verified!
            if (s.state != SessionState.REVEALED) return@withLock false

            s.receiverAccepted = true
            clearUi = true
            if (s.senderConfirmed) {
                finishLocked(s, SessionState.ACCEPTED, now)
                if (!s.trustRecorded) {
                    s.trustRecorded = true
                    trustToSave = s.senderFingerprint to s.senderAlias
                }
            }
            true
        }
        trustToSave?.let { (fp, alias) -> onTrustEstablished(fp, alias) }
        if (clearUi) onRequestChanged(null)
        return ok
    }

    fun rejectPending(pairId: String? = null): Boolean {
        val now = clockMs()
        var clearUi = false
        val ok = lock.withLock {
            pruneFinishedLocked(now)
            if (expireActiveIfNeededLocked(now)) {
                clearUi = true
                return@withLock false
            }
            val s = active ?: return@withLock false
            if (pairId != null && !TlsPinning.constantTimeEquals(s.pairId, pairId)) return@withLock false
            finishLocked(s, SessionState.REJECTED, now)
            clearUi = true
            true
        }
        if (clearUi) onRequestChanged(null)
        return ok
    }

    fun clearAll() {
        lock.withLock {
            active = null
            finished.clear()
        }
        onRequestChanged(null)
    }

    private fun expireActiveIfNeededLocked(now: Long): Boolean {
        val s = active ?: return false
        if (now >= s.expiresAtMs) {
            finishLocked(s, SessionState.EXPIRED, now)
            return true
        }
        return false
    }

    private fun finishLocked(s: PairSession, terminal: SessionState, now: Long) {
        s.state = terminal
        s.expiresAtMs = now + TERMINAL_RETENTION_MS
        active = null
        finished[s.pairId] = s
        while (finished.size > MAX_FINISHED_CACHE) {
            val firstKey = finished.keys.firstOrNull() ?: break
            finished.remove(firstKey)
        }
    }

    private fun pruneFinishedLocked(now: Long) {
        val it = finished.entries.iterator()
        while (it.hasNext()) {
            val e = it.next()
            if (now >= e.value.expiresAtMs) it.remove()
        }
    }

    private fun matchesBinding(s: PairSession, senderFp: String, sourceIp: String): Boolean =
        TlsPinning.constantTimeHexEquals(s.senderFingerprint, senderFp) && s.sourceIp == sourceIp

    private fun requireClientFp(fp: String?): String? =
        fp?.takeIf { TlsPinning.isValidSha256Hex(it) }?.let { TlsPinning.normalizeHex(it) }

    private fun statusJson(state: SessionState, expiresInSec: Int): ServerHttpReply.Json {
        val label = when (state) {
            SessionState.AWAITING_REVEAL, SessionState.REVEALED -> "pending"
            SessionState.ACCEPTED -> "accepted"
            SessionState.REJECTED -> "rejected"
            SessionState.CANCELLED -> "cancelled"
            SessionState.EXPIRED -> "expired"
        }
        return ServerHttpReply.Json(
            200,
            "OK",
            JSONObject().apply {
                put("status", label)
                put("expiresInSec", expiresInSec)
            }.toString(),
        )
    }

    private fun PairSession.toUiRequest() = PendingPairRequest(
        pairId = pairId,
        senderFingerprint = senderFingerprint,
        senderAlias = senderAlias,
        compareCode = compareCode.orEmpty(),
        expiresAtMs = expiresAtMs,
    )

    private fun randomHex(numBytes: Int): String {
        val b = ByteArray(numBytes)
        rng.nextBytes(b)
        return TlsPinning.bytesToHexUpper(b)
    }

    companion object {
        const val PAIR_ID_BYTES = 16
        const val NONCE_BYTES = 32
        const val REVEAL_TIMEOUT_MS = 5_000L
        const val PAIR_TIMEOUT_MS = 60_000L
        const val TERMINAL_RETENTION_MS = 60_000L
        const val RATE_WINDOW_MS = 60_000L
        const val MAX_START_PER_IP = 3
        const val MAX_START_GLOBAL = 10
        const val MAX_ALIAS_LEN = 32
        private const val MAX_FINISHED_CACHE = 32
        private const val DOMAIN_TAG = "CircleDrop-Pair-v1"

        /**
         * Canonical length-prefixed transcript encoding shared with Rust (Run 2):
         *   DOMAIN_TAG (UTF-8, raw)
         *   || uint32_be(len) || UTF-8(upper(senderFingerprint))
         *   || uint32_be(len) || UTF-8(upper(receiverFingerprint))
         *   || uint32_be(len) || UTF-8(upper(senderNonceHex))
         *   || uint32_be(len) || UTF-8(upper(receiverNonceHex))
         *   || uint32_be(len) || UTF-8(senderAlias)
         *   || uint32_be(len) || UTF-8(receiverAlias)
         *
         * Code = (uint32_be(SHA-256(transcript)[0..4])) mod 1_000_000, zero-padded to 6 digits.
         */
        fun deriveCompareCode(
            senderFingerprint: String,
            receiverFingerprint: String,
            senderNonceHex: String,
            receiverNonceHex: String,
            senderAlias: String,
            receiverAlias: String,
        ): String {
            val transcript = buildCanonicalTranscript(
                senderFingerprint,
                receiverFingerprint,
                senderNonceHex,
                receiverNonceHex,
                senderAlias,
                receiverAlias,
            )
            val digest = MessageDigest.getInstance("SHA-256").digest(transcript)
            val u32 = ((digest[0].toLong() and 0xFFL) shl 24) or
                ((digest[1].toLong() and 0xFFL) shl 16) or
                ((digest[2].toLong() and 0xFFL) shl 8) or
                (digest[3].toLong() and 0xFFL)
            return String.format("%06d", u32 % 1_000_000L)
        }

        fun buildCanonicalTranscript(
            senderFingerprint: String,
            receiverFingerprint: String,
            senderNonceHex: String,
            receiverNonceHex: String,
            senderAlias: String,
            receiverAlias: String,
        ): ByteArray {
            val out = ByteArrayOutputStream()
            out.write(DOMAIN_TAG.toByteArray(Charsets.UTF_8))
            writeLp(out, TlsPinning.normalizeHex(senderFingerprint))
            writeLp(out, TlsPinning.normalizeHex(receiverFingerprint))
            writeLp(out, TlsPinning.normalizeHex(senderNonceHex))
            writeLp(out, TlsPinning.normalizeHex(receiverNonceHex))
            writeLp(out, senderAlias)
            writeLp(out, receiverAlias)
            return out.toByteArray()
        }

        private fun writeLp(out: ByteArrayOutputStream, s: String) {
            val b = s.toByteArray(Charsets.UTF_8)
            val len = b.size
            out.write((len ushr 24) and 0xFF)
            out.write((len ushr 16) and 0xFF)
            out.write((len ushr 8) and 0xFF)
            out.write(len and 0xFF)
            out.write(b)
        }

        fun formatCompareCode(code6: String): String =
            if (code6.length == 6) "${code6.substring(0, 3)} ${code6.substring(3, 6)}" else code6

        fun hexToBytes(hex: String): ByteArray? {
            if (hex.length % 2 != 0) return null
            val out = ByteArray(hex.length / 2)
            for (i in out.indices) {
                val hi = Character.digit(hex[i * 2], 16)
                val lo = Character.digit(hex[i * 2 + 1], 16)
                if (hi < 0 || lo < 0) return null
                out[i] = ((hi shl 4) or lo).toByte()
            }
            return out
        }
    }
}
