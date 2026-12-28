package com.dropit.sender

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class ShareSafetyTest {
    @Test
    fun rejectsExternalFileSchemeAndKeepsContentInMixedShare() {
        assertFalse(ShareIntentParser.isAllowedExternalScheme("file"))
        assertFalse(ShareIntentParser.isAllowedExternalScheme("FILE"))
        assertFalse(ShareIntentParser.isAllowedExternalScheme(null))
        assertTrue(ShareIntentParser.isAllowedExternalScheme("content"))
        assertTrue(ShareIntentParser.isAllowedExternalScheme("CONTENT"))

        val mixed = listOf(
            "file" to "file:///data/data/com.dropit.sender/shared_prefs/dropit_secure_prefs.xml",
            "content" to "content://media/external/images/42",
            "file" to "file:///sdcard/photo.jpg",
            "content" to "content://com.android.providers.downloads.documents/document/7",
        )
        val filtered = ShareIntentParser.filterExternalItems(mixed)
        assertEquals(
            listOf(
                "content://media/external/images/42",
                "content://com.android.providers.downloads.documents/document/7",
            ),
            filtered,
        )
    }

    @Test
    fun canonicalSharedBoundaryRejectsCacheDirSiblingDotDotAndSymlink() {
        val root = Files.createTempDirectory("cd-share-test").toFile()
        try {
            val cacheDir = File(root, "cache").apply { mkdirs() }
            val sharedDir = File(cacheDir, "shared").apply { mkdirs() }
            val siblingDir = File(cacheDir, "shared_evil").apply { mkdirs() }
            val insideFile = File(sharedDir, "note.txt").apply { writeText("ok") }
            val siblingFile = File(siblingDir, "secret.txt").apply { writeText("nope") }
            val outsideFile = File(root, "outside.txt").apply { writeText("nope") }
            val dotDotFile = File(sharedDir, "../shared_evil/secret.txt")

            assertTrue(ShareIntentParser.isStrictlyInsideSharedDir(cacheDir, insideFile))
            assertFalse(ShareIntentParser.isStrictlyInsideSharedDir(cacheDir, cacheDir))
            assertFalse(ShareIntentParser.isStrictlyInsideSharedDir(cacheDir, sharedDir))
            assertFalse(ShareIntentParser.isStrictlyInsideSharedDir(cacheDir, siblingFile))
            assertFalse(ShareIntentParser.isStrictlyInsideSharedDir(cacheDir, outsideFile))
            assertFalse(ShareIntentParser.isStrictlyInsideSharedDir(cacheDir, dotDotFile))

            // Best-effort symlink check (may require elevated privilege on Windows).
            val linkFile = File(sharedDir, "escape_link.txt")
            val created = runCatching {
                Files.createSymbolicLink(linkFile.toPath(), outsideFile.toPath())
                true
            }.getOrDefault(false)
            if (created) {
                assertFalse(ShareIntentParser.isStrictlyInsideSharedDir(cacheDir, linkFile))
            }
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun enforcesSharedTextCapAndEmptyHistoryPathForDeletedTemp() {
        val under = "a".repeat(ShareIntentParser.MAX_SHARED_TEXT_BYTES)
        val over = "a".repeat(ShareIntentParser.MAX_SHARED_TEXT_BYTES + 1)
        assertTrue(ShareIntentParser.isSharedTextWithinLimit(under))
        assertFalse(ShareIntentParser.isSharedTextWithinLimit(over))

        // Multi-byte UTF-8 check: 4 bytes per emoji codepoint exceeds 10 MB with fewer chars.
        val emojiOver = "\uD83D\uDE00".repeat((ShareIntentParser.MAX_SHARED_TEXT_BYTES / 4) + 1)
        assertFalse(ShareIntentParser.isSharedTextWithinLimit(emojiOver))

        assertEquals("", ShareIntentParser.historyPathFor(isTempFile = true, uriString = "file:///cache/shared/x.txt"))
        assertEquals(
            "content://media/external/images/99",
            ShareIntentParser.historyPathFor(isTempFile = false, uriString = "content://media/external/images/99"),
        )
    }

    @Test
    fun staleSweepDeletesOnlyOldFilesInsideSharedDir() {
        val root = Files.createTempDirectory("cd-sweep-test").toFile()
        try {
            val cacheDir = File(root, "cache").apply { mkdirs() }
            val sharedDir = File(cacheDir, "shared").apply { mkdirs() }
            val outsideOld = File(cacheDir, "keep_outside.txt").apply { writeText("keep") }
            val staleInside = File(sharedDir, "old.txt").apply { writeText("old") }
            val freshInside = File(sharedDir, "fresh.txt").apply { writeText("fresh") }

            val nowMs = 10_000_000_000L
            outsideOld.setLastModified(nowMs - ShareIntentParser.STALE_TEMP_AGE_MS - 10_000L)
            staleInside.setLastModified(nowMs - ShareIntentParser.STALE_TEMP_AGE_MS - 10_000L)
            freshInside.setLastModified(nowMs - 60_000L)

            val deleted = ShareIntentParser.sweepStaleSharedFiles(cacheDir, nowMs = nowMs)
            assertEquals(1, deleted)
            assertFalse(staleInside.exists())
            assertTrue(freshInside.exists())
            assertTrue(outsideOld.exists())
        } finally {
            root.deleteRecursively()
        }
    }
}
