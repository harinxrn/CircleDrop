package com.dropit.sender

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import com.dropit.core.ClipboardHandler
import com.dropit.core.DeviceCertIdentity
import com.dropit.core.DiscoveredDevice
import com.dropit.core.LocalSendDiscovery
import com.dropit.core.LocalSendServer
import com.dropit.core.LogRedactor
import com.dropit.core.MediaStoreSink
import com.dropit.core.PairingManager
import com.dropit.core.PendingPairRequest
import com.dropit.core.PlainError
import com.dropit.core.Protocol
import com.dropit.core.ReceiveEvent
import com.dropit.core.ReceivedFileEntry
import com.dropit.core.TlsPinning
import com.dropit.core.TransferManager
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

data class PhoneInboxSnapshot(
    val running: Boolean = false,
    val status: String = "Off",
    val fingerprint: String = "",
    val pin: String = "",
    val localIp: String = "",
    val currentReceive: ReceiveEvent.Progress? = null,
    val lastError: String? = null,
    val receivedFiles: List<ReceivedFileEntry> = emptyList(),
    val pendingPairRequest: PendingPairRequest? = null,
    val trustedSenders: List<PhoneTrustedSender> = emptyList(),
    val history: List<com.dropit.core.HistoryEntry> = emptyList(),
)

/**
 * On-demand inbox receiver for the phone:
 * - Starts immediately when the app opens (if receiving is enabled).
 * - Announces on multicast immediately; stops cleanly and frees port 53317 when
 *   the app closes (unless a transfer is active, in which case PhoneReceiveService
 *   keeps it alive only until the transfer completes).
 */
object PhoneInboxRuntime {
    private const val TAG = "DropIT-Inbox"
    private const val KEY_ALIAS = "dropit_phone_tls_identity"
    private const val CERT_FILE = "phone_cert.der"
    private const val CHANNEL_ID = "dropit_inbox"
    private const val NOTIF_RECEIVED_ID = 3002
    private const val NOTIF_CLIPBOARD_ID = 3003
    const val EXTRA_COPY_PENDING_CLIPBOARD = "copy_pending_clipboard"

    // In-memory only: single pending received clipboard item with 2-minute expiry
    // (no disk, no history, no log!). Wiped on copy, expiry, dismiss, stop, or replace.
    private val pendingClipboard = com.dropit.core.PendingClipboardBuffer(
        ttlMs = com.dropit.core.PendingClipboardBuffer.DEFAULT_TTL_MS,
    )

    fun consumePendingClipboard(): String? = pendingClipboard.consume()

    fun clearPendingClipboard() = pendingClipboard.clear()

    private val _state = MutableStateFlow(PhoneInboxSnapshot())
    val state: StateFlow<PhoneInboxSnapshot> = _state.asStateFlow()

    private val _peersFlow = MutableStateFlow<List<DiscoveredDevice>>(emptyList())
    val peersFlow: StateFlow<List<DiscoveredDevice>> = _peersFlow.asStateFlow()

    private val lifecycle = com.dropit.core.ReceiverLifecycleController<PhoneReceiverHandle>()
    private val knownPeersMap = ConcurrentHashMap<String, DiscoveredDevice>()
    @Volatile private var activeStore: SecureStore? = null
    @Volatile private var lastReceiveSenderAlias: String = "Device"
    @Volatile private var currentOwnFp: String = ""
    @Volatile var uiVisible: Boolean = false

    private class PhoneReceiverHandle(
        val identity: DeviceCertIdentity,
        val server: LocalSendServer,
        val discovery: LocalSendDiscovery,
        val transfers: TransferManager,
        val pairingManager: PairingManager,
    ) : com.dropit.core.ReceiverLifecycleController.Handle {
        private val stopped = AtomicBoolean(false)

        override fun announceNow() {
            runCatching { discovery.announceNow() }
        }

        override fun stop() {
            if (!stopped.compareAndSet(false, true)) return
            runCatching { discovery.stop() }
            runCatching { server.stop() }
            runCatching { pairingManager.clearAll() }
            runCatching { transfers.shutdown() }
        }
    }

