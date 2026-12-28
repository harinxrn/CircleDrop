package com.dropit.sender

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import com.dropit.core.PairedDevice
import com.dropit.core.PairedDeviceCodec
import com.dropit.core.Protocol
import com.dropit.core.TlsPinning
import org.json.JSONArray
import org.json.JSONObject
import java.security.KeyStore
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

data class PhoneTrustedSender(
    val fingerprint: String,
    val alias: String,
    val pairedAtMs: Long,
    val lastSeenMs: Long? = null,
)

/**
 * Persists multiple paired devices (laptops, TVs) and encrypts each device's PIN
 * with an Android Keystore AES-256-GCM key.
 * Automatically migrates the Phase 3 single-laptop entry without losing pairing or PIN.
 */
class SecureStore(context: Context) {
    private val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun loadDevices(): List<PairedDevice> {
        val raw = prefs.getString(KEY_DEVICES, null)
        if (raw != null) {
            return PairedDeviceCodec.decode(raw)
        }
        // One-time automatic migration from Phase 3 single-laptop keys.
        val migrated = PairedDeviceCodec.migrateLegacySingleLaptop(
            legacyIp = prefs.getString(LEGACY_IP, null),
            legacyPort = prefs.getInt(LEGACY_PORT, Protocol.DEFAULT_PORT),
            legacyAlias = prefs.getString(LEGACY_ALIAS, null),
            legacyFingerprint = prefs.getString(LEGACY_FINGERPRINT, null),
            legacyPinIv = prefs.getString(LEGACY_PIN_IV, null),
            legacyPinCt = prefs.getString(LEGACY_PIN_CT, null),
        )
        if (migrated != null) {
            val list = listOf(migrated)
            prefs.edit()
                .putString(KEY_DEVICES, PairedDeviceCodec.encode(list))
                .remove(LEGACY_IP)
                .remove(LEGACY_PORT)
                .remove(LEGACY_ALIAS)
                .remove(LEGACY_FINGERPRINT)
                .remove(LEGACY_PIN_IV)
                .remove(LEGACY_PIN_CT)
                .apply()
            return list
        }
        return emptyList()
    }

    fun getDevice(deviceId: String): PairedDevice? =
        loadDevices().firstOrNull { it.id == deviceId }

    fun saveDevice(
        ip: String,
        port: Int,
        alias: String,
        fingerprint: String,
        pin: String? = null,
        trustMode: String = PairedDevice.TRUST_LEGACY_PIN,
    ): PairedDevice {
        val normFp = TlsPinning.normalizeHex(fingerprint)
        val existing = loadDevices().firstOrNull { it.id == normFp }
        val (ivB64, ctB64) = if (!pin.isNullOrBlank()) {
            encryptPin(pin) ?: (null to null)
        } else {
            existing?.pinIvB64 to existing?.pinCtB64
        }
        val device = PairedDevice(
            id = normFp,
            ip = ip,
            port = port,
            alias = alias.ifBlank { existing?.alias ?: "Device" },
            fingerprint = normFp,
            pinIvB64 = ivB64,
            pinCtB64 = ctB64,
            trustMode = trustMode,
        )
        val updated = PairedDeviceCodec.upsert(loadDevices(), device)
        prefs.edit().putString(KEY_DEVICES, PairedDeviceCodec.encode(updated)).apply()
        return device
    }

    fun updateLastKnownIp(deviceId: String, ip: String, port: Int, alias: String? = null) {
        val list = loadDevices()
        val existing = list.firstOrNull { it.id == deviceId } ?: return
        val updated = existing.copy(
            ip = ip,
            port = port,
            alias = if (!alias.isNullOrBlank()) alias else existing.alias,
        )
        prefs.edit()
            .putString(KEY_DEVICES, PairedDeviceCodec.encode(PairedDeviceCodec.upsert(list, updated)))
            .apply()
    }

    fun savePin(deviceId: String, pin: String) {
        val list = loadDevices()
        val existing = list.firstOrNull { it.id == deviceId } ?: return
        val (iv, ct) = encryptPin(pin) ?: return
        val updated = existing.copy(pinIvB64 = iv, pinCtB64 = ct)
        prefs.edit()
            .putString(KEY_DEVICES, PairedDeviceCodec.encode(PairedDeviceCodec.upsert(list, updated)))
            .apply()
    }

