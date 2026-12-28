package com.dropit.sender

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ShareStartGuardTest {
    @Test
    fun unreadableSingleUriMapsToPlainErrorAndClearsPending() {
        val (readable, skipped) = ShareStartGuard.filterReadable(listOf("bad")) {
            throw SecurityException("no permission")
        }
        assertTrue(readable.isEmpty())
        assertEquals(1, skipped)
        val plan = ShareStartGuard.planStart(totalCount = 1, readableCount = readable.size)
        assertEquals(
            ShareStartGuard.StartPlan.Abort(
                ShareStartGuard.MSG_UNREADABLE_SHARED_FILE,
                clearPending = true,
            ),
            plan,
        )
    }

    @Test
    fun validUriProceedsWithZeroSkipped() {
        val (readable, skipped) = ShareStartGuard.filterReadable(listOf("ok1", "ok2")) { true }
        assertEquals(listOf("ok1", "ok2"), readable)
        assertEquals(0, skipped)
        assertEquals(
            ShareStartGuard.StartPlan.Proceed(skippedCount = 0),
            ShareStartGuard.planStart(totalCount = 2, readableCount = readable.size),
        )
    }

    @Test
    fun mixedShareKeepsReadableUrisAndCountsSkipped() {
        val (readable, skipped) = ShareStartGuard.filterReadable(listOf("good1", "denied", "good2")) {
            if (it == "denied") throw SecurityException("expired grant") else true
        }
        assertEquals(listOf("good1", "good2"), readable)
        assertEquals(1, skipped)
        assertEquals(
            ShareStartGuard.StartPlan.Proceed(skippedCount = 1),
            ShareStartGuard.planStart(totalCount = 3, readableCount = readable.size),
        )
    }

    @Test
    fun startServiceFailureReturnsPlainErrorAndClearsPending() {
        val abort = ShareStartGuard.onStartFailure()
        assertTrue(abort.clearPending)
        assertEquals(ShareStartGuard.MSG_UNREADABLE_SHARED_FILE, abort.message)
    }
}
