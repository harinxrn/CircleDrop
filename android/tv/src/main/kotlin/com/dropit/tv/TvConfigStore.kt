package com.dropit.tv

import android.content.Context
import android.os.Build
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import com.dropit.core.PairedDevice
import com.dropit.core.PairedDeviceCodec
import com.dropit.core.TlsPinning
import com.dropit.core.TrustedSenderRecord
import org.json.JSONArray
import org.json.JSONObject
import java.security.KeyStore
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

class TvConfigStore(context: Context) {
    private val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun deviceName(): String {
        val saved = prefs.getString(KEY_DEVICE_NAME, null)?.trim()
        return if (!saved.isNullOrEmpty()) saved else defaultDeviceName()
    }

    fun setDeviceName(name: String) {
        val trimmed = name.trim().take(48)
        if (trimmed.isNotEmpty()) prefs.edit().putString(KEY_DEVICE_NAME, trimmed).apply()
    }

    fun getOrCreatePin(): String =
        pinKeyRecovery.getOrRecoverOwnPin(
            readOwnCiphertext = {
                val iv = prefs.getString(KEY_PIN_IV, null)
                val ct = prefs.getString(KEY_PIN_CT, null)
                if (iv != null && ct != null) {
                    runCatching {
                        Base64.decode(iv, Base64.NO_WRAP) to Base64.decode(ct, Base64.NO_WRAP)
                    }.getOrNull()
                } else {
                    null
                }
            },
            isValidPin = { isValidPin(it) },
        )

    fun loadOwnPin(): String? {
        val iv = prefs.getString(KEY_PIN_IV, null) ?: return null
        val ct = prefs.getString(KEY_PIN_CT, null) ?: return null
        return decryptPin(iv, ct)
    }

    fun regeneratePin(): String = pinKeyRecovery.regenerateOwnPin()

    /** Tracks whether at least one sender has paired (controls auto-hiding PIN). */
    fun hasAnyPairedSender(): Boolean =
        loadTrustedSenders().isNotEmpty() || loadAuthorizedSenders().isNotEmpty() || loadPairedTargets().isNotEmpty()

