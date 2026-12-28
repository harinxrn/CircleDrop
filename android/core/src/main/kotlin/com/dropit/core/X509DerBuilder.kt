package com.dropit.core

import java.io.ByteArrayOutputStream
import java.math.BigInteger
import java.security.PrivateKey
import java.security.PublicKey
import java.security.SecureRandom
import java.security.Signature
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

object X509DerBuilder {
    private val OID_ECDSA_WITH_SHA256 = byteArrayOf(0x2A, 0x86.toByte(), 0x48, 0xCE.toByte(), 0x3D, 0x04, 0x03, 0x02)
    private val OID_COMMON_NAME = byteArrayOf(0x55, 0x04, 0x03)
    private val OID_BASIC_CONSTRAINTS = byteArrayOf(0x55, 0x1D, 0x13)
    private val OID_KEY_USAGE = byteArrayOf(0x55, 0x1D, 0x0F)
    private val OID_EXT_KEY_USAGE = byteArrayOf(0x55, 0x1D, 0x25)
    private val OID_SERVER_AUTH = byteArrayOf(0x2B, 0x06, 0x01, 0x05, 0x05, 0x07, 0x03, 0x01)
    private val OID_CLIENT_AUTH = byteArrayOf(0x2B, 0x06, 0x01, 0x05, 0x05, 0x07, 0x03, 0x02)

    fun buildSelfSignedEcdsaCertDer(
        commonName: String,
        publicKey: PublicKey,
        privateKey: PrivateKey,
        notBefore: Date = Date(System.currentTimeMillis() - 86_400_000L),
        notAfter: Date = Date(System.currentTimeMillis() + 3650L * 86_400_000L),
    ): ByteArray {
        val serialBytes = ByteArray(16)
        SecureRandom().nextBytes(serialBytes)
        serialBytes[0] = (serialBytes[0].toInt() and 0x7F).toByte()
        if (serialBytes.all { it == 0.toByte() }) serialBytes[15] = 1
        val serial = BigInteger(1, serialBytes)

        val sigAlgId = seq(oid(OID_ECDSA_WITH_SHA256))
        val name = rdnCommonName(commonName)
        val validity = seq(derTime(notBefore), derTime(notAfter))
        val version = tlv(0xA0, derInteger(BigInteger.valueOf(2)))
        val extensions = tlv(
            0xA3,
            seq(
                seq(oid(OID_BASIC_CONSTRAINTS), derBoolean(true), octetString(seq())),
                seq(oid(OID_KEY_USAGE), derBoolean(true), octetString(tlv(0x03, byteArrayOf(0x07, 0x80.toByte())))),
                seq(oid(OID_EXT_KEY_USAGE), octetString(seq(oid(OID_SERVER_AUTH), oid(OID_CLIENT_AUTH)))),
            ),
        )
        val tbs = seq(version, derInteger(serial), sigAlgId, name, validity, name, publicKey.encoded, extensions)
        val sig = Signature.getInstance("SHA256withECDSA")
        sig.initSign(privateKey)
        sig.update(tbs)
        return seq(tbs, sigAlgId, bitString(sig.sign()))
    }

    private fun rdnCommonName(cn: String): ByteArray =
        seq(tlv(0x31, seq(oid(OID_COMMON_NAME), tlv(0x0C, cn.toByteArray(Charsets.UTF_8)))))

    private fun derTime(date: Date): ByteArray {
        val year = SimpleDateFormat("yyyy", Locale.US).apply { timeZone = TimeZone.getTimeZone("UTC") }.format(date).toInt()
        return if (year in 1950..2049) {
            tlv(0x17, SimpleDateFormat("yyMMddHHmmss'Z'", Locale.US).apply { timeZone = TimeZone.getTimeZone("UTC") }.format(date).toByteArray(Charsets.US_ASCII))
        } else {
            tlv(0x18, SimpleDateFormat("yyyyMMddHHmmss'Z'", Locale.US).apply { timeZone = TimeZone.getTimeZone("UTC") }.format(date).toByteArray(Charsets.US_ASCII))
        }
    }

    private fun derBoolean(v: Boolean): ByteArray = tlv(0x01, byteArrayOf(if (v) 0xFF.toByte() else 0x00))
    private fun derInteger(value: BigInteger): ByteArray = tlv(0x02, value.toByteArray())
    private fun oid(body: ByteArray): ByteArray = tlv(0x06, body)
    private fun octetString(bytes: ByteArray): ByteArray = tlv(0x04, bytes)
    private fun bitString(bytes: ByteArray): ByteArray = tlv(0x03, ByteArray(bytes.size + 1).also { System.arraycopy(bytes, 0, it, 1, bytes.size) })
    private fun seq(vararg items: ByteArray): ByteArray = tlv(0x30, ByteArrayOutputStream().apply { items.forEach(::write) }.toByteArray())
    private fun tlv(tag: Int, content: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(tag)
        val len = content.size
        if (len < 0x80) {
            out.write(len)
        } else {
            var tmp = len
            val buf = ByteArray(4)
            var n = 0
            while (tmp > 0) {
                buf[n++] = (tmp and 0xFF).toByte()
                tmp = tmp ushr 8
            }
            out.write(0x80 or n)
            for (i in n - 1 downTo 0) out.write(buf[i].toInt() and 0xFF)
        }
        out.write(content)
        return out.toByteArray()
    }
}
