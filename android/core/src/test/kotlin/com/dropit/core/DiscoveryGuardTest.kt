package com.dropit.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicLong

class DiscoveryGuardTest {
    private val ownFp = "11".repeat(32)

    @Test
    fun rejectsInvalidFingerprintsAndHttpsOnlyDropsPlainHttp() {
        val badShort = """{"alias":"Bad","fingerprint":"AABB","port":53317,"protocol":"https","announce":true}"""
        assertNull(Protocol.parseAnnouncement(badShort, "192.168.1.9", ownFp, httpsOnly = true))

        val badMulti = """{"alias":"Bad","fingerprint":"aééééé","port":53317,"protocol":"https","announce":true}"""
        assertNull(Protocol.parseAnnouncement(badMulti, "192.168.1.9", ownFp, httpsOnly = true))

        val validFp = "ab".repeat(32)
        val plainHttp = """{"alias":"Plain","fingerprint":"$validFp","port":53317,"protocol":"http","announce":true}"""
        assertNull(Protocol.parseAnnouncement(plainHttp, "192.168.1.9", ownFp, httpsOnly = true))

        val validHttps = """{"alias":"Good","fingerprint":"$validFp","port":53317,"protocol":"https","announce":true}"""
        val parsed = Protocol.parseAnnouncement(validHttps, "192.168.1.9", ownFp, httpsOnly = true)
        assertNotNull(parsed)
        assertEquals(validFp.uppercase(), parsed!!.fingerprint)
    }

    @Test
    fun capsTransientPeersExpiresStaleAndThrottlesRepliesPerIp() {
        val now = AtomicLong(1_000_000L)
        val guard = DiscoveryGuard(maxPeers = 3, staleTtlMs = 10_000L, replyCooldownMs = 2_000L, nowMs = { now.get() })

        for (i in 1..5) {
            val fp = "%064X".format(i)
            guard.recordPeer(DiscoveredDevice("192.168.1.$i", 53317, "D$i", "desktop", fp, "https", true))
            now.addAndGet(100L)
        }
        assertEquals(3, guard.size())
        val fps = guard.snapshot().map { it.fingerprint }.toSet()
        assertFalse(fps.contains("%064X".format(1)))
        assertFalse(fps.contains("%064X".format(2)))
        assertTrue(fps.contains("%064X".format(5)))

        // Reply cooldown throttles same IP while allowing another IP immediately.
        assertTrue(guard.shouldReply("192.168.1.50"))
        assertFalse(guard.shouldReply("192.168.1.50"))
        assertTrue(guard.shouldReply("192.168.1.51"))
        now.addAndGet(2_000L)
        assertTrue(guard.shouldReply("192.168.1.50"))

        // After stale TTL, transient entries expire.
        now.addAndGet(11_000L)
        assertEquals(0, guard.size())
    }
}
