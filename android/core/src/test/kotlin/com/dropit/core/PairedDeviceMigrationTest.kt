package com.dropit.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PairedDeviceMigrationTest {
    @Test
    fun migratesLegacySingleLaptopWithEncryptedPinIntact() {
        val fp = "AB".repeat(32)
        val migrated = PairedDeviceCodec.migrateLegacySingleLaptop(
            legacyIp = "192.168.1.8",
            legacyPort = 53317,
            legacyAlias = "Work Laptop",
            legacyFingerprint = fp.lowercase(),
            legacyPinIv = "dGVzdGl2",
            legacyPinCt = "dGVzdGN0",
        )
        assertNotNull(migrated)
        assertEquals("192.168.1.8", migrated!!.ip)
        assertEquals(53317, migrated.port)
        assertEquals("Work Laptop", migrated.alias)
        assertEquals(fp, migrated.fingerprint)
        assertEquals("dGVzdGl2", migrated.pinIvB64)
        assertEquals("dGVzdGN0", migrated.pinCtB64)
        assertTrue(migrated.hasPin)

        // Round-trip through JSON list encoding preserves everything.
        val encoded = PairedDeviceCodec.encode(listOf(migrated))
        val decoded = PairedDeviceCodec.decode(encoded)
        assertEquals(1, decoded.size)
        assertEquals(migrated, decoded[0])
    }

    @Test
    fun ignoresInvalidLegacyEntries() {
        assertNull(PairedDeviceCodec.migrateLegacySingleLaptop(null, 53317, "PC", "AB".repeat(32), null, null))
        assertNull(PairedDeviceCodec.migrateLegacySingleLaptop("192.168.1.8", 53317, "PC", "bad-fp", null, null))
    }

    @Test
    fun supportsMultipleDevicesAndPerDeviceForget() {
        val laptop = PairedDevice(
            id = "AA".repeat(32),
            ip = "192.168.1.8",
            port = 53317,
            alias = "Laptop",
            fingerprint = "AA".repeat(32),
            pinIvB64 = "iv1",
            pinCtB64 = "ct1",
        )
        val tv = PairedDevice(
            id = "BB".repeat(32),
            ip = "192.168.1.25",
            port = 53317,
            alias = "Living Room TV",
            fingerprint = "BB".repeat(32),
            pinIvB64 = "iv2",
            pinCtB64 = "ct2",
        )

        var list = PairedDeviceCodec.upsert(emptyList(), laptop)
        list = PairedDeviceCodec.upsert(list, tv)
        assertEquals(2, list.size)

        // Updating laptop IP keeps TV untouched.
        list = PairedDeviceCodec.upsert(list, laptop.copy(ip = "192.168.1.40"))
        assertEquals(2, list.size)
        assertEquals("192.168.1.40", list.first { it.id == laptop.id }.ip)
        assertEquals("192.168.1.25", list.first { it.id == tv.id }.ip)

        // Forget TV only; laptop remains intact.
        list = PairedDeviceCodec.remove(list, tv.id)
        assertEquals(1, list.size)
        assertEquals(laptop.id, list[0].id)
        assertEquals("iv1", list[0].pinIvB64)
    }
}
