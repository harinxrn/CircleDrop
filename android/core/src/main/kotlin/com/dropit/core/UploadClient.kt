package com.dropit.core

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import java.io.Closeable
import java.io.IOException
import java.io.InputStream
import java.net.InetAddress
import java.net.Socket
import java.net.URL
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import javax.net.ssl.HostnameVerifier
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLSocketFactory

class HttpStatusException(val code: Int, val bodyHint: String) :
    Exception(Protocol.messageForHttpStatus(code, bodyHint))

data class UploadSource(
    val fileName: String,
    val size: Long,
    val mimeType: String,
    val openStream: () -> InputStream,
    val cleanup: () -> Unit = {},
)

enum class OutgoingFileStatus { WAITING, SENDING, DONE, FAILED }

data class OutgoingFileState(
    val fileId: String,
    val fileName: String,
    val size: Long,
    val bytesSent: Long,
    val status: OutgoingFileStatus,
)

data class UploadProgress(
    val filesDone: Int,
    val filesTotal: Int,
    val bytesSent: Long,
    val bytesTotal: Long,
    val bytesPerSec: Double,
    val currentLabel: String,
    val fileStates: List<OutgoingFileState> = emptyList(),
)

class TransferCancelController(
    private val onCancelSession: (String) -> Unit = {},
) {
    private val cancelled = AtomicBoolean(false)
    private val cancelSent = AtomicBoolean(false)
    private val sessionId = AtomicReference<String?>(null)
    private val activeSockets = ConcurrentHashMap.newKeySet<Socket>()
    private val activeConnections = ConcurrentHashMap.newKeySet<HttpsURLConnection>()
    private val activeStreams = ConcurrentHashMap.newKeySet<Closeable>()

    fun isCancelled(): Boolean = cancelled.get()

    fun setSessionId(id: String) {
        sessionId.set(id)
        if (cancelled.get()) sendCancelOnce(id)
    }

    fun registerSocket(socket: Socket) {
        activeSockets.add(socket)
        if (cancelled.get()) runCatching { socket.close() }
    }

    fun unregisterSocket(socket: Socket) {
        activeSockets.remove(socket)
    }

    fun registerConnection(conn: HttpsURLConnection) {
        activeConnections.add(conn)
        if (cancelled.get()) runCatching { conn.disconnect() }
    }

    fun unregisterConnection(conn: HttpsURLConnection) {
        activeConnections.remove(conn)
    }

    fun registerStream(stream: Closeable) {
        activeStreams.add(stream)
        if (cancelled.get()) runCatching { stream.close() }
    }

    fun unregisterStream(stream: Closeable) {
        activeStreams.remove(stream)
    }

    fun cancel() {
        cancelled.set(true)
        abortActiveIo()
        sessionId.get()?.let { sendCancelOnce(it) }
    }

    fun abortActiveIo() {
        for (s in activeSockets) runCatching { s.close() }
        for (c in activeConnections) runCatching { c.disconnect() }
        for (st in activeStreams) runCatching { st.close() }
    }

    fun sendCancelOnce(id: String? = sessionId.get()) {
        val target = id ?: return
        if (cancelSent.compareAndSet(false, true)) onCancelSession(target)
    }
}

private class TrackingSslSocketFactory(
    private val delegate: SSLSocketFactory,
    private val controller: TransferCancelController,
) : SSLSocketFactory() {
    override fun getDefaultCipherSuites(): Array<String> = delegate.defaultCipherSuites
    override fun getSupportedCipherSuites(): Array<String> = delegate.supportedCipherSuites
    private fun track(socket: Socket): Socket = socket.also(controller::registerSocket)
    override fun createSocket(): Socket = track(delegate.createSocket())
    override fun createSocket(s: Socket?, host: String?, port: Int, autoClose: Boolean): Socket = track(delegate.createSocket(s, host, port, autoClose))
    override fun createSocket(host: String?, port: Int): Socket = track(delegate.createSocket(host, port))
    override fun createSocket(host: String?, port: Int, localHost: InetAddress?, localPort: Int): Socket = track(delegate.createSocket(host, port, localHost, localPort))
    override fun createSocket(host: InetAddress?, port: Int): Socket = track(delegate.createSocket(host, port))
    override fun createSocket(address: InetAddress?, port: Int, localAddress: InetAddress?, localPort: Int): Socket = track(delegate.createSocket(address, port, localAddress, localPort))
}

