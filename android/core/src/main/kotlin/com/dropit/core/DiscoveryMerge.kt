package com.dropit.core

/**
 * Pure discovery merge & filtering logic shared across platforms and unit tests.
 * - Filters strictly by normalized SHA-256 fingerprint (never IP alone), so a
 *   paired device or peer sharing an IP after DHCP changes is never hidden.
 * - Excludes self and currently-paired devices so forgotten devices reappear
 *   immediately in the same session without duplicates.
 */
object DiscoveryMerge {
    fun mergeAndFilter(
        livePeers: List<DiscoveredDevice>,
        cachedPeers: List<DiscoveredDevice>,
        pairedFingerprints: Set<String>,
        selfFingerprint: String?,
        httpsOnly: Boolean = true,
        onDecision: (fpFirst8: String, reason: String) -> Unit = { _, _ -> },
    ): List<DiscoveredDevice> {
        val normSelf = selfFingerprint?.takeIf { it.isNotBlank() }?.let { TlsPinning.normalizeHex(it) }
        val normPaired = pairedFingerprints
            .filter { it.isNotBlank() }
            .mapTo(HashSet()) { TlsPinning.normalizeHex(it) }

        val merged = LinkedHashMap<String, DiscoveredDevice>()
        for (peer in cachedPeers + livePeers) {
            val normFp = TlsPinning.normalizeHex(peer.fingerprint)
            val fp8 = TlsPinning.first8(normFp)
            if (normFp.isEmpty()) {
                onDecision("empty", "skip:empty_fp")
                continue
            }
            if (httpsOnly && !peer.protocol.equals("https", ignoreCase = true)) {
                onDecision(fp8, "skip:not_https")
                continue
            }
            if (normSelf != null && TlsPinning.constantTimeHexEquals(normFp, normSelf)) {
                onDecision(fp8, "skip:self")
                continue
            }
            if (normFp in normPaired) {
                onDecision(fp8, "skip:paired")
                continue
            }
            merged[normFp] = peer.copy(fingerprint = normFp)
            onDecision(fp8, "kept")
        }
        return merged.values.toList()
    }
}
