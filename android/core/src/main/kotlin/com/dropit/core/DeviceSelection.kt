package com.dropit.core

/**
 * Pure sorting and default selection logic for Home paired devices:
 * - Sorting: favorite first (even if offline), then online devices, then name (A-Z).
 * - Default selection: favorite if online, else first online paired device,
 *   else favorite (if present), else first paired device.
 */
object DeviceSelection {
    fun sortDevices(
        devices: List<PairedDevice>,
        onlineIds: Set<String>,
        favoriteFingerprint: String?,
    ): List<PairedDevice> {
        val normFav = favoriteFingerprint?.takeIf { it.isNotBlank() }?.let { TlsPinning.normalizeHex(it) }
        return devices.sortedWith(
            compareByDescending<PairedDevice> {
                normFav != null && TlsPinning.constantTimeHexEquals(it.fingerprint, normFav)
            }
                .thenByDescending { it.id in onlineIds }
                .thenBy { it.alias.lowercase() }
                .thenBy { it.fingerprint },
        )
    }

    fun defaultSelection(
        devices: List<PairedDevice>,
        onlineIds: Set<String>,
        favoriteFingerprint: String?,
    ): String? {
        if (devices.isEmpty()) return null
        val normFav = favoriteFingerprint?.takeIf { it.isNotBlank() }?.let { TlsPinning.normalizeHex(it) }
        val sorted = sortDevices(devices, onlineIds, normFav)
        val fav = if (normFav != null) {
            sorted.firstOrNull { TlsPinning.constantTimeHexEquals(it.fingerprint, normFav) }
        } else {
            null
        }
        return when {
            fav != null && fav.id in onlineIds -> fav.id
            else -> sorted.firstOrNull { it.id in onlineIds }?.id
                ?: fav?.id
                ?: sorted.first().id
        }
    }

    fun isFavorite(device: PairedDevice, favoriteFingerprint: String?): Boolean {
        val normFav = favoriteFingerprint?.takeIf { it.isNotBlank() }?.let { TlsPinning.normalizeHex(it) }
            ?: return false
        return TlsPinning.constantTimeHexEquals(device.fingerprint, normFav)
    }

    fun clearedFavoriteIfForgotten(currentFavoriteFp: String?, forgottenDeviceId: String): String? {
        val normFav = currentFavoriteFp?.takeIf { it.isNotBlank() }?.let { TlsPinning.normalizeHex(it) }
            ?: return null
        return if (TlsPinning.constantTimeHexEquals(normFav, forgottenDeviceId)) null else normFav
    }
}
