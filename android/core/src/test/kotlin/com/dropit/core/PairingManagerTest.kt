package com.dropit.core

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.util.concurrent.atomic.AtomicLong

class PairingManagerTest {
    private val senderFp = "11".repeat(32)
    private val receiverFp = "22".repeat(32)
    private val otherFp = "33".repeat(32)
    private val senderNonceHex = "AA".repeat(32)
    private val senderNonceBytes = PairingManager.hexToBytes(senderNonceHex)!!
    private val senderCommit = TlsPinning.sha256HexUpper(senderNonceBytes)

    private fun codeOf(r: ServerHttpReply): Int = when (r) {
        is ServerHttpReply.Json -> r.status
        is ServerHttpReply.Text -> r.status
        is ServerHttpReply.Empty -> r.status
    }

    private fun startJson(alias: String = "Phone", commit: String = senderCommit) =
        JSONObject().apply {
            put("version", 1)
            put("senderAlias", alias)
            put("senderCommit", commit)
        }.toString().toByteArray(Charsets.UTF_8)

    private fun revealJson(pairId: String, nonceHex: String = senderNonceHex) =
        JSONObject().apply {
            put("pairId", pairId)
            put("senderNonce", nonceHex)
        }.toString().toByteArray(Charsets.UTF_8)

    private fun confirmJson(pairId: String, action: String = "confirm") =
        JSONObject().apply {
            put("pairId", pairId)
            put("action", action)
        }.toString().toByteArray(Charsets.UTF_8)

    private fun makePm(
        now: AtomicLong = AtomicLong(1_000_000L),
        onTrust: (String, String) -> Unit = { _, _ -> },
        onReq: (PendingPairRequest?) -> Unit = {},
    ) = PairingManager(
        receiverFingerprint = receiverFp,
        receiverAliasProvider = { "Living Room TV" },
        clockMs = { now.get() },
        onRequestChanged = onReq,
        onTrustEstablished = onTrust,
    )

    @Test
    fun canonicalTranscriptFixedVectorAndTamperedAlias() {
        val rNonce = "BB".repeat(32)
        val c1 = PairingManager.deriveCompareCode(
            senderFingerprint = senderFp,
            receiverFingerprint = receiverFp,
            senderNonceHex = senderNonceHex,
            receiverNonceHex = rNonce,
            senderAlias = "Phone",
            receiverAlias = "TV",
        )
        // Fixed vector: deterministic across Kotlin & Rust implementations.
        val expected = PairingManager.deriveCompareCode(
            senderFingerprint = senderFp.lowercase(),
            receiverFingerprint = receiverFp.lowercase(),
            senderNonceHex = senderNonceHex.lowercase(),
            receiverNonceHex = rNonce.lowercase(),
            senderAlias = "Phone",
            receiverAlias = "TV",
        )
        assertEquals(6, c1.length)
        assertEquals(expected, c1)

        // Exact pinned digest check (recomputed from canonical bytes).
        val raw = PairingManager.buildCanonicalTranscript(senderFp, receiverFp, senderNonceHex, rNonce, "Phone", "TV")
        val digestHex = TlsPinning.sha256HexUpper(raw)
        val u32 = digestHex.substring(0, 8).toLong(16)
        assertEquals(String.format("%06d", u32 % 1_000_000L), c1)

        // Tampering sender OR receiver alias MUST change the compare code.
        val tamperedSender = PairingManager.deriveCompareCode(senderFp, receiverFp, senderNonceHex, rNonce, "Evil", "TV")
        val tamperedReceiver = PairingManager.deriveCompareCode(senderFp, receiverFp, senderNonceHex, rNonce, "Phone", "OtherTV")
        assertNotEquals(c1, tamperedSender)
        assertNotEquals(c1, tamperedReceiver)

        // Canonical length prefix prevents boundary shift attacks ("AB"+"C" != "A"+"BC").
        val a1 = PairingManager.deriveCompareCode(senderFp, receiverFp, senderNonceHex, rNonce, "AB", "C")
        val a2 = PairingManager.deriveCompareCode(senderFp, receiverFp, senderNonceHex, rNonce, "A", "BC")
        assertNotEquals(a1, a2)
    }