sealed class SendOutcome {
    data class Completed(val filesTotal: Int, val bytesTotal: Long) : SendOutcome()
    data class Cancelled(val filesCompleted: Int, val filesTotal: Int) : SendOutcome()
    data class Failed(val error: Throwable) : SendOutcome()
}

object UploadClient {
    private const val MAX_PARALLEL = 3
    private const val STREAM_BUFFER_BYTES = 64 * 1024

    suspend fun sendFiles(
        device: PairedDevice,
        senderAlias: String,
        senderModel: String,
        pin: String,
        files: List<UploadSource>,
        controller: TransferCancelController = TransferCancelController(),
        senderIdentity: DeviceCertIdentity? = null,
        onProgress: (UploadProgress) -> Unit,
    ): SendOutcome = withContext(Dispatchers.IO) {
        if (files.isEmpty()) return@withContext SendOutcome.Completed(0, 0L)

        val baseSslFactory = senderIdentity?.createClientSocketFactory(device.fingerprint)
            ?: TlsPinning.pinnedSocketFactory(device.fingerprint)
        val trackedSslFactory = TrackingSslSocketFactory(baseSslFactory, controller)
        val verifier = TlsPinning.ipBoundHostnameVerifier(device.ip)
        val specs = files.mapIndexed { idx, f -> OutgoingFileSpec("f$idx", f.fileName, f.size, f.mimeType) }
        val totalBytes = files.sumOf { it.size }
        val totalFiles = files.size
        val filesDone = AtomicInteger(0)
        val sessionIdRef = AtomicReference<String?>(null)
        val remoteCancelSent = AtomicBoolean(false)

        fun sendCancelRemoteOnce(sid: String?) {
            val target = sid ?: return
            if (remoteCancelSent.compareAndSet(false, true)) {
                runCatching { cancelSession(device, target, baseSslFactory, verifier) }
            }
        }

        try {
            if (controller.isCancelled()) return@withContext SendOutcome.Cancelled(0, totalFiles)

            val prepBody = Protocol.buildPrepareUploadJson(senderAlias, senderModel, specs)
            val prepPath = if (device.isMutualTls && senderIdentity != null && pin.isEmpty()) {
                Protocol.PATH_PREPARE_UPLOAD
            } else {
                "${Protocol.PATH_PREPARE_UPLOAD}?pin=${Protocol.urlEncode(pin)}"
            }
            val prepResp = postJson(
                device.ip, device.port,
                prepPath,
                prepBody, trackedSslFactory, verifier, controller,
            )
            if (controller.isCancelled()) return@withContext SendOutcome.Cancelled(0, totalFiles)
            if (prepResp.first == 204) return@withContext SendOutcome.Completed(totalFiles, totalBytes)
            if (prepResp.first !in 200..299) throw HttpStatusException(prepResp.first, prepResp.second)

            val session = Protocol.parsePrepareResponse(prepResp.second)
            sessionIdRef.set(session.sessionId)
            controller.setSessionId(session.sessionId)

            if (controller.isCancelled()) {
                withContext(NonCancellable) { sendCancelRemoteOnce(session.sessionId) }
                return@withContext SendOutcome.Cancelled(0, totalFiles)
            }

            val bytesSent = AtomicLong(0L)
            val firstError = AtomicReference<Throwable?>(null)
            val semaphore = Semaphore(MAX_PARALLEL)
            val startNanos = System.nanoTime()
            val lastReportMs = AtomicLong(0L)
            val perFileBytes = Array(totalFiles) { AtomicLong(0L) }
            val perFileStatus = Array(totalFiles) { AtomicReference(OutgoingFileStatus.WAITING) }

            fun snapshotFileStates(): List<OutgoingFileState> =
                files.mapIndexed { idx, f ->
                    OutgoingFileState(
                        fileId = "f$idx",
                        fileName = f.fileName,
                        size = f.size,
                        bytesSent = perFileBytes[idx].get(),
                        status = perFileStatus[idx].get(),
                    )
                }

            fun emitProgress(label: String, force: Boolean = false) {
                if (controller.isCancelled()) return
                val nowMs = System.currentTimeMillis()
                val prev = lastReportMs.get()
                if (!force && nowMs - prev < 150L) return
                lastReportMs.compareAndSet(prev, nowMs)
                val elapsedSec = ((System.nanoTime() - startNanos) / 1_000_000_000.0).coerceAtLeast(0.05)
                val sent = bytesSent.get()
                onProgress(
                    UploadProgress(
                        filesDone = filesDone.get(),
                        filesTotal = totalFiles,
                        bytesSent = sent,
                        bytesTotal = totalBytes,
                        bytesPerSec = sent / elapsedSec,
                        currentLabel = label,
                        fileStates = snapshotFileStates(),
                    ),
                )
            }

            emitProgress("Sending...", force = true)

            coroutineScope {
                val jobs = files.mapIndexed { idx, file ->
                    val id = "f$idx"
                    val token = session.fileTokens[id] ?: error("Server did not return upload token")
                    launch {
                        semaphore.withPermit {
                            if (controller.isCancelled() || firstError.get() != null) return@withPermit
                            perFileStatus[idx].set(OutgoingFileStatus.SENDING)
                            emitProgress(file.fileName, force = true)
                            try {
                                uploadSingle(device, session.sessionId, id, token, file, trackedSslFactory, verifier, controller) { n ->
                                    perFileBytes[idx].addAndGet(n)
                                    bytesSent.addAndGet(n)
                                    emitProgress(file.fileName)
                                }
                                if (!controller.isCancelled()) {
                                    perFileStatus[idx].set(OutgoingFileStatus.DONE)
                                    filesDone.incrementAndGet()
                                    emitProgress(file.fileName, force = true)
                                }
                            } catch (e: CancellationException) {
                                throw e
                            } catch (e: Throwable) {
                                if (controller.isCancelled()) throw CancellationException("Transfer cancelled", e)
                                perFileStatus[idx].set(OutgoingFileStatus.FAILED)
                                emitProgress(file.fileName, force = true)
                                firstError.compareAndSet(null, e)
                                controller.abortActiveIo()
                                throw e
                            }
                        }
                    }
                }
                jobs.joinAll()
            }

            if (controller.isCancelled()) {
                withContext(NonCancellable) { sendCancelRemoteOnce(sessionIdRef.get()) }
                return@withContext SendOutcome.Cancelled(filesDone.get(), totalFiles)
            }
            firstError.get()?.let { throw it }
            SendOutcome.Completed(totalFiles, totalBytes)
        } catch (_: CancellationException) {
            controller.cancel()
            withContext(NonCancellable) { sendCancelRemoteOnce(sessionIdRef.get()) }
            SendOutcome.Cancelled(filesDone.get(), totalFiles)
        } catch (e: Throwable) {
            if (controller.isCancelled()) {
                withContext(NonCancellable) { sendCancelRemoteOnce(sessionIdRef.get()) }
                SendOutcome.Cancelled(filesDone.get(), totalFiles)
            } else {
                withContext(NonCancellable) { sendCancelRemoteOnce(sessionIdRef.get()) }
                SendOutcome.Failed(e)
            }
        } finally {
            files.forEach { runCatching { it.cleanup() } }
        }
    }

