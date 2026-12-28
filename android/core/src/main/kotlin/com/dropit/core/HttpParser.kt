package com.dropit.core

import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.atomic.AtomicBoolean

class HttpParseException(val status: Int, val reason: String) : Exception(reason)

sealed class BodyReadResult {
    data class Ok(val bytesRead: Long) : BodyReadResult()
    data object TooLarge : BodyReadResult()
    data object Cancelled : BodyReadResult()
    data object Malformed : BodyReadResult()
}

data class ParsedHttpRequest(
    val method: String,
    val path: String,
    val query: String?,
    val contentLength: Long?,
    val chunked: Boolean,
)

object HttpParser {
    const val MAX_HEADER_BYTES = 16 * 1024
    const val MAX_HEADERS = 64
    const val MAX_LINE_BYTES = 4096
    const val MAX_SMALL_RESPONSE_BYTES = 1024 * 1024
    const val MAX_CHUNK_LINE_BYTES = 128
    const val MAX_CHUNK_TRAILERS = 32
    const val MAX_TRAILER_LINE_BYTES = 1024
    const val MAX_TRAILER_TOTAL_BYTES = 8 * 1024
    const val STREAM_BUF_BYTES = 64 * 1024

    /**
     * Reads a small HTTP response body as UTF-8 with a hard byte cap.
     * Closes the stream and throws [IOException] if the body exceeds [maxBytes].
     * Never use this for file upload/download streaming.
     */
    fun readBoundedUtf8(
        stream: InputStream?,
        declaredContentLength: Long = -1L,
        maxBytes: Int = MAX_SMALL_RESPONSE_BYTES,
    ): String {
        if (declaredContentLength > maxBytes.toLong()) {
            runCatching { stream?.close() }
            throw IOException("Response body exceeded $maxBytes bytes")
        }
        if (stream == null) return ""
        return stream.use { input ->
            val out = ByteArrayOutputStream()
            val buf = ByteArray(8 * 1024)
            var total = 0
            while (true) {
                val toRead = minOf(buf.size, maxBytes - total + 1)
                val n = input.read(buf, 0, toRead)
                if (n < 0) break
                total += n
                if (total > maxBytes) {
                    throw IOException("Response body exceeded $maxBytes bytes")
                }
                out.write(buf, 0, n)
            }
            out.toString(Charsets.UTF_8.name())
        }
    }

    fun readRequestHead(input: BufferedInputStream): ParsedHttpRequest {
        var totalHeaderBytes = 0

        fun readHeaderLine(): String {
            val lineOut = ByteArrayOutputStream(128)
            while (true) {
                val b = input.read()
                if (b < 0) throw HttpParseException(400, "Unexpected EOF")
                totalHeaderBytes++
                if (totalHeaderBytes > MAX_HEADER_BYTES) {
                    throw HttpParseException(431, "Request Header Fields Too Large")
                }
                if (lineOut.size() >= MAX_LINE_BYTES) {
                    throw HttpParseException(431, "Header Line Too Long")
                }
                if (b == '\n'.code) {
                    val bytes = lineOut.toByteArray()
                    val end = if (bytes.isNotEmpty() && bytes.last() == '\r'.code.toByte()) {
                        bytes.size - 1
                    } else {
                        bytes.size
                    }
                    return String(bytes, 0, end, Charsets.ISO_8859_1)
                }
                lineOut.write(b)
            }
        }

        val reqLine = readHeaderLine()
        val parts = reqLine.split(' ')
        if (parts.size != 3) throw HttpParseException(400, "Malformed Request Line")
        val method = parts[0]
        val target = parts[1]
        val version = parts[2]
        if (method.isEmpty() || !method.all { it in 'A'..'Z' }) {
            throw HttpParseException(400, "Invalid Method")
        }
        if (!target.startsWith('/')) {
            throw HttpParseException(400, "Invalid Request Target")
        }
        if (version != "HTTP/1.1" && version != "HTTP/1.0") {
            throw HttpParseException(400, "Unsupported HTTP Version")
        }

        val qIdx = target.indexOf('?')
        val path = if (qIdx >= 0) target.substring(0, qIdx) else target
        val query = if (qIdx >= 0) target.substring(qIdx + 1) else null

        var headerCount = 0
        var contentLength: Long? = null
        var chunked = false

        while (true) {
            val line = readHeaderLine()
            if (line.isEmpty()) break
            headerCount++
            if (headerCount > MAX_HEADERS) {
                throw HttpParseException(431, "Too Many Headers")
            }
            val colon = line.indexOf(':')
            if (colon <= 0) throw HttpParseException(400, "Malformed Header")
            val name = line.substring(0, colon)
            if (name.any { it == ' ' || it == '\t' || it.code < 0x21 || it.code > 0x7E }) {
                throw HttpParseException(400, "Invalid Header Name")
            }
            val value = line.substring(colon + 1).trim()

            if (name.equals("Content-Length", ignoreCase = true)) {
                if (value.isEmpty() || !value.all { it in '0'..'9' }) {
                    throw HttpParseException(400, "Invalid Content-Length")
                }
                val parsed = value.toLongOrNull() ?: throw HttpParseException(400, "Invalid Content-Length")
                if (contentLength != null && contentLength != parsed) {
                    throw HttpParseException(400, "Conflicting Content-Length")
                }
                contentLength = parsed
            } else if (name.equals("Transfer-Encoding", ignoreCase = true)) {
                if (chunked) {
                    throw HttpParseException(400, "Duplicate Transfer-Encoding")
                }
                if (value.equals("chunked", ignoreCase = true)) {
                    chunked = true
                } else {
                    throw HttpParseException(501, "Unsupported Transfer-Encoding")
                }
            }
        }

        if (chunked && contentLength != null) {
            throw HttpParseException(400, "Conflicting Content-Length and Transfer-Encoding")
        }

        return ParsedHttpRequest(method, path, query, contentLength, chunked)
    }

