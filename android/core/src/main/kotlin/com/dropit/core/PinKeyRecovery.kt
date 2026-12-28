package com.dropit.core

import javax.crypto.SecretKey

/**
 * Coordinates one-time, idempotent recovery for the PIN-encryption AES Keystore alias ONLY.
 *
 * - Never touches the TLS device identity certificate key alias.
 * - Never touches trusted senders, paired device entries, blocklists, History, or receive folders.
 * - Clears only undecryptable legacy/saved PIN ciphertexts and regenerates the receiver's own PIN.
 * - Never crashes startup if the Keystore throws KeyPermanentlyInvalidatedException,
 *   UnrecoverableKeyException, KeyStoreException, ProviderException, or GeneralSecurityException.
 */
class PinKeyRecovery(
    private val loadKey: () -> SecretKey?,
    private val deleteKey: () -> Unit,
    private val createKey: () -> SecretKey,
    private val encryptWith: (SecretKey, ByteArray) -> Pair<ByteArray, ByteArray>,
    private val decryptWith: (SecretKey, ByteArray, ByteArray) -> ByteArray,
    private val clearAllSavedPinCiphertexts: () -> Unit,
    private val saveOwnPinCiphertext: (iv: ByteArray, ct: ByteArray) -> Unit,
    private val generatePin: () -> String,
) {
    private val lock = Any()
    @Volatile private var volatilePinFallback: String? = null

    fun encrypt(plain: ByteArray): Pair<ByteArray, ByteArray>? = synchronized(lock) {
        val firstKey = runCatching { loadKey() ?: createKey() }.getOrNull()
        if (firstKey != null) {
            val firstTry = runCatching { encryptWith(firstKey, plain) }.getOrNull()
            if (firstTry != null) return@synchronized firstTry
        }
        val freshKey = recreatePinKeyLocked() ?: return@synchronized null
        clearAllSavedPinCiphertexts()
        runCatching { encryptWith(freshKey, plain) }.getOrNull()
    }

    fun decryptSaved(iv: ByteArray, ct: ByteArray): ByteArray? = synchronized(lock) {
        val key = runCatching { loadKey() }.getOrNull()
        if (key != null) {
            val ok = runCatching { decryptWith(key, iv, ct) }.getOrNull()
            if (ok != null) return@synchronized ok
        }
        recoverAndRegenerateOwnPinLocked()
        null
    }

    fun getOrRecoverOwnPin(
        readOwnCiphertext: () -> Pair<ByteArray, ByteArray>?,
        isValidPin: (String) -> Boolean,
    ): String = synchronized(lock) {
        val existing = readOwnCiphertext()
        if (existing != null) {
            val key = runCatching { loadKey() }.getOrNull()
            if (key != null) {
                val decoded = runCatching {
                    String(decryptWith(key, existing.first, existing.second), Charsets.UTF_8)
                }.getOrNull()
                if (decoded != null && isValidPin(decoded)) {
                    volatilePinFallback = null
                    return@synchronized decoded
                }
            }
            // Existing ciphertext could not be decrypted or key is missing/invalidated:
            // recover once by replacing only the PIN alias, clearing legacy PIN ciphertexts,
            // and regenerating this receiver's own PIN.
            return@synchronized recoverAndRegenerateOwnPinLocked()
        }
        volatilePinFallback?.let { return@synchronized it }
        return@synchronized regenerateOwnPinLocked()
    }

    fun regenerateOwnPin(): String = synchronized(lock) {
        regenerateOwnPinLocked()
    }

    private fun regenerateOwnPinLocked(): String {
        val pin = generatePin()
        val encrypted = encrypt(pin.toByteArray(Charsets.UTF_8))
        if (encrypted != null) {
            saveOwnPinCiphertext(encrypted.first, encrypted.second)
            volatilePinFallback = null
        } else {
            volatilePinFallback = pin
        }
        return pin
    }

    private fun recoverAndRegenerateOwnPinLocked(): String {
        val freshKey = recreatePinKeyLocked()
        clearAllSavedPinCiphertexts()
        val pin = generatePin()
        if (freshKey != null) {
            val encrypted = runCatching { encryptWith(freshKey, pin.toByteArray(Charsets.UTF_8)) }.getOrNull()
            if (encrypted != null) {
                saveOwnPinCiphertext(encrypted.first, encrypted.second)
                volatilePinFallback = null
                return pin
            }
        }
        volatilePinFallback = pin
        return pin
    }

    private fun recreatePinKeyLocked(): SecretKey? {
        runCatching { deleteKey() }
        return runCatching { createKey() }.getOrNull()
    }
}
