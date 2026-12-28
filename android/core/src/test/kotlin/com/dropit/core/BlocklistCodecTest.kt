package com.dropit.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.OutputStream

class BlocklistCodecTest {
    private val fpA = "AA".repeat(32)
    private val fpB = "BB".repeat(32)

    private class FakePrefs {
        var primary: RawPrefValue = RawPrefValue.Absent
        var backup: RawPrefValue = RawPrefValue.Absent
        var writePrimaryCount = 0
        var writeBackupCount = 0

        fun load(): BlocklistLoadResult = BlocklistCodec.loadWithBackup(
            readPrimary = { primary },
            readBackup = { backup },
            writePrimary = { v ->
                writePrimaryCount++
                primary = RawPrefValue.Present(v)
                true
            },
        )

        fun save(set: Set<String>, corrupt: Boolean): Boolean = BlocklistCodec.saveWithBackup(
            newSet = set,
            isCurrentlyCorrupt = corrupt,
            readPrimary = { primary },
            writePrimary = { v ->
                writePrimaryCount++
                primary = RawPrefValue.Present(v)
                true
            },
            writeBackup = { v ->
                writeBackupCount++
                backup = RawPrefValue.Present(v)
                true
            },
        )

        fun reset(): Boolean = BlocklistCodec.resetToEmpty(
            writePrimary = { v ->
                writePrimaryCount++
                primary = RawPrefValue.Present(v)
                true
            },
            writeBackup = { v ->
                writeBackupCount++
                backup = RawPrefValue.Present(v)
                true
            },
        )
    }

    private fun dummySink(): FileSink = object : FileSink {
        override fun availableFreeBytes(): Long = 1024L * 1024L * 1024L
        override fun createPending(safeName: String, mimeType: String): PendingFileHandle = object : PendingFileHandle {
            override val outputStream: OutputStream = ByteArrayOutputStream()
            override val finalName: String = safeName
            override fun commit(): ReceivedFileEntry = ReceivedFileEntry("content://x", safeName, 0L, mimeType, 0L)
            override fun abort() {}
        }
        override fun cleanupStalePending(): Int = 0
    }

    @Test
    fun missingValidBackupRestoreAndCorruptFailClosed() {
        val prefs = FakePrefs()

        // 1. Missing primary and backup -> healthy empty list.
        val missing = prefs.load()
        assertEquals(BlocklistLoadResult.Ok(emptySet()), missing)

        // 2. Valid write persists both primary and backup.
        assertTrue(prefs.save(setOf(fpA), corrupt = false))
        assertEquals(BlocklistLoadResult.Ok(setOf(fpA)), prefs.load())

        // 3. Corrupt primary with valid backup -> restores primary from backup.
        prefs.primary = RawPrefValue.Present("{truncated")
        val restored = prefs.load()
        assertEquals(BlocklistLoadResult.RestoredFromBackup(setOf(fpA)), restored)
        assertEquals(BlocklistLoadResult.Ok(setOf(fpA)), prefs.load())

        // 4. Wrong-type primary with corrupt backup -> Corrupt, original primary preserved unchanged.
        prefs.primary = RawPrefValue.WrongType
        prefs.backup = RawPrefValue.Present("""["not-hex"]""")
        assertEquals(BlocklistLoadResult.Corrupt, prefs.load())
        assertEquals(RawPrefValue.WrongType, prefs.primary)

        // 5. Attempting normal save while corrupt refuses to overwrite primary or backup.
        val writesBefore = prefs.writePrimaryCount
        assertFalse(prefs.save(setOf(fpB), corrupt = true))
        assertEquals(writesBefore, prefs.writePrimaryCount)
        assertEquals(RawPrefValue.WrongType, prefs.primary)

        // 6. Explicit reset clears damaged blocklist cleanly and normal blocking works again.
        assertTrue(prefs.reset())
        assertEquals(BlocklistLoadResult.Ok(emptySet()), prefs.load())
        assertTrue(prefs.save(setOf(fpB), corrupt = false))
        assertEquals(BlocklistLoadResult.Ok(setOf(fpB)), prefs.load())
    }

    @Test
    fun parseStrictRejectsPartiallyCorruptArrays() {
        assertEquals(setOf(fpA), BlocklistCodec.parseStrict("""["${fpA.lowercase()}"]"""))
        assertEquals(null, BlocklistCodec.parseStrict("""["$fpA", 123]"""))
        assertEquals(null, BlocklistCodec.parseStrict("""["$fpA", "SHORT"]"""))
        assertEquals(null, BlocklistCodec.parseStrict("""{"a":1}"""))
        assertEquals(null, BlocklistCodec.parseStrict("""["$fpA""""))
    }

    @Test
    fun failClosedBlocksPinFallbackAndClipboardWhenCorrupt() {
        var corrupt = true
        val pin = "123456"
        val tm = TransferManager(
            sink = dummySink(),
            pinProvider = { pin },
            diskReserveBytes = 0L,
            isTrustedSender = { true },
            isBlockedSender = { corrupt },
            isBlocklistCorrupt = { corrupt },
        )
        val prepBody = """{"info":{"alias":"Official","version":"2.0"},"files":{"f0":{"id":"f0","fileName":"a.txt","size":4,"fileType":"text/plain"}}}"""
            .toByteArray(Charsets.UTF_8)

        // PIN-fallback with no client cert MUST be denied 403 while fail-closed.
        val deniedPin = tm.handlePrepareUpload("192.168.1.9", "pin=$pin", prepBody, clientFingerprint = null) as ServerHttpReply.Text
        assertEquals(403, deniedPin.status)
        assertEquals(BlocklistCodec.CORRUPT_BLOCKLIST_MESSAGE, deniedPin.body)

        // Trusted mTLS sender MUST also be denied 403 while fail-closed.
        val deniedMtls = tm.handlePrepareUpload("192.168.1.9", null, prepBody, clientFingerprint = fpA) as ServerHttpReply.Text
        assertEquals(403, deniedMtls.status)

        // Clipboard MUST be denied 403 while fail-closed.
        val clip = ClipboardHandler(
            isTrustedSender = { true },
            isBlockedSender = { corrupt },
            isBlocklistCorrupt = { corrupt },
            onClipboardAccepted = { _, _ -> },
        )
        val deniedClip = clip.handleIncoming("192.168.1.9", fpA, "hi".toByteArray()) as ServerHttpReply.Text
        assertEquals(403, deniedClip.status)

        // After explicit reset, PIN fallback works again.
        corrupt = false
        val okReply = tm.handlePrepareUpload("192.168.1.9", "pin=$pin", prepBody, clientFingerprint = null)
        assertTrue(okReply is ServerHttpReply.Json)
        tm.shutdown()
    }
}
