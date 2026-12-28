package com.dropit.tv

import com.dropit.core.FileSanitizer
import com.dropit.core.FileSink
import com.dropit.core.ParsedHttpRequest
import com.dropit.core.PendingFileHandle
import com.dropit.core.ReceivedFileEntry
import com.dropit.core.ServerHttpReply
import com.dropit.core.TlsPinning
import com.dropit.core.TransferManager
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.File
import java.io.FileOutputStream
import java.io.OutputStream
import java.nio.file.Files

class TvTransferManagerTest {
    private class TempDirFileSink(
        val dir: File,
        var freeBytes: Long = 10L * 1024L * 1024L * 1024L,
    ) : FileSink {
        val savedFiles = mutableMapOf<String, ByteArray>()
        var abortedCount = 0

        override fun availableFreeBytes(): Long = freeBytes

        override fun createPending(safeName: String, mimeType: String): PendingFileHandle {
            val tmp = File.createTempFile(".pending-", ".dropit-part", dir)
            val out = FileOutputStream(tmp)
            return object : PendingFileHandle {
                override val outputStream: OutputStream = out
                override val finalName: String = safeName

                override fun commit(): ReceivedFileEntry {
                    val chosen = FileSanitizer.nextAvailableName(safeName) { File(dir, it).exists() }
                    val dst = File(dir, chosen)
                    if (!tmp.renameTo(dst)) {
                        tmp.copyTo(dst, overwrite = false)
                        tmp.delete()
                    }
                    savedFiles[chosen] = dst.readBytes()
                    return ReceivedFileEntry(
                        uriString = dst.toURI().toString(),
                        displayName = chosen,
                        size = dst.length(),
                        mimeType = mimeType,
                        timestampMs = System.currentTimeMillis(),
                    )
                }

                override fun abort() {
                    abortedCount++
                    runCatching { out.close() }
                    tmp.delete()
                }
            }
        }

        override fun cleanupStalePending(): Int {
            var count = 0
            dir.listFiles()?.forEach {
                if (it.name.endsWith(".dropit-part") && it.delete()) count++
            }
            return count
        }
    }

    private fun prepareJson(
        fileId: String,
        fileName: String,
        size: Long,
        sha256: String? = null,
    ): ByteArray {
        val f = JSONObject().apply {
            put("id", fileId)
            put("fileName", fileName)
            put("size", size)
            put("fileType", "application/octet-stream")
            if (sha256 != null) put("sha256", sha256)
        }
        return JSONObject().apply {
            put("info", JSONObject().put("alias", "Phone").put("version", "2.0"))
            put("files", JSONObject().put(fileId, f))
        }.toString().toByteArray(Charsets.UTF_8)
    }

    private fun upload(
        mgr: TransferManager,
        ip: String,
        sid: String,
        fid: String,
        tok: String,
        bytes: ByteArray,
        declaredCl: Long = bytes.size.toLong(),
    ): ServerHttpReply {
        val head = ParsedHttpRequest(
            method = "POST",
            path = "/api/localsend/v2/upload",
            query = "sessionId=$sid&fileId=$fid&token=$tok",
            contentLength = declaredCl,
            chunked = false,
        )
        return mgr.handleUpload(ip, head.query, head, ByteArrayInputStream(bytes))
    }

    private fun statusOf(r: ServerHttpReply): Int = when (r) {
        is ServerHttpReply.Empty -> r.status
        is ServerHttpReply.Json -> r.status
        is ServerHttpReply.Text -> r.status
    }

    private fun parseSession(r: ServerHttpReply): Pair<String, Map<String, String>> {
        val j = JSONObject((r as ServerHttpReply.Json).body)
        val sid = j.getString("sessionId")
        val f = j.getJSONObject("files")
        val map = mutableMapOf<String, String>()
        f.keys().forEach { k -> map[k] = f.getString(k) }
        return sid to map
    }

