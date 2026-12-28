package com.dropit.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PendingClipboardBufferTest {
    @Test
    fun returnsTextBeforeExpiryAndWipesOnCopy() {
        var now = 1_000L
        val buf = PendingClipboardBuffer(ttlMs = 120_000L, nowMs = { now })
        buf.set("hello")
        assertTrue(buf.hasValid())
        now += 60_000L
        assertEquals("hello", buf.consume())
        assertFalse(buf.hasValid())
        assertNull("second consume must return null", buf.consume())
    }

    @Test
    fun expiresAfterTwoMinutesAndDoesNotCopyStaleText() {
        var now = 5_000L
        val buf = PendingClipboardBuffer(ttlMs = PendingClipboardBuffer.DEFAULT_TTL_MS, nowMs = { now })
        buf.set("secret")
        now += 120_000L
        assertFalse(buf.hasValid())
        assertNull(buf.consume())
    }

    @Test
    fun clearWipesPendingItem() {
        var now = 0L
        val buf = PendingClipboardBuffer(nowMs = { now })
        buf.set("temp")
        buf.clear()
        assertFalse(buf.hasValid())
        assertNull(buf.consume())
    }

    @Test
    fun replacementWipesOldValueAndResetsExpiry() {
        var now = 10_000L
        val buf = PendingClipboardBuffer(ttlMs = 120_000L, nowMs = { now })
        buf.set("first")
        now += 100_000L
        buf.set("second")
        now += 50_000L // past first's expiry, within second's expiry
        assertEquals("second", buf.consume())
        assertNull(buf.consume())
    }
}
