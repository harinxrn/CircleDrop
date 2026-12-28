package com.dropit.core

import java.io.FilterInputStream
import java.io.InputStream
import java.net.Socket
import java.net.SocketTimeoutException

/**
 * Thread-safe total + per-IP concurrent connection limiter for LocalSendServer.
 */
class ConnectionLimiter(
    private val maxTotal: Int,
    private val maxPerIp: Int,
) {
    private val lock = Any()
    private var total = 0
    private val perIp = HashMap<String, Int>()

    fun tryAcquire(ip: String): Boolean = synchronized(lock) {
        if (total >= maxTotal) return false
        val count = perIp[ip] ?: 0
        if (count >= maxPerIp) return false
        total++
        perIp[ip] = count + 1
        true
    }

    fun release(ip: String) = synchronized(lock) {
        if (total > 0) total--
        val count = perIp[ip] ?: return@synchronized
        if (count <= 1) perIp.remove(ip) else perIp[ip] = count - 1
    }

    fun activeTotal(): Int = synchronized(lock) { total }

    fun activeForIp(ip: String): Int = synchronized(lock) { perIp[ip] ?: 0 }
}

/**
 * Enforces a hard wall-clock deadline across HTTP header reads so slowloris byte drips
 * cannot hold a server worker indefinitely. Call [clearDeadline] once headers are complete
 * so legitimate large/slow streaming uploads remain alive as long as bytes flow.
 */
class DeadlineInputStream(
    input: InputStream,
    private val socket: Socket? = null,
    deadlineMs: Long,
    private val nowNanos: () -> Long = { System.nanoTime() },
) : FilterInputStream(input) {
    @Volatile private var deadlineNs: Long = nowNanos() + deadlineMs * 1_000_000L

    fun clearDeadline(idleTimeoutMs: Int? = null) {
        deadlineNs = 0L
        if (idleTimeoutMs != null) {
            runCatching { socket?.soTimeout = idleTimeoutMs }
        }
    }

    private fun enforceBeforeRead() {
        val dl = deadlineNs
        if (dl == 0L) return
        val remNs = dl - nowNanos()
        if (remNs <= 0L) {
            throw SocketTimeoutException("Header deadline exceeded")
        }
        val remMs = (remNs / 1_000_000L).coerceAtLeast(1L).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
        runCatching { socket?.soTimeout = remMs }
    }

    override fun read(): Int {
        enforceBeforeRead()
        val b = super.read()
        val dl = deadlineNs
        if (dl != 0L && nowNanos() >= dl) {
            throw SocketTimeoutException("Header deadline exceeded")
        }
        return b
    }

    override fun read(b: ByteArray, off: Int, len: Int): Int {
        enforceBeforeRead()
        val n = super.read(b, off, len)
        val dl = deadlineNs
        if (dl != 0L && nowNanos() >= dl) {
            throw SocketTimeoutException("Header deadline exceeded")
        }
        return n
    }
}
