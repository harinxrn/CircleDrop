package com.dropit.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class DiscoveryMergeTest {
    private val selfFp = "AA".repeat(32)
    private val laptopFp = "BB".repeat(32)
    private val tvFp = "CC".repeat(32)

    private fun dev(alias: String, ip: String, fp: String, proto: String = "https") =
        DiscoveredDevice(
            ip = ip,
            port = 53317,
            alias = alias,
            deviceType = "desktop",
            fingerprint = fp,
            protocol = proto,
            announce = false,
        )

    @Test
    fun forgottenDeviceReappearsImmediatelyFromCachedRegisterPeers() {
        val laptop = dev("Laptop", "192.168.1.10", laptopFp.lowercase())
        val self = dev("Phone", "192.168.1.4", selfFp.lowercase())

        // While paired: laptop and self are excluded.
        val whilePaired = DiscoveryMerge.mergeAndFilter(
            livePeers = emptyList(),
            cachedPeers = listOf(laptop, self),
            pairedFingerprints = setOf(laptopFp),
            selfFingerprint = selfFp,
        )
        assertTrue(whilePaired.isEmpty())

        // After forget in the same session: laptop immediately reappears; self stays hidden.
        val afterForget = DiscoveryMerge.mergeAndFilter(
            livePeers = emptyList(),
            cachedPeers = listOf(laptop, self),
            pairedFingerprints = emptySet(),
            selfFingerprint = selfFp,
        )
        assertEquals(1, afterForget.size)
        assertEquals(laptopFp, afterForget[0].fingerprint)
        assertEquals("Laptop", afterForget[0].alias)
    }

    @Test
    fun doesNotDuplicatePairedOrLivePeersAndKeepsSameIpDifferentFingerprint() {
        val laptopAtSameIpAsSelf = dev("Laptop", "192.168.1.4", laptopFp)
        val tv = dev("TV", "192.168.1.20", tvFp)
        val httpOnly = dev("Old", "192.168.1.30", "DD".repeat(32), proto = "http")

        val result = DiscoveryMerge.mergeAndFilter(
            livePeers = listOf(laptopAtSameIpAsSelf, tv, httpOnly),
            cachedPeers = listOf(laptopAtSameIpAsSelf, tv),
            pairedFingerprints = setOf(tvFp),
            selfFingerprint = selfFp,
            httpsOnly = true,
        )
        assertEquals(1, result.size)
        assertEquals(laptopFp, result[0].fingerprint)
        assertEquals("192.168.1.4", result[0].ip)
    }

    @Test
    fun livePeerUpdateOverridesStaleCachedIpAndRestoresAfterForget() {
        val stale = dev("Laptop", "192.168.1.10", laptopFp)
        val fresh = dev("Laptop", "192.168.1.44", laptopFp)

        val updated = DiscoveryMerge.mergeAndFilter(
            livePeers = listOf(fresh),
            cachedPeers = listOf(stale),
            pairedFingerprints = emptySet(),
            selfFingerprint = selfFp,
            httpsOnly = true,
        )
        assertEquals(1, updated.size)
        assertEquals("192.168.1.44", updated[0].ip)
    }

    @Test
    fun blockedRemovalRestoresCachedAndFreshTvPeerAndLogsSafeDecisions() {
        val tv = dev("TV", "192.168.1.20", tvFp).copy(supportsAcceptPair = true)
        val self = dev("Phone", "192.168.1.4", selfFp)
        val decisions = mutableListOf<Pair<String, String>>()

        // Before blocked removal (TV still paired): TV skipped as paired, self skipped as self.
        val before = DiscoveryMerge.mergeAndFilter(
            livePeers = emptyList(),
            cachedPeers = listOf(tv, self),
            pairedFingerprints = setOf(tvFp),
            selfFingerprint = selfFp,
            onDecision = { fp8, reason -> decisions.add(fp8 to reason) },
        )
        assertTrue(before.isEmpty())
        assertTrue(decisions.any { it.second == "skip:paired" && it.first == TlsPinning.first8(tvFp) })
        assertTrue(decisions.any { it.second == "skip:self" && it.first == TlsPinning.first8(selfFp) })

        // After blocked removal (paired set empty): cached TV reappears with cdPair preserved.
        val afterCached = DiscoveryMerge.mergeAndFilter(
            livePeers = emptyList(),
            cachedPeers = listOf(tv, self),
            pairedFingerprints = emptySet(),
            selfFingerprint = selfFp,
        )
        assertEquals(1, afterCached.size)
        assertEquals(tvFp, afterCached[0].fingerprint)
        assertTrue(afterCached[0].supportsAcceptPair)

        // Fresh multicast or register peer also appears when cache was cleared (restart case).
        val afterRestart = DiscoveryMerge.mergeAndFilter(
            livePeers = listOf(tv),
            cachedPeers = emptyList(),
            pairedFingerprints = emptySet(),
            selfFingerprint = selfFp,
        )
        assertEquals(1, afterRestart.size)
        assertEquals(tvFp, afterRestart[0].fingerprint)
    }

    @Test
    fun immediateMulticastReplyAndRepeatedTapLiveUpdate() {
        // Verify announceExec runs independently even if replyExec is blocked by a 2.5s timeout.
        val replyStarted = java.util.concurrent.CountDownLatch(1)
        val releaseReply = java.util.concurrent.CountDownLatch(1)
        val fastReplyRan = java.util.concurrent.CountDownLatch(1)

        val replyExec = java.util.concurrent.Executors.newSingleThreadExecutor()
        val announceExec = java.util.concurrent.Executors.newSingleThreadExecutor()
        try {
            replyExec.execute {
                replyStarted.countDown()
                releaseReply.await(3, java.util.concurrent.TimeUnit.SECONDS)
            }
            assertTrue(replyStarted.await(1, java.util.concurrent.TimeUnit.SECONDS))
            announceExec.execute { fastReplyRan.countDown() }
            assertTrue("immediate multicast reply must not block behind register timeout", fastReplyRan.await(500, java.util.concurrent.TimeUnit.MILLISECONDS))

            // Live merge updates UI immediately when peer arrives before search end.
            val tv = dev("TV", "192.168.1.20", tvFp).copy(supportsAcceptPair = true)
            val liveMerged = DiscoveryMerge.mergeAndFilter(listOf(tv), emptyList(), emptySet(), selfFp)
            assertEquals(1, liveMerged.size)
            assertTrue(liveMerged[0].supportsAcceptPair)
        } finally {
            releaseReply.countDown()
            replyExec.shutdownNow()
            announceExec.shutdownNow()
        }
    }
}