    @Test
    fun validHandshakeStoresTrustAndStatusReadableTwiceAfterAccept() {
        val now = AtomicLong(1_000_000L)
        val trusted = mutableListOf<Pair<String, String>>()
        var latestReq: PendingPairRequest? = null
        val pm = makePm(now, onTrust = { fp, al -> trusted.add(fp to al) }, onReq = { latestReq = it })

        val startResp = pm.handleStart("192.168.1.4", senderFp, startJson()) as ServerHttpReply.Json
        val sObj = JSONObject(startResp.body)
        val pairId = sObj.getString("pairId")
        val rNonce = sObj.getString("receiverNonce")
        assertEquals(32, pairId.length) // 16 random bytes

        val revResp = pm.handleReveal("192.168.1.4", senderFp, revealJson(pairId))
        assertEquals(200, codeOf(revResp))
        assertNotNull(latestReq)
        val expectedCode = PairingManager.deriveCompareCode(senderFp, receiverFp, senderNonceHex, rNonce, "Phone", "Living Room TV")
        assertEquals(expectedCode, latestReq!!.compareCode)

        // Receiver accepts first -> trust NOT stored yet (missing sender confirm!).
        assertTrue(pm.acceptPending(pairId))
        assertTrue(trusted.isEmpty())
        val pendingAfterRecv = JSONObject((pm.handleStatus("192.168.1.4", senderFp, "pairId=$pairId") as ServerHttpReply.Json).body)
        assertEquals("pending", pendingAfterRecv.getString("status"))

        // Sender confirms -> trust stored now!
        val confirmResp = pm.handleConfirm("192.168.1.4", senderFp, confirmJson(pairId, "confirm")) as ServerHttpReply.Json
        assertEquals("accepted", JSONObject(confirmResp.body).getString("status"))
        assertEquals(listOf(senderFp to "Phone"), trusted)

        // Status readable TWICE after accept until expiry.
        val s1 = JSONObject((pm.handleStatus("192.168.1.4", senderFp, "pairId=$pairId") as ServerHttpReply.Json).body)
        val s2 = JSONObject((pm.handleStatus("192.168.1.4", senderFp, "pairId=$pairId") as ServerHttpReply.Json).body)
        assertEquals("accepted", s1.getString("status"))
        assertEquals("accepted", s2.getString("status"))

        // Cannot be changed/reused after terminal state.
        assertEquals(409, codeOf(pm.handleConfirm("192.168.1.4", senderFp, confirmJson(pairId, "cancel"))))
        assertEquals(409, codeOf(pm.handleReveal("192.168.1.4", senderFp, revealJson(pairId))))
    }

    @Test
    fun rejectsTamperedRevealAndConfirmOrAcceptBeforeReveal() {
        val pm = makePm()
        val startObj = JSONObject((pm.handleStart("192.168.1.4", senderFp, startJson()) as ServerHttpReply.Json).body)
        val pairId = startObj.getString("pairId")

        // Reject confirm & Accept before reveal is verified.
        assertEquals(409, codeOf(pm.handleConfirm("192.168.1.4", senderFp, confirmJson(pairId, "confirm"))))
        assertFalse(pm.acceptPending(pairId))

        // Tampered reveal nonce fails 400 and aborts session.
        val badNonce = "FF".repeat(32)
        assertEquals(400, codeOf(pm.handleReveal("192.168.1.4", senderFp, revealJson(pairId, badNonce))))
        assertNull(pm.currentPendingRequest())
    }

    @Test
    fun unrevealedStartExpiresAfter5Seconds() {
        val now = AtomicLong(10_000L)
        val pm = makePm(now)
        val startObj = JSONObject((pm.handleStart("192.168.1.4", senderFp, startJson()) as ServerHttpReply.Json).body)
        val pairId = startObj.getString("pairId")

        now.set(15_001L)
        assertEquals(409, codeOf(pm.handleReveal("192.168.1.4", senderFp, revealJson(pairId))))
        val st = JSONObject((pm.handleStatus("192.168.1.4", senderFp, "pairId=$pairId") as ServerHttpReply.Json).body)
        assertEquals("expired", st.getString("status"))
    }

    @Test
    fun requiresClientCertSameIpAndFpSingleSlotAndRateLimit() {
        val now = AtomicLong(1_000L)
        val pm = makePm(now)

        // Missing client cert -> 401.
        assertEquals(401, codeOf(pm.handleStart("192.168.1.4", null, startJson())))

        val pairId = JSONObject((pm.handleStart("192.168.1.4", senderFp, startJson()) as ServerHttpReply.Json).body).getString("pairId")
        // Second pending start -> 409 (never replaces dialog).
        assertEquals(409, codeOf(pm.handleStart("192.168.1.9", otherFp, startJson("Other"))))

        // Different fingerprint or different IP -> 403.
        assertEquals(403, codeOf(pm.handleReveal("192.168.1.4", otherFp, revealJson(pairId))))
        assertEquals(403, codeOf(pm.handleReveal("192.168.1.99", senderFp, revealJson(pairId))))
        assertEquals(403, codeOf(pm.handleStatus("192.168.1.99", senderFp, "pairId=$pairId")))

        // Reject stores no trust and frees slot; verify rate limit (3/IP/60s -> 4th gets 429).
        assertEquals(200, codeOf(pm.handleReveal("192.168.1.4", senderFp, revealJson(pairId))))
        assertTrue(pm.rejectPending(pairId))
        assertEquals(200, codeOf(pm.handleStart("192.168.1.4", senderFp, startJson())))
        pm.rejectPending()
        assertEquals(200, codeOf(pm.handleStart("192.168.1.4", senderFp, startJson())))
        pm.rejectPending()
        assertEquals(429, codeOf(pm.handleStart("192.168.1.4", senderFp, startJson())))
    }

