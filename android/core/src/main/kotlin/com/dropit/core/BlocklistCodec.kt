package com.dropit.core

import org.json.JSONArray

sealed class RawPrefValue {
    data object Absent : RawPrefValue()
    data class Present(val value: String) : RawPrefValue()
    data object WrongType : RawPrefValue()
}

sealed class BlocklistLoadResult {
    data class Ok(val fingerprints: Set<String>) : BlocklistLoadResult()
    data class RestoredFromBackup(val fingerprints: Set<String>) : BlocklistLoadResult()
    data object Corrupt : BlocklistLoadResult()
}

/**
 * Fail-closed codec and backup manager for `blocked_fingerprints_v1`.
 *
 * - Missing primary AND missing backup -> empty healthy blocklist.
 * - Corrupt/wrong-type/unparseable primary with valid backup -> restores primary from backup.
 * - Corrupt/wrong-type/unparseable primary with missing/corrupt backup -> Corrupt (fail-closed).
 * - Corrupt primary is never overwritten during normal startup, pairing, promotion, or Forget flows.
 */
object BlocklistCodec {
    const val CORRUPT_BLOCKLIST_MESSAGE =
        "Blocked-device list is damaged on this receiver. Reset it in Settings to continue."

    fun parseStrict(raw: String): Set<String>? {
        val trimmed = raw.trim()
        if (!trimmed.startsWith("[") || !trimmed.endsWith("]")) return null
        val arr = try {
            JSONArray(trimmed)
        } catch (_: Exception) {
            return null
        }
        val out = HashSet<String>(arr.length())
        for (i in 0 until arr.length()) {
            val item = arr.opt(i)
            if (item !is String) return null
            if (!TlsPinning.isValidSha256Hex(item)) return null
            out.add(TlsPinning.normalizeHex(item))
        }
        return out
    }

    fun encode(fingerprints: Set<String>): String {
        val arr = JSONArray()
        fingerprints.sorted().forEach { fp ->
            if (TlsPinning.isValidSha256Hex(fp)) {
                arr.put(TlsPinning.normalizeHex(fp))
            }
        }
        return arr.toString()
    }

    fun loadWithBackup(
        readPrimary: () -> RawPrefValue,
        readBackup: () -> RawPrefValue,
        writePrimary: (String) -> Boolean,
    ): BlocklistLoadResult {
        val primary = readPrimary()
        val backup = readBackup()

        val primarySet = when (primary) {
            is RawPrefValue.Present -> parseStrict(primary.value)
            RawPrefValue.Absent, RawPrefValue.WrongType -> null
        }
        if (primary is RawPrefValue.Present && primarySet != null) {
            return BlocklistLoadResult.Ok(primarySet)
        }

        val backupSet = when (backup) {
            is RawPrefValue.Present -> parseStrict(backup.value)
            RawPrefValue.Absent, RawPrefValue.WrongType -> null
        }

        if (primary is RawPrefValue.Absent && backup is RawPrefValue.Absent) {
            return BlocklistLoadResult.Ok(emptySet())
        }

        if (backupSet != null) {
            val restoredEncoded = encode(backupSet)
            writePrimary(restoredEncoded)
            return BlocklistLoadResult.RestoredFromBackup(backupSet)
        }

        return BlocklistLoadResult.Corrupt
    }

    /**
     * Writes an updated blocklist safely:
     * 1. Refuses to overwrite when currently fail-closed (corrupt).
     * 2. Snapshots the current valid primary into backup BEFORE updating primary.
     * 3. Updates primary, then updates backup with the new valid snapshot.
     */
    fun saveWithBackup(
        newSet: Set<String>,
        isCurrentlyCorrupt: Boolean,
        readPrimary: () -> RawPrefValue,
        writePrimary: (String) -> Boolean,
        writeBackup: (String) -> Boolean,
    ): Boolean {
        if (isCurrentlyCorrupt) return false
        val encoded = encode(newSet)
        val cur = readPrimary()
        if (cur is RawPrefValue.Present && parseStrict(cur.value) != null) {
            if (!writeBackup(cur.value)) return false
        }
        if (!writePrimary(encoded)) return false
        return writeBackup(encoded)
    }

    /**
     * Explicitly resets a damaged blocklist after confirmed user action.
     */
    fun resetToEmpty(
        writePrimary: (String) -> Boolean,
        writeBackup: (String) -> Boolean,
    ): Boolean {
        val empty = "[]"
        val okPrimary = writePrimary(empty)
        val okBackup = writeBackup(empty)
        return okPrimary && okBackup
    }
}
