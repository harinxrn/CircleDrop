package com.dropit.core

import android.content.Context
import android.net.wifi.WifiManager
import android.util.Log
import java.net.DatagramPacket
import java.net.HttpURLConnection
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.MulticastSocket
import java.net.NetworkInterface
import java.net.SocketTimeoutException
import java.net.URL
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import javax.net.ssl.HttpsURLConnection

class LocalSendDiscovery(
    private val context: Context,
    private val port: Int,
    private val ownFingerprint: String,
    private val deviceModel: String,
    private val deviceType: String,
    private val aliasProvider: () -> String,
    private val onPeerDiscovered: (DiscoveredDevice) -> Unit = {},
) {
    private val running = AtomicBoolean(false)
    private val replyExec = ThreadPoolExecutor(
        1, 1, 0L, TimeUnit.MILLISECONDS,
        ArrayBlockingQueue(MAX_QUEUED_JOBS),
        { r -> Thread(r, "dropit-reply").apply { isDaemon = true } },
        ThreadPoolExecutor.DiscardPolicy(),
    )
    // Dedicated bounded executor so a slow POST /register timeout never stalls announceNow().
    private val announceExec = ThreadPoolExecutor(
        1, 1, 0L, TimeUnit.MILLISECONDS,
        ArrayBlockingQueue(MAX_QUEUED_JOBS),
        { r -> Thread(r, "dropit-announce").apply { isDaemon = true } },
        ThreadPoolExecutor.DiscardPolicy(),
    )
    private val guard = DiscoveryGuard()
    private var multicastLock: WifiManager.MulticastLock? = null
    private var socket: MulticastSocket? = null
    private var recvThread: Thread? = null

    fun start() {
        if (!running.compareAndSet(false, true)) return
        val wifi = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
        val lock = wifi.createMulticastLock("dropit_discovery").apply {
            setReferenceCounted(false)
            acquire()
        }
        multicastLock = lock

        val group = InetAddress.getByName(Protocol.MULTICAST_ADDR)
        val groupAddr = InetSocketAddress(group, port)
        val ms = MulticastSocket(port).apply {
            reuseAddress = true
            timeToLive = 1
            soTimeout = 1000
        }
        for (nif in activeIpv4Interfaces()) {
            runCatching { ms.joinGroup(groupAddr, nif) }
        }
        socket = ms

        Thread({ sendAnnouncementBurst(ms, group) }, "dropit-burst").apply {
            isDaemon = true
            start()
        }

        // Passive IGMP membership keep-alive (no app-level multicast spam) so idle TV
        // Wi-Fi chips do not silently stop receiving Search announcements.
        Thread({
            val addr = InetSocketAddress(group, port)
            while (running.get()) {
                try {
                    Thread.sleep(20_000L)
                } catch (_: InterruptedException) {
                    break
                }
                if (!running.get()) break
                multicastLock?.let { if (!it.isHeld) runCatching { it.acquire() } }
                for (nif in activeIpv4Interfaces()) {
                    runCatching { ms.joinGroup(addr, nif) }
                }
            }
        }, "dropit-igmp").apply {
            isDaemon = true
            start()
        }

        recvThread = Thread({
            val buf = ByteArray(4096)
            while (running.get()) {
                try {
                    val pkt = DatagramPacket(buf, buf.size)
                    ms.receive(pkt)
                    val ip = pkt.address?.hostAddress ?: continue
                    val json = String(pkt.data, pkt.offset, pkt.length, Charsets.UTF_8)
                    val dev = Protocol.parseAnnouncement(json, ip, ownFingerprint, httpsOnly = true) ?: continue
                    val normalized = guard.recordPeer(dev)
                    Log.i(
                        TAG,
                        "peer fp=${TlsPinning.first8(normalized.fingerprint)} src=multicast announce=${normalized.announce} cdPair=${normalized.supportsAcceptPair}",
                    )
                    onPeerDiscovered(normalized)
                    if (!normalized.announce) continue
                    if (!guard.shouldReply(normalized.ip)) continue

                    // Send immediate non-looping multicast reply (announce=false) on announceExec
                    // so a slow HTTPS POST /register timeout on replyExec NEVER delays discovery.
                    runCatching {
                        announceExec.execute {
                            runCatching { sendMulticastOnAll(ms, group, announce = false) }
                        }
                    }
                    runCatching {
                        replyExec.execute {
                            try {
                                val t0 = System.currentTimeMillis()
                                val ok = sendRegisterReply(normalized.ip, normalized.port, normalized.protocol, normalized.fingerprint)
                                val elapsed = System.currentTimeMillis() - t0
                                Log.i(
                                    TAG,
                                    "reply register to=${TlsPinning.first8(normalized.fingerprint)} ok=$ok elapsedMs=$elapsed",
                                )
                            } catch (e: Exception) {
                                Log.w(TAG, "reply worker error: ${LogRedactor.safeExceptionLabel(e)}")
                            }
                        }
                    }
                } catch (_: SocketTimeoutException) {
                    // Check running flag.
                } catch (e: Exception) {
                    if (!running.get()) break
                    Log.w(TAG, "multicast recv error: ${LogRedactor.safeExceptionLabel(e)}")
                }
            }
        }, "dropit-mcast").apply {
            isDaemon = true
            start()
        }
    }

    fun announceNow() {
        val ms = socket ?: return
        val group = runCatching { InetAddress.getByName(Protocol.MULTICAST_ADDR) }.getOrNull() ?: return
        if (!running.get()) return
        runCatching {
            announceExec.execute {
                try {
                    // Re-acquire MulticastLock and refresh IGMP group membership so idle TV
                    // Wi-Fi power-save or router IGMP expiry cannot leave discovery deaf.
                    multicastLock?.let { if (!it.isHeld) runCatching { it.acquire() } }
                    val groupAddr = InetSocketAddress(group, port)
                    for (nif in activeIpv4Interfaces()) {
                        runCatching { ms.joinGroup(groupAddr, nif) }
                    }
                    // Send a short two-packet burst so Wi-Fi packet loss never forces a second search.
                    sendMulticastOnAll(ms, group, announce = true)
                    runCatching { Thread.sleep(160L) }
                    if (running.get()) {
                        sendMulticastOnAll(ms, group, announce = true)
                    }
                    Log.i(TAG, "announce burst sent self=${TlsPinning.first8(ownFingerprint)}")
                } catch (e: Exception) {
                    Log.w(TAG, "announceNow error: ${LogRedactor.safeExceptionLabel(e)}")
                }
            }
        }
    }

    fun discoveredPeers(): List<DiscoveredDevice> = guard.snapshot()

    fun stop() {
        if (!running.compareAndSet(true, false)) return
        runCatching { socket?.close() }
        announceExec.shutdownNow()
        replyExec.shutdownNow()
        multicastLock?.let { if (it.isHeld) runCatching { it.release() } }
        multicastLock = null
    }

    private fun sendAnnouncementBurst(ms: MulticastSocket, group: InetAddress) {
        val gaps = longArrayOf(0L, 300L, 800L)
        for (gap in gaps) {
            if (!running.get()) return
            if (gap > 0L) {
                runCatching { Thread.sleep(gap) }
                if (!running.get()) return
            }
            sendMulticastOnAll(ms, group, announce = true)
        }
    }

    private fun sendMulticastOnAll(ms: MulticastSocket, group: InetAddress, announce: Boolean) {
        val payload = Protocol.buildAnnouncementJson(
            alias = aliasProvider(),
            fingerprint = ownFingerprint,
            port = port,
            deviceModel = deviceModel,
            deviceType = deviceType,
            announce = announce,
        ).toByteArray(Charsets.UTF_8)

        val ifaces = activeIpv4Interfaces()
        synchronized(ms) {
            if (ifaces.isEmpty()) {
                runCatching { ms.send(DatagramPacket(payload, payload.size, group, port)) }
                return
            }
            for (nif in ifaces) {
                runCatching {
                    ms.networkInterface = nif
                    ms.send(DatagramPacket(payload, payload.size, group, port))
                }
            }
        }
    }

    private fun sendRegisterReply(ip: String, peerPort: Int, protocol: String, peerFingerprint: String): Boolean {
        if (!protocol.equals("https", ignoreCase = true)) return false
        if (!TlsPinning.isValidSha256Hex(peerFingerprint)) return false
        val body = Protocol.buildRegisterJson(
            alias = aliasProvider(),
            fingerprint = ownFingerprint,
            port = port,
            deviceModel = deviceModel,
            deviceType = deviceType,
        ).toByteArray(Charsets.UTF_8)
        var conn: HttpsURLConnection? = null
        return try {
            val url = URL("https://$ip:$peerPort${Protocol.PATH_REGISTER}")
            conn = (url.openConnection() as HttpsURLConnection).apply {
                requestMethod = "POST"
                doOutput = true
                connectTimeout = 2500
                readTimeout = 2500
                setFixedLengthStreamingMode(body.size)
                setRequestProperty("Content-Type", "application/json")
                sslSocketFactory = TlsPinning.pinnedSocketFactory(peerFingerprint)
                hostnameVerifier = TlsPinning.ipBoundHostnameVerifier(ip)
            }
            conn.outputStream.use { it.write(body) }
            conn.responseCode in 200..299
        } catch (_: Exception) {
            false
        } finally {
            conn?.disconnect()
        }
    }

    companion object {
        private const val TAG = "DropIT-Discovery"
        private const val MAX_QUEUED_JOBS = 16

        fun activeIpv4Interfaces(): List<NetworkInterface> {
            val out = ArrayList<NetworkInterface>()
            val all = runCatching { NetworkInterface.getNetworkInterfaces() }.getOrNull() ?: return out
            while (all.hasMoreElements()) {
                val nif = all.nextElement()
                if (!runCatching { nif.isUp && !nif.isLoopback }.getOrDefault(false)) continue
                val hasIpv4 = nif.inetAddresses.asSequence().any {
                    it is Inet4Address && !it.isLoopbackAddress && !it.isLinkLocalAddress
                }
                if (hasIpv4) out.add(nif)
            }
            return out
        }

        fun primaryLocalIpv4(): String =
            activeIpv4Interfaces()
                .flatMap { it.inetAddresses.asSequence().toList() }
                .filterIsInstance<Inet4Address>()
                .firstOrNull { !it.isLoopbackAddress && !it.isLinkLocalAddress }
                ?.hostAddress ?: "0.0.0.0"
    }
}
