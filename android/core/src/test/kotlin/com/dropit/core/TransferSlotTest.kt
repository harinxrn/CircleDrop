package com.dropit.core

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class TransferSlotTest {

    private class MemorySink : FileSink {
        val aborted = AtomicInteger(0)
        val committed = AtomicInteger(0)

        override fun availableFreeBytes(): Long = 1024L * 1024L * 1024L

        override fun createPending(safeName: String, mimeType: String): PendingFileHandle {
            val out = ByteArrayOutputStream()
            return object : PendingFileHandle {
                override val outputStream: OutputStream = out
                override val finalName: String = safeName
                override fun commit(): ReceivedFileEntry {
                    committed.incrementAndGet()
                    return ReceivedFileEntry("content://test/$safeName", safeName, out.size().toLong(), mimeType, 0L)
                }
                override fun abort() {
                    aborted.incrementAndGet()
                }
            }
        }

        override fun cleanupStalePending(): Int = 0
    }

    private fun prepareBody(count: Int, size: Long): ByteArray {
        val files = JSONObject()
        for (i in 0 until count) {
            files.put(
                "f$i",
                JSONObject()
                    .put("id", "f$i")
                    .put("fileName", "file$i.bin")
                    .put("size", size)
                    .put("fileType", "application/octet-stream"),
            )
        }
        return JSONObject()
            .put("info", JSONObject().put("alias", "Sender").put("version", "2.0"))
            .put("files", files)
            .toString()
            .toByteArray(Charsets.UTF_8)
    }

    private fun parsePrepare(reply: ServerHttpReply): Pair<String, Map<String, String>> {
        val json = (reply as ServerHttpReply.Json).body
        val obj = JSONObject(json)
        val sid = obj.getString("sessionId")
        val fObj = obj.getJSONObject("files")
        val map = HashMap<String, String>()
        for (k in fObj.keys()) map[k] = fObj.getString(k)
        return sid to map
    }

    private fun replyStatus(reply: ServerHttpReply): Int = when (reply) {
        is ServerHttpReply.Empty -> reply.status
        is ServerHttpReply.Json -> reply.status
        is ServerHttpReply.Text -> reply.status
    }

    private fun head(size: Long) = ParsedHttpRequest(
        method = "POST",
        path = Protocol.PATH_UPLOAD,
        query = null,
        contentLength = size,
        chunked = false,
    )

    @Test
    fun saturatedSlotsRejectInvalid403AndExtraValid503ImmediatelyAndReuseAfterCancel() {
        val sink = MemorySink()
        val mgr = TransferManager(
            sink = sink,
            pinProvider = { "123456" },
            diskReserveBytes = 0L,
            idleTimeoutMs = 30_000L,
        )
        val ip = "192.168.1.40"
        val (sid, tokens) = parsePrepare(mgr.handlePrepareUpload(ip, "pin=123456", prepareBody(4, 4L)))

        val allClaimed = CountDownLatch(TransferManager.MAX_PARALLEL_UPLOADS)
        val releaseUploads = CountDownLatch(1)
        val executor = Executors.newCachedThreadPool()
        val activeFutures = (0 until TransferManager.MAX_PARALLEL_UPLOADS).map { i ->
            val blockingStream = object : InputStream() {
                private var signaled = false
                override fun read(): Int {
                    if (!signaled) {
                        signaled = true
                        allClaimed.countDown()
                    }
                    releaseUploads.await(5, TimeUnit.SECONDS)
                    return -1
                }
            }
            executor.submit<Int> {
                val r = mgr.handleUpload(ip, "sessionId=$sid&fileId=f$i&token=${tokens.getValue("f$i")}", head(4L), blockingStream)
                replyStatus(r)
            }
        }

        try {
            assertTrue("all upload slots should become occupied", allClaimed.await(2, TimeUnit.SECONDS))

            // 1. Invalid token must return 403 immediately while slots are full.
            val badFuture = executor.submit<Int> {
                replyStatus(mgr.handleUpload(ip, "sessionId=$sid&fileId=f3&token=wrong-token", head(4L), ByteArrayInputStream("test".toByteArray())))
            }
            assertEquals(403, badFuture.get(500, TimeUnit.MILLISECONDS))

            // 2. Extra valid upload must return 503 immediately instead of parking.
            val busyFuture = executor.submit<Int> {
                replyStatus(mgr.handleUpload(ip, "sessionId=$sid&fileId=f3&token=${tokens.getValue("f3")}", head(4L), ByteArrayInputStream("test".toByteArray())))
            }
            assertEquals(503, busyFuture.get(500, TimeUnit.MILLISECONDS))

            // 3. Cancel must succeed immediately while slots are saturated.
            assertEquals(200, replyStatus(mgr.handleCancel(ip, "sessionId=$sid")))
            releaseUploads.countDown()
            activeFutures.forEach { it.get(2, TimeUnit.SECONDS) }

            // 4. Slots are reusable afterwards for a new many-file transfer (sequential batches <= MAX_PARALLEL_UPLOADS).
            val (sid2, tokens2) = parsePrepare(mgr.handlePrepareUpload(ip, "pin=123456", prepareBody(5, 4L)))
            for (i in 0 until 5) {
                val status = replyStatus(
                    mgr.handleUpload(
                        ip,
                        "sessionId=$sid2&fileId=f$i&token=${tokens2.getValue("f$i")}",
                        head(4L),
                        ByteArrayInputStream("test".toByteArray()),
                    ),
                )
                assertEquals(200, status)
            }
            assertEquals(5, sink.committed.get())
        } finally {
            releaseUploads.countDown()
            executor.shutdownNow()
        }
    }
}
