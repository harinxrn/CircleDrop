package com.dropit.sender

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.Uri
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import com.dropit.core.FingerprintMismatchException
import com.dropit.core.HttpStatusException
import com.dropit.core.PairedDevice
import com.dropit.core.Protocol
import com.dropit.core.SendOutcome
import com.dropit.core.TlsPinning
import com.dropit.core.TransferCancelController
import com.dropit.core.UploadClient
import com.dropit.core.UploadSource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread

/**
 * Foreground service that runs active transfers so they survive screen-off.
 * Stops itself immediately when finished, cancelled, or failed (zero idle overhead).
 */
class TransferService : Service() {
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var activeJob: Job? = null
    private var activeController: TransferCancelController? = null
    private var activeResultPosted = AtomicBoolean(false)

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        ensureChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_CANCEL -> {
                triggerCancel()
                return START_NOT_STICKY
            }
            ACTION_START -> {
                val prevController = activeController
                if (activeJob?.isActive == true && prevController?.isCancelled() != true) {
                    return START_NOT_STICKY
                }
                val uris = extractUris(intent)
                val targetId = intent.getStringExtra(EXTRA_DEVICE_ID)
                val store = SecureStore(this)
                val target = if (!targetId.isNullOrBlank()) {
                    store.getDevice(targetId)
                } else {
                    store.loadDevices().firstOrNull()
                }
                val pin = target?.let { store.loadPin(it.id) }
                val useMtlsOnly = target?.isMutualTls == true
                if (target == null || (!useMtlsOnly && pin.isNullOrBlank()) || uris.isEmpty()) {
                    TransferState.update(
                        TransferStatus.Failed("Missing device pairing, PIN, or files."),
                    )
                    stopSelfCleanly(startId)
                    return START_NOT_STICKY
                }
                val senderIdentity = runCatching { PhoneInboxRuntime.loadSenderIdentity(this, store) }.getOrNull()

                val controller = TransferCancelController { sessionId ->
                    // Send POST /cancel off the main thread and outside serviceScope so
                    // cancelling or stopping the service never drops the cancel request.
                    thread(name = "dropit-cancel", isDaemon = true) {
                        runCatching {
                            val sslFactory = senderIdentity?.createClientSocketFactory(target.fingerprint)
                                ?: TlsPinning.pinnedSocketFactory(target.fingerprint)
                            val verifier = TlsPinning.ipBoundHostnameVerifier(target.ip)
                            UploadClient.cancelSession(target, sessionId, sslFactory, verifier)
                        }
                    }
                }
                activeController = controller
                inProcessController.set(controller)
                activeResultPosted = AtomicBoolean(false)
                val resultPosted = activeResultPosted

                startForegroundCompat(buildNotification("Sending to ${target.alias}…", 0, 0))
                val thisJob = serviceScope.launch {
                    try {
                        val batchResult = com.dropit.core.BatchResolver.resolveAll(uris) { idx, uri ->
                            FileMetadataResolver.resolve(contentResolver, uri, idx, cacheDir)
                        }
                        val resolved = batchResult.valid
                        val skippedCount = batchResult.skippedCount
                        if (controller.isCancelled()) {
                            postCancelledOnce(resultPosted, 0, resolved.size)
                            return@launch
                        }
                        if (resolved.isEmpty()) {
                            if (resultPosted.compareAndSet(false, true)) {
                                val msg = com.dropit.core.BatchResolver.formatAllSkippedError(skippedCount.coerceAtLeast(1))
                                TransferState.update(TransferStatus.Failed(msg))
                                postResultNotification(msg)
                            }
                            return@launch
                        }
                        val sources = resolved.map { f ->
                            UploadSource(
                                fileName = f.fileName,
                                size = f.size,
                                mimeType = f.mimeType,
                                openStream = {
                                    contentResolver.openInputStream(f.uri)
                                        ?: error("Cannot read ${f.fileName}")
                                },
                                cleanup = {
                                    if (f.isTempFile) {
                                        f.uri.path?.let { rawPath ->
                                            val candidate = java.io.File(rawPath)
                                            if (ShareIntentParser.isStrictlyInsideSharedDir(cacheDir, candidate)) {
                                                runCatching { candidate.delete() }
                                            }
                                        }
                                    }
                                },
                            )
                        }
                        val outcome = UploadClient.sendFiles(
                            device = target,
                            senderAlias = store.getDeviceName(),
                            senderModel = "${Build.MANUFACTURER} ${Build.MODEL}".trim(),
                            pin = if (useMtlsOnly) "" else pin.orEmpty(),
                            files = sources,
                            controller = controller,
                            senderIdentity = senderIdentity,
                            onProgress = { progress ->
                                if (!controller.isCancelled()) {
                                    TransferState.update(
                                        TransferStatus.Running(
                                            filesDone = progress.filesDone,
                                            filesTotal = progress.filesTotal,
                                            bytesSent = progress.bytesSent,
                                            bytesTotal = progress.bytesTotal,
                                            bytesPerSec = progress.bytesPerSec,
                                            currentLabel = progress.currentLabel,
                                            fileStates = progress.fileStates,
                                        ),
                                    )
                                    val pct = if (progress.bytesTotal > 0) {
                                        ((progress.bytesSent * 100) / progress.bytesTotal).toInt().coerceIn(0, 100)
                                    } else {
                                        0
                                    }
                                    val text = "${progress.filesDone}/${progress.filesTotal} · " +
                                        "${Protocol.formatBytes(progress.bytesSent)} / ${Protocol.formatBytes(progress.bytesTotal)} · " +
                                        Protocol.formatSpeedMbPerSec(progress.bytesPerSec)
                                    updateNotification(text, pct, 100)
                                }
                            },
                        )

                        when (outcome) {
                            is SendOutcome.Completed -> {
                                if (resultPosted.compareAndSet(false, true)) {
                                    val nowMs = System.currentTimeMillis()
                                    sources.forEachIndexed { idx, src ->
                                        val res = resolved.getOrNull(idx)
                                        val pathOrUri = ShareIntentParser.historyPathFor(
                                            isTempFile = res?.isTempFile == true,
                                            uriString = res?.uri?.toString().orEmpty(),
                                        )
                                        store.appendHistory(
                                            com.dropit.core.HistoryEntry(
                                                fileName = src.fileName,
                                                sizeBytes = src.size,
                                                timestampMs = nowMs + idx,
                                                direction = com.dropit.core.HistoryDirection.SENT,
                                                deviceAlias = target.alias,
                                                pathOrUri = pathOrUri,
                                                mimeType = src.mimeType,
                                            ),
                                        )
                                    }
                                    PhoneInboxRuntime.refreshHistory(store)
                                    TransferState.update(
                                        TransferStatus.Completed(outcome.filesTotal, outcome.bytesTotal, skippedCount),
                                    )
                                    postResultNotification(
                                        com.dropit.core.BatchResolver.formatCompletionSummary(
                                            sentCount = outcome.filesTotal,
                                            bytesTotal = outcome.bytesTotal,
                                            skippedCount = skippedCount,
                                            targetAlias = target.alias,
                                        ),
                                    )
                                }
                            }
                            is SendOutcome.Cancelled -> {
                                postCancelledOnce(resultPosted, outcome.filesCompleted, outcome.filesTotal)
                            }
                            is SendOutcome.Failed -> {
                                if (controller.isCancelled()) {
                                    postCancelledOnce(resultPosted, 0, resolved.size)
                                } else if (resultPosted.compareAndSet(false, true)) {
                                    val err = outcome.error
                                    val isPinError = err is HttpStatusException && err.code == 401
                                    val isBlockedByReceiver = err is HttpStatusException &&
                                        Protocol.isExplicitBlockedResponse(err.code, err.bodyHint)
                                    val isFpError = generateSequence(err) { it.cause }
                                        .any { it is FingerprintMismatchException }
                                    val msg = when {
                                        isBlockedByReceiver -> "${target.alias} removed this phone. Pair again to send."
                                        err is HttpStatusException -> err.message ?: Protocol.messageForHttpStatus(err.code)
                                        else -> Protocol.messageForException(err)
                                    }
                                    if (isBlockedByReceiver) {
                                        // Receiver is pinned over TLS and explicitly blocked this phone's cert:
                                        // remove paired device, saved PIN, trustMode, and favorite reference locally.
                                        store.forgetDevice(target.id)
                                    } else if (isPinError) {
                                        // Never retry a wrong PIN automatically.
                                        store.clearPin(target.id)
                                    }
                                    TransferState.update(
                                        TransferStatus.Failed(
                                            message = msg,
                                            needsPinRetry = isPinError,
                                            fingerprintChanged = isFpError,
                                            removedByReceiver = isBlockedByReceiver,
                                            deviceId = target.id,
                                        ),
                                    )
                                    postResultNotification(msg)
                                }
                            }
                        }
                    } catch (_: CancellationException) {
                        postCancelledOnce(resultPosted, 0, uris.size)
                    } catch (e: Throwable) {
                        if (controller.isCancelled()) {
                            postCancelledOnce(resultPosted, 0, uris.size)
                        } else if (resultPosted.compareAndSet(false, true)) {
                            val msg = Protocol.messageForException(e)
                            TransferState.update(TransferStatus.Failed(msg))
                            postResultNotification(msg)
                        }
                    } finally {
                        if (activeController === controller) {
                            activeController = null
                        }
                        inProcessController.compareAndSet(controller, null)
                        if (activeController == null) {
                            stopSelfCleanly()
                        }
                    }
                }
                activeJob = thisJob
            }
            else -> stopSelfCleanly(startId)
        }
        return START_NOT_STICKY
    }

    private fun triggerCancel() {
        val controller = activeController
        val job = activeJob
        if (controller == null && job == null) {
            // Idempotent: nothing active to cancel.
            stopSelfCleanly()
            return
        }
        // Perform socket closes and POST /cancel on a background thread (never on main thread).
        thread(name = "dropit-cancel-trigger", isDaemon = true) {
            controller?.cancel()
            job?.cancel()
        }
        if (job == null || !job.isActive) {
            postCancelledOnce(activeResultPosted, 0, 0)
            stopSelfCleanly()
        }
    }

    private fun postCancelledOnce(flag: AtomicBoolean, filesCompleted: Int, filesTotal: Int) {
        if (flag.compareAndSet(false, true)) {
            TransferState.update(TransferStatus.Cancelled(filesCompleted, filesTotal))
            val text = if (filesCompleted > 0 && filesTotal > 0) {
                "Transfer cancelled ($filesCompleted of $filesTotal sent)."
            } else {
                "Transfer cancelled."
            }
            postResultNotification(text)
        }
    }

    override fun onDestroy() {
        val controller = activeController
        if (controller != null) {
            inProcessController.compareAndSet(controller, null)
            thread(name = "dropit-cancel-destroy", isDaemon = true) {
                controller.cancel()
            }
        }
        activeJob?.cancel()
        serviceScope.cancel()
        super.onDestroy()
    }

    private fun extractUris(intent: Intent): List<Uri> {
        val clip = intent.clipData ?: return emptyList()
        val list = ArrayList<Uri>(clip.itemCount)
        for (i in 0 until clip.itemCount) {
            clip.getItemAt(i).uri?.let(list::add)
        }
        return list
    }

    private fun startForegroundCompat(notification: Notification) {
        val fgsType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
        } else {
            0
        }
        ServiceCompat.startForeground(this, NOTIF_ID, notification, fgsType)
    }

    private fun stopSelfCleanly(startId: Int? = null) {
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        if (startId != null) {
            stopSelfResult(startId)
        } else {
            stopSelf()
        }
    }

    private fun ensureChannel() {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val channel = NotificationChannel(
            CHANNEL_ID,
            "CircleDrop Transfers",
            NotificationManager.IMPORTANCE_LOW,
        ).apply {
            description = "Shows progress while sending files to your laptop"
        }
        nm.createNotificationChannel(channel)
    }

    private fun buildNotification(text: String, progress: Int, max: Int): Notification {
        val openIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val cancelIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, TransferService::class.java).apply { action = ACTION_CANCEL },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_dropit)
            .setContentTitle("Sending files")
            .setContentText(text)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(openIntent)
            .setProgress(max, progress, max == 0)
            .addAction(0, "Cancel", cancelIntent)
            .build()
    }

    private fun updateNotification(text: String, progress: Int, max: Int) {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.notify(NOTIF_ID, buildNotification(text, progress, max))
    }

    private fun postResultNotification(text: String) {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val openIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val n = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_dropit)
            .setContentTitle("CircleDrop")
            .setContentText(text)
            .setAutoCancel(true)
            .setContentIntent(openIntent)
            .build()
        nm.notify(RESULT_NOTIF_ID, n)
    }

    companion object {
        private const val CHANNEL_ID = "dropit_transfers"
        private const val NOTIF_ID = 1001
        private const val RESULT_NOTIF_ID = 1002
        const val ACTION_START = "com.dropit.sender.ACTION_START"
        const val ACTION_CANCEL = "com.dropit.sender.ACTION_CANCEL"
        const val EXTRA_DEVICE_ID = "device_id"

        private val inProcessController = AtomicReference<TransferCancelController?>(null)

        fun startTransfer(context: Context, deviceId: String, uris: List<Uri>): Boolean {
            if (uris.isEmpty()) return false
            val clip = ClipData.newRawUri("files", uris[0])
            for (i in 1 until uris.size) {
                clip.addItem(ClipData.Item(uris[i]))
            }
            val intent = Intent(context, TransferService::class.java).apply {
                action = ACTION_START
                putExtra(EXTRA_DEVICE_ID, deviceId)
                clipData = clip
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            return try {
                context.startForegroundService(intent)
                true
            } catch (_: SecurityException) {
                android.util.Log.w("DropIT-Phone", "Share transfer start denied: unreadable URI")
                false
            } catch (_: IllegalStateException) {
                android.util.Log.w("DropIT-Phone", "Transfer service could not be started")
                false
            }
        }

        fun cancelTransfer(context: Context) {
            // Abort sockets immediately in-process on a background thread (idempotent),
            // and also dispatch ACTION_CANCEL to the service so lifecycle stops cleanly.
            val controller = inProcessController.get()
            if (controller != null) {
                thread(name = "dropit-ui-cancel", isDaemon = true) {
                    controller.cancel()
                }
            }
            runCatching {
                val intent = Intent(context, TransferService::class.java).apply {
                    action = ACTION_CANCEL
                }
                context.startService(intent)
            }
        }
    }
}
