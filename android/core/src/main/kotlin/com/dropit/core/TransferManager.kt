package com.dropit.core

import java.io.InputStream
import java.io.OutputStream
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

data class ReceivedFileEntry(
    val uriString: String,
    val displayName: String,
    val size: Long,
    val mimeType: String,
    val timestampMs: Long,
)

interface PendingFileHandle {
    val outputStream: OutputStream
    val finalName: String
    fun commit(): ReceivedFileEntry
    fun abort()
}

interface FileSink {
    fun availableFreeBytes(): Long
    fun createPending(safeName: String, mimeType: String): PendingFileHandle
    fun cleanupStalePending(): Int
}

sealed class ServerHttpReply {
    data class Empty(val status: Int, val reason: String) : ServerHttpReply()
    data class Json(val status: Int, val reason: String, val body: String) : ServerHttpReply()
    data class Text(val status: Int, val reason: String, val body: String) : ServerHttpReply()
}

sealed class ReceiveEvent {
    data class Status(val text: String) : ReceiveEvent()
    data class Progress(
        val senderAlias: String,
        val filesDone: Int,
        val filesTotal: Int,
        val bytesSent: Long,
        val bytesTotal: Long,
        val bytesPerSec: Double,
        val currentFile: String,
    ) : ReceiveEvent()
    data class SenderAuthorized(val senderAlias: String, val senderIp: String) : ReceiveEvent()
    data class FileReceived(val entry: ReceivedFileEntry) : ReceiveEvent()
    data class SessionFinished(val message: String, val isError: Boolean) : ReceiveEvent()
}

