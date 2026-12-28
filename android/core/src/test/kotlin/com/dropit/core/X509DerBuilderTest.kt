package com.dropit.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.security.KeyPairGenerator
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.security.spec.ECGenParameterSpec

class X509DerBuilderTest {
    @Test
    fun generatesValidVerifiableSelfSignedEcdsaCertificate() {
        val kpg = KeyPairGenerator.getInstance("EC")
        kpg.initialize(ECGenParameterSpec("secp256r1"))
        val kp = kpg.generateKeyPair()

        val der = X509DerBuilder.buildSelfSignedEcdsaCertDer(
            commonName = "Living Room TV",
            publicKey = kp.public,
            privateKey = kp.private,
        )
        val cert = CertificateFactory.getInstance("X.509")
            .generateCertificate(ByteArrayInputStream(der)) as X509Certificate

        assertEquals(3, cert.version)
        assertTrue(cert.subjectX500Principal.name.contains("CN=Living Room TV"))
        cert.verify(kp.public)
        cert.checkValidity()
    }
}