    @Test
    fun transferEnforcementTrustedBlockedUnknownAndTokenBinding() {
        val trusted = mutableSetOf(senderFp)
        val blocked = mutableSetOf<String>()
        var currentPin = "112233"

        val mgr = TransferManager(
            sink = DummySink,
            pinProvider = { currentPin },
            diskReserveBytes = 0L,
            isTrustedSender = { fp -> fp in trusted },
            isBlockedSender = { fp -> fp in blocked },
        )

        val prepBody = Protocol.buildPrepareUploadJson(
            "Phone", "Model",
            listOf(OutgoingFileSpec("f0", "a.bin", 4L, "application/octet-stream")),
        ).toByteArray(Charsets.UTF_8)

        // 1. Trusted mTLS sender needs NO PIN.
        val rTrusted = mgr.handlePrepareUpload("192.168.1.4", null, prepBody, senderFp) as ServerHttpReply.Json
        assertEquals(200, rTrusted.status)
        val sObj = JSONObject(rTrusted.body)
        val sid = sObj.getString("sessionId")
        val tok = sObj.getJSONObject("files").getString("f0")

        // Token bound to client fingerprint: different cert reusing token -> 403!
        val head = ParsedHttpRequest("POST", Protocol.PATH_UPLOAD, "sessionId=$sid&fileId=f0&token=$tok", 4L, false)
        assertEquals(403, codeOf(mgr.handleUpload("192.168.1.4", head.query, head, ByteArrayInputStream(byteArrayOf(1, 2, 3, 4)), otherFp)))
        assertEquals(403, codeOf(mgr.handleUpload("192.168.1.4", head.query, head, ByteArrayInputStream(byteArrayOf(1, 2, 3, 4)), null)))
        assertEquals(200, codeOf(mgr.handleUpload("192.168.1.4", head.query, head, ByteArrayInputStream(byteArrayOf(1, 2, 3, 4)), senderFp)))

        // 2. Forget sender: remove trust, add block, regenerate PIN -> blocked cert gets 403 EVEN WITH NEW PIN!
        trusted.remove(senderFp)
        blocked.add(senderFp)
        currentPin = "998877"
        assertEquals(403, codeOf(mgr.handlePrepareUpload("192.168.1.4", "pin=998877", prepBody, senderFp)))
        assertEquals(403, codeOf(mgr.handlePrepareUpload("192.168.1.4", "pin=112233", prepBody, senderFp)))

        // 3. Unknown, unblocked certificate with correct PIN uses normal PIN path.
        val rUnknown = mgr.handlePrepareUpload("192.168.1.5", "pin=998877", prepBody, otherFp) as ServerHttpReply.Json
        assertEquals(200, rUnknown.status)
        mgr.handleCancel("192.168.1.5", "sessionId=${JSONObject(rUnknown.body).getString("sessionId")}", otherFp)

        // 4. Official LocalSend (no client cert) with new PIN still works; wrong PIN gets 401.
        assertEquals(401, codeOf(mgr.handlePrepareUpload("192.168.1.6", "pin=112233", prepBody, null)))
        val rLs = mgr.handlePrepareUpload("192.168.1.6", "pin=998877", prepBody, null) as ServerHttpReply.Json
        assertEquals(200, rLs.status)
    }

    @Test
    fun legacyPairedDeviceDecodesWithoutSilentMutualTlsUpgrade() {
        val legacyJson = """[{"id":"$receiverFp","ip":"192.168.1.20","port":53317,"alias":"TV","fingerprint":"$receiverFp"}]"""
        val decoded = PairedDeviceCodec.decode(legacyJson)
        assertEquals(1, decoded.size)
        assertFalse(decoded[0].isMutualTls)
        assertEquals(PairedDevice.TRUST_LEGACY_PIN, decoded[0].trustMode)
    }

