package com.dropit.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Calendar

class TransferHistoryTest {
    @Test
    fun encodeDecodeRoundTripAndCapsEntries() {
        var list = emptyList<HistoryEntry>()
        for (i in 1..205) {
            list = TransferHistoryCodec.append(
                list,
                HistoryEntry(
                    id = "id-$i",
                    fileName = "file_$i.mp4",
                    sizeBytes = i * 1024L,
                    timestampMs = 1_700_000_000_000L + i,
                    direction = if (i % 2 == 0) HistoryDirection.SENT else HistoryDirection.RECEIVED,
                    deviceAlias = if (i % 2 == 0) "Studio Laptop" else "Living Room TV",
                    pathOrUri = "content://media/external/downloads/$i",
                    mimeType = "video/mp4",
                ),
            )
        }
        assertEquals(TransferHistoryCodec.MAX_ENTRIES, list.size)
        assertEquals("id-205", list.first().id)

        val encoded = TransferHistoryCodec.encode(list)
        val decoded = TransferHistoryCodec.decode(encoded)
        assertEquals(list, decoded)

        assertEquals(100, TransferHistoryCodec.filter(decoded, HistoryFilter.SENT).size)
        assertEquals(100, TransferHistoryCodec.filter(decoded, HistoryFilter.RECEIVED).size)
        assertEquals(200, TransferHistoryCodec.filter(decoded, HistoryFilter.ALL).size)
    }

    @Test
    fun corruptJsonReturnsEmptyAndGrammarIsAccurate() {
        assertTrue(TransferHistoryCodec.decode("not-json").isEmpty())
        assertTrue(TransferHistoryCodec.decode(null).isEmpty())
        assertEquals("No files", TransferHistoryCodec.formatCount(0))
        assertEquals("1 file", TransferHistoryCodec.formatCount(1))
        assertEquals("9 files", TransferHistoryCodec.formatCount(9))
    }

    @Test
    fun dayGroupLabelsAndTvTileSizesMatchSpec() {
        val now = Calendar.getInstance().apply {
            set(2026, Calendar.DECEMBER, 27, 15, 0, 0)
        }.timeInMillis
        val yesterday = now - 24L * 3600L * 1000L
        val older = now - 3L * 24L * 3600L * 1000L
        assertEquals("Today", TransferHistoryCodec.dayGroupLabel(now, now))
        assertEquals("Yesterday", TransferHistoryCodec.dayGroupLabel(yesterday, now))
        assertEquals("Earlier", TransferHistoryCodec.dayGroupLabel(older, now))

        assertEquals(260 to 170, TransferHistoryCodec.tvTileSizeDp(1))
        assertEquals(230 to 170, TransferHistoryCodec.tvTileSizeDp(2))
        assertEquals(200 to 170, TransferHistoryCodec.tvTileSizeDp(3))
        assertEquals(180 to 170, TransferHistoryCodec.tvTileSizeDp(4))
        assertEquals(180 to 170, TransferHistoryCodec.tvTileSizeDp(7))
    }

    @Test
    fun resolvesMimeTypesFromExtensionWhenMissingOrOctetStream() {
        assertEquals("application/vnd.android.package-archive", TransferHistoryCodec.resolveMimeType("app.apk", "application/octet-stream"))
        assertEquals("video/mp4", TransferHistoryCodec.resolveMimeType("clip.mp4", ""))
        assertEquals("image/jpeg", TransferHistoryCodec.resolveMimeType("pic.JPG", "*/*"))
        assertEquals("application/pdf", TransferHistoryCodec.resolveMimeType("doc.pdf", null))
        assertEquals("image/png", TransferHistoryCodec.resolveMimeType("unknown", "image/png"))
        assertEquals("*/*", TransferHistoryCodec.resolveMimeType("noext", "application/octet-stream"))
    }
}
