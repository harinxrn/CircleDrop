package com.dropit.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LogRedactorTest {
    @Test
    fun redactsFullFingerprintToFirst8() {
        val fp = "a1b2c3d4e5f60718293a4b5c6d7e8f90a1b2c3d4e5f60718293a4b5c6d7e8f90"
        val out = LogRedactor.redact("peer fp=$fp ok")
        assertFalse(out.contains(fp))
        assertTrue(out.contains("fp=a1b2c3d4..."))
    }

    @Test
    fun redactsPathsAndUsernames() {
        val win = LogRedactor.redact("""path C:\Users\alice\Downloads\DropIT\file.mp4""")
        assertFalse(win.contains("alice"))
        assertTrue(win.contains("""C:\Users\<user>"""))

        val unix = LogRedactor.redact("path /home/bob/DropIT/a.txt")
        assertFalse(unix.contains("bob"))
        assertTrue(unix.contains("/home/<user>"))

        val android = LogRedactor.redact("open /storage/emulated/0/Download/DropIT/secret.pdf")
        assertFalse(android.contains("secret.pdf"))
        assertTrue(android.contains("<storage-path>"))
    }

    @Test
    fun redactsPinTokenSessionAndNonce() {
        val out = LogRedactor.redact("POST /x?pin=482913&token=tok_secret&sessionId=s999&nonce=nn88")
        assertFalse(out.contains("482913"))
        assertFalse(out.contains("tok_secret"))
        assertFalse(out.contains("s999"))
        assertFalse(out.contains("nn88"))
        assertTrue(out.contains("pin=<redacted>"))
        assertTrue(out.contains("token=<redacted>"))
        assertTrue(out.contains("sessionId=<redacted>"))
        assertTrue(out.contains("nonce=<redacted>"))
    }

    @Test
    fun safeExceptionLabelDropsRawMessage() {
        val err = IllegalStateException("/storage/emulated/0/secret.txt pin=123456")
        assertEquals("IllegalStateException", LogRedactor.safeExceptionLabel(err))
    }
}
