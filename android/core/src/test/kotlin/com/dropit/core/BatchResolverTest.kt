package com.dropit.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.FileNotFoundException

class BatchResolverTest {
    @Test
    fun oneBadFileOrNoFilenameDoesNotKillBatchAndSkipsCountCleanly() {
        val raw = listOf("ok1.jpg", "broken-no-filename", "ok2.mp4", "unreadable.bin", "ok3.pdf")
        val res = BatchResolver.resolveAll(raw) { _, name ->
            when (name) {
                "broken-no-filename" -> throw FileNotFoundException("No filename found")
                "unreadable.bin" -> throw SecurityException("Cannot open file")
                else -> name
            }
        }
        assertEquals(listOf("ok1.jpg", "ok2.mp4", "ok3.pdf"), res.valid)
        assertEquals(2, res.skippedCount)

        val summary = BatchResolver.formatCompletionSummary(
            sentCount = res.valid.size,
            bytesTotal = 2048L,
            skippedCount = res.skippedCount,
            targetAlias = "Laptop",
        )
        assertTrue(summary.contains("Sent 3 files"))
        assertTrue(summary.contains("2 files could not be sent"))
    }

    @Test
    fun allBadBatchReturnsEmptyValidAndClearError() {
        val res = BatchResolver.resolveAll(listOf("bad1", "bad2")) { _, _ ->
            throw FileNotFoundException("No filename found")
        }
        assertTrue(res.valid.isEmpty())
        assertEquals(2, res.skippedCount)
        assertEquals(
            "2 files could not be read. Nothing was sent.",
            BatchResolver.formatAllSkippedError(res.skippedCount),
        )
    }

    @Test
    fun normalManyFileBatchHasZeroSkippedAndCleanSummary() {
        val batch = (1..55).map { "photo_$it.jpg" }
        val res = BatchResolver.resolveAll(batch) { _, name -> name }
        assertEquals(55, res.valid.size)
        assertEquals(0, res.skippedCount)
        assertEquals(
            "Sent 55 files (1.0 KiB) to Laptop",
            BatchResolver.formatCompletionSummary(55, 1024L, 0, "Laptop"),
        )
    }
}
