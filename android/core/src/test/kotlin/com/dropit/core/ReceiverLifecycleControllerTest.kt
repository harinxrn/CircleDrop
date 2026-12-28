package com.dropit.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class ReceiverLifecycleControllerTest {
    private class FakeHandle(
        private val id: Int,
        private val liveCount: AtomicInteger,
        private val stoppedIds: MutableList<Int>,
        private val announceCount: AtomicInteger = AtomicInteger(0),
    ) : ReceiverLifecycleController.Handle {
        init {
            liveCount.incrementAndGet()
        }

        override fun announceNow() {
            announceCount.incrementAndGet()
        }

        override fun stop() {
            liveCount.decrementAndGet()
            synchronized(stoppedIds) { stoppedIds.add(id) }
        }
    }

    @Test
    fun stopDuringStartupPreventsOrphanedHandleAndReleasesResources() {
        val exec = Executors.newCachedThreadPool()
        val controller = ReceiverLifecycleController<FakeHandle>(exec)
        val liveCount = AtomicInteger(0)
        val stoppedIds = mutableListOf<Int>()
        val enteredFactory = CountDownLatch(1)
        val releaseFactory = CountDownLatch(1)
        val factoryFinished = CountDownLatch(1)

        try {
            assertTrue(
                controller.startIfNeeded(
                    factory = {
                        enteredFactory.countDown()
                        releaseFactory.await(5, TimeUnit.SECONDS)
                        FakeHandle(1, liveCount, stoppedIds).also { factoryFinished.countDown() }
                    },
                ),
            )
            assertTrue(enteredFactory.await(2, TimeUnit.SECONDS))

            // Call stopAll while factory is still binding socket / starting discovery.
            controller.stopAll()
            assertFalse(controller.isRunning())
            assertFalse(controller.isDesiredRunning())

            // Allow the in-flight startup to finish; it must stop itself immediately.
            releaseFactory.countDown()
            assertTrue(factoryFinished.await(2, TimeUnit.SECONDS))

            val deadline = System.currentTimeMillis() + 2000L
            while (liveCount.get() != 0 && System.currentTimeMillis() < deadline) {
                Thread.sleep(10)
            }
            assertEquals("no orphaned receiver instance may remain live", 0, liveCount.get())
            assertEquals(listOf(1), stoppedIds)
            assertFalse(controller.isRunning())
        } finally {
            releaseFactory.countDown()
            exec.shutdownNow()
        }
    }

    @Test
    fun startStopStartRapidlyLeavesExactlyOneRunningInstanceAndRepeatedCallsAreSafe() {
        val exec = Executors.newCachedThreadPool()
        val controller = ReceiverLifecycleController<FakeHandle>(exec)
        val liveCount = AtomicInteger(0)
        val nextId = AtomicInteger(0)
        val stoppedIds = mutableListOf<Int>()
        val firstEntered = CountDownLatch(1)
        val releaseFirst = CountDownLatch(1)
        val secondStarted = CountDownLatch(1)
        val announces = AtomicInteger(0)

        try {
            // 1. Start #1 (blocks inside factory).
            assertTrue(
                controller.startIfNeeded(
                    factory = {
                        val id = nextId.incrementAndGet()
                        if (id == 1) {
                            firstEntered.countDown()
                            releaseFirst.await(5, TimeUnit.SECONDS)
                        }
                        FakeHandle(id, liveCount, stoppedIds, announces)
                    },
                ),
            )
            assertTrue(firstEntered.await(2, TimeUnit.SECONDS))

            // 2. Repeated startIfNeeded while starting must NOT launch a duplicate.
            assertFalse(controller.startIfNeeded { error("must not run duplicate factory") })

            // 3. Stop then immediately start #2 while #1 is still finishing.
            controller.stopAll()
            assertTrue(
                controller.startIfNeeded(
                    onStarted = { secondStarted.countDown() },
                    factory = { isCancelled ->
                        if (isCancelled()) return@startIfNeeded null
                        FakeHandle(nextId.incrementAndGet(), liveCount, stoppedIds, announces)
                    },
                ),
            )
            releaseFirst.countDown()
            assertTrue(secondStarted.await(3, TimeUnit.SECONDS))
            assertEquals("exactly one instance must be live after start-stop-start", 1, liveCount.get())
            assertTrue(controller.isRunning())

            // Repeated startIfNeeded while running triggers announce without new instance.
            assertFalse(controller.startIfNeeded { error("must not replace running instance") })
            assertEquals(1, announces.get())
            assertEquals(1, liveCount.get())

            // Repeated stopAll releases cleanly once.
            controller.stopAll()
            controller.stopAll()
            assertEquals(0, liveCount.get())
            assertFalse(controller.isRunning())
        } finally {
            releaseFirst.countDown()
            exec.shutdownNow()
        }
    }
}