    fun isRunning(): Boolean = lifecycle.isRunning()

    fun knownPeers(): List<DiscoveredDevice> {
        val own = currentOwnFp
        return knownPeersMap.values.filterNot {
            own.isNotBlank() && TlsPinning.constantTimeHexEquals(it.fingerprint, own)
        }
    }

    fun triggerAnnounceNow() {
        lifecycle.currentHandle()?.announceNow()
    }

    fun recordLivePeer(dev: DiscoveredDevice, source: String) {
        recordPeer(dev, source)
    }

    private fun recordPeer(dev: DiscoveredDevice, source: String) {
        val normFp = TlsPinning.normalizeHex(dev.fingerprint)
        if (normFp.isEmpty()) return
        val own = currentOwnFp
        if (own.isNotBlank() && TlsPinning.constantTimeHexEquals(normFp, own)) return
        knownPeersMap[normFp] = dev.copy(fingerprint = normFp)
        Log.i(TAG, "cached peer fp=${TlsPinning.first8(normFp)} src=$source cdPair=${dev.supportsAcceptPair}")
        _peersFlow.value = knownPeers()
    }

    fun hasActiveTransfer(): Boolean = lifecycle.currentHandle()?.transfers?.hasActiveSession() == true

    /**
     * Loads or creates the phone's persistent ECDSA identity for mTLS client auth
     * without starting the inbox server or discovery.
     */
    fun loadSenderIdentity(context: Context, store: SecureStore): DeviceCertIdentity =
        DeviceCertIdentity.loadOrCreate(context.applicationContext, KEY_ALIAS, CERT_FILE, store.getDeviceName())

    /**
     * Returns this phone's persistent TLS certificate SHA-256 fingerprint if available,
     * either from live state or by reading the existing cert file (never creates a key or starts server).
     */
    fun knownOwnFingerprint(context: Context): String? {
        val live = _state.value.fingerprint
        if (live.isNotBlank()) return live
        val certFile = java.io.File(context.applicationContext.filesDir, CERT_FILE)
        if (!certFile.isFile) return null
        return runCatching {
            val der = certFile.readBytes()
            com.dropit.core.TlsPinning.sha256HexUpper(der)
        }.getOrNull()
    }