    @Test
    fun pinRequiredWrongPinAndPerIpLockout() {
        val dir = Files.createTempDirectory("tv_pin_").toFile()
        val sink = TempDirFileSink(dir)
        val mgr = TransferManager(sink, { "123456" }, diskReserveBytes = 0)
        try {
            val body = prepareJson("f1", "a.txt", 3)
            assertEquals(401, statusOf(mgr.handlePrepareUpload("10.0.0.1", null, body)))
            repeat(4) {
                assertEquals(401, statusOf(mgr.handlePrepareUpload("10.0.0.1", "pin=000000", body)))
            }
            assertEquals(429, statusOf(mgr.handlePrepareUpload("10.0.0.1", "pin=000000", body)))
            // Correct PIN is also blocked during lockout.
            assertEquals(429, statusOf(mgr.handlePrepareUpload("10.0.0.1", "pin=123456", body)))
            // Another IP can still connect.
            assertEquals(200, statusOf(mgr.handlePrepareUpload("10.0.0.2", "pin=123456", body)))
        } finally {
            mgr.shutdown()
            dir.deleteRecursively()
        }
    }

    @Test
    fun globalRateLimitAcrossMultipleIps() {
        val dir = Files.createTempDirectory("tv_global_").toFile()
        val sink = TempDirFileSink(dir)
        val mgr = TransferManager(sink, { "123456" }, diskReserveBytes = 0)
        try {
            val body = prepareJson("f1", "a.txt", 3)
            for (i in 1..14) {
                val r = statusOf(mgr.handlePrepareUpload("10.0.1.$i", "pin=999999", body))
                assertEquals(401, r)
            }
            // 15th wrong PIN from a brand new IP triggers global 429 lockout.
            assertEquals(429, statusOf(mgr.handlePrepareUpload("10.0.1.99", "pin=999999", body)))
        } finally {
            mgr.shutdown()
            dir.deleteRecursively()
        }
    }

    @Test
    fun badFilenamesExistingFilesNoOverwriteAndDiskFull() {
        val dir = Files.createTempDirectory("tv_files_").toFile()
        val sink = TempDirFileSink(dir)
        val mgr = TransferManager(sink, { "123456" }, diskReserveBytes = 100)
        try {
            // Explicit ".." rejected with 400.
            assertEquals(400, statusOf(mgr.handlePrepareUpload("10.0.0.1", "pin=123456", prepareJson("f1", "..", 3))))

            // Insufficient disk space rejected before accepting.
            sink.freeBytes = 50
            assertEquals(500, statusOf(mgr.handlePrepareUpload("10.0.0.1", "pin=123456", prepareJson("f1", "ok.txt", 3))))
            sink.freeBytes = 10_000_000

            // Path traversal + reserved name sanitised safely, never overwrites.
            val (s1, t1) = parseSession(mgr.handlePrepareUpload("10.0.0.1", "pin=123456", prepareJson("f1", "../../CON.txt", 5)))
            assertEquals(200, statusOf(upload(mgr, "10.0.0.1", s1, "f1", t1["f1"]!!, "first".toByteArray())))

            val (s2, t2) = parseSession(mgr.handlePrepareUpload("10.0.0.1", "pin=123456", prepareJson("f1", "_CON.txt", 6)))
            assertEquals(200, statusOf(upload(mgr, "10.0.0.1", s2, "f1", t2["f1"]!!, "second".toByteArray())))

            assertEquals("first", String(sink.savedFiles["_CON.txt"]!!))
            assertEquals("second", String(sink.savedFiles["_CON (1).txt"]!!))
        } finally {
            mgr.shutdown()
            dir.deleteRecursively()
        }
    }

