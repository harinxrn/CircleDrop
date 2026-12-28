package com.dropit.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class OnlineStatusTrackerTest {
    private val laptop = "AA".repeat(32)
    private val tv = "BB".repeat(32)

    @Test
    fun oneMissedProbeKeepsReadyAndThreeConsecutiveBecomeOffline() {
        val tracker = OnlineStatusTracker(failureThreshold = 3)
        assertTrue(tracker.markSeenOnline(laptop))
        assertEquals(DeviceLinkState.ONLINE, tracker.stateOf(laptop))

        // Miss 1 and 2 must NOT blink Offline.
        assertFalse(tracker.recordProbe(laptop, succeeded = false))
        assertEquals(DeviceLinkState.ONLINE, tracker.stateOf(laptop))
        assertFalse(tracker.recordProbe(laptop, succeeded = false))
        assertEquals(DeviceLinkState.ONLINE, tracker.stateOf(laptop))

        // Success resets miss counter.
        assertFalse(tracker.recordProbe(laptop, succeeded = true))
        assertFalse(tracker.recordProbe(laptop, succeeded = false))
        assertFalse(tracker.recordProbe(laptop, succeeded = false))
        assertEquals(DeviceLinkState.ONLINE, tracker.stateOf(laptop))

        // Third consecutive miss genuinely marks Offline.
        assertTrue(tracker.recordProbe(laptop, succeeded = false))
        assertEquals(DeviceLinkState.OFFLINE, tracker.stateOf(laptop))
    }

    @Test
    fun initialCheckingNeverBecomesReadyWithoutEvidenceAndAbsentBecomesOffline() {
        val tracker = OnlineStatusTracker(failureThreshold = 3)
        assertEquals(DeviceLinkState.CHECKING, tracker.stateOf(tv))
        assertFalse(tracker.recordProbe(tv, succeeded = false))
        assertEquals(DeviceLinkState.CHECKING, tracker.stateOf(tv))
        assertFalse(tracker.recordProbe(tv, succeeded = false))
        assertEquals(DeviceLinkState.CHECKING, tracker.stateOf(tv))
        assertTrue(tracker.recordProbe(tv, succeeded = false))
        assertEquals(DeviceLinkState.OFFLINE, tracker.stateOf(tv))

        // Discovery announcement immediately restores Online.
        assertTrue(tracker.markSeenOnline(tv.lowercase()))
        assertEquals(DeviceLinkState.ONLINE, tracker.stateOf(tv))
    }

    @Test
    fun activeTransferPinsDeviceOnlineThroughMissedProbes() {
        val tracker = OnlineStatusTracker(failureThreshold = 3)
        tracker.setActiveTransfer(laptop, true)
        repeat(5) {
            assertFalse(tracker.recordProbe(laptop, succeeded = false))
            assertEquals(DeviceLinkState.ONLINE, tracker.stateOf(laptop))
        }
        tracker.setActiveTransfer(laptop, false)
        // After transfer ends, misses count cleanly again.
        assertFalse(tracker.recordProbe(laptop, succeeded = false))
        assertFalse(tracker.recordProbe(laptop, succeeded = false))
        assertTrue(tracker.recordProbe(laptop, succeeded = false))
        assertEquals(DeviceLinkState.OFFLINE, tracker.stateOf(laptop))
    }
}
