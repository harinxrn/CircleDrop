package com.dropit.core

import android.util.Log
import java.io.BufferedInputStream
import java.net.InetSocketAddress
import java.net.SocketTimeoutException
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import javax.net.ssl.SSLServerSocket
import javax.net.ssl.SSLSocket

class LocalSendServer(
    private val identity: DeviceCertIdentity,
    private val port: Int,
    private val deviceModel: String,
    private val deviceType: String,
    private val aliasProvider: () -> String,
    private val transfers: TransferManager,
    private val onPeerRegistered: (DiscoveredDevice) -> Unit = {},
    private val pairingManager: PairingManager? = null,
    private val clipboardHandler: ClipboardHandler? = null,
) {
    private val running = AtomicBoolean(false)
    private val limiter = ConnectionLimiter(MAX_TOTAL_CONNS, MAX_CONCURRENT_PER_IP)
    private val workers = ThreadPoolExecutor(
        MAX_WORKERS,
        MAX_WORKERS,
        0L,
        TimeUnit.MILLISECONDS,
        ArrayBlockingQueue(MAX_PENDING_QUEUE),
        { r -> Thread(r, "dropit-http").apply { isDaemon = true } },
        ThreadPoolExecutor.AbortPolicy(),
    )
    private var serverSocket: SSLServerSocket? = null
    private var acceptThread: Thread? = null

    fun start() {
        if (!running.compareAndSet(false, true)) return
        val factory = identity.createServerSocketFactory()
        val ss = (factory.createServerSocket() as SSLServerSocket).apply {
            reuseAddress = true
            wantClientAuth = true
            enabledProtocols = supportedProtocols.filter {
                it == "TLSv1.2" || it == "TLSv1.3"
            }.toTypedArray().ifEmpty { enabledProtocols }
            bind(InetSocketAddress("0.0.0.0", port), 16)
        }
        serverSocket = ss
        acceptThread = Thread({
            while (running.get()) {
                val client = try {
                    ss.accept() as SSLSocket
                } catch (_: Exception) {
                    if (!running.get()) break
                    continue
                }
                val peerIp = client.inetAddress?.hostAddress ?: "unknown"
                if (!limiter.tryAcquire(peerIp)) {
                    runCatching { client.close() }
                    continue
                }
                try {
                    workers.execute {
                        try {
                            handleClient(client, peerIp)
                        } finally {
                            limiter.release(peerIp)
                        }
                    }
                } catch (_: Exception) {
                    limiter.release(peerIp)
                    runCatching { client.close() }
                }
            }
        }, "dropit-accept").apply {
            isDaemon = true
            start()
        }
    }

    fun stop() {
        if (!running.compareAndSet(true, false)) return
        runCatching { serverSocket?.close() }
        workers.shutdownNow()
    }

    private fun handleClient(socket: SSLSocket, peerIp: String) {
        socket.use { s ->
            val out = s.outputStream
            try {
                // Enforce a short total deadline across TLS handshake + HTTP request headers.
                val startNs = System.nanoTime()
                s.soTimeout = HEADER_DEADLINE_MS.toInt()
                s.startHandshake()
                val elapsedMs = (System.nanoTime() - startNs) / 1_000_000L
                val remainingMs = HEADER_DEADLINE_MS - elapsedMs
                if (remainingMs <= 0L) {
                    throw SocketTimeoutException("Header deadline exceeded during handshake")
                }
                val deadlineStream = DeadlineInputStream(s.inputStream, s, remainingMs)
                val input = BufferedInputStream(deadlineStream, 8 * 1024)
                val head = HttpParser.readRequestHead(input)
                // Headers completed within deadline; restore normal idle read timeout for uploads.
                deadlineStream.clearDeadline(SOCKET_READ_TIMEOUT_MS)

                // Extract peer certificate SHA-256 directly from the live TLS session on every request.
                val clientFingerprint = runCatching {
                    s.session.peerCertificates.firstOrNull()?.encoded?.let { TlsPinning.sha256HexUpper(it) }
                }.getOrNull()

                val reply = when {
                    head.method == "GET" && head.path == Protocol.PATH_INFO ->
                        ServerHttpReply.Json(200, "OK", Protocol.buildInfoJson(aliasProvider(), identity.fingerprint, deviceModel, deviceType, supportsClipboard = clipboardHandler != null))
                    head.method == "POST" && head.path == Protocol.PATH_REGISTER -> {
                        val body = HttpParser.readBodyBytes(input, head, MAX_REGISTER_BODY_BYTES)
                        val req = Protocol.parseRegisterRequest(String(body, Charsets.UTF_8))
                        if (req == null) {
                            ServerHttpReply.Text(400, "Bad Request", "Invalid JSON")
                        } else {
                            if (TlsPinning.isValidSha256Hex(req.fingerprint) &&
                                !TlsPinning.constantTimeHexEquals(req.fingerprint, identity.fingerprint)
                            ) {
                                Log.i(
                                    "DropIT-Server",
                                    "peer fp=${TlsPinning.first8(req.fingerprint)} src=register cdPair=${req.supportsAcceptPair}",
                                )
                                runCatching {
                                    onPeerRegistered(
                                        DiscoveredDevice(
                                            ip = peerIp,
                                            port = req.port,
                                            alias = req.alias,
                                            deviceType = req.deviceType ?: "desktop",
                                            fingerprint = TlsPinning.normalizeHex(req.fingerprint),
                                            protocol = req.protocol.lowercase(),
                                            announce = false,
                                            supportsAcceptPair = req.supportsAcceptPair,
                                        ),
                                    )
                                }
                            }
                            ServerHttpReply.Json(200, "OK", Protocol.buildInfoJson(aliasProvider(), identity.fingerprint, deviceModel, deviceType, supportsClipboard = clipboardHandler != null))
                        }
                    }
                    head.method == "POST" && head.path == Protocol.PATH_PAIR_START -> {
                        val pm = pairingManager ?: return@use HttpParser.writeText(out, 404, "Not Found", "Pairing unsupported")
                        val body = HttpParser.readBodyBytes(input, head, MAX_PAIR_BODY_BYTES)
                        pm.handleStart(peerIp, clientFingerprint, body)
                    }
                    head.method == "POST" && head.path == Protocol.PATH_PAIR_REVEAL -> {
                        val pm = pairingManager ?: return@use HttpParser.writeText(out, 404, "Not Found", "Pairing unsupported")
                        val body = HttpParser.readBodyBytes(input, head, MAX_PAIR_BODY_BYTES)
                        pm.handleReveal(peerIp, clientFingerprint, body)
                    }
                    head.method == "POST" && head.path == Protocol.PATH_PAIR_CONFIRM -> {
                        val pm = pairingManager ?: return@use HttpParser.writeText(out, 404, "Not Found", "Pairing unsupported")
                        val body = HttpParser.readBodyBytes(input, head, MAX_PAIR_BODY_BYTES)
                        pm.handleConfirm(peerIp, clientFingerprint, body)
                    }
                    head.method == "GET" && head.path == Protocol.PATH_PAIR_STATUS -> {
                        val pm = pairingManager ?: return@use HttpParser.writeText(out, 404, "Not Found", "Pairing unsupported")
                        pm.handleStatus(peerIp, clientFingerprint, head.query)
                    }
                    head.method == "POST" && head.path == Protocol.PATH_CLIPBOARD -> {
                        val ch = clipboardHandler ?: return@use HttpParser.writeText(out, 404, "Not Found", "Clipboard unsupported")
                        val body = HttpParser.readBodyBytes(input, head, Protocol.MAX_CLIPBOARD_BYTES.toLong())
                        ch.handleIncoming(peerIp, clientFingerprint, body)
                    }
                    head.method == "POST" && head.path == Protocol.PATH_PREPARE_UPLOAD -> {
                        Log.i("DropIT-Server", "prepare-upload hasClientCert=${clientFingerprint != null}")
                        val body = HttpParser.readBodyBytes(input, head, TransferManager.MAX_PREPARE_BODY_BYTES)
                        transfers.handlePrepareUpload(peerIp, head.query, body, clientFingerprint)
                    }
                    head.method == "POST" && head.path == Protocol.PATH_UPLOAD ->
                        transfers.handleUpload(peerIp, head.query, head, input, clientFingerprint)
                    head.method == "POST" && head.path == Protocol.PATH_CANCEL ->
                        transfers.handleCancel(peerIp, head.query, clientFingerprint)
                    head.path == Protocol.PATH_INFO || head.path == Protocol.PATH_REGISTER ||
                        head.path == Protocol.PATH_PREPARE_UPLOAD || head.path == Protocol.PATH_UPLOAD ||
                        head.path == Protocol.PATH_CANCEL ||
                        head.path == Protocol.PATH_PAIR_START || head.path == Protocol.PATH_PAIR_REVEAL ||
                        head.path == Protocol.PATH_PAIR_CONFIRM || head.path == Protocol.PATH_PAIR_STATUS ||
                        head.path == Protocol.PATH_CLIPBOARD ->
                        ServerHttpReply.Text(405, "Method Not Allowed", "Method Not Allowed")
                    else -> ServerHttpReply.Text(404, "Not Found", "Not Found")
                }

                when (reply) {
                    is ServerHttpReply.Empty -> HttpParser.writeEmpty(out, reply.status, reply.reason)
                    is ServerHttpReply.Json -> HttpParser.writeJson(out, reply.status, reply.reason, reply.body)
                    is ServerHttpReply.Text -> HttpParser.writeText(out, reply.status, reply.reason, reply.body)
                }
            } catch (e: HttpParseException) {
                Log.w("DropIT-Server", "HTTP parse error: ${e.status} ${e.reason}")
                runCatching { HttpParser.writeText(out, e.status, e.reason, e.reason) }
            } catch (e: Exception) {
                Log.w("DropIT-Server", "TLS/HTTP error: ${LogRedactor.safeExceptionLabel(e)}")
            }
        }
    }

    companion object {
        private const val MAX_WORKERS = 12
        private const val MAX_PENDING_QUEUE = 8
        private const val MAX_TOTAL_CONNS = MAX_WORKERS + MAX_PENDING_QUEUE
        private const val MAX_CONCURRENT_PER_IP = 5
        private const val HEADER_DEADLINE_MS = 6_000L
        private const val SOCKET_READ_TIMEOUT_MS = 30_000
        private const val MAX_REGISTER_BODY_BYTES = 64L * 1024L
        private const val MAX_PAIR_BODY_BYTES = 8L * 1024L
    }
}