    fun loadPin(deviceId: String): String? {
        val device = getDevice(deviceId) ?: return null
        val ivB64 = device.pinIvB64 ?: return null
        val ctB64 = device.pinCtB64 ?: return null
        val iv = runCatching { Base64.decode(ivB64, Base64.NO_WRAP) }.getOrNull() ?: return null
        val ct = runCatching { Base64.decode(ctB64, Base64.NO_WRAP) }.getOrNull() ?: return null
        return pinKeyRecovery.decryptSaved(iv, ct)?.let { String(it, Charsets.UTF_8) }
    }

    fun clearPin(deviceId: String) {
        val list = loadDevices()
        val existing = list.firstOrNull { it.id == deviceId } ?: return
        val updated = existing.copy(pinIvB64 = null, pinCtB64 = null)
        prefs.edit()
            .putString(KEY_DEVICES, PairedDeviceCodec.encode(PairedDeviceCodec.upsert(list, updated)))
            .apply()
    }

    fun forgetDevice(deviceId: String) {
        val remaining = PairedDeviceCodec.remove(loadDevices(), deviceId)
        val editor = prefs.edit().putString(KEY_DEVICES, PairedDeviceCodec.encode(remaining))
        val clearedFav = com.dropit.core.DeviceSelection.clearedFavoriteIfForgotten(getFavoriteFingerprint(), deviceId)
        if (clearedFav == null && getFavoriteFingerprint() != null) {
            editor.remove(KEY_FAVORITE_FP)
        }
        editor.apply()
    }

    // Single favorite paired device stored by normalized SHA-256 fingerprint.
    fun getFavoriteFingerprint(): String? =
        prefs.getString(KEY_FAVORITE_FP, null)?.takeIf { it.isNotBlank() }?.let { TlsPinning.normalizeHex(it) }

    fun setFavoriteFingerprint(fingerprint: String?) {
        val norm = fingerprint?.takeIf { it.isNotBlank() }?.let { TlsPinning.normalizeHex(it) }
        if (norm == null) {
            prefs.edit().remove(KEY_FAVORITE_FP).apply()
        } else {
            prefs.edit().putString(KEY_FAVORITE_FP, norm).apply()
        }
    }

    // Editable device name (defaults to Build.MODEL if never edited).
    fun getDeviceName(): String {
        val saved = prefs.getString(KEY_DEVICE_NAME, null)?.trim()
        if (!saved.isNullOrEmpty()) return saved
        return android.os.Build.MODEL.orEmpty().ifBlank { "Android Phone" }
    }

    fun setDeviceName(raw: String): String? {
        val cleaned = raw.trim().replace(Regex("\\s+"), " ")
        if (cleaned.isEmpty() || cleaned.length > MAX_DEVICE_NAME_LEN) return null
        prefs.edit().putString(KEY_DEVICE_NAME, cleaned).apply()
        return cleaned
    }

    // Phone inbox receiver own PIN + receive-enabled toggle.
    fun isReceiveEnabled(): Boolean = prefs.getBoolean(KEY_RECEIVE_ENABLED, true)

