package com.dropit.tv

import com.dropit.core.HistoryDirection
import com.dropit.core.HistoryEntry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TvHistoryOpenerTest {
    private fun entry(name: String, pathOrUri: String, mime: String = "", dir: HistoryDirection = HistoryDirection.SENT) =
        HistoryEntry(
            fileName = name,
            sizeBytes = 1024L,
            timestampMs = 1L,
            direction = dir,
            deviceAlias = "Phone",
            pathOrUri = pathOrUri,
            mimeType = mime,
        )

    @Test
    fun sentAbsolutePathResolvesViaMediaStoreOrFileProviderAndNeverFileUri() {
        val sent = entry("photo.jpg", "/storage/emulated/0/Download/photo.jpg", "image/jpeg")

        val viaMediaStore = TvHistoryOpener.resolve(
            sent,
            fileExists = { true },
            lookupMediaStoreUri = { "content://media/external/file/42" },
            createFileProviderUri = { "content://com.dropit.tv.fileprovider/downloads/photo.jpg" },
        ) as HistoryOpenTarget.ContentUri
        assertEquals("content://media/external/file/42", viaMediaStore.uriString)
        assertEquals("image/jpeg", viaMediaStore.mimeType)
        assertFalse(viaMediaStore.uriString.startsWith("file://"))

        val viaProvider = TvHistoryOpener.resolve(
            sent,
            fileExists = { true },
            lookupMediaStoreUri = { null },
            createFileProviderUri = { "content://com.dropit.tv.fileprovider/downloads/photo.jpg" },
        ) as HistoryOpenTarget.ContentUri
        assertEquals("content://com.dropit.tv.fileprovider/downloads/photo.jpg", viaProvider.uriString)
        assertFalse(viaProvider.uriString.startsWith("file://"))

        // Raw file:// path must NEVER be passed through.
        val rawFile = TvHistoryOpener.resolve(entry("bad.jpg", "file:///sdcard/bad.jpg"))
        assertTrue(rawFile is HistoryOpenTarget.Unavailable)
    }

    @Test
    fun receivedContentUriUnchangedAndMissingFileShowsUnavailable() {
        val received = entry(
            "clip.mp4",
            "content://media/external/downloads/99",
            "video/mp4",
            dir = HistoryDirection.RECEIVED,
        )
        val ok = TvHistoryOpener.resolve(received) as HistoryOpenTarget.ContentUri
        assertEquals("content://media/external/downloads/99", ok.uriString)
        assertEquals("video/mp4", ok.mimeType)

        val missing = TvHistoryOpener.resolve(
            entry("gone.pdf", "/storage/emulated/0/Download/gone.pdf", "application/pdf"),
            fileExists = { false },
        ) as HistoryOpenTarget.Unavailable
        assertTrue(missing.message.contains("no longer available"))

        val outside = TvHistoryOpener.resolve(
            entry("secret.txt", "/data/other/secret.txt", "text/plain"),
            fileExists = { true },
            lookupMediaStoreUri = { null },
            createFileProviderUri = { null },
        ) as HistoryOpenTarget.Unavailable
        assertTrue(outside.message.contains("no longer available"))
    }

    @Test
    fun resolvesCommonMimeTypesAndUnknownFallback() {
        assertEquals("application/vnd.android.package-archive", TvHistoryOpener.resolveMimeType("app.apk", "application/octet-stream"))
        assertEquals("image/png", TvHistoryOpener.resolveMimeType("pic.png", ""))
        assertEquals("video/mp4", TvHistoryOpener.resolveMimeType("vid.mp4", ""))
        assertEquals("audio/mpeg", TvHistoryOpener.resolveMimeType("song.mp3", ""))
        assertEquals("application/pdf", TvHistoryOpener.resolveMimeType("doc.pdf", ""))
        assertEquals("text/plain", TvHistoryOpener.resolveMimeType("note.txt", ""))
        assertEquals("application/zip", TvHistoryOpener.resolveMimeType("arc.zip", ""))
        assertEquals("*/*", TvHistoryOpener.resolveMimeType("mystery.bin", ""))
    }
}