    // --- Two-way trusted senders (mTLS certificate fingerprint + blocklist) ---
    fun loadTrustedSenders(): List<TrustedSenderRecord> {
        val raw = prefs.getString(KEY_TRUSTED_SENDERS, null) ?: return emptyList()
        val arr = runCatching { JSONArray(raw) }.getOrNull() ?: return emptyList()
        val out = ArrayList<TrustedSenderRecord>(arr.length())
        for (i in 0 until arr.length()) {
            val obj = arr.optJSONObject(i) ?: continue
            val fp = obj.optString("fingerprint", "")
            if (!TlsPinning.isValidSha256Hex(fp)) continue
            val last = if (obj.has("lastSeenMs") && !obj.isNull("lastSeenMs")) obj.optLong("lastSeenMs") else null
            out.add(
                TrustedSenderRecord(
                    fingerprint = TlsPinning.normalizeHex(fp),
                    alias = obj.optString("alias", "Device").ifBlank { "Device" },
                    pairedAtMs = obj.optLong("pairedAtMs", 0L),
                    lastSeenMs = last,
                ),
            )
        }
        return out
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

    fun loadBlockedFingerprints(): Set<String> =
        when (val state = loadBlockedState()) {
            is com.dropit.core.BlocklistLoadResult.Ok -> state.fingerprints
            is com.dropit.core.BlocklistLoadResult.RestoredFromBackup -> state.fingerprints
            com.dropit.core.BlocklistLoadResult.Corrupt -> emptySet()
        }

    fun resetCorruptBlocklistAndRegenPin(): String {
        com.dropit.core.BlocklistCodec.resetToEmpty(
            writePrimary = { encoded -> prefs.edit().putString(KEY_BLOCKED_FPS, encoded).commit() },
            writeBackup = { encoded -> prefs.edit().putString(KEY_BLOCKED_FPS_BACKUP, encoded).commit() },
        )
        return regeneratePin()
    }

    /**
     * Records a mutually confirmed sender fingerprint as trusted, removes any prior block,
     * drops legacy duplicate alias entries, and promotes/adds it as an mTLS send target.
     */
    fun trustSender(fingerprint: String, alias: String, ip: String = "", port: Int = 53317) {
        val norm = TlsPinning.normalizeHex(fingerprint)
        if (!TlsPinning.isValidSha256Hex(norm)) return
        val cleanAlias = alias.trim().ifBlank { "Device" }
        val now = System.currentTimeMillis()
        val existing = loadTrustedSenders().filterNot { TlsPinning.constantTimeHexEquals(it.fingerprint, norm) }.toMutableList()
        existing.add(TrustedSenderRecord(norm, cleanAlias, now, now))
        saveTrustedSenders(existing)
        // Completed accept pairing removes the block and drops any legacy duplicate alias entry.
        if (!isBlocklistCorrupt()) {
            val unblocked = loadBlockedFingerprints().filterNot { TlsPinning.constantTimeHexEquals(it, norm) }.toSet()
            saveBlockedFingerprints(unblocked)
        }
        if (cleanAlias.isNotEmpty()) {
            forgetAuthorizedSender(cleanAlias)
        }
        promoteSendTargetToMutualTls(norm, cleanAlias, ip, port)
    }

    private fun promoteSendTargetToMutualTls(normFp: String, cleanAlias: String, ip: String, port: Int) {
        val targets = loadPairedTargets()
        val matchByFp = targets.firstOrNull { TlsPinning.constantTimeHexEquals(it.fingerprint, normFp) }
        val matchByAlias = targets.firstOrNull { it.alias.trim().equals(cleanAlias, ignoreCase = true) }
        val resolvedIp = ip.ifBlank { matchByFp?.ip ?: matchByAlias?.ip.orEmpty() }
        val resolvedPort = if (port > 0) port else (matchByFp?.port ?: matchByAlias?.port ?: 53317)
        val filtered = targets.filterNot {
            TlsPinning.constantTimeHexEquals(it.fingerprint, normFp) ||
                it.alias.trim().equals(cleanAlias, ignoreCase = true)
        }.toMutableList()
        filtered.add(
            PairedDevice(
                id = normFp,
                ip = resolvedIp,
                port = resolvedPort,
                alias = cleanAlias,
                fingerprint = normFp,
                pinIvB64 = null,
                pinCtB64 = null,
                trustMode = PairedDevice.TRUST_MUTUAL_TLS,
            ),
        )
        prefs.edit().putString(KEY_PAIRED_TARGETS, PairedDeviceCodec.encode(filtered)).apply()
    }

    /** Safely prunes legacy PIN alias duplicates and promotes matching send targets to mTLS when trusted. */
    fun pruneLegacyDuplicates() {
        val trusted = loadTrustedSenders()
        val secureAliases = trusted.map { it.alias.trim().lowercase() }.toSet()
        if (secureAliases.isEmpty()) return
        val existing = loadAuthorizedSenders()
        val kept = existing.filterNot { it.trim().lowercase() in secureAliases }
        if (kept.size != existing.size) {
            val arr = JSONArray()
            kept.forEach { arr.put(it) }
            prefs.edit().putString(KEY_AUTHORIZED_SENDERS, arr.toString()).apply()
        }
        val promoted = TvDeviceDeduper.resolveSendTargets(trusted, loadPairedTargets(), emptyList())
        if (promoted != loadPairedTargets()) {
            prefs.edit().putString(KEY_PAIRED_TARGETS, PairedDeviceCodec.encode(promoted)).apply()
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
     * Removes trust, adds the fingerprint to the blocked list (blocks even with new PIN),
     * AND regenerates the receiver PIN. Returns the new PIN.
     */
    fun forgetTrustedSenderAndRegenPin(fingerprint: String): String {
        val norm = TlsPinning.normalizeHex(fingerprint)
        val remaining = loadTrustedSenders().filterNot { TlsPinning.constantTimeHexEquals(it.fingerprint, norm) }
        saveTrustedSenders(remaining)
        if (TlsPinning.isValidSha256Hex(norm)) {
            if (!isBlocklistCorrupt()) {
                val blocked = loadBlockedFingerprints().toMutableSet().apply { add(norm) }
                saveBlockedFingerprints(blocked)
            }
            forgetPairedTarget(norm)
        }
        return regeneratePin()
    }

    private fun saveTrustedSenders(list: List<TrustedSenderRecord>) {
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

    fun loadAuthorizedSenders(): List<String> {
        val raw = prefs.getString(KEY_AUTHORIZED_SENDERS, null) ?: return emptyList()
        val arr = runCatching { JSONArray(raw) }.getOrNull() ?: return emptyList()
        return List(arr.length()) { arr.optString(it) }.filter { it.isNotBlank() }
    }

    fun recordAuthorizedSender(alias: String) {
        val name = alias.trim().ifBlank { "Device" }
        val existing = loadAuthorizedSenders().toMutableList()
        if (existing.none { it.equals(name, ignoreCase = true) }) {
            existing.add(name)
            val arr = JSONArray()
            existing.forEach { arr.put(it) }
            prefs.edit().putString(KEY_AUTHORIZED_SENDERS, arr.toString()).apply()
        }
    }

    fun forgetAuthorizedSender(alias: String) {
        val remaining = loadAuthorizedSenders().filterNot { it.equals(alias, ignoreCase = true) }
        val arr = JSONArray()
        remaining.forEach { arr.put(it) }
        prefs.edit().putString(KEY_AUTHORIZED_SENDERS, arr.toString()).apply()
    }

    // Paired target receivers (laptop/phone) for TV -> device sending.
    fun loadPairedTargets(): List<PairedDevice> =
        PairedDeviceCodec.decode(prefs.getString(KEY_PAIRED_TARGETS, null))

    fun savePairedTarget(
        ip: String,
        port: Int,
        alias: String,
        fingerprint: String,
        pin: String? = null,
        trustMode: String = PairedDevice.TRUST_LEGACY_PIN,
    ): PairedDevice {
        val normFp = TlsPinning.normalizeHex(fingerprint)
        val existing = loadPairedTargets().firstOrNull { it.id == normFp }
        val isMutual = trustMode == PairedDevice.TRUST_MUTUAL_TLS || existing?.isMutualTls == true
        val (iv, ct) = when {
            isMutual -> (null to null)
            !pin.isNullOrBlank() -> encryptPin(pin) ?: (null to null)
            else -> (existing?.pinIvB64 to existing?.pinCtB64)
        }
        val effectiveTrust = if (isMutual) PairedDevice.TRUST_MUTUAL_TLS else PairedDevice.TRUST_LEGACY_PIN
        val device = PairedDevice(
            id = normFp,
            ip = ip,
            port = port,
            alias = alias.ifBlank { existing?.alias ?: "Device" },
            fingerprint = normFp,
            pinIvB64 = iv,
            pinCtB64 = ct,
            trustMode = effectiveTrust,
        )
        val updated = PairedDeviceCodec.upsert(loadPairedTargets(), device)
        prefs.edit().putString(KEY_PAIRED_TARGETS, PairedDeviceCodec.encode(updated)).apply()
        return device
    }

    fun updateTargetEndpointIfKnown(fingerprint: String, ip: String, port: Int, alias: String) {
        val norm = TlsPinning.normalizeHex(fingerprint)
        if (!TlsPinning.isValidSha256Hex(norm) || ip.isBlank()) return
        val targets = loadPairedTargets()
        val existing = targets.firstOrNull { TlsPinning.constantTimeHexEquals(it.fingerprint, norm) } ?: return
        if (existing.ip == ip && existing.port == port && (alias.isBlank() || existing.alias == alias)) return
        val updated = PairedDeviceCodec.upsert(
            targets,
            existing.copy(ip = ip, port = port, alias = alias.ifBlank { existing.alias }),
        )
        prefs.edit().putString(KEY_PAIRED_TARGETS, PairedDeviceCodec.encode(updated)).apply()
    }

    fun loadTargetPin(deviceId: String): String? {
        val dev = loadPairedTargets().firstOrNull { it.id == deviceId } ?: return null
        val iv = dev.pinIvB64 ?: return null
        val ct = dev.pinCtB64 ?: return null
        return decryptPin(iv, ct)
    }

    fun clearTargetPin(deviceId: String) {
        val list = loadPairedTargets()
        val dev = list.firstOrNull { it.id == deviceId } ?: return
        val updated = PairedDeviceCodec.upsert(list, dev.copy(pinIvB64 = null, pinCtB64 = null))
        prefs.edit().putString(KEY_PAIRED_TARGETS, PairedDeviceCodec.encode(updated)).apply()
    }

    fun forgetPairedTarget(deviceId: String) {
        val remaining = PairedDeviceCodec.remove(loadPairedTargets(), deviceId)
        prefs.edit().putString(KEY_PAIRED_TARGETS, PairedDeviceCodec.encode(remaining)).apply()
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

    private val pinKeyRecovery by lazy {
        com.dropit.core.PinKeyRecovery(
            loadKey = { loadExistingPinKey() },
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
                    .putString(KEY_PIN_IV, Base64.encodeToString(iv, Base64.NO_WRAP))
                    .putString(KEY_PIN_CT, Base64.encodeToString(ct, Base64.NO_WRAP))
                    .commit()
            },
            generatePin = { generateSixDigitPin() },
        )
    }

    private fun clearAllSavedPinCiphertexts() {
        val editor = prefs.edit().remove(KEY_PIN_IV).remove(KEY_PIN_CT)
        val targets = loadPairedTargets()
        if (targets.any { it.pinIvB64 != null || it.pinCtB64 != null }) {
            val cleared = targets.map { it.copy(pinIvB64 = null, pinCtB64 = null) }
            editor.putString(KEY_PAIRED_TARGETS, PairedDeviceCodec.encode(cleared))
        }
        editor.commit()
    }

    private fun encryptPin(pin: String): Pair<String, String>? =
        pinKeyRecovery.encrypt(pin.toByteArray(Charsets.UTF_8))?.let { (iv, ct) ->
            Base64.encodeToString(iv, Base64.NO_WRAP) to Base64.encodeToString(ct, Base64.NO_WRAP)
        }

    private fun decryptPin(ivB64: String, ctB64: String): String? {
        val iv = runCatching { Base64.decode(ivB64, Base64.NO_WRAP) }.getOrNull() ?: return null
        val ct = runCatching { Base64.decode(ctB64, Base64.NO_WRAP) }.getOrNull() ?: return null
        return pinKeyRecovery.decryptSaved(iv, ct)?.let { String(it, Charsets.UTF_8) }
    }

    private fun loadExistingPinKey(): SecretKey? {
        val ks = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        return ks.getKey(KEY_ALIAS, null) as? SecretKey
    }

    private fun deletePinKey() {
        val ks = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        if (ks.containsAlias(KEY_ALIAS)) {
            ks.deleteEntry(KEY_ALIAS)
        }
    }

    private fun createPinKey(): SecretKey {
        val kg = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
        kg.init(
            KeyGenParameterSpec.Builder(KEY_ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build(),
        )
        return kg.generateKey()
    }

    companion object {
        private const val PREFS_NAME = "dropit_tv_prefs"
        private const val ANDROID_KEYSTORE = "AndroidKeyStore"
        private const val KEY_ALIAS = "dropit_tv_pin_aes_key"
        private const val TRANSFORMATION = "AES/GCM/NoPadding"

        private const val KEY_DEVICE_NAME = "device_name"
        private const val KEY_PIN_IV = "pin_iv"
        private const val KEY_PIN_CT = "pin_ct"
        private const val KEY_AUTHORIZED_SENDERS = "authorized_senders"
        private const val KEY_TRUSTED_SENDERS = "trusted_senders_v1"
        private const val KEY_BLOCKED_FPS = "blocked_fingerprints_v1"
        private const val KEY_BLOCKED_FPS_BACKUP = "blocked_fingerprints_v1_backup"
        private const val KEY_PAIRED_TARGETS = "paired_targets"
        private const val KEY_HISTORY = "transfer_history_v1"

        fun defaultDeviceName(): String {
            val model = Build.MODEL.orEmpty().trim()
            val mfr = Build.MANUFACTURER.orEmpty().trim()
            return when {
                model.isNotEmpty() && mfr.isNotEmpty() && !model.startsWith(mfr, ignoreCase = true) -> "$mfr $model"
                model.isNotEmpty() -> model
                else -> "Android TV"
            }
        }

        fun isValidPin(pin: String): Boolean = pin.length == 6 && pin.all { it in '0'..'9' }

        fun generateSixDigitPin(): String = String.format("%06d", SecureRandom().nextInt(1_000_000))
    }
}
