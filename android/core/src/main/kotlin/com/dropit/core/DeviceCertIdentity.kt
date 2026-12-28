package com.dropit.core

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Log
import java.io.ByteArrayInputStream
import java.io.File
import java.net.Socket
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.Principal
import java.security.PrivateKey
import java.security.Signature
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.security.spec.ECGenParameterSpec
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLEngine
import javax.net.ssl.SSLServerSocketFactory
import javax.net.ssl.SSLSocketFactory
import javax.net.ssl.X509ExtendedKeyManager
import javax.net.ssl.X509TrustManager
import java.security.cert.CertificateException

/**
 * Shared persistent self-signed TLS identity backed by AndroidKeyStore ECDSA P-256.
 * Used by both TV and phone receivers. Never exports private key material.
 */
class DeviceCertIdentity(
    private val keyAlias: String,
    private val privateKey: PrivateKey,
    val certificate: X509Certificate,
    val fingerprint: String,
) {
    private fun ecKeyManager(forClient: Boolean): X509ExtendedKeyManager =
        object : X509ExtendedKeyManager() {
            private fun isEcKeyType(keyType: String?): Boolean =
                keyType == null || keyType.equals("EC", ignoreCase = true) ||
                    keyType.equals("EC_EC", ignoreCase = true) ||
                    keyType.equals("EC_RSA", ignoreCase = true)

            override fun getClientAliases(keyType: String?, issuers: Array<out Principal>?): Array<String>? =
                if (forClient && isEcKeyType(keyType)) arrayOf(keyAlias) else null

            override fun chooseClientAlias(keyType: Array<out String>?, issuers: Array<out Principal>?, socket: Socket?): String? =
                if (forClient && (keyType == null || keyType.any(::isEcKeyType))) keyAlias else null

            override fun chooseEngineClientAlias(keyType: Array<out String>?, issuers: Array<out Principal>?, engine: SSLEngine?): String? =
                if (forClient && (keyType == null || keyType.any(::isEcKeyType))) keyAlias else null

            override fun getServerAliases(keyType: String?, issuers: Array<out Principal>?): Array<String>? =
                if (!forClient && isEcKeyType(keyType)) arrayOf(keyAlias) else null

            override fun chooseServerAlias(keyType: String?, issuers: Array<out Principal>?, socket: Socket?): String? =
                if (!forClient && isEcKeyType(keyType)) keyAlias else null

            override fun chooseEngineServerAlias(keyType: String?, issuers: Array<out Principal>?, engine: SSLEngine?): String? =
                if (!forClient && isEcKeyType(keyType)) keyAlias else null

            override fun getCertificateChain(alias: String?): Array<X509Certificate>? =
                if (alias == keyAlias) arrayOf(certificate) else null

            override fun getPrivateKey(alias: String?): PrivateKey? =
                if (alias == keyAlias) privateKey else null
        }

    /**
     * Server socket factory supporting OPTIONAL mutual TLS client certificates.
     * Any self-signed client certificate presented is accepted at TLS level while
     * Conscrypt verifies its handshake signature (CertificateVerify). Trust/blocklist
     * checks are strictly enforced at the application layer on every request.
     */
    fun createServerSocketFactory(): SSLServerSocketFactory {
        val optionalClientTm = object : X509TrustManager {
            override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) {
                if (chain.isNullOrEmpty()) {
                    throw CertificateException("Empty client certificate chain")
                }
            }

            override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {
                throw CertificateException("Unexpected server cert check")
            }

            override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
        }
        val ctx = SSLContext.getInstance("TLS")
        ctx.init(arrayOf(ecKeyManager(forClient = false)), arrayOf(optionalClientTm), null)
        return ctx.serverSocketFactory
    }

    /**
     * Client socket factory presenting this device's EC identity certificate (mTLS)
     * while strictly pinning the server's leaf certificate SHA-256 fingerprint.
     */
    fun createClientSocketFactory(expectedServerFingerprintHex: String): SSLSocketFactory {
        val ctx = SSLContext.getInstance("TLS")
        ctx.init(
            arrayOf(ecKeyManager(forClient = true)),
            arrayOf(TlsPinning.pinnedTrustManager(expectedServerFingerprintHex)),
            null,
        )
        return ctx.socketFactory
    }

    companion object {
        private const val TAG = "DropIT-Cert"
        private const val ANDROID_KEYSTORE = "AndroidKeyStore"

        private fun canSignTlsHandshake(privateKey: PrivateKey): Boolean =
            runCatching {
                Signature.getInstance("NONEwithECDSA").initSign(privateKey)
                true
            }.getOrDefault(false)

        fun loadOrCreate(
            context: Context,
            keyAlias: String,
            certFileName: String,
            commonName: String,
        ): DeviceCertIdentity {
            val certFile = File(context.filesDir, certFileName)
            val ks = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
            val hasKey = ks.containsAlias(keyAlias)

            if (hasKey && certFile.exists()) {
                val privateKey = ks.getKey(keyAlias, null) as PrivateKey
                if (canSignTlsHandshake(privateKey)) {
                    val certBytes = certFile.readBytes()
                    val cert = CertificateFactory.getInstance("X.509")
                        .generateCertificate(ByteArrayInputStream(certBytes)) as X509Certificate
                    return DeviceCertIdentity(keyAlias, privateKey, cert, TlsPinning.sha256HexUpper(certBytes))
                }
                Log.w(TAG, "Existing keystore key lacks NONEwithECDSA; regenerating TLS identity")
                runCatching { ks.deleteEntry(keyAlias) }
                runCatching { certFile.delete() }
            } else if (hasKey && !certFile.exists()) {
                error("Keystore identity key exists but $certFileName is missing")
            }

            val kpg = KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_EC, ANDROID_KEYSTORE)
            val spec = KeyGenParameterSpec.Builder(keyAlias, KeyProperties.PURPOSE_SIGN)
                .setAlgorithmParameterSpec(ECGenParameterSpec("secp256r1"))
                .setDigests(
                    KeyProperties.DIGEST_NONE,
                    KeyProperties.DIGEST_SHA256,
                    KeyProperties.DIGEST_SHA384,
                    KeyProperties.DIGEST_SHA512,
                )
                .build()
            kpg.initialize(spec)
            val kp = kpg.generateKeyPair()

            val der = X509DerBuilder.buildSelfSignedEcdsaCertDer(
                commonName = commonName.ifBlank { "DropIT Device" },
                publicKey = kp.public,
                privateKey = kp.private,
            )

            val tmp = File(context.filesDir, "$certFileName.tmp")
            tmp.writeBytes(der)
            if (!tmp.renameTo(certFile)) {
                certFile.writeBytes(der)
                tmp.delete()
            }

            val cert = CertificateFactory.getInstance("X.509")
                .generateCertificate(ByteArrayInputStream(der)) as X509Certificate
            return DeviceCertIdentity(keyAlias, kp.private, cert, TlsPinning.sha256HexUpper(der))
        }
    }
}