    private suspend fun uploadSingle(
        device: PairedDevice,
        sessionId: String,
        fileId: String,
        token: String,
        file: UploadSource,
        sslFactory: SSLSocketFactory,
        verifier: HostnameVerifier,
        controller: TransferCancelController,
        onBytes: (Long) -> Unit,
    ) {
        if (controller.isCancelled()) throw CancellationException("Transfer cancelled")
        val qs = "sessionId=${Protocol.urlEncode(sessionId)}&fileId=${Protocol.urlEncode(fileId)}&token=${Protocol.urlEncode(token)}"
        val url = URL("https://${device.ip}:${device.port}${Protocol.PATH_UPLOAD}?$qs")
        val conn = (url.openConnection() as HttpsURLConnection).apply {
            requestMethod = "POST"
            doOutput = true
            connectTimeout = 5000
            readTimeout = 30000
            setFixedLengthStreamingMode(file.size)
            setRequestProperty("Content-Type", file.mimeType)
            this.sslSocketFactory = sslFactory
            hostnameVerifier = verifier
        }
        controller.registerConnection(conn)
        try {
            val input = file.openStream()
            controller.registerStream(input)
            try {
                val out = conn.outputStream
                controller.registerStream(out)
                try {
                    val buf = ByteArray(STREAM_BUFFER_BYTES)
                    var written = 0L
                    while (true) {
                        if (controller.isCancelled()) throw CancellationException("Transfer cancelled")
                        currentCoroutineContext().ensureActive()
                        val n = input.read(buf)
                        if (n < 0) break
                        if (n == 0) continue
                        if (controller.isCancelled()) throw CancellationException("Transfer cancelled")
                        out.write(buf, 0, n)
                        written += n
                        onBytes(n.toLong())
                    }
                    if (controller.isCancelled()) throw CancellationException("Transfer cancelled")
                    if (written != file.size) error("File size changed while reading ${file.fileName}")
                    out.flush()
                } finally {
                    controller.unregisterStream(out)
                    runCatching { out.close() }
                }
            } finally {
                controller.unregisterStream(input)
                runCatching { input.close() }
            }
            if (controller.isCancelled()) throw CancellationException("Transfer cancelled")
            val code = conn.responseCode
            if (code !in 200..299) {
                val errBody = runCatching { HttpParser.readBoundedUtf8(conn.errorStream, conn.contentLengthLong) }.getOrDefault("")
                throw HttpStatusException(code, errBody)
            }
        } catch (e: IOException) {
            if (controller.isCancelled()) throw CancellationException("Transfer cancelled", e)
            throw e
        } finally {
            controller.unregisterConnection(conn)
            runCatching { conn.disconnect() }
        }
    }

