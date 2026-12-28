package com.dropit.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.math.BigInteger
import java.security.Principal
import java.security.PublicKey
import java.security.cert.X509Certificate
import java.util.Date

class TlsPinningTest {
    private fun fakeCert(derBytes: ByteArray): X509Certificate = object : X509Certificate() {
        override fun getEncoded(): ByteArray = derBytes
        override fun checkValidity() {}
        override fun checkValidity(date: Date?) {}
        override fun getVersion(): Int = 3
        override fun getSerialNumber(): BigInteger = BigInteger.ONE
        override fun getIssuerDN(): Principal = Principal { "CN=Test" }
        override fun getSubjectDN(): Principal = Principal { "CN=Test" }
        override fun getNotBefore(): Date = Date(0)
        override fun getNotAfter(): Date = Date(Long.MAX_VALUE)
        override fun getTBSCertificate(): ByteArray = ByteArray(0)
        override fun getSignature(): ByteArray = ByteArray(0)
        override fun getSigAlgName(): String = "SHA256withECDSA"
        override fun getSigAlgOID(): String = "1.2.840.10045.4.3.2"
        override fun getSigAlgParams(): ByteArray? = null
        override fun getIssuerUniqueID(): BooleanArray? = null
        override fun getSubjectUniqueID(): BooleanArray? = null
        override fun getKeyUsage(): BooleanArray? = null
        override fun getBasicConstraints(): Int = -1
        override fun hasUnsupportedCriticalExtension(): Boolean = false
        override fun getCriticalExtensionOIDs(): MutableSet<String> = mutableSetOf()
        override fun getNonCriticalExtensionOIDs(): MutableSet<String> = mutableSetOf()
        override fun getExtensionValue(oid: String?): ByteArray? = null
        override fun toString(): String = "FakeCert"
        override fun verify(key: PublicKey?) {}
        override fun verify(key: PublicKey?, sigProvider: String?) {}
        override fun getPublicKey(): PublicKey = throw UnsupportedOperationException()
    }

    @Test
    fun matchingFingerprintIsAccepted() {
        val cert = fakeCert("device-cert-der-bytes-v1".toByteArray())
        val expected = TlsPinning.sha256HexUpper(cert.encoded)
        val tm = TlsPinning.pinnedTrustManager(expected.lowercase())
        tm.checkServerTrusted(arrayOf(cert), "ECDHE_ECDSA")
    }

    @Test
    fun mismatchedFingerprintIsRejected() {
        val certA = fakeCert("device-cert-der-bytes-v1".toByteArray())
        val certB = fakeCert("attacker-cert-der-bytes-v2".toByteArray())
        val expected = TlsPinning.sha256HexUpper(certA.encoded)
        val actual = TlsPinning.sha256HexUpper(certB.encoded)
        val tm = TlsPinning.pinnedTrustManager(expected)
        try {
            tm.checkServerTrusted(arrayOf(certB), "ECDHE_ECDSA")
            fail("Expected FingerprintMismatchException")
        } catch (e: FingerprintMismatchException) {
            assertEquals(expected.take(8), e.expectedFirst8)
            assertEquals(actual.take(8), e.actualFirst8)
        }
    }

    @Test
    fun validatesHexAndConstantTimeCompare() {
        val valid = "A".repeat(64)
        assertTrue(TlsPinning.isValidSha256Hex(valid))
        assertTrue(TlsPinning.isValidSha256Hex(valid.lowercase()))
        assertFalse(TlsPinning.isValidSha256Hex("A".repeat(63)))
        assertFalse(TlsPinning.isValidSha256Hex("Z".repeat(64)))
        assertTrue(TlsPinning.constantTimeHexEquals(valid, valid.lowercase()))
        assertFalse(TlsPinning.constantTimeHexEquals(valid, "A".repeat(63) + "B"))
        assertEquals("ABCDEF12", TlsPinning.first8("abcdef1234567890"))
    }
}