    fun readBodyBytes(input: InputStream, head: ParsedHttpRequest, maxBytes: Long): ByteArray {
        val out = ByteArrayOutputStream()
        val cancel = AtomicBoolean(false)
        when (streamBodyToSink(input, head, maxBytes, cancel) { data, len -> out.write(data, 0, len) }) {
            is BodyReadResult.Ok -> return out.toByteArray()
            BodyReadResult.TooLarge -> throw HttpParseException(413, "Payload Too Large")
            BodyReadResult.Cancelled -> throw HttpParseException(403, "Cancelled")
            BodyReadResult.Malformed -> throw HttpParseException(400, "Malformed Request Body")
        }
    }

    fun streamBodyToSink(
        input: InputStream,
        head: ParsedHttpRequest,
        maxBytes: Long,
        cancel: AtomicBoolean,
        onChunk: (ByteArray, Int) -> Unit,
    ): BodyReadResult {
        val buf = ByteArray(STREAM_BUF_BYTES)
        var total = 0L

        if (head.chunked) {
            while (true) {
                if (cancel.get()) return BodyReadResult.Cancelled
                val sizeLine = readChunkLine(input, MAX_CHUNK_LINE_BYTES) ?: return BodyReadResult.Malformed
                val hex = sizeLine.substringBefore(';').trim()
                if (hex.isEmpty() || !hex.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }) {
                    return BodyReadResult.Malformed
                }
                val chunkLen = hex.toLongOrNull(16) ?: return BodyReadResult.Malformed
                if (chunkLen < 0L) return BodyReadResult.Malformed
                if (chunkLen == 0L) {
                    var trailerCount = 0
                    var trailerBytes = 0
                    while (true) {
                        val trailer = readChunkLine(input, MAX_TRAILER_LINE_BYTES) ?: return BodyReadResult.Malformed
                        if (trailer.isEmpty()) break
                        trailerCount++
                        trailerBytes += trailer.length
                        if (trailerCount > MAX_CHUNK_TRAILERS || trailerBytes > MAX_TRAILER_TOTAL_BYTES) {
                            return BodyReadResult.Malformed
                        }
                    }
                    break
                }
                if (chunkLen > maxBytes - total) return BodyReadResult.TooLarge
                var rem = chunkLen
                while (rem > 0L) {
                    if (cancel.get()) return BodyReadResult.Cancelled
                    val want = minOf(rem, buf.size.toLong()).toInt()
                    val got = input.read(buf, 0, want)
                    if (got < 0) return BodyReadResult.Malformed
                    if (got == 0) continue
                    onChunk(buf, got)
                    total += got
                    rem -= got
                }
                if (input.read() != '\r'.code || input.read() != '\n'.code) {
                    return BodyReadResult.Malformed
                }
            }
            return BodyReadResult.Ok(total)
        }

        val len = head.contentLength ?: return BodyReadResult.Ok(0L)
        if (len > maxBytes) return BodyReadResult.TooLarge
        var rem = len
        while (rem > 0L) {
            if (cancel.get()) return BodyReadResult.Cancelled
            val want = minOf(rem, buf.size.toLong()).toInt()
            val got = input.read(buf, 0, want)
            if (got < 0) return BodyReadResult.Malformed
            if (got == 0) continue
            onChunk(buf, got)
            total += got
            rem -= got
        }
        return BodyReadResult.Ok(total)
    }

    private fun readChunkLine(input: InputStream, maxBytes: Int): String? {
        val out = ByteArrayOutputStream(32)
        while (true) {
            val b = input.read()
            if (b < 0 || out.size() > maxBytes) return null
            if (b == '\n'.code) {
                val bytes = out.toByteArray()
                val end = if (bytes.isNotEmpty() && bytes.last() == '\r'.code.toByte()) bytes.size - 1 else bytes.size
                return String(bytes, 0, end, Charsets.ISO_8859_1)
            }
            out.write(b)
        }
    }

    @Throws(IOException::class)
    fun writeEmpty(out: OutputStream, status: Int, reason: String) {
        out.write("HTTP/1.1 $status $reason\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray(Charsets.ISO_8859_1))
        out.flush()
    }

    @Throws(IOException::class)
    fun writeJson(out: OutputStream, status: Int, reason: String, json: String) {
        val body = json.toByteArray(Charsets.UTF_8)
        val h = "HTTP/1.1 $status $reason\r\nContent-Type: application/json\r\nContent-Length: ${body.size}\r\nConnection: close\r\n\r\n"
        out.write(h.toByteArray(Charsets.ISO_8859_1))
        out.write(body)
        out.flush()
    }

    @Throws(IOException::class)
    fun writeText(out: OutputStream, status: Int, reason: String, text: String) {
        val body = text.toByteArray(Charsets.UTF_8)
        val h = "HTTP/1.1 $status $reason\r\nContent-Type: text/plain; charset=utf-8\r\nContent-Length: ${body.size}\r\nConnection: close\r\n\r\n"
        out.write(h.toByteArray(Charsets.ISO_8859_1))
        out.write(body)
        out.flush()
    }
}
