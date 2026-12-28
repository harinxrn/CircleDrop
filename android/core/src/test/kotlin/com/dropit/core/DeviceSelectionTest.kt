package com.dropit.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DeviceSelectionTest {
    private val laptop = PairedDevice("AA".repeat(32), "192.168.1.10", 53317, "Laptop", "AA".repeat(32), null, null)
    private val tv = PairedDevice("BB".repeat(32), "192.168.1.20", 53317, "TV", "BB".repeat(32), null, null)
    private val tablet = PairedDevice("CC".repeat(32), "192.168.1.30", 53317, "Alpha Tablet", "CC".repeat(32), null, null)

    @Test
    fun favoriteAlwaysSitsFirstEvenWhenOfflineThenOnlineThenName() {
        val sorted = DeviceSelection.sortDevices(
            devices = listOf(laptop, tv, tablet),
            onlineIds = setOf(laptop.id, tablet.id),
            favoriteFingerprint = tv.fingerprint.lowercase(),
        )
        assertEquals(listOf(tv.id, tablet.id, laptop.id), sorted.map { it.id })
        assertTrue(DeviceSelection.isFavorite(tv, tv.fingerprint))
    }

    @Test
    fun replacingOrRemovingFavoriteReordersCorrectly() {
        val replaced = DeviceSelection.sortDevices(
            devices = listOf(laptop, tv, tablet),
            onlineIds = emptySet(),
            favoriteFingerprint = tv.fingerprint,
        )
        assertEquals(listOf(tv.id, tablet.id, laptop.id), replaced.map { it.id })

        val removed = DeviceSelection.sortDevices(
            devices = listOf(laptop, tv, tablet),
            onlineIds = setOf(laptop.id),
            favoriteFingerprint = null,
        )
        assertEquals(listOf(laptop.id, tablet.id, tv.id), removed.map { it.id })
    }

    @Test
    fun defaultSelectionPrefersOnlineFavoriteElseFirstOnlineElseFavorite() {
        // Favorite online -> pick favorite.
        assertEquals(
            tv.id,
            DeviceSelection.defaultSelection(listOf(laptop, tv, tablet), setOf(laptop.id, tv.id), tv.fingerprint),
        )
        // Favorite offline, laptop online -> pick online device.
        assertEquals(
            laptop.id,
            DeviceSelection.defaultSelection(listOf(laptop, tv, tablet), setOf(laptop.id), tv.fingerprint),
        )
        // All offline -> pick favorite.
        assertEquals(
            tv.id,
            DeviceSelection.defaultSelection(listOf(laptop, tv, tablet), emptySet(), tv.fingerprint),
        )
        // All offline, no favorite -> pick alphabetically first.
        assertEquals(
            tablet.id,
            DeviceSelection.defaultSelection(listOf(laptop, tv, tablet), emptySet(), null),
        )
        // Empty list -> null.
        assertNull(DeviceSelection.defaultSelection(emptyList(), emptySet(), null))
    }

    @Test
    fun forgettingFavoriteClearsItAndLeavesOtherFavoriteUntouched() {
        assertNull(DeviceSelection.clearedFavoriteIfForgotten(tv.fingerprint, tv.id))
        assertEquals(laptop.fingerprint, DeviceSelection.clearedFavoriteIfForgotten(laptop.fingerprint, tv.id))
    }
}
