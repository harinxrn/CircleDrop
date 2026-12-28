package com.dropit.core

/**
 * Hysteresis tracker for live paired-device online status.
 *
 * Rule:
 * - Initial state for an unseen device is [DeviceLinkState.CHECKING].
 * - Any positive signal (probe success, discovery/register packet, successful send,
 *   or active transfer) immediately sets [DeviceLinkState.ONLINE] and resets misses to 0.
 * - While pinned for an active transfer, missed probes never flip the device offline.
 * - Otherwise, [failureThreshold] consecutive missed probes (default: 3, ~6 s at a 2 s
 *   probe interval) are required before transitioning to [DeviceLinkState.OFFLINE].
 */
enum class DeviceLinkState { CHECKING, ONLINE, OFFLINE }

class OnlineStatusTracker(
    private val failureThreshold: Int = DEFAULT_FAILURE_THRESHOLD,
) {
    private data class Entry(
        var state: DeviceLinkState = DeviceLinkState.CHECKING,
        var consecutiveMisses: Int = 0,
    )

    private val lock = Any()
    private val entries = HashMap<String, Entry>()
    private val activeTransferIds = HashSet<String>()

    /**
     * Records a probe result. Returns `true` if the visible [DeviceLinkState] changed.
     */
    fun recordProbe(deviceId: String, succeeded: Boolean): Boolean = synchronized(lock) {
        val norm = normalize(deviceId)
        val entry = entries.getOrPut(norm) { Entry() }
        val prev = entry.state
        if (succeeded) {
            entry.consecutiveMisses = 0
            entry.state = DeviceLinkState.ONLINE
        } else if (norm in activeTransferIds) {
            entry.consecutiveMisses = 0
            entry.state = DeviceLinkState.ONLINE
        } else {
            entry.consecutiveMisses++
            if (entry.consecutiveMisses >= failureThreshold) {
                entry.state = DeviceLinkState.OFFLINE
            }
        }
        entry.state != prev
    }

    /**
     * Records a positive non-probe signal (discovery announcement, register reply, successful send).
     * Returns `true` if the visible [DeviceLinkState] changed.
     */
    fun markSeenOnline(deviceId: String): Boolean = synchronized(lock) {
        val norm = normalize(deviceId)
        val entry = entries.getOrPut(norm) { Entry() }
        val prev = entry.state
        entry.consecutiveMisses = 0
        entry.state = DeviceLinkState.ONLINE
        entry.state != prev
    }

    /**
     * Pins or unpins a device as currently transferring. Returns `true` if visible state changed.
     */
    fun setActiveTransfer(deviceId: String, active: Boolean): Boolean = synchronized(lock) {
        val norm = normalize(deviceId)
        if (active) {
            activeTransferIds.add(norm)
            val entry = entries.getOrPut(norm) { Entry() }
            val prev = entry.state
            entry.consecutiveMisses = 0
            entry.state = DeviceLinkState.ONLINE
            entry.state != prev
        } else {
            activeTransferIds.remove(norm)
            false
        }
    }

    fun remove(deviceId: String) = synchronized(lock) {
        val norm = normalize(deviceId)
        entries.remove(norm)
        activeTransferIds.remove(norm)
    }

    fun retainOnly(knownIds: Set<String>) = synchronized(lock) {
        val norm = knownIds.map(::normalize).toSet()
        entries.keys.retainAll(norm)
        activeTransferIds.retainAll(norm)
    }

    fun stateOf(deviceId: String): DeviceLinkState = synchronized(lock) {
        val norm = normalize(deviceId)
        if (norm in activeTransferIds) return DeviceLinkState.ONLINE
        entries[norm]?.state ?: DeviceLinkState.CHECKING
    }

    fun onlineIds(): Set<String> = synchronized(lock) {
        val out = HashSet<String>()
        for ((id, entry) in entries) {
            if (entry.state == DeviceLinkState.ONLINE || id in activeTransferIds) out.add(id)
        }
        out.addAll(activeTransferIds)
        out
    }

    fun checkingIds(): Set<String> = synchronized(lock) {
        val out = HashSet<String>()
        for ((id, entry) in entries) {
            if (entry.state == DeviceLinkState.CHECKING && id !in activeTransferIds) out.add(id)
        }
        out
    }

    private fun normalize(id: String): String =
        if (TlsPinning.isValidSha256Hex(id)) TlsPinning.normalizeHex(id) else id

    companion object {
        const val DEFAULT_FAILURE_THRESHOLD = 3
    }
}
