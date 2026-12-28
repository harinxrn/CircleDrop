package com.dropit.core

import kotlinx.coroutines.CancellationException

data class BatchResolveResult<T>(
    val valid: List<T>,
    val skippedCount: Int,
)

/**
 * Resolves multi-file send batches per item so one bad/unreadable file
 * (e.g. an incomplete browser download throwing "No filename found")
 * never kills the rest of the batch.
 */
object BatchResolver {
    fun <I, O> resolveAll(
        items: List<I>,
        resolveOne: (index: Int, item: I) -> O,
    ): BatchResolveResult<O> {
        val valid = ArrayList<O>(items.size)
        var skipped = 0
        for ((idx, item) in items.withIndex()) {
            try {
                valid.add(resolveOne(idx, item))
            } catch (e: CancellationException) {
                throw e
            } catch (_: Throwable) {
                skipped++
            }
        }
        return BatchResolveResult(valid = valid, skippedCount = skipped)
    }

    fun formatCompletionSummary(
        sentCount: Int,
        bytesTotal: Long,
        skippedCount: Int,
        targetAlias: String,
    ): String {
        val sentWord = if (sentCount == 1) "file" else "files"
        val base = "Sent $sentCount $sentWord (${Protocol.formatBytes(bytesTotal)}) to $targetAlias"
        if (skippedCount <= 0) return base
        val skipWord = if (skippedCount == 1) "file" else "files"
        return "$base · $skippedCount $skipWord could not be sent"
    }

    fun formatAllSkippedError(skippedCount: Int): String {
        val word = if (skippedCount == 1) "file" else "files"
        return "$skippedCount $word could not be read. Nothing was sent."
    }
}