class TransferManager(
    private val sink: FileSink,
    private val pinProvider: () -> String,
    private val onEvent: (ReceiveEvent) -> Unit = {},
    private val diskReserveBytes: Long = DISK_SAFETY_RESERVE_BYTES,
    private val idleTimeoutMs: Long = SESSION_IDLE_TIMEOUT_MS,
    private val isTrustedSender: (fingerprint: String) -> Boolean = { false },
    private val isBlockedSender: (fingerprint: String) -> Boolean = { false },
    private val isBlocklistCorrupt: () -> Boolean = { false },
    private val onTrustedSenderUsed: (fingerprint: String, alias: String, ip: String) -> Unit = { _, _, _ -> },
) {
    private val lock = ReentrantLock()
    private val slotAvailable = lock.newCondition()
    private val rng = SecureRandom()
    private val watchdog = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "dropit-wd").apply { isDaemon = true }
    }

    private var activeSession: ActiveSession? = null
    private var watchdogTask: ScheduledFuture<*>? = null
    private val perIpAttempts = HashMap<String, AttemptBucket>()
    private val globalAttempts = AttemptBucket()

    private enum class FileState { PENDING, UPLOADING, COMPLETED, FAILED }

    private class FileSlot(
        val safeName: String,
        val mimeType: String,
        val expectedSize: Long,
        val expectedSha256Hex: String?,
        val token: String,
        var state: FileState = FileState.PENDING,
        var handle: PendingFileHandle? = null,
    )

    private class ActiveSession(
        val id: String,
        val senderIp: String,
        val senderAlias: String,
        val files: HashMap<String, FileSlot>,
        val boundFingerprint: String? = null,
        val cancelled: AtomicBoolean = AtomicBoolean(false),
        var lastProgressMs: Long = System.currentTimeMillis(),
        var activeUploads: Int = 0,
        var completedFiles: Int = 0,
        var failedFiles: Int = 0,
        var bytesCompleted: Long = 0L,
        var bytesInFlight: Long = 0L,
        val totalFiles: Int = files.size,
        val totalBytes: Long,
        val startedNanos: Long = System.nanoTime(),
        var finalized: Boolean = false,
        val activeHandles: MutableSet<PendingFileHandle> = HashSet(),
    )

    private class AttemptBucket(
        var failures: Int = 0,
        var windowStartMs: Long = System.currentTimeMillis(),
        var lockedUntilMs: Long? = null,
    ) {
        fun isLocked(nowMs: Long): Boolean {
            val until = lockedUntilMs ?: return false
            if (nowMs < until) return true
            lockedUntilMs = null
            failures = 0
            windowStartMs = nowMs
            return false
        }

        fun recordFailure(nowMs: Long, limit: Int, lockoutMs: Long) {
            if (nowMs - windowStartMs >= lockoutMs) {
                failures = 0
                windowStartMs = nowMs
            }
            failures++
            if (failures >= limit) {
                lockedUntilMs = nowMs + lockoutMs
            }
        }

        fun reset(nowMs: Long) {
            failures = 0
            windowStartMs = nowMs
            lockedUntilMs = null
        }
    }

    fun hasActiveSession(): Boolean = lock.withLock { activeSession != null }

    fun cleanupStartupPending(): Int = runCatching { sink.cleanupStalePending() }.getOrDefault(0)

    fun shutdown() {
        val toAbort: List<PendingFileHandle>
        lock.withLock {
            watchdogTask?.cancel(false)
            watchdogTask = null
            val sess = activeSession
            activeSession = null
            if (sess != null) {
                sess.cancelled.set(true)
                toAbort = sess.activeHandles.toList()
                sess.activeHandles.clear()
            } else {
                toAbort = emptyList()
            }
            slotAvailable.signalAll()
        }
        toAbort.forEach { runCatching { it.abort() } }
        watchdog.shutdownNow()
    }

    fun handlePrepareUpload(
        senderIp: String,
        query: String?,
        body: ByteArray,
        clientFingerprint: String? = null,
    ): ServerHttpReply {
        reapIfExpired()

        val normClientFp = clientFingerprint
            ?.takeIf { TlsPinning.isValidSha256Hex(it) }
            ?.let { TlsPinning.normalizeHex(it) }

        // 0. If the receiver blocklist is corrupt, fail closed for ALL transfers
        // (including PIN-fallback with no client certificate and previously trusted devices).
        if (isBlocklistCorrupt()) {
            return ServerHttpReply.Text(403, "Forbidden", BlocklistCodec.CORRUPT_BLOCKLIST_MESSAGE)
        }

        // 1. Blocked fingerprints are ALWAYS rejected 403, even with the current or new PIN.
        if (normClientFp != null && isBlockedSender(normClientFp)) {
            return ServerHttpReply.Text(403, "Forbidden", "Device is blocked. Pair again to send.")
        }

        // 2. Trusted mutual-TLS CircleDrop senders bypass PIN completely.
        val trustedMtls = normClientFp != null && isTrustedSender(normClientFp)
        if (!trustedMtls) {
            val now = System.currentTimeMillis()
            lock.withLock {
                if (isRateLimitedLocked(senderIp, now)) {
                    return ServerHttpReply.Text(429, "Too Many Requests", "Too many invalid PIN attempts")
                }
            }

            val expectedPin = pinProvider()
            val suppliedPin = Protocol.queryParam(query, "pin")
            if (suppliedPin.isNullOrEmpty()) {
                return ServerHttpReply.Text(401, "Unauthorized", "PIN required")
            }
            if (!TlsPinning.constantTimeEquals(suppliedPin, expectedPin)) {
                val lockedNow = lock.withLock {
                    globalAttempts.recordFailure(now, PIN_MAX_GLOBAL, PIN_LOCKOUT_MS)
                    perIpAttempts.getOrPut(senderIp) { AttemptBucket(windowStartMs = now) }
                        .recordFailure(now, PIN_MAX_PER_IP, PIN_LOCKOUT_MS)
                    isRateLimitedLocked(senderIp, now)
                }
                return if (lockedNow) {
                    ServerHttpReply.Text(429, "Too Many Requests", "Too many invalid PIN attempts")
                } else {
                    ServerHttpReply.Text(401, "Unauthorized", "Invalid PIN")
                }
            }
            lock.withLock { perIpAttempts[senderIp]?.reset(now) }
        }

        val req = Protocol.parsePrepareUploadRequest(String(body, Charsets.UTF_8))
            ?: return ServerHttpReply.Text(400, "Bad Request", "Invalid JSON")

        if (req.files.isEmpty()) {
            if (trustedMtls) {
                onTrustedSenderUsed(normClientFp, req.senderAlias, senderIp)
            }
            onEvent(ReceiveEvent.SenderAuthorized(req.senderAlias, senderIp))
            return ServerHttpReply.Empty(204, "No Content")
        }
        if (req.files.size > MAX_FILES_PER_SESSION) {
            return ServerHttpReply.Text(400, "Bad Request", "Too many files in session")
        }

        var totalBytes = 0L
        val slots = HashMap<String, FileSlot>(req.files.size)
        val tokens = LinkedHashMap<String, String>(req.files.size)
        for ((key, meta) in req.files) {
            val safeName = FileSanitizer.sanitizeFilename(meta.fileName)
                ?: return ServerHttpReply.Text(400, "Bad Request", "Invalid filename")
            val sha = meta.sha256?.let {
                if (!TlsPinning.isValidSha256Hex(it)) {
                    return ServerHttpReply.Text(400, "Bad Request", "Invalid sha256 hash")
                }
                TlsPinning.normalizeHex(it)
            }
            if (Long.MAX_VALUE - totalBytes < meta.size) {
                return ServerHttpReply.Text(400, "Bad Request", "Invalid total file size")
            }
            totalBytes += meta.size
            val token = randomHex(16)
            tokens[key] = token
            slots[key] = FileSlot(safeName, meta.fileType, meta.size, sha, token)
        }

        val free = runCatching { sink.availableFreeBytes() }.getOrElse {
            return ServerHttpReply.Text(500, "Internal Server Error", "Disk space check failed")
        }
        if (totalBytes > free || free - totalBytes < diskReserveBytes) {
            return ServerHttpReply.Text(500, "Internal Server Error", "Insufficient disk space")
        }

        val sessionId = randomHex(16)
        lock.withLock {
            if (activeSession != null) {
                return ServerHttpReply.Text(409, "Conflict", "Blocked by another session")
            }
            activeSession = ActiveSession(
                id = sessionId,
                senderIp = senderIp,
                senderAlias = req.senderAlias,
                files = slots,
                boundFingerprint = normClientFp,
                totalBytes = totalBytes,
            )
            scheduleWatchdogLocked(sessionId)
        }

        if (trustedMtls) {
            onTrustedSenderUsed(normClientFp, req.senderAlias, senderIp)
        }
        onEvent(ReceiveEvent.SenderAuthorized(req.senderAlias, senderIp))
        onEvent(ReceiveEvent.Status("Receiving from ${req.senderAlias} (0/${slots.size})…"))
        return ServerHttpReply.Json(200, "OK", Protocol.buildPrepareResponseJson(sessionId, tokens))
    }

    fun handleUpload(
        senderIp: String,
        query: String?,
        head: ParsedHttpRequest,
        input: InputStream,
        clientFingerprint: String? = null,
    ): ServerHttpReply {
        reapIfExpired()

        val normClientFp = clientFingerprint
            ?.takeIf { TlsPinning.isValidSha256Hex(it) }
            ?.let { TlsPinning.normalizeHex(it) }

        val sessionId = Protocol.queryParam(query, "sessionId").orEmpty()
        val fileId = Protocol.queryParam(query, "fileId").orEmpty()
        val token = Protocol.queryParam(query, "token").orEmpty()
        if (sessionId.isEmpty() || fileId.isEmpty() || token.isEmpty()) {
            return ServerHttpReply.Text(400, "Bad Request", "Missing parameters")
        }

        val claimResult: Any = lock.withLock {
            val sess = activeSession ?: return@withLock ServerHttpReply.Text(403, "Forbidden", "No active session")
            if (sess.cancelled.get()) return@withLock ServerHttpReply.Text(403, "Forbidden", "Session cancelled")
            if (!TlsPinning.constantTimeEquals(sess.id, sessionId)) return@withLock ServerHttpReply.Text(409, "Conflict", "Blocked by another session")
            if (sess.senderIp != senderIp) return@withLock ServerHttpReply.Text(403, "Forbidden", "Invalid IP address")
            if (sess.boundFingerprint != null && (normClientFp == null || !TlsPinning.constantTimeHexEquals(normClientFp, sess.boundFingerprint))) {
                return@withLock ServerHttpReply.Text(403, "Forbidden", "Client certificate mismatch")
            }
            val slot = sess.files[fileId] ?: return@withLock ServerHttpReply.Text(403, "Forbidden", "Unknown file id")
            if (!TlsPinning.constantTimeEquals(slot.token, token)) return@withLock ServerHttpReply.Text(403, "Forbidden", "Invalid token")
            if (slot.state != FileState.PENDING) return@withLock ServerHttpReply.Text(403, "Forbidden", "Token already used")
            if (sess.activeUploads >= MAX_PARALLEL_UPLOADS) {
                return@withLock ServerHttpReply.Text(503, "Service Unavailable", "Upload slots busy. Try again shortly.")
            }
            slot.state = FileState.UPLOADING
            sess.activeUploads++
            sess.lastProgressMs = System.currentTimeMillis()
            ClaimedFile(
                slot.safeName, slot.mimeType, slot.expectedSize, slot.expectedSha256Hex,
                sess.cancelled, sess.senderAlias, sess.totalFiles, sess.totalBytes, sess.startedNanos,
            )
        }
        if (claimResult is ServerHttpReply) return claimResult
        val claimed = claimResult as ClaimedFile

        if (head.contentLength != null && head.contentLength != claimed.expectedSize) {
            finishFileFailure(sessionId, fileId, null, 0L)
            return ServerHttpReply.Text(400, "Bad Request", "Size mismatch")
        }

        val handle = try {
            sink.createPending(claimed.safeName, claimed.mimeType)
        } catch (_: Exception) {
            finishFileFailure(sessionId, fileId, null, 0L)
            return ServerHttpReply.Text(500, "Internal Server Error", "Failed to create pending file")
        }

        val cancelledAfterClaim = lock.withLock {
            val sess = activeSession
            if (sess == null || sess.id != sessionId || sess.cancelled.get()) {
                true
            } else {
                sess.activeHandles.add(handle)
                sess.files[fileId]?.handle = handle
                false
            }
        }
        if (cancelledAfterClaim) {
            finishFileFailure(sessionId, fileId, handle, 0L)
            return ServerHttpReply.Text(403, "Forbidden", "Session cancelled")
        }

        val digest = MessageDigest.getInstance("SHA-256")
        var fileBytes = 0L
        var lastEmitMs = 0L
        val readResult = try {
            handle.outputStream.use { out ->
                HttpParser.streamBodyToSink(input, head, claimed.expectedSize, claimed.cancelled) { chunk, len ->
                    out.write(chunk, 0, len)
                    digest.update(chunk, 0, len)
                    fileBytes += len
                    val nowMs = System.currentTimeMillis()
                    if (nowMs - lastEmitMs >= 200L) {
                        lastEmitMs = nowMs
                        touchAndSnapshotProgress(sessionId, len.toLong(), claimed.safeName)?.let(onEvent)
                    } else {
                        touchBytesOnly(sessionId, len.toLong())
                    }
                }.also { out.flush() }
            }
        } catch (_: Exception) {
            finishFileFailure(sessionId, fileId, handle, fileBytes)
            return ServerHttpReply.Text(400, "Bad Request", "Incomplete or malformed upload")
        }

        val receivedBytes = when (readResult) {
            is BodyReadResult.Ok -> readResult.bytesRead
            BodyReadResult.TooLarge -> {
                finishFileFailure(sessionId, fileId, handle, fileBytes)
                return ServerHttpReply.Text(400, "Bad Request", "Exceeded declared size")
            }
            BodyReadResult.Cancelled -> {
                finishFileFailure(sessionId, fileId, handle, fileBytes)
                return ServerHttpReply.Text(403, "Forbidden", "Session cancelled")
            }
            BodyReadResult.Malformed -> {
                finishFileFailure(sessionId, fileId, handle, fileBytes)
                return ServerHttpReply.Text(400, "Bad Request", "Incomplete or malformed upload")
            }
        }

        if (receivedBytes != claimed.expectedSize) {
            finishFileFailure(sessionId, fileId, handle, fileBytes)
            return ServerHttpReply.Text(400, "Bad Request", "Size mismatch")
        }

        if (claimed.expectedSha256Hex != null) {
            val actualHex = TlsPinning.bytesToHexUpper(digest.digest())
            if (!TlsPinning.constantTimeHexEquals(actualHex, claimed.expectedSha256Hex)) {
                finishFileFailure(sessionId, fileId, handle, fileBytes)
                return ServerHttpReply.Text(422, "Unprocessable Entity", "Checksum mismatch")
            }
        }

        if (claimed.cancelled.get()) {
            finishFileFailure(sessionId, fileId, handle, fileBytes)
            return ServerHttpReply.Text(403, "Forbidden", "Session cancelled")
        }

        val entry = try {
            handle.commit()
        } catch (_: Exception) {
            finishFileFailure(sessionId, fileId, handle, fileBytes)
            return ServerHttpReply.Text(500, "Internal Server Error", "Failed to save file")
        }

        finishFileSuccess(sessionId, fileId, handle, receivedBytes, entry)
        return ServerHttpReply.Empty(200, "OK")
    }

    fun handleCancel(
        senderIp: String,
        query: String?,
        clientFingerprint: String? = null,
    ): ServerHttpReply {
        val sessionId = Protocol.queryParam(query, "sessionId")
            ?: return ServerHttpReply.Text(400, "Bad Request", "Missing sessionId")

        val normClientFp = clientFingerprint
            ?.takeIf { TlsPinning.isValidSha256Hex(it) }
            ?.let { TlsPinning.normalizeHex(it) }

        val toAbort: List<PendingFileHandle>?
        val senderAlias: String?
        lock.withLock {
            val sess = activeSession
            if (sess == null || !TlsPinning.constantTimeEquals(sess.id, sessionId) || sess.senderIp != senderIp) {
                return ServerHttpReply.Empty(200, "OK")
            }
            if (sess.boundFingerprint != null && (normClientFp == null || !TlsPinning.constantTimeHexEquals(normClientFp, sess.boundFingerprint))) {
                return ServerHttpReply.Text(403, "Forbidden", "Client certificate mismatch")
            }
            sess.cancelled.set(true)
            toAbort = sess.activeHandles.toList()
            sess.activeHandles.clear()
            senderAlias = sess.senderAlias
            activeSession = null
            watchdogTask?.cancel(false)
            watchdogTask = null
            slotAvailable.signalAll()
        }

        toAbort?.forEach { runCatching { it.abort() } }
        onEvent(ReceiveEvent.SessionFinished("Transfer from $senderAlias cancelled.", isError = false))
        return ServerHttpReply.Empty(200, "OK")
    }

    private data class ClaimedFile(
        val safeName: String,
        val mimeType: String,
        val expectedSize: Long,
        val expectedSha256Hex: String?,
        val cancelled: AtomicBoolean,
        val senderAlias: String,
        val totalFiles: Int,
        val totalBytes: Long,
        val startedNanos: Long,
    )

    private fun touchBytesOnly(sessionId: String, delta: Long) {
        lock.withLock {
            val sess = activeSession ?: return
            if (sess.id != sessionId) return
            sess.bytesInFlight += delta
            sess.lastProgressMs = System.currentTimeMillis()
        }
    }

    private fun touchAndSnapshotProgress(sessionId: String, delta: Long, label: String): ReceiveEvent.Progress? =
        lock.withLock {
            val sess = activeSession ?: return null
            if (sess.id != sessionId) return null
            sess.bytesInFlight += delta
            sess.lastProgressMs = System.currentTimeMillis()
            val elapsedSec = ((System.nanoTime() - sess.startedNanos) / 1_000_000_000.0).coerceAtLeast(0.05)
            ReceiveEvent.Progress(
                senderAlias = sess.senderAlias,
                filesDone = sess.completedFiles,
                filesTotal = sess.totalFiles,
                bytesSent = sess.bytesInFlight,
                bytesTotal = sess.totalBytes,
                bytesPerSec = sess.bytesInFlight / elapsedSec,
                currentFile = label,
            )
        }

    private fun finishFileSuccess(sessionId: String, fileId: String, handle: PendingFileHandle, bytes: Long, entry: ReceivedFileEntry) {
        var finishedMsg: String? = null
        lock.withLock {
            val sess = activeSession ?: return@withLock
            if (sess.id != sessionId) return@withLock
            sess.activeUploads = (sess.activeUploads - 1).coerceAtLeast(0)
            sess.completedFiles++
            sess.bytesCompleted += bytes
            sess.lastProgressMs = System.currentTimeMillis()
            sess.activeHandles.remove(handle)
            sess.files[fileId]?.apply {
                state = FileState.COMPLETED
                this.handle = null
            }
            val done = sess.completedFiles + sess.failedFiles
            if (done >= sess.totalFiles && !sess.finalized) {
                sess.finalized = true
                val word = if (sess.completedFiles == 1) "file" else "files"
                finishedMsg = "Received ${sess.completedFiles} $word (${Protocol.formatBytes(sess.bytesCompleted)}) from ${sess.senderAlias}."
                activeSession = null
                watchdogTask?.cancel(false)
                watchdogTask = null
            }
            slotAvailable.signalAll()
        }
        onEvent(ReceiveEvent.FileReceived(entry))
        finishedMsg?.let { onEvent(ReceiveEvent.SessionFinished(it, isError = false)) }
    }

    private fun finishFileFailure(sessionId: String, fileId: String, handle: PendingFileHandle?, fileBytesWritten: Long) {
        handle?.let { runCatching { it.abort() } }
        var finishedMsg: String? = null
        lock.withLock {
            val sess = activeSession ?: return@withLock
            if (sess.id != sessionId) return@withLock
            sess.activeUploads = (sess.activeUploads - 1).coerceAtLeast(0)
            sess.bytesInFlight = (sess.bytesInFlight - fileBytesWritten).coerceAtLeast(0L)
            sess.failedFiles++
            sess.lastProgressMs = System.currentTimeMillis()
            if (handle != null) sess.activeHandles.remove(handle)
            sess.files[fileId]?.apply {
                state = FileState.FAILED
                this.handle = null
            }
            val done = sess.completedFiles + sess.failedFiles
            if (done >= sess.totalFiles && sess.activeUploads == 0 && !sess.finalized) {
                sess.finalized = true
                finishedMsg = "Transfer interrupted (${sess.completedFiles} saved, ${sess.failedFiles} failed)."
                activeSession = null
                watchdogTask?.cancel(false)
                watchdogTask = null
            }
            slotAvailable.signalAll()
        }
        finishedMsg?.let { onEvent(ReceiveEvent.SessionFinished(it, isError = true)) }
    }

    private fun scheduleWatchdogLocked(sessionId: String) {
        watchdogTask?.cancel(false)
        val period = (idleTimeoutMs / 4).coerceIn(50L, 5000L)
        watchdogTask = watchdog.scheduleAtFixedRate({
            val activeId = lock.withLock { activeSession?.id }
            if (activeId == sessionId) reapIfExpired()
        }, period, period, TimeUnit.MILLISECONDS)
    }

    fun reapIfExpired() {
        val expired: List<PendingFileHandle>?
        val alias: String?
        lock.withLock {
            val sess = activeSession ?: return
            if (System.currentTimeMillis() - sess.lastProgressMs < idleTimeoutMs) return
            sess.cancelled.set(true)
            expired = sess.activeHandles.toList()
            sess.activeHandles.clear()
            alias = sess.senderAlias
            activeSession = null
            watchdogTask?.cancel(false)
            watchdogTask = null
            slotAvailable.signalAll()
        }
        expired?.forEach { runCatching { it.abort() } }
        onEvent(ReceiveEvent.SessionFinished("Transfer from $alias timed out.", isError = true))
    }

    private fun isRateLimitedLocked(ip: String, nowMs: Long): Boolean {
        perIpAttempts.entries.removeAll { (_, b) -> !b.isLocked(nowMs) && nowMs - b.windowStartMs >= PIN_LOCKOUT_MS }
        return globalAttempts.isLocked(nowMs) || perIpAttempts[ip]?.isLocked(nowMs) == true
    }

    private fun randomHex(bytes: Int): String {
        val buf = ByteArray(bytes)
        rng.nextBytes(buf)
        return TlsPinning.bytesToHexLower(buf)
    }

    companion object {
        const val MAX_PREPARE_BODY_BYTES = 4L * 1024L * 1024L
        const val MAX_FILES_PER_SESSION = 2000
        const val MAX_PARALLEL_UPLOADS = 3
        const val DISK_SAFETY_RESERVE_BYTES = 256L * 1024L * 1024L
        const val SESSION_IDLE_TIMEOUT_MS = 60_000L
        const val PIN_MAX_PER_IP = 5
        const val PIN_MAX_GLOBAL = 15
        const val PIN_LOCKOUT_MS = 300_000L
    }
}