    fun startIfNeeded(context: Context, store: SecureStore) {
        if (!store.isReceiveEnabled()) {
            stopAll()
            return
        }
        val ctx = context.applicationContext
        activeStore = store
        store.promoteMutualTlsDevicesToTrustedSenders()
        val pin = store.getOrCreateOwnPin()
        val persistedHistory = store.loadHistory()
        val model = Build.MODEL.orEmpty().ifBlank { "Android Phone" }

        val started = lifecycle.startIfNeeded(
            onStarting = {
                _state.value = _state.value.copy(
                    running = true,
                    status = "Starting…",
                    pin = pin,
                    localIp = LocalSendDiscovery.primaryLocalIpv4(),
                    lastError = null,
                    trustedSenders = store.loadTrustedSenders(),
                    history = persistedHistory,
                )
            },
            onStarted = { handle ->
                val ip = LocalSendDiscovery.primaryLocalIpv4()
                _state.value = _state.value.copy(
                    running = true,
                    status = "Ready to receive ($ip:${Protocol.DEFAULT_PORT})",
                    fingerprint = handle.identity.fingerprint,
                    localIp = ip,
                    lastError = null,
                )
            },
            onError = { e ->
                Log.w(TAG, "Inbox start failed: ${LogRedactor.safeExceptionLabel(e)}")
                val plain = PlainError.forReceiverStart(e, Protocol.DEFAULT_PORT)
                knownPeersMap.clear()
                _peersFlow.value = emptyList()
                _state.value = _state.value.copy(
                    running = false,
                    status = "Off",
                    lastError = plain,
                )
            },
            factory = { isCancelled ->
                val identity = DeviceCertIdentity.loadOrCreate(ctx, KEY_ALIAS, CERT_FILE, model)
                if (isCancelled()) return@startIfNeeded null
                currentOwnFp = identity.fingerprint
                val sink = MediaStoreSink(
                    resolver = ctx.contentResolver,
                    relativePath = MediaStoreSink.DOWNLOADS_ROOT,
                    extraCleanupPaths = listOf(MediaStoreSink.RELATIVE_PATH),
                )
                val mgr = TransferManager(
                    sink = sink,
                    pinProvider = { store.getOrCreateOwnPin() },
                    onEvent = { ev -> handleEvent(ctx, ev) },
                    isTrustedSender = { fp -> store.isTrustedSender(fp) },
                    isBlockedSender = { fp -> store.isBlockedSender(fp) },
                    isBlocklistCorrupt = { store.isBlocklistCorrupt() },
                    onTrustedSenderUsed = { fp, alias, _ ->
                        store.touchTrustedSender(fp, alias)
                        _state.value = _state.value.copy(trustedSenders = store.loadTrustedSenders())
                    },
                )
                mgr.cleanupStartupPending()
                if (isCancelled()) {
                    runCatching { mgr.shutdown() }
                    return@startIfNeeded null
                }

                val pm = PairingManager(
                    receiverFingerprint = identity.fingerprint,
                    receiverAliasProvider = { store.getDeviceName() },
                    onRequestChanged = { req ->
                        _state.value = _state.value.copy(pendingPairRequest = req)
                    },
                    onTrustEstablished = { fp, alias ->
                        store.trustSender(fp, alias)
                        _state.value = _state.value.copy(
                            trustedSenders = store.loadTrustedSenders(),
                            pendingPairRequest = null,
                        )
                    },
                )

                val clipHandler = ClipboardHandler(
                    isTrustedSender = { fp -> store.isTrustedSender(fp) },
                    isBlockedSender = { fp -> store.isBlockedSender(fp) },
                    isBlocklistCorrupt = { store.isBlocklistCorrupt() },
                    onClipboardAccepted = { fp, text ->
                        // Never log content, never save to disk or history. Replaces any prior item.
                        pendingClipboard.set(text)
                        val senderAlias = store.loadTrustedSenders()
                            .firstOrNull { TlsPinning.constantTimeHexEquals(it.fingerprint, fp) }
                            ?.alias ?: "Device"
                        notifyClipboardReceived(ctx, senderAlias)
                    },
                )

                val srv = LocalSendServer(
                    identity = identity,
                    port = Protocol.DEFAULT_PORT,
                    deviceModel = model,
                    deviceType = "mobile",
                    aliasProvider = { store.getDeviceName() },
                    transfers = mgr,
                    onPeerRegistered = { dev -> recordPeer(dev, "register") },
                    pairingManager = pm,
                    clipboardHandler = clipHandler,
                )
                try {
                    srv.start()
                } catch (e: Exception) {
                    runCatching { srv.stop() }
                    runCatching { pm.clearAll() }
                    runCatching { mgr.shutdown() }
                    throw e
                }
                if (isCancelled()) {
                    runCatching { srv.stop() }
                    runCatching { pm.clearAll() }
                    runCatching { mgr.shutdown() }
                    return@startIfNeeded null
                }

                val disc = LocalSendDiscovery(
                    context = ctx,
                    port = Protocol.DEFAULT_PORT,
                    ownFingerprint = identity.fingerprint,
                    deviceModel = model,
                    deviceType = "mobile",
                    aliasProvider = { store.getDeviceName() },
                    onPeerDiscovered = { dev -> recordPeer(dev, "multicast") },
                )
                try {
                    disc.start()
                } catch (e: Exception) {
                    runCatching { disc.stop() }
                    runCatching { srv.stop() }
                    runCatching { pm.clearAll() }
                    runCatching { mgr.shutdown() }
                    throw e
                }
                PhoneReceiverHandle(identity, srv, disc, mgr, pm)
            },
        )
        if (!started) {
            _state.value = _state.value.copy(pin = pin, history = persistedHistory, trustedSenders = store.loadTrustedSenders())
        }
    }

