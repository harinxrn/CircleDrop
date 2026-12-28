package com.dropit.core

/**
 * Bounds transient discovery cache size, expires stale entries, and enforces
 * per-source-IP reply cooldowns so discovery bursts cannot flood the LAN or grow RAM.
 * Never touches persistent paired or trusted device stores.
 */
class DiscoveryGuard(
    private val maxPeers: Int = MAX_KNOWN_PEERS,
    private val staleTtlMs: Long = STALE_PEER_TTL_MS,
    private val replyCooldownMs: Long = REPLY_COOLDOWN_MS,
    private val maxCooldownEntries: Int = MAX_COOLDOWN_ENTRIES,
    private val nowMs: () -> Long = { System.currentTimeMillis() },
) {
    private val lock = Any()
    private val peers = HashMap<String, Pair<DiscoveredDevice, Long>>()
    private val lastReplyByIp = HashMap<String, Long>()

    fun recordPeer(device: DiscoveredDevice): DiscoveredDevice = synchronized(lock) {
        val now = nowMs()
        pruneStaleLocked(now)
        val fp = TlsPinning.normalizeHex(device.fingerprint)
        val norm = device.copy(fingerprint = fp)
        if (!peers.containsKey(fp) && peers.size >= maxPeers) {
            val oldest = peers.entries.minByOrNull { it.value.second }?.key
            if (oldest != null) peers.remove(oldest)
        }
        peers[fp] = norm to now
        norm
    }

    fun snapshot(): List<DiscoveredDevice> = synchronized(lock) {
        pruneStaleLocked(nowMs())
        peers.values.map { it.first }
    }

    fun shouldReply(sourceIp: String): Boolean = synchronized(lock) {
        val now = nowMs()
        lastReplyByIp.entries.removeAll { now - it.value >= replyCooldownMs }
        val prev = lastReplyByIp[sourceIp]
        if (prev != null && now - prev < replyCooldownMs) {
            return false
        }
        if (!lastReplyByIp.containsKey(sourceIp) && lastReplyByIp.size >= maxCooldownEntries) {
            val oldest = lastReplyByIp.entries.minByOrNull { it.value }?.key
            if (oldest != null) lastReplyByIp.remove(oldest)
        }
        lastReplyByIp[sourceIp] = now
        true
    }

    fun size(): Int = synchronized(lock) {
        pruneStaleLocked(nowMs())
        peers.size
    }

    private fun pruneStaleLocked(now: Long) {
        peers.entries.removeAll { now - it.value.second >= staleTtlMs }
    }

    companion object {
        const val MAX_KNOWN_PEERS = 64
        const val STALE_PEER_TTL_MS = 120_000L
        const val REPLY_COOLDOWN_MS = 2_000L
        const val MAX_COOLDOWN_ENTRIES = 256
    }
}
