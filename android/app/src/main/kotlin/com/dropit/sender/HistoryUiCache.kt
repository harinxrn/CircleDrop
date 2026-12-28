package com.dropit.sender

import com.dropit.core.HistoryDirection
import com.dropit.core.HistoryEntry
import com.dropit.core.HistoryFilter
import com.dropit.core.Protocol
import com.dropit.core.TransferHistoryCodec
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

data class HistoryRowModel(
    val key: String,
    val entry: HistoryEntry,
    val isSent: Boolean,
    val subtitle: String,
    val isFirstInGroup: Boolean,
    val isLastInGroup: Boolean,
)

data class HistoryDaySection(
    val dayLabel: String,
    val countLabel: String,
    val rows: List<HistoryRowModel>,
)

/**
 * Bounded, main-thread-cheap cache for phone History rows.
 *
 * Precomputes day grouping (using one Calendar pair instead of 2 per row),
 * formatted time/size/direction strings, and unique stable LazyColumn keys
 * once per `(entries, day)` change, and reuses the prepared sections across
 * Home / History / Settings tab switches and filter toggles.
 *
 * Memory is bounded strictly by the existing History list cap (200 entries).
 */
class HistoryUiCache(
    private val nowMs: () -> Long = { System.currentTimeMillis() },
    private val localeProvider: () -> Locale = { Locale.getDefault() },
) {
    private var cachedEntriesRef: List<HistoryEntry>? = null
    private var cachedEntriesSize: Int = -1
    private var cachedEntriesHeadId: String? = null
    private var cachedEntriesTailId: String? = null
    private var cachedTodayStartMs: Long = Long.MIN_VALUE
    private var cachedLocale: Locale? = null
    private var cachedByFilter: Map<HistoryFilter, List<HistoryDaySection>> = emptyMap()

    var rebuildCount: Int = 0
        private set

    fun sectionsFor(
        entries: List<HistoryEntry>,
        filter: HistoryFilter,
    ): List<HistoryDaySection> {
        val now = nowMs()
        val locale = localeProvider()
        val (todayStart, yesterdayStart) = dayBoundaries(now)
        val sameEntries = cachedEntriesRef === entries || (
            entries.size == cachedEntriesSize &&
                entries.firstOrNull()?.id == cachedEntriesHeadId &&
                entries.lastOrNull()?.id == cachedEntriesTailId
            )
        if (!sameEntries || cachedTodayStartMs != todayStart || cachedLocale != locale) {
            cachedEntriesRef = entries
            cachedEntriesSize = entries.size
            cachedEntriesHeadId = entries.firstOrNull()?.id
            cachedEntriesTailId = entries.lastOrNull()?.id
            cachedTodayStartMs = todayStart
            cachedLocale = locale
            cachedByFilter = buildAllFilters(entries, todayStart, yesterdayStart, locale)
            rebuildCount += 1
        }
        return cachedByFilter[filter].orEmpty()
    }

    fun clear() {
        cachedEntriesRef = null
        cachedEntriesSize = -1
        cachedEntriesHeadId = null
        cachedEntriesTailId = null
        cachedTodayStartMs = Long.MIN_VALUE
        cachedLocale = null
        cachedByFilter = emptyMap()
    }

    private fun buildAllFilters(
        entries: List<HistoryEntry>,
        todayStart: Long,
        yesterdayStart: Long,
        locale: Locale,
    ): Map<HistoryFilter, List<HistoryDaySection>> {
        if (entries.isEmpty()) {
            return mapOf(
                HistoryFilter.ALL to emptyList(),
                HistoryFilter.SENT to emptyList(),
                HistoryFilter.RECEIVED to emptyList(),
            )
        }
        val timeFmt = SimpleDateFormat("HH:mm", locale)
        val allToday = ArrayList<PreparedBase>()
        val allYesterday = ArrayList<PreparedBase>()
        val allEarlier = ArrayList<PreparedBase>()
        val sentToday = ArrayList<PreparedBase>()
        val sentYesterday = ArrayList<PreparedBase>()
        val sentEarlier = ArrayList<PreparedBase>()
        val recvToday = ArrayList<PreparedBase>()
        val recvYesterday = ArrayList<PreparedBase>()
        val recvEarlier = ArrayList<PreparedBase>()

        val seenKeys = HashMap<String, Int>(entries.size)
        val reusableDate = Date()

        for (entry in entries) {
            val baseKey = entry.id.ifBlank { "${entry.timestampMs}-${entry.fileName}" }
            val count = (seenKeys[baseKey] ?: 0) + 1
            seenKeys[baseKey] = count
            val uniqueKey = if (count == 1) baseKey else "$baseKey#$count"

            val isSent = entry.direction == HistoryDirection.SENT
            val dirLabel = if (isSent) "Sent to ${entry.deviceAlias}" else "From ${entry.deviceAlias}"
            reusableDate.time = entry.timestampMs
            val tStr = runCatching { timeFmt.format(reusableDate) }.getOrDefault("")
            val subtitle = "$dirLabel · ${Protocol.formatBytes(entry.sizeBytes)} · $tStr"
            val item = PreparedBase(uniqueKey, entry, isSent, subtitle)

            when {
                entry.timestampMs >= todayStart -> {
                    allToday.add(item)
                    if (isSent) sentToday.add(item) else recvToday.add(item)
                }
                entry.timestampMs >= yesterdayStart -> {
                    allYesterday.add(item)
                    if (isSent) sentYesterday.add(item) else recvYesterday.add(item)
                }
                else -> {
                    allEarlier.add(item)
                    if (isSent) sentEarlier.add(item) else recvEarlier.add(item)
                }
            }
        }

        return mapOf(
            HistoryFilter.ALL to toSections(allToday, allYesterday, allEarlier),
            HistoryFilter.SENT to toSections(sentToday, sentYesterday, sentEarlier),
            HistoryFilter.RECEIVED to toSections(recvToday, recvYesterday, recvEarlier),
        )
    }

    private fun toSections(
        today: List<PreparedBase>,
        yesterday: List<PreparedBase>,
        earlier: List<PreparedBase>,
    ): List<HistoryDaySection> {
        val out = ArrayList<HistoryDaySection>(3)
        if (today.isNotEmpty()) out.add(toSection("Today", today))
        if (yesterday.isNotEmpty()) out.add(toSection("Yesterday", yesterday))
        if (earlier.isNotEmpty()) out.add(toSection("Earlier", earlier))
        return out
    }

    private fun toSection(day: String, items: List<PreparedBase>): HistoryDaySection {
        val lastIdx = items.lastIndex
        val rows = List(items.size) { idx ->
            val p = items[idx]
            HistoryRowModel(
                key = p.key,
                entry = p.entry,
                isSent = p.isSent,
                subtitle = p.subtitle,
                isFirstInGroup = idx == 0,
                isLastInGroup = idx == lastIdx,
            )
        }
        return HistoryDaySection(
            dayLabel = day,
            countLabel = TransferHistoryCodec.formatCount(items.size),
            rows = rows,
        )
    }

    private fun dayBoundaries(now: Long): Pair<Long, Long> {
        val cal = Calendar.getInstance().apply {
            timeInMillis = now
            set(Calendar.HOUR_OF_DAY, 0)
            set(Calendar.MINUTE, 0)
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)
        }
        val todayStart = cal.timeInMillis
        cal.add(Calendar.DAY_OF_YEAR, -1)
        val yesterdayStart = cal.timeInMillis
        return todayStart to yesterdayStart
    }

    private class PreparedBase(
        val key: String,
        val entry: HistoryEntry,
        val isSent: Boolean,
        val subtitle: String,
    )
}
