package com.dropit.core

import org.json.JSONArray
import org.json.JSONObject

data class PairedDevice(
    val id: String,
    val ip: String,
    val port: Int,
    val alias: String,
    val fingerprint: String,
    val pinIvB64: String? = null,
    val pinCtB64: String? = null,
    val trustMode: String = TRUST_LEGACY_PIN,
) {
    val hasPin: Boolean
        get() = !pinIvB64.isNullOrBlank() && !pinCtB64.isNullOrBlank()

    val isMutualTls: Boolean
        get() = trustMode == TRUST_MUTUAL_TLS

    companion object {
        const val TRUST_LEGACY_PIN = "legacy_pin"
        const val TRUST_MUTUAL_TLS = "mutual_tls"
    }
}

object PairedDeviceCodec {
    fun encode(devices: List<PairedDevice>): String {
        val arr = JSONArray()
        for (d in devices) {
            arr.put(
                JSONObject().apply {
                    put("id", d.id)
                    put("ip", d.ip)
                    put("port", d.port)
                    put("alias", d.alias)
                    put("fingerprint", TlsPinning.normalizeHex(d.fingerprint))
                    if (!d.pinIvB64.isNullOrBlank()) put("pinIv", d.pinIvB64)
                    if (!d.pinCtB64.isNullOrBlank()) put("pinCt", d.pinCtB64)
                    put("trustMode", d.trustMode)
                },
            )
        }
        return arr.toString()
    }

    fun decode(json: String?): List<PairedDevice> {
        if (json.isNullOrBlank()) return emptyList()
        val arr = runCatching { JSONArray(json) }.getOrNull() ?: return emptyList()
        val out = ArrayList<PairedDevice>(arr.length())
        for (i in 0 until arr.length()) {
            val obj = arr.optJSONObject(i) ?: continue
            val fp = obj.optString("fingerprint", "")
            val ip = obj.optString("ip", "")
            if (!TlsPinning.isValidSha256Hex(fp) || ip.isBlank()) continue
            val normFp = TlsPinning.normalizeHex(fp)
            val id = obj.optString("id", "").ifBlank { normFp }
            val port = obj.optInt("port", Protocol.DEFAULT_PORT).let {
                if (it in 1..65535) it else Protocol.DEFAULT_PORT
            }
            val alias = obj.optString("alias", "Device").ifBlank { "Device" }
            val iv = optStringOrNull(obj, "pinIv")
            val ct = optStringOrNull(obj, "pinCt")
            val trust = obj.optString("trustMode", PairedDevice.TRUST_LEGACY_PIN).let {
                if (it == PairedDevice.TRUST_MUTUAL_TLS) it else PairedDevice.TRUST_LEGACY_PIN
            }
            out.add(PairedDevice(id, ip, port, alias, normFp, iv, ct, trust))
        }
        return out
    }

    fun migrateLegacySingleLaptop(
        legacyIp: String?,
        legacyPort: Int,
        legacyAlias: String?,
        legacyFingerprint: String?,
        legacyPinIv: String?,
        legacyPinCt: String?,
    ): PairedDevice? {
        if (legacyIp.isNullOrBlank() || legacyFingerprint.isNullOrBlank()) return null
        if (!TlsPinning.isValidSha256Hex(legacyFingerprint)) return null
        val normFp = TlsPinning.normalizeHex(legacyFingerprint)
        return PairedDevice(
            id = normFp,
            ip = legacyIp.trim(),
            port = if (legacyPort in 1..65535) legacyPort else Protocol.DEFAULT_PORT,
            alias = legacyAlias?.ifBlank { "Computer" } ?: "Computer",
            fingerprint = normFp,
            pinIvB64 = legacyPinIv?.ifBlank { null },
            pinCtB64 = legacyPinCt?.ifBlank { null },
        )
    }

    fun upsert(list: List<PairedDevice>, device: PairedDevice): List<PairedDevice> {
        val normFp = TlsPinning.normalizeHex(device.fingerprint)
        val normalized = device.copy(id = normFp, fingerprint = normFp)
        val existingIdx = list.indexOfFirst { it.id == normFp || it.fingerprint == normFp }
        return if (existingIdx >= 0) {
            list.toMutableList().apply { set(existingIdx, normalized) }
        } else {
            list + normalized
        }
    }

    fun remove(list: List<PairedDevice>, deviceId: String): List<PairedDevice> =
        list.filterNot { it.id == deviceId }

    private fun optStringOrNull(obj: JSONObject, key: String): String? =
        obj.optString(key, "").ifBlank { null }
}
