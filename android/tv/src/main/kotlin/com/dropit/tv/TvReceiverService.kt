package com.dropit.tv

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
import com.dropit.core.DeviceCertIdentity
import com.dropit.core.DiscoveredDevice
import com.dropit.core.LocalSendDiscovery
import com.dropit.core.LocalSendServer
import com.dropit.core.LogRedactor
import com.dropit.core.MediaStoreSink
import com.dropit.core.PairingManager
import com.dropit.core.PlainError
import com.dropit.core.Protocol
import com.dropit.core.ReceiveEvent
import com.dropit.core.TransferManager
import java.util.concurrent.atomic.AtomicBoolean

/**
 * On-demand TV receiver engine:
 * - Starts immediately when TvActivity opens (no always-on background service!).
 * - Promotes to a `connectedDevice` foreground service ONLY while an active
 *   transfer is running and the user leaves the app.
 * - Stops completely and releases port 53317 when the app closes with no active transfer
 *   (or as soon as an in-flight background transfer ends).
 */
object TvRuntime {
    private const val TAG = "DropIT-TV"
    private const val KEY_ALIAS = "dropit_tv_tls_identity"
    private const val CERT_FILE = "tv_cert.der"

    private val lifecycle = com.dropit.core.ReceiverLifecycleController<TvReceiverHandle>()
    @Volatile private var appContext: Context? = null
    @Volatile private var store: TvConfigStore? = null
    @Volatile private var identity: DeviceCertIdentity? = null
    @Volatile private var lastReceiveSenderAlias: String = "Device"
    @Volatile private var sessionReceivedCount: Int = 0
    @Volatile private var sessionLatestEntry: com.dropit.core.ReceivedFileEntry? = null
    @Volatile var uiVisible: Boolean = false

