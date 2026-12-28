package com.dropit.tv

import com.dropit.core.DeviceCertIdentity
import com.dropit.core.TlsPinning
import com.dropit.core.X509DerBuilder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.net.InetSocketAddress
import java.security.KeyPairGenerator
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.security.spec.ECGenParameterSpec
import java.util.concurrent.Executors
import javax.net.ssl.SSLServerSocket
import javax.net.ssl.SSLSocket

class TvTlsHandshakeTest {
    @Test
    fun completesRealTlsHandshakeAndPinnedProbeWithGeneratedCert() {
        val kpg = KeyPairGenerator.getInstance("EC")
        kpg.initialize(ECGenParameterSpec("secp256r1"))
        val kp = kpg.generateKeyPair()

        val der = X509DerBuilder.buildSelfSignedEcdsaCertDer(
            commonName = "Test TV",
            publicKey = kp.public,
            privateKey = kp.private,
        )
        val cert = CertificateFactory.getInstance("X.509")
            .generateCertificate(ByteArrayInputStream(der)) as X509Certificate
        val expectedFp = TlsPinning.sha256HexUpper(der)
        val identity = DeviceCertIdentity("test_alias", kp.private, cert, expectedFp)

        val serverSocket = (identity.createServerSocketFactory().createServerSocket() as SSLServerSocket).apply {
            reuseAddress = true
            enabledProtocols = supportedProtocols.filter { it == "TLSv1.2" || it == "TLSv1.3" }.toTypedArray()
            bind(InetSocketAddress("127.0.0.1", 0), 8)
        }
        val port = serverSocket.localPort
        val pool = Executors.newSingleThreadExecutor()

        try {
            // 1. Accept pairing probe (aborts right after sending ServerHello/Certificate).
            val f1 = pool.submit {
                runCatching {
                    (serverSocket.accept() as SSLSocket).use { s ->
                        s.startHandshake()
                    }
                }
            }
            val probedFp = TlsPinning.probeServerFingerprint("127.0.0.1", port, timeoutMs = 4000)
            assertEquals(expectedFp, probedFp)
            f1.get()

            // 2. Complete full TLS handshake + application data exchange using pinned client factory.
            val f2 = pool.submit {
                (serverSocket.accept() as SSLSocket).use { s ->
                    s.startHandshake()
                    val buf = ByteArray(4)
                    assertEquals(4, s.inputStream.read(buf))
                    assertEquals("ping", String(buf, Charsets.US_ASCII))
                    s.outputStream.write("pong".toByteArray(Charsets.US_ASCII))
                    s.outputStream.flush()
                }
            }

            val client = (TlsPinning.pinnedSocketFactory(expectedFp).createSocket("127.0.0.1", port) as SSLSocket)
            client.use { c ->
                c.startHandshake()
                assertTrue(c.session.isValid)
                c.outputStream.write("ping".toByteArray(Charsets.US_ASCII))
                c.outputStream.flush()
                val reply = ByteArray(4)
                assertEquals(4, c.inputStream.read(reply))
                assertEquals("pong", String(reply, Charsets.US_ASCII))
            }
            f2.get()

            // 3. Optional mutual TLS: client presenting DeviceCertIdentity exposes exact fingerprint.
            serverSocket.wantClientAuth = true
            val f3 = pool.submit<String?> {
                (serverSocket.accept() as SSLSocket).use { s ->
                    s.startHandshake()
                    runCatching {
                        s.session.peerCertificates.firstOrNull()?.encoded?.let { TlsPinning.sha256HexUpper(it) }
                    }.getOrNull()
                }
            }
            val clientKpg = KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }
            val clientKp = clientKpg.generateKeyPair()
            val clientDer = X509DerBuilder.buildSelfSignedEcdsaCertDer("Test Phone", clientKp.public, clientKp.private)
            val clientCert = CertificateFactory.getInstance("X.509").generateCertificate(ByteArrayInputStream(clientDer)) as X509Certificate
            val clientFp = TlsPinning.sha256HexUpper(clientDer)
            val clientId = DeviceCertIdentity("client_alias", clientKp.private, clientCert, clientFp)
            (clientId.createClientSocketFactory(expectedFp).createSocket("127.0.0.1", port) as SSLSocket).use { c ->
                c.startHandshake()
                assertTrue(c.session.isValid)
            }
            assertEquals(clientFp, f3.get())

            // 4. Optional mutual TLS: client WITHOUT cert (official LocalSend) still connects with null fp.
            val f4 = pool.submit<String?> {
                (serverSocket.accept() as SSLSocket).use { s ->
                    s.startHandshake()
                    runCatching {
                        s.session.peerCertificates.firstOrNull()?.encoded?.let { TlsPinning.sha256HexUpper(it) }
                    }.getOrNull()
                }
            }
            (TlsPinning.pinnedSocketFactory(expectedFp).createSocket("127.0.0.1", port) as SSLSocket).use { c ->
                c.startHandshake()
                assertTrue(c.session.isValid)
            }
            assertEquals(null, f4.get())
        } finally {
            runCatching { serverSocket.close() }
            pool.shutdownNow()
        }
    }
}
