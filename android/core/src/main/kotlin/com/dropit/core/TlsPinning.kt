package com.dropit.core

import java.net.InetSocketAddress
import java.security.MessageDigest
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import java.util.concurrent.atomic.AtomicReference
import javax.net.ssl.HostnameVerifier
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory
import javax.net.ssl.X509TrustManager

class FingerprintMismatchException(
    val expectedFirst8: String,
    val actualFirst8: String,
) : CertificateException(
    "Device certificate fingerprint changed (expected $expectedFirst8, got $actualFirst8). Nothing was sent.",
)

object TlsPinning {
    private val HEX_UPPER = "0123456789ABCDEF".toCharArray()
    private val HEX_LOWER = "0123456789abcdef".toCharArray()

    fun sha256HexUpper(bytes: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
        return bytesToHexUpper(digest)
    }

    fun sha256HexLower(bytes: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
        return bytesToHexLower(digest)
    }

    fun bytesToHexUpper(bytes: ByteArray): String = bytesToHex(bytes, HEX_UPPER)

    fun bytesToHexLower(bytes: ByteArray): String = bytesToHex(bytes, HEX_LOWER)

    private fun bytesToHex(bytes: ByteArray, alphabet: CharArray): String {
        val chars = CharArray(bytes.size * 2)
        for (i in bytes.indices) {
            val v = bytes[i].toInt() and 0xFF
            chars[i * 2] = alphabet[v ushr 4]
            chars[i * 2 + 1] = alphabet[v and 0x0F]
        }
        return String(chars)
    }

    fun normalizeHex(s: String): String = s.trim().uppercase()

    fun isValidSha256Hex(s: String): Boolean {
        val norm = normalizeHex(s)
        return norm.length == 64 && norm.all { it in '0'..'9' || it in 'A'..'F' }
    }

    fun first8(hex: String): String = normalizeHex(hex).take(8)

    fun constantTimeEquals(a: String, b: String): Boolean {
        val ab = a.toByteArray(Charsets.UTF_8)
        val bb = b.toByteArray(Charsets.UTF_8)
        var diff = ab.size xor bb.size
        val max = maxOf(ab.size, bb.size)
        for (i in 0 until max) {
            val x = if (i < ab.size) ab[i].toInt() else 0
            val y = if (i < bb.size) bb[i].toInt() else 0
            diff = diff or (x xor y)
        }
        return diff == 0
    }

    fun constantTimeHexEquals(a: String, b: String): Boolean =
        constantTimeEquals(normalizeHex(a), normalizeHex(b))

    fun pinnedTrustManager(expectedFingerprintHex: String): X509TrustManager {
        val expected = normalizeHex(expectedFingerprintHex)
        require(isValidSha256Hex(expected)) { "Invalid SHA-256 fingerprint" }

        return object : X509TrustManager {
            override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) {
                throw CertificateException("Client certificates are not accepted")
            }

            override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {
                if (chain.isNullOrEmpty()) {
                    throw CertificateException("Server presented no certificate")
                }
                val actual = sha256HexUpper(chain[0].encoded)
                if (!constantTimeHexEquals(actual, expected)) {
                    throw FingerprintMismatchException(
                        expectedFirst8 = first8(expected),
                        actualFirst8 = first8(actual),
                    )
                }
            }

            override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
        }
    }

    fun pinnedSocketFactory(expectedFingerprintHex: String): SSLSocketFactory {
        val ctx = SSLContext.getInstance("TLS")
        ctx.init(null, arrayOf(pinnedTrustManager(expectedFingerprintHex)), null)
        return ctx.socketFactory
    }

    fun ipBoundHostnameVerifier(expectedHost: String): HostnameVerifier =
        HostnameVerifier { hostname, _ -> hostname == expectedHost }

    /**
     * First-use pairing probe ONLY: captures the leaf certificate SHA-256 and
     * immediately throws [CertificateException] so zero HTTP bytes are ever sent.
     */
    fun probeServerFingerprint(ip: String, port: Int, timeoutMs: Int = 4000): String {
        val captured = AtomicReference<String?>(null)
        val abortingTm = object : X509TrustManager {
            override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) {
                throw CertificateException("Client certificates are not accepted")
            }

            override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {
                if (!chain.isNullOrEmpty()) {
                    captured.set(sha256HexUpper(chain[0].encoded))
                }
                throw CertificateException("pairing-probe-abort")
            }

            override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
        }

        val ctx = SSLContext.getInstance("TLS")
        ctx.init(null, arrayOf(abortingTm), null)
        val socket = ctx.socketFactory.createSocket() as SSLSocket
        var handshakeErr: Exception? = null
        socket.use { s ->
            s.soTimeout = timeoutMs
            s.connect(InetSocketAddress(ip, port), timeoutMs)
            try {
                s.startHandshake()
            } catch (e: Exception) {
                handshakeErr = e
            }
        }
        return captured.get() ?: run {
            val detail = handshakeErr?.let { "${it.javaClass.simpleName}: ${it.message}" } ?: "unknown"
            throw CertificateException("Could not read TLS certificate from $ip:$port ($detail)", handshakeErr)
        }
    }
}
