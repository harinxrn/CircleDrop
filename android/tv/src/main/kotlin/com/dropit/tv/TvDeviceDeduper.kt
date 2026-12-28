package com.dropit.tv

import com.dropit.core.DiscoveredDevice
import com.dropit.core.PairedDevice
import com.dropit.core.TlsPinning
import com.dropit.core.TrustedSenderRecord

data class TvDisplayDevice(
    val id: String,
    val alias: String,
    val fingerprint: String,
    val isTrustedSecure: Boolean,
    val isOnline: Boolean,
    val isSendTarget: Boolean = false,
)

enum class TvDeviceKind { PHONE, LAPTOP, TV }
enum class TvFileKind { VIDEO, IMAGE, DOCUMENT, APK, AUDIO, GENERIC }

object TvDeviceDeduper {
    /**
     * Deduplicates trusted senders, send targets, and legacy PIN senders.
     * - Matches by normalized fingerprint first, then trimmed case-insensitive alias.
     * - Strictly prefers `Paired securely` (mutual TLS trusted) over legacy PIN duplicates.
     */
    fun merge(
        trusted: List<TrustedSenderRecord>,
        targets: List<PairedDevice>,
        legacyAliases: List<String>,
        onlineFingerprints: Set<String>,
    ): List<TvDisplayDevice> {
        val onlineNorm = onlineFingerprints.map { TlsPinning.normalizeHex(it) }.toSet()
        val result = ArrayList<TvDisplayDevice>()
        val seenFps = HashSet<String>()
        val secureAliases = HashSet<String>()

        for (tr in trusted) {
            val fp = TlsPinning.normalizeHex(tr.fingerprint)
            if (fp.isNotEmpty() && !seenFps.add(fp)) continue
            val aliasKey = tr.alias.trim().lowercase()
            if (aliasKey.isNotEmpty()) secureAliases.add(aliasKey)
            result.add(
                TvDisplayDevice(
                    id = "tr-$fp",
                    alias = tr.alias.trim().ifBlank { "Device" },
                    fingerprint = fp,
                    isTrustedSecure = true,
                    isOnline = fp in onlineNorm,
                ),
            )
        }

        for (t in targets) {
            val fp = TlsPinning.normalizeHex(t.fingerprint)
            if (fp.isNotEmpty() && fp in seenFps) continue
            val aliasKey = t.alias.trim().lowercase()
            if (aliasKey.isNotEmpty() && aliasKey in secureAliases) continue
            if (fp.isNotEmpty()) seenFps.add(fp)
            result.add(
                TvDisplayDevice(
                    id = "tg-${t.id}",
                    alias = t.alias.trim().ifBlank { "Device" },
                    fingerprint = fp,
                    isTrustedSecure = t.trustMode == PairedDevice.TRUST_MUTUAL_TLS,
                    isOnline = fp in onlineNorm,
                    isSendTarget = true,
                ),
            )
        }

        val seenAliases = result.map { it.alias.trim().lowercase() }.toMutableSet()
        for (rawAlias in legacyAliases) {
            val clean = rawAlias.trim()
            if (clean.isEmpty()) continue
            if (!seenAliases.add(clean.lowercase())) continue
            result.add(
                TvDisplayDevice(
                    id = "lg-${clean.lowercase()}",
                    alias = clean,
                    fingerprint = "",
                    isTrustedSecure = false,
                    isOnline = false,
                ),
            )
        }

        return result
    }

    fun resolveSendTargets(
        trusted: List<TrustedSenderRecord>,
        targets: List<PairedDevice>,
        peers: List<DiscoveredDevice>,
    ): List<PairedDevice> {
        val peerByFp = peers.associateBy { TlsPinning.normalizeHex(it.fingerprint) }
        val peerByAlias = peers.groupBy { it.alias.trim().lowercase() }
        val targetByFp = targets.associateBy { TlsPinning.normalizeHex(it.fingerprint) }
        val result = ArrayList<PairedDevice>()
        val usedFps = HashSet<String>()
        val secureAliases = HashSet<String>()

        for (tr in trusted) {
            val fp = TlsPinning.normalizeHex(tr.fingerprint)
            if (fp.isEmpty() || !usedFps.add(fp)) continue
            val aliasKey = tr.alias.trim().lowercase()
            if (aliasKey.isNotEmpty()) secureAliases.add(aliasKey)
            val existing = targetByFp[fp]
            val peer = peerByFp[fp] ?: peerByAlias[aliasKey]?.singleOrNull()
            val ip = peer?.ip ?: existing?.ip.orEmpty()
            val port = peer?.port ?: existing?.port ?: 53317
            result.add(
                PairedDevice(
                    id = fp,
                    ip = ip,
                    port = port,
                    alias = tr.alias.trim().ifBlank { existing?.alias ?: "Device" },
                    fingerprint = fp,
                    pinIvB64 = null,
                    pinCtB64 = null,
                    trustMode = PairedDevice.TRUST_MUTUAL_TLS,
                ),
            )
        }

        for (t in targets) {
            val fp = TlsPinning.normalizeHex(t.fingerprint)
            if (fp.isNotEmpty() && fp in usedFps) continue
            val aliasKey = t.alias.trim().lowercase()
            // Legacy duplicate matching a trusted alias is already promoted above.
            if (aliasKey.isNotEmpty() && aliasKey in secureAliases) continue
            if (fp.isNotEmpty()) usedFps.add(fp)
            val peer = peerByFp[fp]
            result.add(
                if (peer != null) t.copy(ip = peer.ip, port = peer.port, alias = peer.alias.ifBlank { t.alias })
                else t,
            )
        }
        return result
    }

    fun formatReceivedCount(count: Int): String = when (count) {
        0 -> "No files"
        1 -> "1 file"
        else -> "$count files"
    }

    fun formatReceivedBanner(count: Int): String = when (count) {
        1 -> "Received 1 file"
        else -> "Received $count files"
    }

    fun guessDeviceKind(alias: String): TvDeviceKind {
        val low = alias.lowercase()
        return when {
            "tv" in low || "tcl" in low || "bravia" in low || "shield" in low -> TvDeviceKind.TV
            "laptop" in low || "pc" in low || "desktop" in low || "windows" in low || "mac" in low -> TvDeviceKind.LAPTOP
            else -> TvDeviceKind.PHONE
        }
    }

    fun classifyFile(name: String, mimeType: String): Pair<TvFileKind, String> {
        val lower = name.lowercase()
        val mime = mimeType.lowercase()
        return when {
            lower.endsWith(".apk") || mime.contains("android.package-archive") -> TvFileKind.APK to "APK"
            mime.startsWith("video/") || lower.endsWith(".mp4") || lower.endsWith(".mkv") || lower.endsWith(".webm") || lower.endsWith(".mov") -> TvFileKind.VIDEO to "Video"
            mime.startsWith("image/") || lower.endsWith(".jpg") || lower.endsWith(".jpeg") || lower.endsWith(".png") || lower.endsWith(".webp") -> TvFileKind.IMAGE to "Image"
            mime.startsWith("audio/") || lower.endsWith(".mp3") || lower.endsWith(".m4a") || lower.endsWith(".flac") || lower.endsWith(".wav") -> TvFileKind.AUDIO to "Audio"
            mime.contains("pdf") || lower.endsWith(".pdf") || lower.endsWith(".doc") || lower.endsWith(".docx") || lower.endsWith(".txt") || lower.endsWith(".md") -> TvFileKind.DOCUMENT to "Document"
            else -> TvFileKind.GENERIC to "File"
        }
    }
}
