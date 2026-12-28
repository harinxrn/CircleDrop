package com.dropit.core

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.ConnectException
import java.net.SocketTimeoutException

class ProtocolTest {
    @Test
    fun parsesAnnouncementAndIgnoresSelf() {
        val ownFp = "11".repeat(32)
        val tvFp = "EF".repeat(32)

        val selfMsg = Protocol.buildAnnouncementJson("Phone", ownFp)
        assertNull(Protocol.parseAnnouncement(selfMsg, "192.168.1.20", ownFp))

        val fallbackReply = """
            {"alias":"TCL TV","version":"2.0","deviceModel":"TCL","deviceType":"desktop","fingerprint":"$tvFp","port":53317,"protocol":"https","download":false,"announce":false}
        """.trimIndent()
        val dev = Protocol.parseAnnouncement(fallbackReply, "192.168.1.30", ownFp)
        assertNotNull(dev)
        assertEquals("TCL TV", dev!!.alias)
        assertEquals("192.168.1.30", dev.ip)
        assertEquals(53317, dev.port)
        assertEquals(tvFp, dev.fingerprint)

        // Plain HTTP peer rejected when httpsOnly = true (phone discovery).
        val httpPeer = """
            {"alias":"Insecure","version":"2.0","fingerprint":"$tvFp","port":53317,"protocol":"http","announce":true}
        """.trimIndent()
        assertNull(Protocol.parseAnnouncement(httpPeer, "192.168.1.31", ownFp, httpsOnly = true))
        assertNotNull(Protocol.parseAnnouncement(httpPeer, "192.168.1.31", ownFp, httpsOnly = false))
    }

    @Test
    fun selfFilterIgnoresCaseAndExtraFingerprintsButKeepsSameIpOtherDevice() {
        val ownFp = "AA".repeat(32)
        val extraSelfFp = "CC".repeat(32)
        val otherFp = "BB".repeat(32)

        val ownLower = Protocol.buildAnnouncementJson("Phone", ownFp.lowercase())
        assertNull(Protocol.parseAnnouncement(ownLower, "192.168.1.4", ownFp, httpsOnly = true))

        val extraMsg = Protocol.buildAnnouncementJson("Phone", extraSelfFp.lowercase())
        assertNull(
            Protocol.parseAnnouncement(
                extraMsg,
                "192.168.1.4",
                ownFp,
                httpsOnly = true,
                extraOwnFingerprints = setOf(extraSelfFp),
            ),
        )

        // Same IP as self (e.g., DHCP reassignment or NAT test) with a DIFFERENT fingerprint must be kept!
        val otherAtSameIp = Protocol.buildAnnouncementJson("Laptop", otherFp)
        val kept = Protocol.parseAnnouncement(otherAtSameIp, "192.168.1.4", ownFp, httpsOnly = true)
        assertNotNull(kept)
        assertEquals(otherFp, kept!!.fingerprint)
    }

    @Test
    fun rejectsMalformedSizeAndDecodesQueryParams() {
        val badSize = """{"info":{"alias":"Phone"},"files":{"f0":{"id":"f0","fileName":"a.bin","size":"123"}}}"""
        assertNull(Protocol.parsePrepareUploadRequest(badSize))
        val floatSize = """{"info":{"alias":"Phone"},"files":{"f0":{"id":"f0","fileName":"a.bin","size":12.5}}}"""
        assertNull(Protocol.parsePrepareUploadRequest(floatSize))
        assertEquals("hello world", Protocol.queryParam("a=1&name=hello+world&b=%32", "name"))
        assertEquals("2", Protocol.queryParam("a=1&name=hello+world&b=%32", "b"))
        assertNull(Protocol.queryParam("a=1", "pin"))
    }

    @Test
    fun buildsAndParsesPrepareUpload() {
        val body = Protocol.buildPrepareUploadJson(
            senderAlias = "Pixel 9",
            senderModel = "Google Pixel 9",
            files = listOf(
                OutgoingFileSpec("f0", "photo.jpg", 123456L, "image/jpeg"),
                OutgoingFileSpec("f1", "video.mp4", 2_000_000_000L, "video/mp4"),
            ),
        )
        val obj = JSONObject(body)
        assertEquals("Pixel 9", obj.getJSONObject("info").getString("alias"))
        assertEquals(2_000_000_000L, obj.getJSONObject("files").getJSONObject("f1").getLong("size"))

        val parsed = Protocol.parsePrepareUploadRequest(body)!!
        assertEquals("Pixel 9", parsed.senderAlias)
        assertEquals("video.mp4", parsed.files["f1"]!!.fileName)

        val respJson = Protocol.buildPrepareResponseJson("sess123", mapOf("f0" to "tokA", "f1" to "tokB"))
        val resp = Protocol.parsePrepareResponse(respJson)
        assertEquals("sess123", resp.sessionId)
        assertEquals("tokA", resp.fileTokens["f0"])
        assertEquals("tokB", resp.fileTokens["f1"])
    }

    @Test
    fun mapsHttpStatusAndExceptionsToClearMessages() {
        assertTrue(Protocol.messageForHttpStatus(401).contains("PIN"))
        assertTrue(Protocol.messageForHttpStatus(403).contains("paused"))
        assertTrue(Protocol.messageForHttpStatus(409).contains("busy"))
        assertEquals("Too many tries. Wait 5 minutes and try again.", Protocol.messageForHttpStatus(429))
        assertTrue(Protocol.messageForHttpStatus(500, "Insufficient disk space").contains("disk space"))
        assertTrue(Protocol.messageForException(ConnectException()).contains("unreachable"))
        assertTrue(Protocol.messageForException(SocketTimeoutException()).contains("unreachable"))
        assertTrue(
            Protocol.messageForException(FingerprintMismatchException("AAAAAAAA", "BBBBBBBB"))
                .contains("fingerprint changed"),
        )
    }

    @Test
    fun generatesTextAndLinkFileNamesAndFormats() {
        assertEquals("link-example.com.txt", Protocol.textShareFileName("https://example.com/some/path?q=1"))
        assertEquals("text.txt", Protocol.textShareFileName("Hello world"))
        assertEquals("2.0 KiB", Protocol.formatBytes(2048))
        assertEquals("1.00 GiB", Protocol.formatBytes(1024L * 1024L * 1024L))
        assertEquals("10.0 MB/s", Protocol.formatSpeedMbPerSec(10.0 * 1024.0 * 1024.0))
    }
}
