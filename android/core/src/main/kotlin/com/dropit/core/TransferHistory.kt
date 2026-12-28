package com.dropit.core

import org.json.JSONArray
import org.json.JSONObject
import java.util.Calendar
import java.util.UUID

enum class HistoryDirection { SENT, RECEIVED }
enum class HistoryFilter { ALL, SENT, RECEIVED }

data class HistoryEntry(
    val id: String = UUID.randomUUID().toString(),
    val fileName: String,
    val sizeBytes: Long,
    val timestampMs: Long,
    val direction: HistoryDirection,
    val deviceAlias: String,
    val pathOrUri: String,
    val mimeType: String = "*/*",
)

object TransferHistoryCodec {
    const val MAX_ENTRIES = 200

    fun append(existing: List<HistoryEntry>, entry: HistoryEntry, maxEntries: Int = MAX_ENTRIES): List<HistoryEntry> {
        val merged = ArrayList<HistoryEntry>(minOf(existing.size + 1, maxEntries))
        merged.add(entry)
        for (item in existing) {
            if (merged.size >= maxEntries) break
            if (item.id != entry.id) merged.add(item)
        }
        return merged
    }

    fun filter(entries: List<HistoryEntry>, filter: HistoryFilter): List<HistoryEntry> = when (filter) {
        HistoryFilter.ALL -> entries
        HistoryFilter.SENT -> entries.filter { it.direction == HistoryDirection.SENT }
        HistoryFilter.RECEIVED -> entries.filter { it.direction == HistoryDirection.RECEIVED }
    }

    fun encode(entries: List<HistoryEntry>): String {
        val arr = JSONArray()
        for (e in entries.take(MAX_ENTRIES)) {
            arr.put(
                JSONObject().apply {
                    put("id", e.id)
                    put("fileName", e.fileName)
                    put("sizeBytes", e.sizeBytes)
                    put("timestampMs", e.timestampMs)
                    put("direction", e.direction.name)
                    put("deviceAlias", e.deviceAlias)
                    put("pathOrUri", e.pathOrUri)
                    put("mimeType", e.mimeType)
                },
            )
        }
        return arr.toString()
    }

    fun decode(raw: String?): List<HistoryEntry> {
        if (raw.isNullOrBlank()) return emptyList()
        val arr = runCatching { JSONArray(raw) }.getOrNull() ?: return emptyList()
        val out = ArrayList<HistoryEntry>(minOf(arr.length(), MAX_ENTRIES))
        for (i in 0 until arr.length()) {
            if (out.size >= MAX_ENTRIES) break
            val o = arr.optJSONObject(i) ?: continue
            val rawName = o.optString("fileName", "").trim()
            if (rawName.isEmpty()) continue
            val name = FileSanitizer.sanitizeDisplayText(rawName, "file")
            val dir = runCatching { HistoryDirection.valueOf(o.optString("direction", "RECEIVED")) }
                .getOrDefault(HistoryDirection.RECEIVED)
            out.add(
                HistoryEntry(
                    id = o.optString("id", "").ifBlank { "${o.optLong("timestampMs", 0L)}-$i" },
                    fileName = name,
                    sizeBytes = o.optLong("sizeBytes", 0L).coerceAtLeast(0L),
                    timestampMs = o.optLong("timestampMs", 0L),
                    direction = dir,
                    deviceAlias = FileSanitizer.sanitizeDisplayText(o.optString("deviceAlias", ""), "Device"),
                    pathOrUri = o.optString("pathOrUri", ""),
                    mimeType = o.optString("mimeType", "*/*").ifBlank { "*/*" },
                ),
            )
        }
        return out
    }

    fun formatCount(count: Int): String = when (count) {
        0 -> "No files"
        1 -> "1 file"
        else -> "$count files"
    }

    fun dayGroupLabel(timestampMs: Long, nowMs: Long = System.currentTimeMillis()): String {
        val nowCal = Calendar.getInstance().apply { timeInMillis = nowMs }
        val tsCal = Calendar.getInstance().apply { timeInMillis = timestampMs }
        val nowYear = nowCal.get(Calendar.YEAR)
        val tsYear = tsCal.get(Calendar.YEAR)
        val nowDay = nowCal.get(Calendar.DAY_OF_YEAR)
        val tsDay = tsCal.get(Calendar.DAY_OF_YEAR)
        return when {
            tsYear == nowYear && tsDay == nowDay -> "Today"
            tsYear == nowYear && tsDay == nowDay - 1 -> "Yesterday"
            tsYear == nowYear - 1 && nowDay == 1 && tsDay == tsCal.getActualMaximum(Calendar.DAY_OF_YEAR) -> "Yesterday"
            else -> "Earlier"
        }
    }

    /** Resolves a specific MIME type when stored metadata is blank, wildcard, or octet-stream. */
    fun resolveMimeType(fileName: String, storedMime: String?): String {
        val clean = storedMime?.trim().orEmpty()
        if (clean.isNotEmpty() && clean != "*/*" && !clean.equals("application/octet-stream", ignoreCase = true)) {
            return clean
        }
        val ext = fileName.substringAfterLast('.', "").lowercase()
        return when (ext) {
            "apk" -> "application/vnd.android.package-archive"
            "jpg", "jpeg" -> "image/jpeg"
            "png" -> "image/png"
            "webp" -> "image/webp"
            "gif" -> "image/gif"
            "mp4" -> "video/mp4"
            "mkv" -> "video/x-matroska"
            "webm" -> "video/webm"
            "mov" -> "video/quicktime"
            "mp3" -> "audio/mpeg"
            "m4a" -> "audio/mp4"
            "flac" -> "audio/flac"
            "wav" -> "audio/wav"
            "pdf" -> "application/pdf"
            "txt", "md", "log" -> "text/plain"
            "zip" -> "application/zip"
            else -> "*/*"
        }
    }

    /** Exact TV Ready device tile sizing (widthDp to heightDp) for 960x540dp canvas. */
    fun tvTileSizeDp(deviceCount: Int): Pair<Int, Int> = when {
        deviceCount <= 1 -> 260 to 170
        deviceCount == 2 -> 230 to 170
        deviceCount == 3 -> 200 to 170
        else -> 180 to 170
    }
}
