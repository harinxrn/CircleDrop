package com.dropit.sender

import android.content.Context
import android.net.wifi.WifiManager
import android.os.Build
import com.dropit.core.DiscoveredDevice
import com.dropit.core.FingerprintMismatchException
import com.dropit.core.HttpParser
import com.dropit.core.PairedDevice
import com.dropit.core.Protocol
import com.dropit.core.TlsPinning
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.net.DatagramPacket
import java.net.InetAddress
import java.net.MulticastSocket
import java.net.SocketTimeoutException
import java.net.URL
import java.security.SecureRandom
import javax.net.ssl.HttpsURLConnection

/**
 * Finds the DropIT laptop without running any server on the phone:
 * 1. Tries last-known IP via pinned HTTPS GET /info (when paired).
 * 2. Sends a LocalSend v2 multicast announcement on 224.0.0.167:53317 while holding
 *    a WifiManager.MulticastLock (released immediately in `finally`) and listens for
 *    announcements or `announce: false` multicast fallback replies from DropIT.
 */
object DiscoveryClient {
    /**
     * Checks the paired laptop at its last-known IP using strict SHA-256 pinning.
     * Throws [FingerprintMismatchException] if the certificate changed (zero HTTP bytes sent).
     * Returns updated alias if reachable, or null if unreachable.
     */
    suspend fun probePairedDevice(device: PairedDevice, timeoutMs: Int = 2000): String? =
        withContext(Dispatchers.IO) {
            var conn: HttpsURLConnection? = null
            try {
                val url = URL("https://${device.ip}:${device.port}${Protocol.PATH_INFO}")
                conn = (url.openConnection() as HttpsURLConnection).apply {
                    requestMethod = "GET"
                    connectTimeout = timeoutMs
                    readTimeout = timeoutMs
                    sslSocketFactory = TlsPinning.pinnedSocketFactory(device.fingerprint)
                    hostnameVerifier = TlsPinning.ipBoundHostnameVerifier(device.ip)
                }
                if (conn.responseCode == 200) {
                    val body = HttpParser.readBoundedUtf8(conn.inputStream, conn.contentLengthLong)
                    Protocol.parseInfoAlias(body) ?: device.alias
                } else {
                    null
                }
            } catch (e: Exception) {
                var cur: Throwable? = e
                while (cur != null) {
                    if (cur is FingerprintMismatchException) throw cur
                    cur = cur.cause
                }
                null
            } finally {
                conn?.disconnect()
            }
        }

    /**
     * Direct pinned /info probe used after Forget so a live forgotten device reappears
     * on the very first Pair search even if a router drops a UDP multicast packet.
     * Strictly keeps certificate verification intact.
     */
    suspend fun probePeerForPairing(
        ip: String,
        port: Int,
        fingerprint: String,
        fallbackAlias: String,
        timeoutMs: Int = 1200,
    ): DiscoveredDevice? = withContext(Dispatchers.IO) {
        var conn: HttpsURLConnection? = null
        try {
            val url = URL("https://$ip:$port${Protocol.PATH_INFO}")
            conn = (url.openConnection() as HttpsURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = timeoutMs
                readTimeout = timeoutMs
                sslSocketFactory = TlsPinning.pinnedSocketFactory(fingerprint)
                hostnameVerifier = TlsPinning.ipBoundHostnameVerifier(ip)
            }
            if (conn.responseCode == 200) {
                val body = HttpParser.readBoundedUtf8(conn.inputStream, conn.contentLengthLong)
                DiscoveredDevice(
                    ip = ip,
                    port = port,
                    alias = Protocol.parseInfoAlias(body) ?: fallbackAlias,
                    deviceType = "desktop",
                    fingerprint = TlsPinning.normalizeHex(fingerprint),
                    protocol = "https",
                    announce = false,
                    supportsAcceptPair = Protocol.parseInfoAcceptPair(body),
                )
            } else {
                null
            }
        } catch (_: Exception) {
            null
        } finally {
            conn?.disconnect()
        }
    }

    /**
     * Runs multicast UDP discovery on 224.0.0.167:53317.
     * Because the phone runs no HTTP server, DropIT laptop's POST /register fails and
     * DropIT replies with a multicast message (`announce: false`), which this catches.
     */
    suspend fun discoverMulticast(
        context: Context,
        durationMs: Long = 4500L,
        ownFingerprint: String? = null,
        deviceAlias: String? = null,
        onPeerFound: (DiscoveredDevice) -> Unit = {},
    ): List<DiscoveredDevice> = withContext(Dispatchers.IO) {
        val wifi = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
        val lock = wifi.createMulticastLock("dropit_discovery").apply {
            setReferenceCounted(false)
        }
        val ephemeralFp = randomFingerprint()
        val announceFp = ownFingerprint?.takeIf { TlsPinning.isValidSha256Hex(it) } ?: ephemeralFp
        val extraSelf = if (announceFp != ephemeralFp) setOf(ephemeralFp) else emptySet()
        val found = LinkedHashMap<String, DiscoveredDevice>()
        val group = InetAddress.getByName(Protocol.MULTICAST_ADDR)
        val payload = Protocol.buildAnnouncementJson(
            alias = deviceAlias?.takeIf { it.isNotBlank() } ?: Build.MODEL.ifBlank { "Android Phone" },
            fingerprint = announceFp,
            port = Protocol.DEFAULT_PORT,
        ).toByteArray(Charsets.UTF_8)

        var socket: MulticastSocket? = null
        try {
            lock.acquire()
            socket = MulticastSocket(Protocol.DEFAULT_PORT).apply {
                reuseAddress = true
                timeToLive = 1
                soTimeout = 500
                joinGroup(group)
            }

            val sendOffsets = longArrayOf(0L, 400L, 1000L, 2200L)
            var nextSendIdx = 0
            val start = System.currentTimeMillis()
            val buf = ByteArray(4096)

            while (System.currentTimeMillis() - start < durationMs) {
                val elapsed = System.currentTimeMillis() - start
                if (nextSendIdx < sendOffsets.size && elapsed >= sendOffsets[nextSendIdx]) {
                    runCatching {
                        socket.send(DatagramPacket(payload, payload.size, group, Protocol.DEFAULT_PORT))
                    }
                    nextSendIdx++
                }

                try {
                    val pkt = DatagramPacket(buf, buf.size)
                    socket.receive(pkt)
                    val ip = pkt.address?.hostAddress ?: continue
                    val json = String(pkt.data, pkt.offset, pkt.length, Charsets.UTF_8)
                    val dev = Protocol.parseAnnouncement(
                        json,
                        ip,
                        announceFp,
                        httpsOnly = true,
                        extraOwnFingerprints = extraSelf,
                    ) ?: continue
                    found[dev.fingerprint] = dev
                    onPeerFound(dev)
                } catch (_: SocketTimeoutException) {
                    // Continue until durationMs expires.
                }
            }
        } finally {
            runCatching { socket?.leaveGroup(group) }
            runCatching { socket?.close() }
            if (lock.isHeld) {
                lock.release()
            }
        }
        found.values.toList()
    }

    private fun randomFingerprint(): String {
        val bytes = ByteArray(32)
        SecureRandom().nextBytes(bytes)
        return TlsPinning.bytesToHexUpper(bytes)
    }
}
