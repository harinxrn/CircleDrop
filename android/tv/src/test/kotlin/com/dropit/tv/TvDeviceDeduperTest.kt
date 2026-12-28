package com.dropit.tv

import com.dropit.core.DiscoveredDevice
import com.dropit.core.PairedDevice
import com.dropit.core.TrustedSenderRecord
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TvDeviceDeduperTest {
    @Test
    fun dedupesSameFingerprintAndAliasPreferringSecure() {
        val fpA = "AA".repeat(32)
        val fpB = "BB".repeat(32)
        val trusted = listOf(
            TrustedSenderRecord(fpA, "Realme", 100L, 200L),
        )
        val targets = listOf(
            PairedDevice(fpA, "192.168.1.5", 53317, "Realme", fpA, null, null, PairedDevice.TRUST_LEGACY_PIN),
            PairedDevice(fpB, "192.168.1.6", 53317, "Laptop", fpB, null, null, PairedDevice.TRUST_MUTUAL_TLS),
        )
        val legacy = listOf("realme", "Laptop", "Old Phone")

        val merged = TvDeviceDeduper.merge(trusted, targets, legacy, setOf(fpA))
        assertEquals(3, merged.size)

        val realme = merged.first { it.alias == "Realme" }
        assertTrue(realme.isTrustedSecure)
        assertTrue(realme.isOnline)

        val laptop = merged.first { it.alias == "Laptop" }
        assertTrue(laptop.isTrustedSecure)

        val oldPhone = merged.first { it.alias == "Old Phone" }
        assertEquals(false, oldPhone.isTrustedSecure)
    }

    @Test
    fun promotesLegacySendTargetMatchingTrustedFingerprintOrAlias() {
        val fpTrusted = "11".repeat(32)
        val fpLegacyMatchAlias = "22".repeat(32)
        val fpUnknown = "33".repeat(32)
        val trusted = listOf(
            TrustedSenderRecord(fpTrusted, "Realme Phone", 10L, 20L),
        )
        val targets = listOf(
            PairedDevice(fpLegacyMatchAlias, "192.168.1.10", 53317, "realme phone", fpLegacyMatchAlias, "iv", "ct", PairedDevice.TRUST_LEGACY_PIN),
            PairedDevice(fpUnknown, "192.168.1.20", 53317, "Guest Tablet", fpUnknown, "iv2", "ct2", PairedDevice.TRUST_LEGACY_PIN),
        )
        val peers = listOf(
            DiscoveredDevice("192.168.1.44", 53317, "Realme Phone", "mobile", fpTrusted, "https"),
        )

        val resolved = TvDeviceDeduper.resolveSendTargets(trusted, targets, peers)
        assertEquals(2, resolved.size)

        val phone = resolved.first { it.alias == "Realme Phone" }
        assertEquals(PairedDevice.TRUST_MUTUAL_TLS, phone.trustMode)
        assertEquals(fpTrusted, phone.fingerprint)
        assertEquals("192.168.1.44", phone.ip)
        assertNull(phone.pinIvB64)
        assertNull(phone.pinCtB64)

        val guest = resolved.first { it.alias == "Guest Tablet" }
        assertEquals(PairedDevice.TRUST_LEGACY_PIN, guest.trustMode)
        assertEquals("iv2", guest.pinIvB64)
    }

    @Test
    fun formatsReceivedGrammarAndFileTypes() {
        assertEquals("No files", TvDeviceDeduper.formatReceivedCount(0))
        assertEquals("1 file", TvDeviceDeduper.formatReceivedCount(1))
        assertEquals("9 files", TvDeviceDeduper.formatReceivedCount(9))
        assertEquals("Received 1 file", TvDeviceDeduper.formatReceivedBanner(1))
        assertEquals("Received 9 files", TvDeviceDeduper.formatReceivedBanner(9))

        assertEquals(TvFileKind.APK to "APK", TvDeviceDeduper.classifyFile("app.apk", "application/octet-stream"))
        assertEquals(TvFileKind.VIDEO to "Video", TvDeviceDeduper.classifyFile("clip.mp4", "video/mp4"))
        assertEquals(TvFileKind.IMAGE to "Image", TvDeviceDeduper.classifyFile("pic.jpg", "image/jpeg"))
        assertEquals(TvFileKind.DOCUMENT to "Document", TvDeviceDeduper.classifyFile("note.pdf", "application/pdf"))
        assertEquals(TvFileKind.AUDIO to "Audio", TvDeviceDeduper.classifyFile("song.mp3", "audio/mpeg"))
        assertEquals(TvFileKind.GENERIC to "File", TvDeviceDeduper.classifyFile("data.bin", "application/octet-stream"))
    }
}
