package com.dropit.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.InputStream
import java.net.SocketTimeoutException
import java.util.concurrent.atomic.AtomicLong

class ConnectionLimiterTest {
    @Test
    fun perIpCapIsolatesFloodingHostAndAllowsLegitimateParallelTraffic() {
        val limiter = ConnectionLimiter(maxTotal = 20, maxPerIp = 5)
        val ipA = "192.168.1.10"
        val ipB = "192.168.1.20"

        // 5 slots > 3 parallel uploads + pairing/cancel/info traffic.
        repeat(5) { assertTrue(limiter.tryAcquire(ipA)) }
        assertFalse("flooding IP must be capped", limiter.tryAcquire(ipA))
        assertEquals(5, limiter.activeForIp(ipA))

        // Second IP must still succeed immediately.
        assertTrue(limiter.tryAcquire(ipB))
        assertEquals(6, limiter.activeTotal())

        repeat(5) { limiter.release(ipA) }
        assertEquals(0, limiter.activeForIp(ipA))
        assertTrue(limiter.tryAcquire(ipA))
    }

    @Test
    fun totalQueueSaturationRejectsCleanlyAndReusesReleasedSlots() {
        val limiter = ConnectionLimiter(maxTotal = 3, maxPerIp = 2)
        assertTrue(limiter.tryAcquire("10.0.0.1"))
        assertTrue(limiter.tryAcquire("10.0.0.2"))
        assertTrue(limiter.tryAcquire("10.0.0.3"))
        assertFalse(limiter.tryAcquire("10.0.0.4"))
        limiter.release("10.0.0.1")
        assertTrue(limiter.tryAcquire("10.0.0.4"))
    }

    @Test
    fun deadlineInputStreamAbortsSlowDripAndDisablesForStreamingAfterHeaders() {
        val clockNs = AtomicLong(0L)
        val slowStream = object : InputStream() {
            override fun read(): Int {
                clockNs.addAndGet(80_000_000L) // 80ms per byte
                return 'a'.code
            }
        }
        val ds = DeadlineInputStream(slowStream, socket = null, deadlineMs = 200L, nowNanos = { clockNs.get() })
        try {
            repeat(10) { ds.read() }
            fail("Expected SocketTimeoutException on slow drip")
        } catch (_: SocketTimeoutException) {
            // Expected!
        }

        // After headers finish, clearDeadline allows long legitimate streaming uploads.
        val body = DeadlineInputStream(ByteArrayInputStream(ByteArray(16)), socket = null, deadlineMs = 50L, nowNanos = { clockNs.get() })
        body.clearDeadline()
        clockNs.addAndGet(600_000_000_000L) // +10 minutes elapsed while streaming
        val buf = ByteArray(16)
        assertEquals(16, body.read(buf))
    }
}