    fun refreshPin(pin: String) {
        _state.value = _state.value.copy(pin = pin)
    }

    fun refreshHistory(store: SecureStore) {
        _state.value = _state.value.copy(history = store.loadHistory())
    }

    fun refreshTrustedSenders(store: SecureStore) {
        _state.value = _state.value.copy(trustedSenders = store.loadTrustedSenders())
    }

    fun acceptPendingPair(pairId: String): Boolean =
        lifecycle.currentHandle()?.pairingManager?.acceptPending(pairId) ?: false

    fun rejectPendingPair(pairId: String): Boolean =
        lifecycle.currentHandle()?.pairingManager?.rejectPending(pairId) ?: false

    fun forgetTrustedSender(store: SecureStore, fingerprint: String): String {
        val newPin = store.forgetTrustedSenderAndRegenPin(fingerprint)
        _state.value = _state.value.copy(
            pin = newPin,
            trustedSenders = store.loadTrustedSenders(),
        )
        lifecycle.currentHandle()?.announceNow()
        return newPin
    }

    private fun handleEvent(ctx: Context, ev: ReceiveEvent) {
        when (ev) {
            is ReceiveEvent.SenderAuthorized -> {}
            is ReceiveEvent.Status -> {
                _state.value = _state.value.copy(status = ev.text)
                if (!uiVisible && hasActiveTransfer()) {
                    PhoneReceiveService.startForTransfer(ctx, ev.text)
                }
            }
            is ReceiveEvent.Progress -> {
                lastReceiveSenderAlias = ev.senderAlias.ifBlank { "Device" }
                _state.value = _state.value.copy(currentReceive = ev)
                PhoneReceiveService.updateIfRunning(
                    ctx,
                    "Receiving ${ev.filesDone}/${ev.filesTotal} · ${Protocol.formatSpeedMbPerSec(ev.bytesPerSec)}",
                )
            }
            is ReceiveEvent.FileReceived -> {
                val cfg = activeStore ?: SecureStore(ctx).also { activeStore = it }
                val updatedHistory = cfg.appendHistory(
                    com.dropit.core.HistoryEntry(
                        fileName = ev.entry.displayName,
                        sizeBytes = ev.entry.size,
                        timestampMs = ev.entry.timestampMs,
                        direction = com.dropit.core.HistoryDirection.RECEIVED,
                        deviceAlias = lastReceiveSenderAlias,
                        pathOrUri = ev.entry.uriString,
                        mimeType = ev.entry.mimeType,
                    ),
                )
                _state.value = _state.value.copy(
                    receivedFiles = listOf(ev.entry) + _state.value.receivedFiles.take(49),
                    history = updatedHistory,
                )
                notifyReceived(ctx, ev.entry.displayName)
            }
            is ReceiveEvent.SessionFinished -> {
                lastReceiveSenderAlias = "Device"
                val ip = LocalSendDiscovery.primaryLocalIpv4()
                _state.value = _state.value.copy(
                    currentReceive = null,
                    status = if (lifecycle.isDesiredRunning()) "Ready to receive ($ip:${Protocol.DEFAULT_PORT})" else "Off",
                    lastError = if (ev.isError) ev.message else null,
                )
                PhoneReceiveService.stopIfRunning(ctx)
                if (!uiVisible) {
                    stopAll()
                }
            }
        }
    }

    fun onUiBackgrounded(context: Context) {
        uiVisible = false
        if (hasActiveTransfer()) {
            PhoneReceiveService.startForTransfer(context, _state.value.status)
        } else {
            PhoneReceiveService.stopIfRunning(context)
            stopAll()
        }
    }

