package com.dropit.core

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.BufferedInputStream
import java.io.ByteArrayInputStream
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean

class HttpParserTest {
    private fun parse(raw: String): ParsedHttpRequest =
        HttpParser.readRequestHead(BufferedInputStream(ByteArrayInputStream(raw.toByteArray(Charsets.ISO_8859_1))))

    private fun expectStatus(expected: Int, raw: String) {
        try {
            parse(raw)
            fail("Expected HTTP $expected")
        } catch (e: HttpParseException) {
            assertEquals(expected, e.status)
        }
    }

    @Test
    fun parsesValidRequestAndChunkedBody() {
        val req = parse("POST /api/localsend/v2/upload?sessionId=s&fileId=f&token=t HTTP/1.1\r\nHost: tv\r\nTransfer-Encoding: chunked\r\n\r\n")
        assertEquals("POST", req.method)
        assertEquals("/api/localsend/v2/upload", req.path)
        assertTrue(req.chunked)
        val body = "5\r\nhello\r\n6\r\n world\r\n0\r\n\r\n".toByteArray(Charsets.ISO_8859_1)
        assertEquals("hello world", String(HttpParser.readBodyBytes(ByteArrayInputStream(body), req, 1024), Charsets.UTF_8))
    }

    @Test
    fun rejectsMalformedAndSmugglingRequests() {
        expectStatus(400, "BADREQUEST\r\n\r\n")
        expectStatus(400, "get /info HTTP/1.1\r\n\r\n")
        expectStatus(400, "GET no-slash HTTP/1.1\r\n\r\n")
        expectStatus(400, "GET /info HTTP/2.0\r\n\r\n")
        expectStatus(400, "POST /x HTTP/1.1\r\nContent-Length: abc\r\n\r\n")
        expectStatus(400, "POST /x HTTP/1.1\r\nContent-Length: 5\r\nContent-Length: 6\r\n\r\n")
        expectStatus(400, "POST /x HTTP/1.1\r\nContent-Length: 5\r\nTransfer-Encoding: chunked\r\n\r\n")
        expectStatus(400, "GET /info HTTP/1.1\r\nBad Header: val\r\n\r\n")
        expectStatus(501, "POST /x HTTP/1.1\r\nTransfer-Encoding: gzip\r\n\r\n")
        expectStatus(431, "GET /info HTTP/1.1\r\nX-Big: ${"A".repeat(20_000)}\r\n\r\n")
        expectStatus(431, buildString { append("GET /info HTTP/1.1\r\n"); repeat(70) { append("X-H$it: v\r\n") }; append("\r\n") })
    }

    @Test
    fun rejectsTruncatedAndOversizedBodies() {
        val req = parse("POST /x HTTP/1.1\r\nContent-Length: 10\r\n\r\n")
        assertEquals(BodyReadResult.Malformed, HttpParser.streamBodyToSink(ByteArrayInputStream(ByteArray(4)), req, 100, AtomicBoolean(false)) { _, _ -> })
        assertEquals(BodyReadResult.TooLarge, HttpParser.streamBodyToSink(ByteArrayInputStream(ByteArray(10)), req, 5, AtomicBoolean(false)) { _, _ -> })
    }

