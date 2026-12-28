package com.dropit.core

import java.util.concurrent.Executor
import java.util.concurrent.Executors

/**
 * Thread-safe generation-guarded lifecycle controller for on-demand receivers.
 *
 * Guarantees:
 * - At most one receiver instance is ever published as active.
 * - If [stopAll] runs while startup is still in progress, the late-starting instance
 *   is stopped immediately and never published.
 * - Rapid start-stop-start serializes backend startup on [startupLock] so a newly
 *   requested start never races to bind port 53317 before an aborted startup releases it.
 * - Repeated [startIfNeeded] and [stopAll] calls are idempotent and safe from any thread.
 */
class ReceiverLifecycleController<T : ReceiverLifecycleController.Handle>(
    private val executor: Executor = defaultExecutor(),
) {
    interface Handle {
        fun announceNow() {}
        fun stop()
    }

    private val stateLock = Any()
    private val startupLock = Any()

    private var desiredRunning = false
    private var generation = 0L
    private var activeHandle: T? = null

    fun isRunning(): Boolean = synchronized(stateLock) { desiredRunning && activeHandle != null }

    fun isDesiredRunning(): Boolean = synchronized(stateLock) { desiredRunning }

    fun currentHandle(): T? = synchronized(stateLock) { activeHandle }

    /**
     * Starts a receiver instance if not already desired-running.
     * If already desired-running, calls [Handle.announceNow] on the active handle if ready
     * and returns `false` without launching a duplicate startup.
     */
    fun startIfNeeded(
        onStarting: () -> Unit = {},
        onStarted: (T) -> Unit = {},
        onError: (Exception) -> Unit = {},
        factory: (isCancelled: () -> Boolean) -> T?,
    ): Boolean {
        val myGen: Long
        val existingToAnnounce: T?
        synchronized(stateLock) {
            if (desiredRunning) {
                existingToAnnounce = activeHandle
                myGen = -1L
            } else {
                desiredRunning = true
                generation++
                myGen = generation
                existingToAnnounce = null
            }
        }
        if (myGen < 0L) {
            existingToAnnounce?.announceNow()
            return false
        }

        onStarting()

        executor.execute {
            val isCancelled = {
                synchronized(stateLock) { !desiredRunning || generation != myGen }
            }
            var created: T? = null
            try {
                synchronized(startupLock) {
                    if (isCancelled()) return@execute
                    created = factory(isCancelled)
                    val handle = created ?: return@execute
                    val shouldStopImmediately = synchronized(stateLock) {
                        if (!desiredRunning || generation != myGen) {
                            true
                        } else {
                            activeHandle = handle
                            false
                        }
                    }
                    if (shouldStopImmediately) {
                        runCatching { handle.stop() }
                        created = null
                        return@execute
                    }
                }
                created?.let { h ->
                    if (!isCancelled()) {
                        onStarted(h)
                    }
                }
            } catch (e: Exception) {
                created?.let { runCatching { it.stop() } }
                val reportError = synchronized(stateLock) {
                    if (generation == myGen && desiredRunning) {
                        desiredRunning = false
                        generation++
                        activeHandle = null
                        true
                    } else {
                        false
                    }
                }
                if (reportError) {
                    onError(e)
                }
            }
        }
        return true
    }

    /**
     * Requests stop immediately. Any in-flight startup sees its generation invalidated
     * and tears down its resources instead of publishing them.
     */
    fun stopAll(onStopped: () -> Unit = {}) {
        val toStop: T?
        val hadState: Boolean
        synchronized(stateLock) {
            hadState = desiredRunning || activeHandle != null
            desiredRunning = false
            generation++
            toStop = activeHandle
            activeHandle = null
        }
        toStop?.let { runCatching { it.stop() } }
        if (hadState) {
            onStopped()
        }
    }

    companion object {
        private fun defaultExecutor(): Executor =
            Executors.newCachedThreadPool { r ->
                Thread(r, "dropit-rx-lifecycle").apply { isDaemon = true }
            }
    }
}