    fun setReceiveEnabled(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_RECEIVE_ENABLED, enabled).apply()
    }

    fun getOrCreateOwnPin(): String =
        pinKeyRecovery.getOrRecoverOwnPin(
            readOwnCiphertext = {
                val iv = prefs.getString(KEY_OWN_PIN_IV, null)
                val ct = prefs.getString(KEY_OWN_PIN_CT, null)
                if (iv != null && ct != null) {
                    runCatching {
                        Base64.decode(iv, Base64.NO_WRAP) to Base64.decode(ct, Base64.NO_WRAP)
                    }.getOrNull()
                } else {
                    null
                }
            },
            isValidPin = { it.length == 6 && it.all(Char::isDigit) },
        )

    fun regenerateOwnPin(): String = pinKeyRecovery.regenerateOwnPin()

    // Trusted senders (mutual TLS accept pairing) and persistent blocked fingerprints.
    fun loadTrustedSenders(): List<PhoneTrustedSender> {
        val raw = prefs.getString(KEY_TRUSTED_SENDERS, null) ?: return emptyList()
        val arr = runCatching { JSONArray(raw) }.getOrNull() ?: return emptyList()
        val out = ArrayList<PhoneTrustedSender>(arr.length())
        for (i in 0 until arr.length()) {
            val obj = arr.optJSONObject(i) ?: continue
            val fp = obj.optString("fingerprint", "")
            if (!TlsPinning.isValidSha256Hex(fp)) continue
            val last = if (obj.has("lastSeenMs") && !obj.isNull("lastSeenMs")) obj.optLong("lastSeenMs") else null
            out.add(
                PhoneTrustedSender(
                    fingerprint = TlsPinning.normalizeHex(fp),
                    alias = obj.optString("alias", "Device").ifBlank { "Device" },
                    pairedAtMs = obj.optLong("pairedAtMs", 0L),
                    lastSeenMs = last,
                ),
            )
        }
        return out
    }

    /**
     * Safely upgrades already-paired TRUST_MUTUAL_TLS devices into incoming trusted senders
     * so TV/laptop mutual TLS sends never hit "Wrong PIN" / 401 when Phone initiated pairing.
     * Strictly skips any fingerprint currently in the persistent blocklist.
     */
    fun promoteMutualTlsDevicesToTrustedSenders(): Int {
        val blockedState = loadBlockedState()
        if (blockedState is com.dropit.core.BlocklistLoadResult.Corrupt) return 0
        val blocked = when (blockedState) {
            is com.dropit.core.BlocklistLoadResult.Ok -> blockedState.fingerprints
            is com.dropit.core.BlocklistLoadResult.RestoredFromBackup -> blockedState.fingerprints
            com.dropit.core.BlocklistLoadResult.Corrupt -> return 0
        }
        val existing = loadTrustedSenders()
        val existingFps = existing.map { TlsPinning.normalizeHex(it.fingerprint) }.toMutableSet()
        val added = ArrayList<PhoneTrustedSender>()
        val now = System.currentTimeMillis()
        for (dev in loadDevices()) {
            if (!dev.isMutualTls) continue
            val norm = TlsPinning.normalizeHex(dev.fingerprint)
            if (!TlsPinning.isValidSha256Hex(norm)) continue
            if (blocked.any { TlsPinning.constantTimeHexEquals(it, norm) }) continue
            if (existingFps.add(norm)) {
                added.add(PhoneTrustedSender(norm, dev.alias.ifBlank { "Device" }, now, null))
            }
        }
        if (added.isNotEmpty()) {
            saveTrustedSenders(existing + added)
        }
        return added.size
    }

    // --- Persistent local transfer history (capped at 200, survives restart & update) ---
    fun loadHistory(): List<com.dropit.core.HistoryEntry> =
        com.dropit.core.TransferHistoryCodec.decode(prefs.getString(KEY_HISTORY, null))

    fun appendHistory(entry: com.dropit.core.HistoryEntry): List<com.dropit.core.HistoryEntry> {
        val updated = com.dropit.core.TransferHistoryCodec.append(loadHistory(), entry)
        check(prefs.edit().putString(KEY_HISTORY, com.dropit.core.TransferHistoryCodec.encode(updated)).commit()) {
            "Failed to save transfer history"
        }
        return updated
    }

    fun clearHistory() {
        check(prefs.edit().remove(KEY_HISTORY).commit()) {
            "Failed to clear transfer history"
        }
    }

    fun isTrustedSender(fingerprint: String): Boolean {
        val norm = TlsPinning.normalizeHex(fingerprint)
        return loadTrustedSenders().any { TlsPinning.constantTimeHexEquals(it.fingerprint, norm) }
    }

    private fun readRawPref(key: String): com.dropit.core.RawPrefValue {
        if (!prefs.contains(key)) return com.dropit.core.RawPrefValue.Absent
        return try {
            val v = prefs.getString(key, null)
            if (v == null) com.dropit.core.RawPrefValue.Absent else com.dropit.core.RawPrefValue.Present(v)
        } catch (_: ClassCastException) {
            com.dropit.core.RawPrefValue.WrongType
        }
    }

    fun loadBlockedState(): com.dropit.core.BlocklistLoadResult =
        com.dropit.core.BlocklistCodec.loadWithBackup(
            readPrimary = { readRawPref(KEY_BLOCKED_FPS) },
            readBackup = { readRawPref(KEY_BLOCKED_FPS_BACKUP) },
            writePrimary = { encoded -> prefs.edit().putString(KEY_BLOCKED_FPS, encoded).commit() },
        )

    fun isBlocklistCorrupt(): Boolean =
        loadBlockedState() is com.dropit.core.BlocklistLoadResult.Corrupt

    fun loadBlockedFingerprints(): Set<String> =
        when (val state = loadBlockedState()) {
            is com.dropit.core.BlocklistLoadResult.Ok -> state.fingerprints
            is com.dropit.core.BlocklistLoadResult.RestoredFromBackup -> state.fingerprints
            com.dropit.core.BlocklistLoadResult.Corrupt -> emptySet()
        }

    fun isBlockedSender(fingerprint: String): Boolean {
        val state = loadBlockedState()
        val blocked = when (state) {
            is com.dropit.core.BlocklistLoadResult.Ok -> state.fingerprints
            is com.dropit.core.BlocklistLoadResult.RestoredFromBackup -> state.fingerprints
            com.dropit.core.BlocklistLoadResult.Corrupt -> return true
        }
        val norm = TlsPinning.normalizeHex(fingerprint)
        return blocked.any { TlsPinning.constantTimeHexEquals(it, norm) }
    }

    fun resetCorruptBlocklistAndRegenPin(): String {
        com.dropit.core.BlocklistCodec.resetToEmpty(
            writePrimary = { encoded -> prefs.edit().putString(KEY_BLOCKED_FPS, encoded).commit() },
            writeBackup = { encoded -> prefs.edit().putString(KEY_BLOCKED_FPS_BACKUP, encoded).commit() },
        )
        return regenerateOwnPin()
    }

    /**
     * Records a mutually confirmed sender fingerprint as trusted AND removes any prior block.
     */
    fun trustSender(fingerprint: String, alias: String) {
        val norm = TlsPinning.normalizeHex(fingerprint)
        if (!TlsPinning.isValidSha256Hex(norm)) return
        val now = System.currentTimeMillis()
        val updated = loadTrustedSenders()
            .filterNot { TlsPinning.constantTimeHexEquals(it.fingerprint, norm) }
            .toMutableList()
        updated.add(PhoneTrustedSender(norm, alias.trim().ifBlank { "Device" }, now, now))
        saveTrustedSenders(updated)
        if (!isBlocklistCorrupt()) {
            val unblocked = loadBlockedFingerprints()
                .filterNot { TlsPinning.constantTimeHexEquals(it, norm) }
                .toSet()
            saveBlockedFingerprints(unblocked)
        }
    }

    fun touchTrustedSender(fingerprint: String, alias: String) {
        val norm = TlsPinning.normalizeHex(fingerprint)
        val list = loadTrustedSenders().toMutableList()
        val idx = list.indexOfFirst { TlsPinning.constantTimeHexEquals(it.fingerprint, norm) }
        if (idx < 0) return
        val cur = list[idx]
        list[idx] = cur.copy(
            alias = alias.trim().ifBlank { cur.alias },
            lastSeenMs = System.currentTimeMillis(),
        )
        saveTrustedSenders(list)
    }

    /**
     * Removes trust, adds the fingerprint to the persistent blocklist (denied even with new PIN),
     * AND regenerates this phone's global PIN. Returns the new PIN.
     */
    fun forgetTrustedSenderAndRegenPin(fingerprint: String): String {
        val norm = TlsPinning.normalizeHex(fingerprint)
        val remaining = loadTrustedSenders().filterNot { TlsPinning.constantTimeHexEquals(it.fingerprint, norm) }
        saveTrustedSenders(remaining)
        if (TlsPinning.isValidSha256Hex(norm) && !isBlocklistCorrupt()) {
            val blocked = loadBlockedFingerprints().toMutableSet().apply { add(norm) }
            saveBlockedFingerprints(blocked)
        }
        return regenerateOwnPin()
    }

    private fun saveTrustedSenders(list: List<PhoneTrustedSender>) {
        val arr = JSONArray()
        for (r in list) {
            arr.put(
                JSONObject().apply {
                    put("fingerprint", r.fingerprint)
                    put("alias", r.alias)
                    put("pairedAtMs", r.pairedAtMs)
                    if (r.lastSeenMs != null) put("lastSeenMs", r.lastSeenMs)
                },
            )
        }
        check(prefs.edit().putString(KEY_TRUSTED_SENDERS, arr.toString()).commit()) {
            "Failed to save trusted senders"
        }
    }

    private fun saveBlockedFingerprints(set: Set<String>) {
        com.dropit.core.BlocklistCodec.saveWithBackup(
            newSet = set,
            isCurrentlyCorrupt = isBlocklistCorrupt(),
            readPrimary = { readRawPref(KEY_BLOCKED_FPS) },
            writePrimary = { encoded -> prefs.edit().putString(KEY_BLOCKED_FPS, encoded).commit() },
            writeBackup = { encoded -> prefs.edit().putString(KEY_BLOCKED_FPS_BACKUP, encoded).commit() },
        )
    }

    private val pinKeyRecovery by lazy {
        com.dropit.core.PinKeyRecovery(
            loadKey = { loadExistingKey() },
            deleteKey = { deletePinKey() },
            createKey = { createPinKey() },
            encryptWith = { key, plain ->
                val cipher = Cipher.getInstance(TRANSFORMATION)
                cipher.init(Cipher.ENCRYPT_MODE, key)
                cipher.iv to cipher.doFinal(plain)
            },
            decryptWith = { key, iv, ct ->
                val cipher = Cipher.getInstance(TRANSFORMATION)
                cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, iv))
                cipher.doFinal(ct)
            },
            clearAllSavedPinCiphertexts = { clearAllSavedPinCiphertexts() },
            saveOwnPinCiphertext = { iv, ct ->
                prefs.edit()
                    .putString(KEY_OWN_PIN_IV, Base64.encodeToString(iv, Base64.NO_WRAP))
                    .putString(KEY_OWN_PIN_CT, Base64.encodeToString(ct, Base64.NO_WRAP))
                    .commit()
            },
            generatePin = { String.format("%06d", SecureRandom().nextInt(1_000_000)) },
        )
    }

    private fun clearAllSavedPinCiphertexts() {
        val editor = prefs.edit()
            .remove(KEY_OWN_PIN_IV)
            .remove(KEY_OWN_PIN_CT)
            .remove(LEGACY_PIN_IV)
            .remove(LEGACY_PIN_CT)
        val devices = loadDevices()
        if (devices.any { it.pinIvB64 != null || it.pinCtB64 != null }) {
            val cleared = devices.map { it.copy(pinIvB64 = null, pinCtB64 = null) }
            editor.putString(KEY_DEVICES, PairedDeviceCodec.encode(cleared))
        }
        editor.commit()
    }

    private fun encryptPin(pin: String): Pair<String, String>? =
        pinKeyRecovery.encrypt(pin.toByteArray(Charsets.UTF_8))?.let { (iv, ct) ->
            Base64.encodeToString(iv, Base64.NO_WRAP) to Base64.encodeToString(ct, Base64.NO_WRAP)
        }

    private fun loadExistingKey(): SecretKey? {
        val ks = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        return ks.getKey(KEYSTORE_ALIAS, null) as? SecretKey
    }

    private fun deletePinKey() {
        val ks = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        if (ks.containsAlias(KEYSTORE_ALIAS)) {
            ks.deleteEntry(KEYSTORE_ALIAS)
        }
    }

    private fun createPinKey(): SecretKey {
        val keyGen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
        val spec = KeyGenParameterSpec.Builder(
            KEYSTORE_ALIAS,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
        )
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .build()
        keyGen.init(spec)
        return keyGen.generateKey()
    }

    companion object {
        private const val PREFS_NAME = "dropit_secure_prefs"
        private const val ANDROID_KEYSTORE = "AndroidKeyStore"
        private const val KEYSTORE_ALIAS = "dropit_pin_aes_key"
        private const val TRANSFORMATION = "AES/GCM/NoPadding"

        private const val KEY_DEVICES = "paired_devices"
        private const val KEY_FAVORITE_FP = "favorite_device_fp"
        private const val KEY_DEVICE_NAME = "device_name"
        private const val MAX_DEVICE_NAME_LEN = 32
        private const val KEY_RECEIVE_ENABLED = "receive_enabled"
        private const val KEY_OWN_PIN_IV = "own_pin_iv"
        private const val KEY_OWN_PIN_CT = "own_pin_ct"
        private const val KEY_TRUSTED_SENDERS = "trusted_senders_v1"
        private const val KEY_BLOCKED_FPS = "blocked_fingerprints_v1"
        private const val KEY_BLOCKED_FPS_BACKUP = "blocked_fingerprints_v1_backup"
        private const val KEY_HISTORY = "transfer_history_v1"
        private const val LEGACY_IP = "laptop_ip"
        private const val LEGACY_PORT = "laptop_port"
        private const val LEGACY_ALIAS = "laptop_alias"
        private const val LEGACY_FINGERPRINT = "laptop_fingerprint"
        private const val LEGACY_PIN_IV = "pin_iv"
        private const val LEGACY_PIN_CT = "pin_ct"
    }
}
