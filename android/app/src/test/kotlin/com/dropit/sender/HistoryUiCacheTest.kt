package com.dropit.sender

import com.dropit.core.HistoryDirection
import com.dropit.core.HistoryEntry
import com.dropit.core.HistoryFilter
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Calendar
import java.util.Locale

class HistoryUiCacheTest {
    private fun makeEntries(count: Int, nowMs: Long): List<HistoryEntry> =
        List(count) { i ->
            val dir = if (i % 2 == 0) HistoryDirection.RECEIVED else HistoryDirection.SENT
            val offsetMs = when {
                i < count / 3 -> i * 60_000L
                i < (count * 2) / 3 -> 24L * 3_600_000L + (i % 10) * 60_000L
                else -> 7L * 24L * 3_600_000L + (i % 10) * 60_000L
            }
            HistoryEntry(
                id = "e-$i",
                fileName = "file_$i.jpg",
                sizeBytes = (i + 1) * 1024L,
                timestampMs = nowMs - offsetMs,
                direction = dir,
                deviceAlias = if (dir == HistoryDirection.SENT) "Laptop" else "TCL TV",
                pathOrUri = "content://media/$i",
                mimeType = "image/jpeg",
            )
        }

    @Test
    fun cachesPreparedSectionsAcrossTabAndFilterSwitches() {
        val now = Calendar.getInstance().apply {
            set(2026, Calendar.DECEMBER, 27, 18, 0, 0)
            set(Calendar.MILLISECOND, 0)
        }.timeInMillis
        val entries = makeEntries(200, now)
        val cache = HistoryUiCache(nowMs = { now }, localeProvider = { Locale.US })

        val t0 = System.nanoTime()
        val all1 = cache.sectionsFor(entries, HistoryFilter.ALL)
        val firstBuildUs = (System.nanoTime() - t0) / 1_000L

        val sent = cache.sectionsFor(entries, HistoryFilter.SENT)
        val recv = cache.sectionsFor(entries, HistoryFilter.RECEIVED)
        val all2 = cache.sectionsFor(entries, HistoryFilter.ALL)

        assertEquals(1, cache.rebuildCount)
        assertSame("re-opening History must reuse cached section list", all1, all2)
        assertEquals(200, all1.sumOf { it.rows.size })
        assertEquals(100, sent.sumOf { it.rows.size })
        assertEquals(100, recv.sumOf { it.rows.size })
        assertEquals(listOf("Today", "Yesterday", "Earlier"), all1.map { it.dayLabel })

        // Verify group boundary flags match grouped card rounding.
        for (sec in all1) {
            assertTrue(sec.rows.first().isFirstInGroup)
            assertTrue(sec.rows.last().isLastInGroup)
            if (sec.rows.size > 2) {
                assertTrue(!sec.rows[1].isFirstInGroup && !sec.rows[1].isLastInGroup)
            }
        }

        // Verify all 200 keys are unique.
        val keys = all1.flatMap { s -> s.rows.map { it.key } }
        assertEquals(200, keys.toSet().size)

        println("HistoryUiCache 200-entry cold build: ${firstBuildUs} us")
    }

    @Test
    fun disambiguatesDuplicateIdsForStableLazyKeys() {
        val now = Calendar.getInstance().apply {
            set(2026, Calendar.DECEMBER, 27, 12, 0, 0)
            set(Calendar.MILLISECOND, 0)
        }.timeInMillis
        val dup1 = HistoryEntry("dup", "a.txt", 10, now, HistoryDirection.RECEIVED, "PC", "", "text/plain")
        val dup2 = HistoryEntry("dup", "b.txt", 20, now - 1000, HistoryDirection.RECEIVED, "PC", "", "text/plain")
        val cache = HistoryUiCache(nowMs = { now }, localeProvider = { Locale.US })

        val rows = cache.sectionsFor(listOf(dup1, dup2), HistoryFilter.ALL).single().rows
        assertEquals(2, rows.map { it.key }.toSet().size)
    }

    @Test
    fun rebuildsWhenEntriesChangeOrDayRollsOver() {
        var now = Calendar.getInstance().apply {
            set(2026, Calendar.DECEMBER, 27, 23, 59, 0)
            set(Calendar.MILLISECOND, 0)
        }.timeInMillis
        val e1 = HistoryEntry("1", "a.txt", 10, now, HistoryDirection.RECEIVED, "PC", "", "text/plain")
        val e2 = HistoryEntry("2", "b.txt", 20, now + 1000, HistoryDirection.SENT, "PC", "", "text/plain")
        val cache = HistoryUiCache(nowMs = { now }, localeProvider = { Locale.US })

        val s1 = cache.sectionsFor(listOf(e1), HistoryFilter.ALL)
        assertEquals("Today", s1.single().dayLabel)
        assertEquals(1, cache.rebuildCount)

        // New entry triggers rebuild.
        val s2 = cache.sectionsFor(listOf(e2, e1), HistoryFilter.ALL)
        assertEquals(2, s2.single().rows.size)
        assertEquals(2, cache.rebuildCount)

        // Day rollover triggers rebuild and moves entries into Yesterday.
        now += 2L * 60_000L // 00:01 next day
        val s3 = cache.sectionsFor(listOf(e2, e1), HistoryFilter.ALL)
        assertEquals("Yesterday", s3.single().dayLabel)
        assertEquals(3, cache.rebuildCount)
    }

    @Test
    fun clearDropsCachedSections() {
        val now = System.currentTimeMillis()
        val e1 = HistoryEntry("1", "a.txt", 10, now, HistoryDirection.RECEIVED, "PC", "", "text/plain")
        val cache = HistoryUiCache(nowMs = { now }, localeProvider = { Locale.US })
        assertEquals(1, cache.sectionsFor(listOf(e1), HistoryFilter.ALL).size)
        cache.clear()
        assertEquals(0, cache.sectionsFor(emptyList(), HistoryFilter.ALL).size)
        assertEquals(2, cache.rebuildCount)
    }
}
