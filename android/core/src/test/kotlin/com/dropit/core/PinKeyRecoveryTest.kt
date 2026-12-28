package com.dropit.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.security.GeneralSecurityException
import java.util.concurrent.atomic.AtomicInteger
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey

class PinKeyRecoveryTest {
    private fun newAesKey(): SecretKey =
        KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()

    private inner class FakeKeyStoreEnv {
        var pinKey: SecretKey? = null
        var identityFingerprint: String = "AA".repeat(32)
        var trustedSenders: MutableList<String> = mutableListOf("BB".repeat(32))
        var blocklist: MutableSet<String> = mutableSetOf("CC".repeat(32))
        var ownPinCt: Pair<ByteArray, ByteArray>? = null
        var savedLegacyPinCleared = false
        var deleteCount = 0
        var createCount = 0
        val pinCounter = AtomicInteger(100000)
        var failNextEncrypt = false
        var failNextDecrypt = false
        var throwOnLoad = false

        val recovery = PinKeyRecovery(
            loadKey = {
                if (throwOnLoad) throw GeneralSecurityException("Key permanently invalidated")
                pinKey
            },
            deleteKey = {
                deleteCount++
                pinKey = null
                throwOnLoad = false
            },
            createKey = {
                createCount++
                newAesKey().also { pinKey = it }
            },
            encryptWith = { key, plain ->
                if (failNextEncrypt) {
                    failNextEncrypt = false
                    throw GeneralSecurityException("KeyPermanentlyInvalidatedException")
                }
                val marker = key.encoded
                marker.copyOf(12) to plain.mapIndexed { i, b -> (b.toInt() xor marker[i % marker.size].toInt()).toByte() }.toByteArray()
            },
            decryptWith = { key, _, ct ->
                if (failNextDecrypt) {
                    failNextDecrypt = false
                    throw GeneralSecurityException("AEADBadTagException")
                }
                val marker = key.encoded
                ct.mapIndexed { i, b -> (b.toInt() xor marker[i % marker.size].toInt()).toByte() }.toByteArray()
            },
            clearAllSavedPinCiphertexts = {
                savedLegacyPinCleared = true
                ownPinCt = null
            },
            saveOwnPinCiphertext = { iv, ct -> ownPinCt = iv to ct },
            generatePin = { String.format("%06d", pinCounter.incrementAndGet()) },
        )
    }

    @Test
    fun decryptFailureRecoversOncePreservesDataAndSecondLaunchIsStable() {
        val env = FakeKeyStoreEnv()
        val initialFp = env.identityFingerprint
        val initialPin = env.recovery.getOrRecoverOwnPin({ env.ownPinCt }) { it.length == 6 && it.all(Char::isDigit) }
        assertEquals("100001", initialPin)
        assertEquals(1, env.createCount)

        // Simulate decrypt failure (e.g. invalidated key / corrupted ciphertext).
        env.failNextDecrypt = true
        val recoveredPin = env.recovery.getOrRecoverOwnPin({ env.ownPinCt }) { it.length == 6 && it.all(Char::isDigit) }
        assertEquals("100002", recoveredPin)
        assertTrue(env.savedLegacyPinCleared)
        assertEquals(1, env.deleteCount)
        assertEquals(2, env.createCount)
        // Trust, blocklist, and identity fingerprint must remain unchanged.
        assertEquals(initialFp, env.identityFingerprint)
        assertEquals(listOf("BB".repeat(32)), env.trustedSenders)
        assertEquals(setOf("CC".repeat(32)), env.blocklist)

        // Second startup MUST reuse the new key and PIN without resetting again.
        val secondLaunchPin = env.recovery.getOrRecoverOwnPin({ env.ownPinCt }) { it.length == 6 && it.all(Char::isDigit) }
        assertEquals(recoveredPin, secondLaunchPin)
        assertEquals(1, env.deleteCount)
        assertEquals(2, env.createCount)
    }

    @Test
    fun encryptFailureAndUnrecoverableLoadRecoverCleanlyWithoutCrashing() {
        val env = FakeKeyStoreEnv()
        env.pinKey = newAesKey()
        env.failNextEncrypt = true
        val encrypted = env.recovery.encrypt("654321".toByteArray(Charsets.UTF_8))
        assertNotNull(encrypted)
        assertEquals(1, env.deleteCount)
        assertEquals(1, env.createCount)
        assertTrue(env.savedLegacyPinCleared)

        // Simulate KeyPermanentlyInvalidatedException thrown from KeyStore.getKey().
        env.ownPinCt = encrypted
        env.throwOnLoad = true
        env.savedLegacyPinCleared = false
        val afterInvalidated = env.recovery.getOrRecoverOwnPin({ env.ownPinCt }) { it.length == 6 && it.all(Char::isDigit) }
        assertEquals("100001", afterInvalidated)
        assertTrue(env.savedLegacyPinCleared)
        // Note: key is still throwing on load; second call returns saved volatile fallback without crashing.
        val sameFallback = env.recovery.getOrRecoverOwnPin({ env.ownPinCt }) { it.length == 6 && it.all(Char::isDigit) }
        assertEquals(afterInvalidated, sameFallback)

        // Saved PIN decrypt failure returns null and clears undecryptable ciphertexts.
        env.throwOnLoad = false
        env.failNextDecrypt = true
        env.savedLegacyPinCleared = false
        assertNull(env.recovery.decryptSaved(ByteArray(12), ByteArray(6)))
        assertTrue(env.savedLegacyPinCleared)
        assertFalse(env.blocklist.isEmpty())
    }
}
