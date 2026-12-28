package com.dropit.core

/**
 * In-memory, single-slot pending received clipboard buffer with strict expiry.
 * Never persisted, never logged, and wiped on consume, expiry, clear, or replacement.
 */
class PendingClipboardBuffer(
    private val ttlMs: Long = DEFAULT_TTL_MS,
    private val nowMs: () -> Long = { System.currentTimeMillis() },
) {
    private var value: String? = null
    private var expiresAtMs: Long = 0L

    @Synchronized
    fun set(text: String, now: Long = nowMs()) {
        // Always wipe the previous slot before assigning the new item.
        value = null
        expiresAtMs = 0L
        value = text
        expiresAtMs = now + ttlMs
    }

    @Synchronized
    fun consume(now: Long = nowMs()): String? {
        val current = value
        val expiry = expiresAtMs
        value = null
        expiresAtMs = 0L
        if (current == null || now >= expiry) {
            return null
        }
        return current
    }

    @Synchronized
    fun hasValid(now: Long = nowMs()): Boolean {
        if (value == null) return false
        if (now >= expiresAtMs) {
            value = null
            expiresAtMs = 0L
            return false
        }
        return true
    }

    @Synchronized
    fun clear() {
        value = null
        expiresAtMs = 0L
    }

    companion object {
        const val DEFAULT_TTL_MS: Long = 120_000L // 2 minutes
    }
}
