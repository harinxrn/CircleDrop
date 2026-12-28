package com.dropit.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class FileSanitizerTest {
    @Test
    fun sanitizesDangerousFilenames() {
        assertEquals("passwd", FileSanitizer.sanitizeFilename("../../etc/passwd"))
        assertEquals("win.ini", FileSanitizer.sanitizeFilename("..\\..\\Windows\\win.ini"))
        assertEquals("photo.jpg", FileSanitizer.sanitizeFilename("C:\\Users\\foo\\photo.jpg"))
        assertEquals("secret.txt", FileSanitizer.sanitizeFilename("C:secret.txt"))
        assertEquals("file_stream.txt", FileSanitizer.sanitizeFilename("file:stream.txt"))
        assertEquals("bad_______name.txt", FileSanitizer.sanitizeFilename("bad<>\"|?*\u0001name.txt"))
        assertEquals("_CON", FileSanitizer.sanitizeFilename("CON"))
        assertEquals("_con.txt", FileSanitizer.sanitizeFilename("con.txt"))
        assertEquals("_NUL.tar.gz", FileSanitizer.sanitizeFilename("NUL.tar.gz"))
        assertEquals("_COM1", FileSanitizer.sanitizeFilename("COM1"))
        assertEquals("_lpt9.log", FileSanitizer.sanitizeFilename("lpt9.log"))
        assertEquals("trailing.txt", FileSanitizer.sanitizeFilename("trailing.txt...   "))
        assertNull(FileSanitizer.sanitizeFilename(".."))
        assertNull(FileSanitizer.sanitizeFilename("."))
        assertNull(FileSanitizer.sanitizeFilename("   "))
        assertNull(FileSanitizer.sanitizeFilename("..."))
        assertEquals("x.dropit-part.file", FileSanitizer.sanitizeFilename("x.dropit-part"))
        assertEquals("foo.png", FileSanitizer.sanitizeFilename("dir/sub/..\\foo.png"))

        val longName = "${"a".repeat(300)}.mp4"
        val sanitized = FileSanitizer.sanitizeFilename(longName)!!
        assertTrue(sanitized.toByteArray(Charsets.UTF_8).size <= FileSanitizer.MAX_FILENAME_BYTES)
        assertTrue(sanitized.endsWith(".mp4"))
    }

    @Test
    fun nextAvailableNameNeverOverwrites() {
        val existing = mutableSetOf("report.txt", "report (1).txt")
        assertEquals("report (2).txt", FileSanitizer.nextAvailableName("report.txt") { it in existing })
        assertEquals("fresh.txt", FileSanitizer.nextAvailableName("fresh.txt") { it in existing })
    }

    @Test
    fun stripsBidiOverridesAndIsolatesWhilePreservingMalayalam() {
        val spoofed = "report\u202Efdp.exe"
        val out = FileSanitizer.sanitizeFilename(spoofed)!!
        assertTrue(!out.contains('\u202E'))
        assertEquals("reportfdp.exe", out)

        val isolated = "\u2066my \u202Bfile.name\u202C\u2069.txt"
        assertEquals("my file.name.txt", FileSanitizer.sanitizeFilename(isolated))

        val malayalam = "മലയാളം രേഖ.pdf"
        assertEquals(malayalam, FileSanitizer.sanitizeFilename(malayalam))

        assertNull(FileSanitizer.sanitizeFilename("\u202E\u2066\u2069\u0007"))
        assertEquals("file", FileSanitizer.sanitizeOrFallback("\u202E\u2066"))

        assertEquals("My Phone", FileSanitizer.sanitizeDisplayText("My\u202E Phone\u2069\u0007", "Device"))
        assertEquals("ഫോൺ", FileSanitizer.sanitizeDisplayText("ഫോൺ", "Device"))
        assertEquals("Device", FileSanitizer.sanitizeDisplayText("\u202E\u2066\t\n", "Device"))
    }
}