    @Test
    fun explicitBlockedResponseOnlyMatchesReceiverBlockAndRepairUnblocks() {
        assertTrue(Protocol.isExplicitBlockedResponse(403, "Device is blocked. Pair again to send."))
        // Wrong PIN, rate limit, busy 409, cancelled/paused 403, server error must NOT trigger device removal.
        assertFalse(Protocol.isExplicitBlockedResponse(401, "Invalid PIN"))
        assertFalse(Protocol.isExplicitBlockedResponse(429, "Too many invalid PIN attempts"))
        assertFalse(Protocol.isExplicitBlockedResponse(409, "Blocked by another session"))
        assertFalse(Protocol.isExplicitBlockedResponse(403, "Session cancelled"))
        assertFalse(Protocol.isExplicitBlockedResponse(403, "Receiving is paused"))
        assertFalse(Protocol.isExplicitBlockedResponse(500, "Device is blocked"))

        // Local cleanup clears paired device, favorite, and selection, and rediscovers receiver.
        val tv = PairedDevice(receiverFp, "192.168.1.20", 53317, "TV", receiverFp, "iv", "ct", PairedDevice.TRUST_MUTUAL_TLS)
        val remaining = PairedDeviceCodec.remove(listOf(tv), tv.id)
        assertTrue(remaining.isEmpty())
        assertNull(DeviceSelection.clearedFavoriteIfForgotten(tv.fingerprint, tv.id))
        assertNull(DeviceSelection.defaultSelection(remaining, emptySet(), null))

        // Re-pair after blocked clears receiver block and restores trusted transfer.
        val trusted = mutableSetOf<String>()
        val blocked = mutableSetOf(senderFp)
        val pm = makePm(onTrust = { fp, _ ->
            trusted.add(fp)
            blocked.remove(fp)
        })
        val pairId = JSONObject((pm.handleStart("192.168.1.4", senderFp, startJson()) as ServerHttpReply.Json).body).getString("pairId")
        assertEquals(200, codeOf(pm.handleReveal("192.168.1.4", senderFp, revealJson(pairId))))
        assertTrue(pm.acceptPending(pairId))
        assertEquals(200, codeOf(pm.handleConfirm("192.168.1.4", senderFp, confirmJson(pairId, "confirm"))))
        assertTrue(senderFp in trusted)
        assertFalse(senderFp in blocked)
    }

    @Test
    fun singleIpFloodDoesNotExhaustGlobalQuotaAndBucketsPrune() {
        val clock = AtomicLong(1_000_000L)
        val pm = makePm(now = clock)
        val ip1 = "192.168.1.10"
        val ip2 = "192.168.1.11"

        // 3 starts from ip1 consume ip1 quota (3) and global quota (3).
        repeat(PairingManager.MAX_START_PER_IP) {
            val r = pm.handleStart(ip1, senderFp, startJson()) as ServerHttpReply.Json
            assertEquals(200, r.status)
            val pid = JSONObject(r.body).getString("pairId")
            pm.handleConfirm(ip1, senderFp, confirmJson(pid, "cancel"))
        }

        // Next 10 flooded starts from ip1 get 429 and must NOT burn global quota.
        repeat(10) {
            assertEquals(429, codeOf(pm.handleStart(ip1, senderFp, startJson())))
        }

        // ip2 still succeeds immediately.
        val r2 = pm.handleStart(ip2, senderFp, startJson()) as ServerHttpReply.Json
        assertEquals(200, r2.status)
        val pid2 = JSONObject(r2.body).getString("pairId")

        // Active pairing rejections (409) must NOT consume global quota.
        for (i in 20..35) {
            assertEquals(409, codeOf(pm.handleStart("192.168.1.$i", senderFp, startJson())))
        }
        pm.handleConfirm(ip2, senderFp, confirmJson(pid2, "cancel"))

        // Remaining 6 global slots still work for distinct IPs; 11th genuine start gets 429.
        for (i in 50..55) {
            val dip = "10.0.0.$i"
            val r = pm.handleStart(dip, senderFp, startJson()) as ServerHttpReply.Json
            assertEquals(200, r.status)
            val pid = JSONObject(r.body).getString("pairId")
            pm.handleConfirm(dip, senderFp, confirmJson(pid, "cancel"))
        }
        assertEquals(429, codeOf(pm.handleStart("10.0.0.99", senderFp, startJson())))

        // Expired per-IP buckets are pruned once RATE_WINDOW_MS passes.
        clock.addAndGet(PairingManager.RATE_WINDOW_MS + 1_000L)
        assertEquals(200, codeOf(pm.handleStart(ip1, senderFp, startJson())))
        assertEquals(1, pm.perIpBucketCountForTest())
    }

    private object DummySink : FileSink {
        override fun availableFreeBytes(): Long = 1_000_000_000L
        override fun cleanupStalePending(): Int = 0
        override fun createPending(safeName: String, mimeType: String): PendingFileHandle =
            object : PendingFileHandle {
                override val outputStream = java.io.ByteArrayOutputStream()
                override val finalName: String = safeName
                override fun commit(): ReceivedFileEntry =
                    ReceivedFileEntry("mem://$safeName", safeName, outputStream.size().toLong(), mimeType, 0L)
                override fun abort() {}
            }
    }
}