    fun stopAll() {
        clearPendingClipboard()
        lifecycle.stopAll {
            knownPeersMap.clear()
            _peersFlow.value = emptyList()
            _state.value = _state.value.copy(
                running = false,
                status = "Off",
                currentReceive = null,
                pendingPairRequest = null,
            )
        }
    }

    private fun notifyReceived(ctx: Context, fileName: String) {
        val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, "CircleDrop Received", NotificationManager.IMPORTANCE_LOW),
        )
        val open = PendingIntent.getActivity(
            ctx, 0, Intent(ctx, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val notif = NotificationCompat.Builder(ctx, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_dropit)
            .setContentTitle("Received file")
            .setContentText(fileName)
            .setAutoCancel(true)
            .setContentIntent(open)
            .build()
        nm.notify(NOTIF_RECEIVED_ID, notif)
    }

    private fun notifyClipboardReceived(ctx: Context, senderAlias: String) {
        val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, "CircleDrop Received", NotificationManager.IMPORTANCE_HIGH),
        )
        val open = PendingIntent.getActivity(
            ctx,
            NOTIF_CLIPBOARD_ID,
            Intent(ctx, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
                putExtra(EXTRA_COPY_PENDING_CLIPBOARD, true)
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        // Intentionally omits clipboard content from notification body!
        val notif = NotificationCompat.Builder(ctx, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_dropit)
            .setContentTitle("Clipboard received from $senderAlias")
            .setContentText("Tap to copy (expires in 2 min)")
            .setTimeoutAfter(com.dropit.core.PendingClipboardBuffer.DEFAULT_TTL_MS)
            .setAutoCancel(true)
            .setContentIntent(open)
            .build()
        nm.notify(NOTIF_CLIPBOARD_ID, notif)
    }
}

class PhoneReceiveService : Service() {
    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
                stopSelf()
            }
            ACTION_UPDATE -> {
                val text = intent.getStringExtra(EXTRA_TEXT) ?: "Receiving files…"
                updateNotif(text)
            }
            ACTION_START -> {
                val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
                nm.createNotificationChannel(
                    NotificationChannel(CHANNEL_ID, "CircleDrop Receiving", NotificationManager.IMPORTANCE_LOW),
                )
                val fgsType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
                } else {
                    0
                }
                ServiceCompat.startForeground(this, NOTIF_ID, buildNotif(intent.getStringExtra(EXTRA_TEXT) ?: "Receiving files…"), fgsType)
            }
        }
        return START_NOT_STICKY
    }

    private fun buildNotif(text: String): Notification =
        NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_dropit)
            .setContentTitle("CircleDrop")
            .setContentText(text)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .build()

    private fun updateNotif(text: String) {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.notify(NOTIF_ID, buildNotif(text))
    }

    companion object {
        private const val CHANNEL_ID = "dropit_rx_fgs"
        private const val NOTIF_ID = 3001
        private const val ACTION_START = "com.dropit.sender.RX_START"
        private const val ACTION_UPDATE = "com.dropit.sender.RX_UPDATE"
        private const val ACTION_STOP = "com.dropit.sender.RX_STOP"
        private const val EXTRA_TEXT = "text"
        @Volatile private var active = false

        fun startForTransfer(ctx: Context, text: String) {
            active = true
            runCatching {
                ctx.startForegroundService(Intent(ctx, PhoneReceiveService::class.java).apply {
                    action = ACTION_START
                    putExtra(EXTRA_TEXT, text)
                })
            }
        }

        fun updateIfRunning(ctx: Context, text: String) {
            if (!active) return
            runCatching {
                ctx.startService(Intent(ctx, PhoneReceiveService::class.java).apply {
                    action = ACTION_UPDATE
                    putExtra(EXTRA_TEXT, text)
                })
            }
        }

        fun stopIfRunning(ctx: Context) {
            if (!active) return
            active = false
            runCatching {
                ctx.startService(Intent(ctx, PhoneReceiveService::class.java).apply { action = ACTION_STOP })
            }
        }
    }
}
