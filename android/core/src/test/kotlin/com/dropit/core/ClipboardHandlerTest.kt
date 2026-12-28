package com.dropit.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicLong

class ClipboardHandlerTest {
    private val trustedFp = "11".repeat(32)
    private val unknownFp = "22".repeat(32)
    private val blockedFp = "33".repeat(32)

    private fun statusOf(r: ServerHttpReply): Int = when (r) {
        is ServerHttpReply.Json -> r.status
        is ServerHttpReply.Text -> r.status
        is ServerHttpReply.Empty -> r.status
    }

    @Test
    fun trustedSuccessAndSecurityChecks() {
        val received = mutableListOf<Pair<String, String>>()
        val now = AtomicLong(1_000_000L)
        val handler = ClipboardHandler(
            isTrustedSender = { TlsPinning.constantTimeHexEquals(it, trustedFp) },
            isBlockedSender = { TlsPinning.constantTimeHexEquals(it, blockedFp) },
            clockMs = { now.get() },
            onClipboardAccepted = { fp, text -> received.add(fp to text) },
        )

        // Trusted succeeds
        assertEquals(200, statusOf(handler.handleIncoming("192.168.1.5", trustedFp, "hello".toByteArray(Charsets.UTF_8))))
        assertEquals(1, received.size)
        assertEquals("hello", received[0].second)

        // No cert denied (401)
        assertEquals(401, statusOf(handler.handleIncoming("192.168.1.5", null, "hi".toByteArray())))
        // Unknown cert denied (403)
        assertEquals(403, statusOf(handler.handleIncoming("192.168.1.5", unknownFp, "hi".toByteArray())))
        // Blocked cert denied (403)
        assertEquals(403, statusOf(handler.handleIncoming("192.168.1.5", blockedFp, "hi".toByteArray())))
        // Empty denied (400)
        assertEquals(400, statusOf(handler.handleIncoming("192.168.1.5", trustedFp, "   \n".toByteArray())))
        // Invalid UTF-8 denied (400)
        assertEquals(400, statusOf(handler.handleIncoming("192.168.1.5", trustedFp, byteArrayOf(0xFF.toByte(), 0xFE.toByte()))))
        // Oversize denied (413)
        val big = ByteArray(Protocol.MAX_CLIPBOARD_BYTES + 1) { 'a'.code.toByte() }
        assertEquals(413, statusOf(handler.handleIncoming("192.168.1.5", trustedFp, big)))
        // Only the single valid message was delivered
        assertEquals(1, received.size)
        assertTrue(received[0].first.equals(trustedFp, ignoreCase = true))
    }

    @Test
    fun rateLimitBlocksAfterTenPerMinute() {
        val now = AtomicLong(5_000_000L)
        val handler = ClipboardHandler(
            isTrustedSender = { true },
            isBlockedSender = { false },
            clockMs = { now.get() },
            onClipboardAccepted = { _, _ -> },
        )
        repeat(ClipboardHandler.RATE_LIMIT_MAX) {
            assertEquals(200, statusOf(handler.handleIncoming("192.168.1.9", trustedFp, "ok".toByteArray())))
        }
        assertEquals(429, statusOf(handler.handleIncoming("192.168.1.9", trustedFp, "ok".toByteArray())))
        now.addAndGet(ClipboardHandler.RATE_WINDOW_MS)
        assertEquals(200, statusOf(handler.handleIncoming("192.168.1.9", trustedFp, "ok".toByteArray())))
    }
}