    fun cancelSession(device: PairedDevice, sessionId: String, sslFactory: SSLSocketFactory, verifier: HostnameVerifier) {
        val qs = "sessionId=${Protocol.urlEncode(sessionId)}"
        val url = URL("https://${device.ip}:${device.port}${Protocol.PATH_CANCEL}?$qs")
        val conn = (url.openConnection() as HttpsURLConnection).apply {
            requestMethod = "POST"
            doOutput = false
            connectTimeout = 2500
            readTimeout = 2500
            this.sslSocketFactory = sslFactory
            hostnameVerifier = verifier
        }
        try {
            conn.responseCode
        } finally {
            runCatching { conn.disconnect() }
        }
    }

    private fun postJson(
        host: String,
        port: Int,
        pathAndQuery: String,
        body: String,
        sslFactory: SSLSocketFactory,
        verifier: HostnameVerifier,
        controller: TransferCancelController,
    ): Pair<Int, String> {
        val payload = body.toByteArray(Charsets.UTF_8)
        val url = URL("https://$host:$port$pathAndQuery")
        val conn = (url.openConnection() as HttpsURLConnection).apply {
            requestMethod = "POST"
            doOutput = true
            connectTimeout = 5000
            readTimeout = 15000
            setFixedLengthStreamingMode(payload.size)
            setRequestProperty("Content-Type", "application/json")
            this.sslSocketFactory = sslFactory
            hostnameVerifier = verifier
        }
        controller.registerConnection(conn)
        try {
            val out = conn.outputStream
            controller.registerStream(out)
            try {
                out.write(payload)
                out.flush()
            } finally {
                controller.unregisterStream(out)
                runCatching { out.close() }
            }
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val respBody = HttpParser.readBoundedUtf8(stream, conn.contentLengthLong)
            return code to respBody
        } catch (e: IOException) {
            if (controller.isCancelled()) throw CancellationException("Transfer cancelled", e)
            throw e
        } finally {
            controller.unregisterConnection(conn)
            runCatching { conn.disconnect() }
        }
    }
}