    private class TvReceiverHandle(
        val identity: DeviceCertIdentity,
        val server: LocalSendServer,
        val discovery: LocalSendDiscovery,
        val transferManager: TransferManager,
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
            runCatching { transferManager.shutdown() }
        }
    }

    fun acceptPendingPair(pairId: String): Boolean = lifecycle.currentHandle()?.pairingManager?.acceptPending(pairId) == true

    fun rejectPendingPair(pairId: String): Boolean = lifecycle.currentHandle()?.pairingManager?.rejectPending(pairId) == true

    fun announceNow() {
        lifecycle.currentHandle()?.announceNow()
    }

    fun hasActiveTransfer(): Boolean = lifecycle.currentHandle()?.transferManager?.hasActiveSession() == true

    fun discoveredPeers(): List<DiscoveredDevice> = lifecycle.currentHandle()?.discovery?.discoveredPeers().orEmpty()

    fun deviceIdentity(context: Context): DeviceCertIdentity {
        identity?.let { return it }
        val ctx = context.applicationContext
        val cfg = store ?: TvConfigStore(ctx).also { store = it }
        return DeviceCertIdentity.loadOrCreate(ctx, KEY_ALIAS, CERT_FILE, cfg.deviceName()).also {
            identity = it
        }
    }

    fun startIfNeeded(context: Context) {
        val ctx = context.applicationContext
        appContext = ctx
        val cfg = store ?: TvConfigStore(ctx).also { store = it }
        val name = cfg.deviceName()
        val pin = cfg.getOrCreatePin()
        val hasPaired = cfg.hasAnyPairedSender()

        lifecycle.startIfNeeded(
            onStarting = {
                val localIp = LocalSendDiscovery.primaryLocalIpv4()
                TvReceiverState.update {
                    it.copy(
                        running = true,
                        status = "Ready ($localIp:${Protocol.DEFAULT_PORT})",
                        localIp = localIp,
                        port = Protocol.DEFAULT_PORT,
                        deviceName = name,
                        pin = pin,
                        hasPaired = hasPaired,
                        trustedSenders = cfg.loadTrustedSenders(),
                        authorizedSenders = cfg.loadAuthorizedSenders(),
                        history = cfg.loadHistory(),
                        lastMessage = null,
                    )
                }
            },
            onStarted = { handle ->
                val ip = LocalSendDiscovery.primaryLocalIpv4()
                TvReceiverState.update {
                    it.copy(
                        running = true,
                        status = "Ready ($ip:${Protocol.DEFAULT_PORT})",
                        localIp = ip,
                        fingerprint = handle.identity.fingerprint,
                        lastMessage = null,
                        lastMessageIsError = false,
                    )
                }
            },
            onError = { e ->
                Log.e(TAG, "Failed to start TV receiver: ${LogRedactor.safeExceptionLabel(e)}")
                val plain = PlainError.forReceiverStart(e, Protocol.DEFAULT_PORT)
                TvReceiverState.update {
                    it.copy(
                        running = false,
                        status = "Unavailable",
                        lastMessage = plain,
                        lastMessageIsError = true,
                    )
                }
            },
            factory = { isCancelled ->
                val id = DeviceCertIdentity.loadOrCreate(ctx, KEY_ALIAS, CERT_FILE, name)
                if (isCancelled()) return@startIfNeeded null
                identity = id

                val sink = MediaStoreSink(ctx.contentResolver)
                val manager = TransferManager(
                    sink = sink,
                    pinProvider = { cfg.getOrCreatePin() },
                    onEvent = { ev -> onReceiveEvent(ctx, cfg, ev) },
                    isTrustedSender = { fp -> cfg.isTrustedSender(fp) },
                    isBlockedSender = { fp -> cfg.isBlockedSender(fp) },
                    isBlocklistCorrupt = { cfg.isBlocklistCorrupt() },
                    onTrustedSenderUsed = { fp, alias, _ ->
                        cfg.touchTrustedSender(fp, alias)
                        TvReceiverState.update { it.copy(trustedSenders = cfg.loadTrustedSenders()) }
                    },
                )
                manager.cleanupStartupPending()
                if (isCancelled()) {
                    runCatching { manager.shutdown() }
                    return@startIfNeeded null
                }

                val pm = PairingManager(
                    receiverFingerprint = id.fingerprint,
                    receiverAliasProvider = { cfg.deviceName() },
                    onRequestChanged = { req ->
                        TvReceiverState.update { it.copy(pendingPairRequest = req) }
                    },
                    onTrustEstablished = { fp, alias ->
                        val peer = discoveredPeers().firstOrNull {
                            com.dropit.core.TlsPinning.constantTimeHexEquals(it.fingerprint, fp)
                        }
                        cfg.trustSender(fp, alias, peer?.ip.orEmpty(), peer?.port ?: Protocol.DEFAULT_PORT)
                        TvReceiverState.update {
                            it.copy(
                                hasPaired = true,
                                trustedSenders = cfg.loadTrustedSenders(),
                                pendingPairRequest = null,
                                pairingModeActive = false,
                                pairingExpiresAtMs = 0L,
                                lastMessage = "Paired with $alias.",
                                lastMessageIsError = false,
                            )
                        }
                    },
                )

                val server = LocalSendServer(
                    identity = id,
                    port = Protocol.DEFAULT_PORT,
                    deviceModel = TvConfigStore.defaultDeviceName(),
                    deviceType = "desktop",
                    aliasProvider = { cfg.deviceName() },
                    transfers = manager,
                    pairingManager = pm,
                )
                try {
                    server.start()
                } catch (e: Exception) {
                    runCatching { server.stop() }
                    runCatching { pm.clearAll() }
                    runCatching { manager.shutdown() }
                    throw e
                }
                if (isCancelled()) {
                    runCatching { server.stop() }
                    runCatching { pm.clearAll() }
                    runCatching { manager.shutdown() }
                    return@startIfNeeded null
                }

                val disc = LocalSendDiscovery(
                    context = ctx,
                    port = Protocol.DEFAULT_PORT,
                    ownFingerprint = id.fingerprint,
                    deviceModel = TvConfigStore.defaultDeviceName(),
                    deviceType = "desktop",
                    aliasProvider = { cfg.deviceName() },
                    onPeerDiscovered = { peer ->
                        cfg.updateTargetEndpointIfKnown(peer.fingerprint, peer.ip, peer.port, peer.alias)
                        TvReceiverState.update { s -> s.copy(discoveredPeers = discoveredPeers()) }
                    },
                )
                try {
                    disc.start()
                } catch (e: Exception) {
                    runCatching { disc.stop() }
                    runCatching { server.stop() }
                    runCatching { pm.clearAll() }
                    runCatching { manager.shutdown() }
                    throw e
                }
                TvReceiverHandle(id, server, disc, manager, pm)
            },
        )
    }

    private fun onReceiveEvent(ctx: Context, cfg: TvConfigStore, event: ReceiveEvent) {
        when (event) {
            is ReceiveEvent.SenderAuthorized -> {
                cfg.recordAuthorizedSender(event.senderAlias)
                TvReceiverState.update {
                    it.copy(
                        hasPaired = true,
                        authorizedSenders = cfg.loadAuthorizedSenders(),
                        pairingModeActive = false,
                        pairingExpiresAtMs = 0L,
                    )
                }
            }
            is ReceiveEvent.Status -> {
                TvReceiverState.update { it.copy(status = event.text) }
                if (!uiVisible && hasActiveTransfer()) {
                    TvReceiverService.startForTransfer(ctx, event.text)
                }
            }
            is ReceiveEvent.Progress -> {
                lastReceiveSenderAlias = event.senderAlias.ifBlank { "Device" }
                val pct = if (event.bytesTotal > 0) ((event.bytesSent * 100) / event.bytesTotal).toInt().coerceIn(0, 100) else 0
                val text = "Receiving ${event.filesDone}/${event.filesTotal} · $pct% · ${Protocol.formatSpeedMbPerSec(event.bytesPerSec)}"
                TvReceiverState.update { it.copy(status = text, currentReceive = event, lastMessage = null) }
                TvReceiverService.updateIfRunning(ctx, text)
            }
            is ReceiveEvent.FileReceived -> {
                sessionReceivedCount++
                sessionLatestEntry = event.entry
                val updatedHistory = cfg.appendHistory(
                    com.dropit.core.HistoryEntry(
                        fileName = event.entry.displayName,
                        sizeBytes = event.entry.size,
                        timestampMs = event.entry.timestampMs,
                        direction = com.dropit.core.HistoryDirection.RECEIVED,
                        deviceAlias = lastReceiveSenderAlias,
                        pathOrUri = event.entry.uriString,
                        mimeType = event.entry.mimeType,
                    ),
                )
                TvReceiverState.update {
                    it.copy(
                        receivedFiles = listOf(event.entry) + it.receivedFiles.take(49),
                        history = updatedHistory,
                    )
                }
            }
            is ReceiveEvent.SessionFinished -> {
                val count = sessionReceivedCount
                val latest = sessionLatestEntry
                sessionReceivedCount = 0
                sessionLatestEntry = null
                lastReceiveSenderAlias = "Device"
                val ip = LocalSendDiscovery.primaryLocalIpv4()
                TvReceiverState.update {
                    it.copy(
                        status = if (lifecycle.isDesiredRunning()) "Ready ($ip:${Protocol.DEFAULT_PORT})" else "Stopped",
                        localIp = ip,
                        currentReceive = null,
                        lastMessage = event.message,
                        lastMessageIsError = event.isError,
                        lastReceiveResultCount = if (!event.isError && count > 0) count else 0,
                        lastReceiveLatest = if (!event.isError && count > 0) latest else null,
                    )
                }
                TvReceiverService.stopIfRunning(ctx)
                if (!uiVisible) {
                    stopAll()
                }
            }
        }
    }

    fun onUiBackgrounded(context: Context) {
        uiVisible = false
        if (hasActiveTransfer()) {
            TvReceiverService.startForTransfer(context, TvReceiverState.state.value.status)
        } else {
            TvReceiverService.stopIfRunning(context)
            stopAll()
        }
    }

    fun stopAll() {
        lifecycle.stopAll {
            TvReceiverState.update { it.copy(running = false, status = "Stopped", currentReceive = null, pendingPairRequest = null) }
        }
    }
}

