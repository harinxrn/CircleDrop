package com.dropit.sender

/**
 * Pure decision helper for validating incoming share URIs before forwarding to
 * TransferService. Never logs URIs, filenames, paths, PINs, or tokens.
 */
object ShareStartGuard {
    const val MSG_UNREADABLE_SHARED_FILE = "Could not read the shared file. Try sharing it again."
    const val MSG_UNREADABLE_SOME_SHARED_FILES = "Some shared files could not be read and were skipped."

    sealed interface StartPlan {
        data class Proceed(val skippedCount: Int) : StartPlan
        data class Abort(val message: String, val clearPending: Boolean) : StartPlan
    }

    /**
     * Evaluates each candidate item safely. Any exception thrown by [canRead]
     * (such as SecurityException for missing/expired grants) marks that item unreadable.
     */
    fun <T> filterReadable(items: List<T>, canRead: (T) -> Boolean): Pair<List<T>, Int> {
        if (items.isEmpty()) return emptyList<T>() to 0
        val readable = ArrayList<T>(items.size)
        var skipped = 0
        for (item in items) {
            val ok = try {
                canRead(item)
            } catch (_: SecurityException) {
                false
            } catch (_: Exception) {
                false
            }
            if (ok) readable.add(item) else skipped += 1
        }
        return readable to skipped
    }

    fun planStart(totalCount: Int, readableCount: Int): StartPlan {
        if (totalCount <= 0 || readableCount <= 0) {
            return StartPlan.Abort(MSG_UNREADABLE_SHARED_FILE, clearPending = true)
        }
        return StartPlan.Proceed(skippedCount = (totalCount - readableCount).coerceAtLeast(0))
    }

    fun onStartFailure(): StartPlan.Abort =
        StartPlan.Abort(MSG_UNREADABLE_SHARED_FILE, clearPending = true)
}