    @Test
    fun shaMismatchSizeMismatchInterruptedCancelAndConflict() {
        val dir = Files.createTempDirectory("tv_err_").toFile()
        val sink = TempDirFileSink(dir)
        val mgr = TransferManager(sink, { "123456" }, diskReserveBytes = 0)
        try {
            // SHA-256 mismatch -> 422 and no file left.
            val badHash = "00".repeat(32)
            val (s1, t1) = parseSession(mgr.handlePrepareUpload("10.0.0.5", "pin=123456", prepareJson("f1", "bad.bin", 5, badHash)))
            assertEquals(422, statusOf(upload(mgr, "10.0.0.5", s1, "f1", t1["f1"]!!, "hello".toByteArray())))
            assertTrue(dir.listFiles().isNullOrEmpty())

            // Size mismatch -> 400.
            val (s2, t2) = parseSession(mgr.handlePrepareUpload("10.0.0.5", "pin=123456", prepareJson("f1", "sz.bin", 10)))
            assertEquals(400, statusOf(upload(mgr, "10.0.0.5", s2, "f1", t2["f1"]!!, "abc".toByteArray(), declaredCl = 3)))

            // Interrupted upload (declared 10 bytes, only 3 arrive) -> 400 and no partial left.
            val (s3, t3) = parseSession(mgr.handlePrepareUpload("10.0.0.5", "pin=123456", prepareJson("f1", "tr.bin", 10)))
            assertEquals(400, statusOf(upload(mgr, "10.0.0.5", s3, "f1", t3["f1"]!!, "abc".toByteArray(), declaredCl = 10)))
            assertTrue(dir.listFiles().isNullOrEmpty())

            // Second session blocked with 409, cancel clears immediately.
            val (s4, t4) = parseSession(mgr.handlePrepareUpload("10.0.0.5", "pin=123456", prepareJson("f1", "v.mp4", 10)))
            assertEquals(409, statusOf(mgr.handlePrepareUpload("10.0.0.6", "pin=123456", prepareJson("f1", "other.mp4", 10))))
            // Wrong IP upload rejected with 403.
            assertEquals(403, statusOf(upload(mgr, "10.0.0.6", s4, "f1", t4["f1"]!!, ByteArray(10))))
            assertEquals(200, statusOf(mgr.handleCancel("10.0.0.5", "sessionId=$s4")))
            val (s5, _) = parseSession(mgr.handlePrepareUpload("10.0.0.6", "pin=123456", prepareJson("f1", "ok.mp4", 10)))
            // Cancel with wrong sessionId does nothing; real session stays active (409).
            assertEquals(200, statusOf(mgr.handleCancel("10.0.0.6", "sessionId=invalid")))
            assertEquals(409, statusOf(mgr.handlePrepareUpload("10.0.0.7", "pin=123456", prepareJson("f1", "good.bin", 5))))
            // Cancel real session frees slot.
            assertEquals(200, statusOf(mgr.handleCancel("10.0.0.6", "sessionId=$s5")))
            assertEquals(200, statusOf(mgr.handlePrepareUpload("10.0.0.7", "pin=123456", prepareJson("f1", "good.bin", 5))))
        } finally {
            mgr.shutdown()
            dir.deleteRecursively()
        }
    }

    @Test
    fun validSha256CommitsCleanlyAndRejectsTokenReuse() {
        val dir = Files.createTempDirectory("tv_ok_").toFile()
        val sink = TempDirFileSink(dir)
        val mgr = TransferManager(sink, { "123456" }, diskReserveBytes = 0)
        try {
            val payload = "dropit-tv-verified-bytes".toByteArray()
            val goodHash = TlsPinning.sha256HexLower(payload)
            val (sid, tok) = parseSession(mgr.handlePrepareUpload("10.0.0.9", "pin=123456", prepareJson("f1", "good.bin", payload.size.toLong(), goodHash)))
            assertEquals(200, statusOf(upload(mgr, "10.0.0.9", sid, "f1", tok["f1"]!!, payload)))
            assertEquals("dropit-tv-verified-bytes", String(sink.savedFiles["good.bin"]!!))
            // Reusing the same token must fail (session ended or token already used).
            assertEquals(403, statusOf(upload(mgr, "10.0.0.9", sid, "f1", tok["f1"]!!, payload)))

            // Empty files map returns 204.
            val emptyReq = JSONObject()
                .put("info", JSONObject().put("alias", "Phone").put("version", "2.0"))
                .put("files", JSONObject())
                .toString()
                .toByteArray(Charsets.UTF_8)
            assertEquals(204, statusOf(mgr.handlePrepareUpload("10.0.0.9", "pin=123456", emptyReq)))
        } finally {
            mgr.shutdown()
            dir.deleteRecursively()
        }
    }

    @Test
    fun inactivityTimeoutReleasesSessionAndToken() {
        val dir = Files.createTempDirectory("tv_timeout_").toFile()
        val sink = TempDirFileSink(dir)
        val mgr = TransferManager(sink, { "123456" }, diskReserveBytes = 0, idleTimeoutMs = 150L)
        try {
            val (sid, tok) = parseSession(mgr.handlePrepareUpload("10.0.0.10", "pin=123456", prepareJson("f1", "slow.bin", 10)))
            Thread.sleep(300L)
            // After inactivity timeout, upload token is invalid (403) and a new session succeeds (200).
            assertEquals(403, statusOf(upload(mgr, "10.0.0.10", sid, "f1", tok["f1"]!!, ByteArray(10))))
            assertEquals(200, statusOf(mgr.handlePrepareUpload("10.0.0.11", "pin=123456", prepareJson("f1", "next.bin", 5))))
        } finally {
            mgr.shutdown()
            dir.deleteRecursively()
        }
    }
}