class TvReceiverService : Service() {
    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        ensureChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
                stopSelf()
            }
            ACTION_UPDATE -> {
                val text = intent.getStringExtra(EXTRA_TEXT) ?: "Receiving files…"
                updateNotification(text)
            }
            ACTION_START -> {
                val text = intent.getStringExtra(EXTRA_TEXT) ?: "Receiving files…"
                val fgsType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
                } else {
                    0
                }
                ServiceCompat.startForeground(this, NOTIF_ID, buildNotification(text), fgsType)
            }
        }
        return START_NOT_STICKY
    }

    private fun ensureChannel() {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, "CircleDrop Transfer", NotificationManager.IMPORTANCE_LOW),
        )
    }

    private fun buildNotification(text: String): Notification {
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, TvActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_dropit)
            .setContentTitle("CircleDrop")
            .setContentText(text)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(open)
            .build()
    }

    private fun updateNotification(text: String) {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.notify(NOTIF_ID, buildNotification(text))
    }

    companion object {
        private const val CHANNEL_ID = "dropit_tv_transfer"
        private const val NOTIF_ID = 2001
        private const val ACTION_START = "com.dropit.tv.ACTION_START_TRANSFER_FGS"
        private const val ACTION_UPDATE = "com.dropit.tv.ACTION_UPDATE_TRANSFER_FGS"
        private const val ACTION_STOP = "com.dropit.tv.ACTION_STOP_TRANSFER_FGS"
        private const val EXTRA_TEXT = "text"
        @Volatile private var active = false

        fun startForTransfer(context: Context, text: String) {
            active = true
            runCatching {
                context.startForegroundService(
                    Intent(context, TvReceiverService::class.java).apply {
                        action = ACTION_START
                        putExtra(EXTRA_TEXT, text)
                    },
                )
            }
        }

        fun updateIfRunning(context: Context, text: String) {
            if (!active) return
            runCatching {
                context.startService(
                    Intent(context, TvReceiverService::class.java).apply {
                        action = ACTION_UPDATE
                        putExtra(EXTRA_TEXT, text)
                    },
                )
            }
        }

        fun stopIfRunning(context: Context) {
            if (!active) return
            active = false
            runCatching {
                context.startService(
                    Intent(context, TvReceiverService::class.java).apply { action = ACTION_STOP },
                )
            }
        }
    }
}