    @Test
    fun readBoundedUtf8CapsSmallResponsesAndPreservesPrepareUploadAndNormalPayloads() {
        // 1. Declared Content-Length over 1 MB closes stream and throws IOException.
        var closedDeclared = false
        val declaredStream = object : ByteArrayInputStream(ByteArray(0)) {
            override fun close() {
                closedDeclared = true
                super.close()
            }
        }
        try {
            HttpParser.readBoundedUtf8(declaredStream, (HttpParser.MAX_SMALL_RESPONSE_BYTES + 1).toLong())
            fail("Expected IOException for declared Content-Length > 1 MB")
        } catch (_: IOException) {
            assertTrue("stream must close on oversize Content-Length", closedDeclared)
        }

        // 2. Undeclared/chunked body over 1 MB closes stream and throws IOException.
        var closedActual = false
        val hugeStream = object : ByteArrayInputStream(ByteArray(HttpParser.MAX_SMALL_RESPONSE_BYTES + 16) { 'x'.code.toByte() }) {
            override fun close() {
                closedActual = true
                super.close()
            }
        }
        try {
            HttpParser.readBoundedUtf8(hugeStream, -1L)
            fail("Expected IOException for actual body > 1 MB")
        } catch (_: IOException) {
            assertTrue("stream must close on oversize body", closedActual)
        }

        // 3. Normal 2000-file prepare-upload response (~152 KB) parses cleanly.
        val files = JSONObject()
        val tok = "a".repeat(64)
        for (i in 0 until 2000) files.put("f$i", tok)
        val prepJson = JSONObject().put("sessionId", "sess1").put("files", files).toString()
        val prepBytes = prepJson.toByteArray(Charsets.UTF_8)
        assertTrue(prepBytes.size in (64 * 1024 + 1) until HttpParser.MAX_SMALL_RESPONSE_BYTES)
        val parsed = HttpParser.readBoundedUtf8(ByteArrayInputStream(prepBytes), prepBytes.size.toLong())
        assertEquals(prepJson, parsed)
        assertEquals("sess1", Protocol.parsePrepareResponse(parsed).sessionId)

        // 4. Normal small responses (info/pairing/clipboard/error) and null stream work.
        assertEquals("", HttpParser.readBoundedUtf8(null))
        assertEquals("Device blocked", HttpParser.readBoundedUtf8(ByteArrayInputStream("Device blocked".toByteArray(Charsets.UTF_8))))

        // 5. 1 MB header line with no newline rejected with 431.
        expectStatus(431, "GET /info HTTP/1.1\r\nX-Big: " + "A".repeat(1024 * 1024))
    }

    @Test
    fun rejectsTransferEncodingTricksSignedContentLengthAndEndlessTrailers() {
        // Substring and duplicate Transfer-Encoding tricks rejected.
        expectStatus(501, "POST /x HTTP/1.1\r\nTransfer-Encoding: not-chunked\r\n\r\n")
        expectStatus(501, "POST /x HTTP/1.1\r\nTransfer-Encoding: gzip, chunked\r\n\r\n")
        expectStatus(400, "POST /x HTTP/1.1\r\nTransfer-Encoding: chunked\r\nTransfer-Encoding: chunked\r\n\r\n")

        // Signed, blank, conflicting, and overflowing Content-Length rejected.
        expectStatus(400, "POST /x HTTP/1.1\r\nContent-Length: +5\r\n\r\n")
        expectStatus(400, "POST /x HTTP/1.1\r\nContent-Length: -5\r\n\r\n")
        expectStatus(400, "POST /x HTTP/1.1\r\nContent-Length: \r\n\r\n")
        expectStatus(400, "POST /x HTTP/1.1\r\nContent-Length: 999999999999999999999999\r\n\r\n")

        val chunkHead = parse("POST /x HTTP/1.1\r\nTransfer-Encoding: chunked\r\n\r\n")

        // Endless / too-many trailers rejected cleanly.
        val endless = buildString {
            append("0\r\n")
            repeat(40) { append("X-T$it: v\r\n") }
            append("\r\n")
        }.toByteArray(Charsets.ISO_8859_1)
        assertEquals(
            BodyReadResult.Malformed,
            HttpParser.streamBodyToSink(ByteArrayInputStream(endless), chunkHead, 1024L, AtomicBoolean(false)) { _, _ -> },
        )

        // Signed hex chunk length rejected.
        val signedChunk = "+5\r\nhello\r\n0\r\n\r\n".toByteArray(Charsets.ISO_8859_1)
        assertEquals(
            BodyReadResult.Malformed,
            HttpParser.streamBodyToSink(ByteArrayInputStream(signedChunk), chunkHead, 1024L, AtomicBoolean(false)) { _, _ -> },
        )

        // Large Content-Length streaming body (>1 MB) still accepted.
        val largeLen = 1024L * 1024L + 64L * 1024L
        val largeHead = parse("POST /upload HTTP/1.1\r\nContent-Length: $largeLen\r\n\r\n")
        var streamed = 0L
        val res = HttpParser.streamBodyToSink(
            ByteArrayInputStream(ByteArray(largeLen.toInt()) { 0x42 }),
            largeHead,
            largeLen,
            AtomicBoolean(false),
        ) { _, n -> streamed += n }
        assertEquals(BodyReadResult.Ok(largeLen), res)
        assertEquals(largeLen, streamed)
    }
}
