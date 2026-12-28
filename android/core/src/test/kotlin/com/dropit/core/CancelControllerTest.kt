package com.dropit.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.Closeable
import java.net.Socket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class CancelControllerTest {
    private class CountingSocket : Socket() {
        val closeCount = AtomicInteger(0)
        override fun close() {
            closeCount.incrementAndGet()
        }
    }

    private class CountingStream : Closeable {
        val closeCount = AtomicInteger(0)
        override fun close() {
            closeCount.incrementAndGet()
        }
    }

    @Test
    fun cancelClosesAllParallelSocketsAndStreamsAndSendsRemoteCancelOnce() {
        val remoteCalls = AtomicInteger(0)
        val controller = TransferCancelController { sid ->
            assertEquals("sess-abc", sid)
            remoteCalls.incrementAndGet()
        }
        controller.setSessionId("sess-abc")

        val sockets = List(3) { CountingSocket().also(controller::registerSocket) }
        val streams = List(3) { CountingStream().also(controller::registerStream) }

        // Fire 8 concurrent cancels (simulating double-taps + app + notification).
        val pool = Executors.newFixedThreadPool(8)
        val latch = CountDownLatch(8)
        repeat(8) {
            pool.submit {
                try {
                    controller.cancel()
                } finally {
                    latch.countDown()
                }
            }
        }
        assertTrue(latch.await(5, TimeUnit.SECONDS))
        pool.shutdownNow()

        assertTrue(controller.isCancelled())
        assertEquals(1, remoteCalls.get())
        sockets.forEach { assertTrue(it.closeCount.get() >= 1) }
        streams.forEach { assertTrue(it.closeCount.get() >= 1) }
    }

    @Test
    fun registeringAfterCancelAbortsImmediately() {
        val remoteCalls = AtomicInteger(0)
        val controller = TransferCancelController { remoteCalls.incrementAndGet() }

        // Cancel fires before prepare-upload returns sessionId or socket registers.
        controller.cancel()
        assertEquals(0, remoteCalls.get())

        val lateSocket = CountingSocket()
        val lateStream = CountingStream()
        controller.registerSocket(lateSocket)
        controller.registerStream(lateStream)
        controller.setSessionId("late-session")
        controller.setSessionId("late-session")

        assertEquals(1, lateSocket.closeCount.get())
        assertEquals(1, lateStream.closeCount.get())
        assertEquals(1, remoteCalls.get())
    }

    @Test
    fun cancelledOutcomeAndStatusPreserveCompletedFileCount() {
        val outcome: SendOutcome = SendOutcome.Cancelled(filesCompleted = 3, filesTotal = 20)
        assertTrue(outcome is SendOutcome.Cancelled)
        val c = outcome as SendOutcome.Cancelled
        assertEquals(3, c.filesCompleted)
        assertEquals(20, c.filesTotal)
    }
}
