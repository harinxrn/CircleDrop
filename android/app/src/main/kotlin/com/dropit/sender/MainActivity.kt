package com.dropit.sender

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.OpenableColumns
import android.util.Log
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import com.dropit.core.ActiveOutgoingPair
import com.dropit.core.ClipboardClient
import com.dropit.core.DeviceSelection
import com.dropit.core.DiscoveredDevice
import com.dropit.core.DiscoveryMerge
import com.dropit.core.FingerprintMismatchException
import com.dropit.core.LogRedactor
import com.dropit.core.PairedDevice
import com.dropit.core.PairingClient
import com.dropit.core.PairingHttpException
import com.dropit.core.PairingManager
import com.dropit.core.PlainError
import com.dropit.core.Protocol
import com.dropit.core.TlsPinning
import com.dropit.sender.ui.AppTab
import com.dropit.sender.ui.CircleDropColors
import com.dropit.sender.ui.CircleDropIcons
import com.dropit.sender.ui.CircleDropShapes
import com.dropit.sender.ui.CircleDropSpacing
import com.dropit.sender.ui.CircleDropTheme
import com.dropit.sender.ui.CircleDropType
import com.dropit.sender.ui.DeviceRow
import com.dropit.sender.ui.EmptyState
import com.dropit.sender.ui.ErrorBanner
import com.dropit.sender.ui.FileRowState
import com.dropit.sender.ui.FileTransferRow
import com.dropit.sender.ui.FloatingTabBar
import com.dropit.sender.ui.GroupedCard
import com.dropit.sender.ui.HairlineDivider
import com.dropit.sender.ui.PinBoxes
import com.dropit.sender.ui.PrimaryPillButton
import com.dropit.sender.ui.SecondaryPillButton
import com.dropit.sender.ui.SectionLabel
import com.dropit.sender.ui.animDurationMs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private const val PERMISSION_LOCAL_NETWORK = "android.permission.ACCESS_LOCAL_NETWORK"

data class PendingPairing(
    val ip: String,
    val port: Int,
    val alias: String,
    val fingerprint: String,
)

private data class QueuedFilePreview(
    val name: String,
    val size: Long,
)

class MainActivity : ComponentActivity() {
    private lateinit var store: SecureStore

    private var activeTab by mutableStateOf(AppTab.Home)
    private var inPairingScreen by mutableStateOf(false)
    private var pairedDevices by mutableStateOf<List<PairedDevice>>(emptyList())
    private var favoriteFp by mutableStateOf<String?>(null)
    private var onlineDeviceIds by mutableStateOf<Set<String>>(emptySet())
    private var checkingDeviceIds by mutableStateOf<Set<String>>(emptySet())
    private val onlineTracker = com.dropit.core.OnlineStatusTracker()
    private var selectedDeviceId by mutableStateOf<String?>(null)
    private var userPickedDevice by mutableStateOf(false)
    private var discoveryJob: Job? = null
    private var pendingUris by mutableStateOf<List<Uri>>(emptyList())
    private var lastSentUris by mutableStateOf<List<Uri>>(emptyList())
    private var lastSentPreviews by mutableStateOf<List<QueuedFilePreview>>(emptyList())
    private var lastSentDeviceId by mutableStateOf<String?>(null)
    private var discovered by mutableStateOf<List<DiscoveredDevice>>(emptyList())
    private var searching by mutableStateOf(false)
    private var statusMessage by mutableStateOf<String?>(null)
    private var clipboardBusy by mutableStateOf(false)
    private var pairingInlineError by mutableStateOf<String?>(null)
    private var fingerprintWarning by mutableStateOf<Pair<String, String>?>(null)
    private var pendingPairing by mutableStateOf<PendingPairing?>(null)
    private var activeOutgoingPair by mutableStateOf<ActiveOutgoingPair?>(null)
    private var pairConfirmedLocally by mutableStateOf(false)
    private var pairPollJob: Job? = null
    private var pinPromptDeviceId by mutableStateOf<String?>(null)
    private var pinDialogMessage by mutableStateOf<String?>(null)
    private var deviceSheetTarget by mutableStateOf<PairedDevice?>(null)
    private var detailsDialogTarget by mutableStateOf<PairedDevice?>(null)
    private var forgetConfirmTarget by mutableStateOf<PairedDevice?>(null)
    private var showEditNameDialog by mutableStateOf(false)
    private var showRegenPinConfirm by mutableStateOf(false)
    private var showResetBlocklistConfirm by mutableStateOf(false)
    private var showClearHistoryConfirm by mutableStateOf(false)
    private var historyFilter by mutableStateOf(com.dropit.core.HistoryFilter.ALL)
    private var historyMessage by mutableStateOf<String?>(null)
    private val historyUiCache = HistoryUiCache()
    private var forgetTrustedTarget by mutableStateOf<PhoneTrustedSender?>(null)
    private var ownDeviceName by mutableStateOf("")
    private var localNetworkDenied by mutableStateOf(false)
    private var localNetworkPrompted = false
    private var pendingPickTargetId: String? = null
    private var pendingPickForAny: Boolean = false

    private val pickFilesLauncher = registerForActivityResult(
        ActivityResultContracts.OpenMultipleDocuments(),
    ) { uris ->
        val targetId = pendingPickTargetId
        val pickAny = pendingPickForAny
        pendingPickTargetId = null
        pendingPickForAny = false
        if (uris.isNotEmpty()) {
            // Keep read permission across restarts so sent files stay openable from History.
            for (uri in uris) {
                runCatching {
                    contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
            }
            pendingUris = uris
            if (targetId != null) {
                selectedDeviceId = targetId
                maybeSendOrPrompt(targetId)
            } else if (pickAny) {
                val chosen = selectedDeviceId ?: pairedDevices.singleOrNull()?.id
                if (chosen != null) {
                    maybeSendOrPrompt(chosen)
                } else {
                    val word = if (uris.size == 1) "file" else "files"
                    statusMessage = "Tap a device to send ${uris.size} $word."
                }
            }
        }
    }

    private val notificationPermLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) {
        selectedDeviceId?.let { startPendingTransfer(it) }
    }

    private val localNetworkPermLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted ->
        localNetworkDenied = !granted
        if (granted) {
            if (store.isReceiveEnabled()) {
                PhoneInboxRuntime.startIfNeeded(this, store)
                startLiveOnlineLoop()
            }
            if (pairedDevices.isEmpty() || inPairingScreen) {
                discoverDevices()
            }
        } else {
            liveOnlineJob?.cancel()
            liveOnlineJob = null
            PhoneInboxRuntime.stopAll()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(android.graphics.Color.parseColor("#08090A")),
            navigationBarStyle = SystemBarStyle.dark(android.graphics.Color.parseColor("#08090A")),
        )
        super.onCreate(savedInstanceState)
        store = SecureStore(this)
        ShareIntentParser.sweepStaleSharedFiles(cacheDir)
        store.promoteMutualTlsDevicesToTrustedSenders()
        ownDeviceName = store.getDeviceName()
        refreshPairedState()
        PhoneInboxRuntime.refreshHistory(store)
        handleIncomingIntent(intent)

        setContent {
            CircleDropTheme {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(CircleDropColors.Canvas),
                ) {
                    CircleDropApp()
                }
            }
        }

        if (ensureLocalNetworkPermission(promptIfNeeded = true) && pairedDevices.isEmpty()) {
            discoverDevices()
        }
    }

    private var liveOnlineJob: kotlinx.coroutines.Job? = null

    override fun onStart() {
        super.onStart()
        PhoneInboxRuntime.uiVisible = true
        if (ensureLocalNetworkPermission(promptIfNeeded = false)) {
            PhoneInboxRuntime.startIfNeeded(this, store)
            startLiveOnlineLoop()
        } else {
            liveOnlineJob?.cancel()
            liveOnlineJob = null
            PhoneInboxRuntime.stopAll()
        }
    }

    override fun onStop() {
        super.onStop()
        liveOnlineJob?.cancel()
        liveOnlineJob = null
        PhoneInboxRuntime.onUiBackgrounded(this)
    }

    private fun startLiveOnlineLoop() {
        liveOnlineJob?.cancel()
        liveOnlineJob = lifecycleScope.launch {
            var first = true
            while (true) {
                refreshOnlineStatus(showChecking = first)
                first = false
                delay(2000L)
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIncomingIntent(intent)
    }

    private fun refreshPairedState() {
        pairedDevices = store.loadDevices()
        favoriteFp = store.getFavoriteFingerprint()
        if (selectedDeviceId != null && pairedDevices.none { it.id == selectedDeviceId }) {
            selectedDeviceId = null
            userPickedDevice = false
        }
        applyDefaultSelectionIfNeeded()
    }

    private fun applyDefaultSelectionIfNeeded() {
        if (userPickedDevice && selectedDeviceId != null && pairedDevices.any { it.id == selectedDeviceId }) {
            return
        }
        selectedDeviceId = DeviceSelection.defaultSelection(pairedDevices, onlineDeviceIds, favoriteFp)
    }

    private fun handleIncomingIntent(intent: Intent?) {
        if (intent?.getBooleanExtra(PhoneInboxRuntime.EXTRA_COPY_PENDING_CLIPBOARD, false) == true) {
            intent.removeExtra(PhoneInboxRuntime.EXTRA_COPY_PENDING_CLIPBOARD)
            val text = PhoneInboxRuntime.consumePendingClipboard()
            if (text != null) {
                val cm = getSystemService(CLIPBOARD_SERVICE) as android.content.ClipboardManager
                cm.setPrimaryClip(android.content.ClipData.newPlainText("CircleDrop", text))
                android.widget.Toast.makeText(this, "Copied to clipboard", android.widget.Toast.LENGTH_SHORT).show()
                statusMessage = "Copied to clipboard"
            } else {
                statusMessage = "Clipboard item expired."
            }
            return
        }
        val uris = ShareIntentParser.extractUris(this, intent)
        if (uris.isNotEmpty()) {
            // Keep read permission across restarts so sent files stay openable from History.
            for (uri in uris) {
                runCatching {
                    contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
            }
            val (readable, skipped) = ShareStartGuard.filterReadable(uris) { canReadSharedUri(it) }
            when (val plan = ShareStartGuard.planStart(uris.size, readable.size)) {
                is ShareStartGuard.StartPlan.Abort -> {
                    pendingUris = emptyList()
                    TransferState.reset()
                    statusMessage = plan.message
                    return
                }
                is ShareStartGuard.StartPlan.Proceed -> {
                    pendingUris = readable
                    TransferState.reset()
                    inPairingScreen = false
                    activeTab = AppTab.Home
                    selectedDeviceId = pairedDevices.singleOrNull()?.id
                    if (skipped > 0) {
                        statusMessage = ShareStartGuard.MSG_UNREADABLE_SOME_SHARED_FILES
                    }
                }
            }
        }
    }

    private fun ensureLocalNetworkPermission(promptIfNeeded: Boolean = true): Boolean {
        val granted = !com.dropit.core.LocalNetworkPermissionGate.isRequired(Build.VERSION.SDK_INT) ||
            ContextCompat.checkSelfPermission(
                this,
                PERMISSION_LOCAL_NETWORK,
            ) == PackageManager.PERMISSION_GRANTED
        return when (
            com.dropit.core.LocalNetworkPermissionGate.evaluate(
                sdkInt = Build.VERSION.SDK_INT,
                isGranted = granted,
                alreadyPrompted = localNetworkPrompted,
                hasPairedDevices = pairedDevices.isNotEmpty(),
            )
        ) {
            com.dropit.core.LocalNetworkPermissionGate.Decision.Allow -> {
                localNetworkDenied = false
                true
            }
            com.dropit.core.LocalNetworkPermissionGate.Decision.RequestPermission -> {
                localNetworkDenied = true
                if (promptIfNeeded) {
                    localNetworkPrompted = true
                    localNetworkPermLauncher.launch(PERMISSION_LOCAL_NETWORK)
                }
                false
            }
            com.dropit.core.LocalNetworkPermissionGate.Decision.OpenSettings -> {
                localNetworkDenied = true
                false
            }
        }
    }

    private fun openAppSettings() {
        val intent = Intent(
            android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
            Uri.fromParts("package", packageName, null),
        )
        runCatching { startActivity(intent) }
    }

    private fun sendClipboardTo(device: PairedDevice) {
        if (clipboardBusy) return
        if (device.trustMode != PairedDevice.TRUST_MUTUAL_TLS) {
            statusMessage = "Pair securely to send clipboard."
            return
        }
        val cm = getSystemService(CLIPBOARD_SERVICE) as android.content.ClipboardManager
        val text = cm.primaryClip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.coerceToText(this)?.toString().orEmpty()
        if (text.trim().isEmpty()) {
            statusMessage = "Nothing copied."
            return
        }
        if (text.toByteArray(Charsets.UTF_8).size > Protocol.MAX_CLIPBOARD_BYTES) {
            statusMessage = "Clipboard text is too large (max 64 KB)."
            return
        }
        clipboardBusy = true
        statusMessage = "Sending clipboard..."
        lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) {
                val id = PhoneInboxRuntime.loadSenderIdentity(this@MainActivity, store)
                ClipboardClient.sendText(device.ip, device.port, device.fingerprint, id, text)
            }
            clipboardBusy = false
            when (result) {
                is ClipboardClient.Result.Sent -> {
                    if (onlineTracker.markSeenOnline(device.id)) syncOnlineStateFromTracker()
                    statusMessage = "Clipboard sent"
                    android.widget.Toast.makeText(this@MainActivity, "Clipboard sent", android.widget.Toast.LENGTH_SHORT).show()
                }
                is ClipboardClient.Result.Error -> {
                    if (result.blocked) {
                        store.forgetDevice(device.id)
                        refreshPairedState()
                        onlineTracker.remove(device.id)
                        syncOnlineStateFromTracker()
                    }
                    statusMessage = result.message
                }
            }
        }
    }

    private fun syncOnlineStateFromTracker() {
        val nextOnline = onlineTracker.onlineIds()
        val nextChecking = onlineTracker.checkingIds()
        if (onlineDeviceIds != nextOnline) onlineDeviceIds = nextOnline
        if (checkingDeviceIds != nextChecking) checkingDeviceIds = nextChecking
    }

    private fun refreshOnlineStatus(showChecking: Boolean = true) {
        val list = pairedDevices
        if (list.isEmpty()) {
            onlineTracker.retainOnly(emptySet())
            syncOnlineStateFromTracker()
            return
        }
        onlineTracker.retainOnly(list.map { it.id }.toSet())
        val activeSendId = if (TransferState.status.value is TransferStatus.Running) selectedDeviceId else null
        val activeRecvAlias = PhoneInboxRuntime.state.value.currentReceive?.senderAlias
        for (dev in list) {
            val isTransferring = (activeSendId != null && dev.id == activeSendId) ||
                (!activeRecvAlias.isNullOrBlank() && dev.alias.equals(activeRecvAlias, ignoreCase = true))
            onlineTracker.setActiveTransfer(dev.id, isTransferring)
        }
        if (showChecking) {
            syncOnlineStateFromTracker()
        }
        lifecycleScope.launch {
            // Probe all paired devices in parallel with a 1200ms timeout so an offline TV never delays laptop status.
            val jobs = list.map { device ->
                async {
                    var changed = false
                    try {
                        val liveAlias = DiscoveryClient.probePairedDevice(device, timeoutMs = 1200)
                        if (liveAlias != null) {
                            if (liveAlias != device.alias) {
                                store.updateLastKnownIp(device.id, device.ip, device.port, liveAlias)
                                refreshPairedState()
                            }
                            changed = onlineTracker.markSeenOnline(device.id)
                        } else {
                            changed = onlineTracker.recordProbe(device.id, succeeded = false)
                        }
                    } catch (_: FingerprintMismatchException) {
                        fingerprintWarning = device.id to
                            "This device's identity changed. Nothing was sent. Forget and re-pair it."
                        onlineTracker.remove(device.id)
                        changed = true
                    } catch (_: Exception) {
                        changed = onlineTracker.recordProbe(device.id, succeeded = false)
                    }
                    if (changed) syncOnlineStateFromTracker()
                }
            }
            jobs.awaitAll()
            syncOnlineStateFromTracker()
            applyDefaultSelectionIfNeeded()
        }
    }

    private fun applyLivePeers(peers: List<DiscoveredDevice>) {
        val selfFp = PhoneInboxRuntime.knownOwnFingerprint(this@MainActivity)
        val pairedFps = pairedDevices.map { TlsPinning.normalizeHex(it.fingerprint) }.toSet()
        var pairedChanged = false
        var onlineChanged = false
        for (d in peers) {
            val normFp = TlsPinning.normalizeHex(d.fingerprint)
            if (normFp in pairedFps) {
                val existing = pairedDevices.firstOrNull { TlsPinning.normalizeHex(it.fingerprint) == normFp }
                if (existing != null && (existing.ip != d.ip || existing.port != d.port || existing.alias != d.alias)) {
                    store.updateLastKnownIp(normFp, d.ip, d.port, d.alias)
                    pairedChanged = true
                }
                if (onlineTracker.markSeenOnline(normFp)) onlineChanged = true
            }
        }
        if (pairedChanged) refreshPairedState()
        if (onlineChanged) syncOnlineStateFromTracker()
        applyDefaultSelectionIfNeeded()
        discovered = DiscoveryMerge.mergeAndFilter(
            livePeers = peers,
            cachedPeers = PhoneInboxRuntime.knownPeers(),
            pairedFingerprints = pairedFps,
            selfFingerprint = selfFp,
            httpsOnly = true,
            onDecision = { fp8, reason ->
                Log.i("DropIT-Discovery", "merge fp=$fp8 decision=$reason")
            },
        )
    }

    private fun discoverDevices() {
        if (!ensureLocalNetworkPermission()) return
        // Do NOT cancel or delay an already-active search on repeated taps; send one extra
        // immediate announce pulse and let live updates continue streaming in.
        if (discoveryJob?.isActive == true) {
            if (PhoneInboxRuntime.isRunning()) {
                PhoneInboxRuntime.triggerAnnounceNow()
            }
            return
        }

        val searchStartMs = System.currentTimeMillis()
        searching = true
        statusMessage = null
        pairingInlineError = null
        fingerprintWarning = null
        // Show any already-cached unpaired peers right away while fresh announces run.
        applyLivePeers(PhoneInboxRuntime.knownPeers())

        discoveryJob = lifecycleScope.launch {
            try {
                val selfFp = PhoneInboxRuntime.knownOwnFingerprint(this@MainActivity)
                // If receiving is enabled, wait briefly for PhoneInboxRuntime to finish binding :53317
                // so we never race a second UDP socket against it.
                if (store.isReceiveEnabled() && !PhoneInboxRuntime.isRunning()) {
                    var waited = 0L
                    while (!PhoneInboxRuntime.isRunning() && waited < 800L) {
                        delay(80L)
                        waited += 80L
                    }
                }

                if (PhoneInboxRuntime.isRunning()) {
                    val offsets = longArrayOf(0L, 180L, 500L, 1100L, 2100L)
                    val windowMs = 4500L
                    val start = System.currentTimeMillis()
                    var nextIdx = 0
                    while (System.currentTimeMillis() - start < windowMs) {
                        val elapsed = System.currentTimeMillis() - start
                        if (nextIdx < offsets.size && elapsed >= offsets[nextIdx]) {
                            PhoneInboxRuntime.triggerAnnounceNow()
                            nextIdx++
                        }
                        applyLivePeers(PhoneInboxRuntime.knownPeers())
                        delay(150L)
                    }
                    applyLivePeers(PhoneInboxRuntime.knownPeers())
                } else {
                    val liveList = mutableListOf<DiscoveredDevice>()
                    DiscoveryClient.discoverMulticast(
                        this@MainActivity,
                        durationMs = 4500L,
                        ownFingerprint = selfFp,
                        deviceAlias = store.getDeviceName(),
                        onPeerFound = { dev ->
                            Log.i(
                                "DropIT-Discovery",
                                "found fp=${TlsPinning.first8(dev.fingerprint)} src=multicast elapsedMs=${System.currentTimeMillis() - searchStartMs}",
                            )
                            launch(Dispatchers.Main) {
                                liveList.add(dev)
                                applyLivePeers(liveList.toList())
                            }
                        },
                    )
                    applyLivePeers(liveList)
                }

                Log.i(
                    "DropIT-Discovery",
                    "search finished count=${discovered.size} elapsedMs=${System.currentTimeMillis() - searchStartMs}",
                )
                if (discovered.isEmpty()) {
                    statusMessage = "No new devices found on this Wi-Fi."
                }
            } finally {
                searching = false
            }
        }
    }

    private fun beginPairing(ip: String, port: Int, alias: String, supportsAcceptPair: Boolean = false) {
        if (!ensureLocalNetworkPermission()) return
        searching = true
        pairingInlineError = null
        statusMessage = null
        fingerprintWarning = null
        activeOutgoingPair = null
        pairConfirmedLocally = false
        pairPollJob?.cancel()
        lifecycleScope.launch {
            try {
                val fp = withContext(Dispatchers.IO) {
                    TlsPinning.probeServerFingerprint(ip, port)
                }
                if (supportsAcceptPair) {
                    val senderId = withContext(Dispatchers.IO) {
                        PhoneInboxRuntime.loadSenderIdentity(this@MainActivity, store)
                    }
                    val started = withContext(Dispatchers.IO) {
                        PairingClient.startAndReveal(
                            ip = ip,
                            port = port,
                            receiverFingerprint = fp,
                            senderIdentity = senderId,
                            senderAlias = store.getDeviceName(),
                        )
                    }
                    activeOutgoingPair = started
                    inPairingScreen = true
                    startPairStatusPolling(started)
                } else {
                    pendingPairing = PendingPairing(
                        ip = ip,
                        port = port,
                        alias = alias,
                        fingerprint = fp,
                    )
                    inPairingScreen = true
                }
            } catch (e: PairingHttpException) {
                pairingInlineError = e.message
                statusMessage = e.message
            } catch (e: Exception) {
                Log.w("DropIT-Phone", "Pairing TLS probe failed: ${LogRedactor.safeExceptionLabel(e)}")
                val msg = PlainError.forPairing(e)
                pairingInlineError = msg
                statusMessage = msg
            } finally {
                searching = false
            }
        }
    }

    private fun startPairStatusPolling(pair: ActiveOutgoingPair) {
        pairPollJob?.cancel()
        pairPollJob = lifecycleScope.launch {
            val senderId = withContext(Dispatchers.IO) {
                PhoneInboxRuntime.loadSenderIdentity(this@MainActivity, store)
            }
            while (activeOutgoingPair?.pairId == pair.pairId) {
                delay(1100L)
                val status = withContext(Dispatchers.IO) {
                    runCatching { PairingClient.pollStatus(pair, senderId) }.getOrElse { "error" }
                }
                when (status) {
                    "accepted" -> {
                        if (pairConfirmedLocally) {
                            completeAcceptPairing(pair)
                        }
                        break
                    }
                    "rejected" -> {
                        activeOutgoingPair = null
                        pairConfirmedLocally = false
                        pairingInlineError = "Pairing was rejected on ${pair.receiverAlias}."
                        break
                    }
                    "expired" -> {
                        activeOutgoingPair = null
                        pairConfirmedLocally = false
                        pairingInlineError = "Pairing request expired. Try again."
                        break
                    }
                    "cancelled" -> {
                        activeOutgoingPair = null
                        pairConfirmedLocally = false
                        break
                    }
                    "error" -> {
                        activeOutgoingPair = null
                        pairConfirmedLocally = false
                        pairingInlineError = "Lost connection while waiting for ${pair.receiverAlias}."
                        break
                    }
                }
            }
        }
    }

    private fun confirmOutgoingPair(pair: ActiveOutgoingPair) {
        pairConfirmedLocally = true
        lifecycleScope.launch {
            try {
                val senderId = withContext(Dispatchers.IO) {
                    PhoneInboxRuntime.loadSenderIdentity(this@MainActivity, store)
                }
                val status = withContext(Dispatchers.IO) {
                    PairingClient.confirm(pair, senderId, accept = true)
                }
                if (status == "accepted") {
                    completeAcceptPairing(pair)
                } else if (status == "rejected" || status == "expired" || status == "cancelled") {
                    pairPollJob?.cancel()
                    activeOutgoingPair = null
                    pairConfirmedLocally = false
                    pairingInlineError = "Pairing $status."
                }
            } catch (e: Exception) {
                pairPollJob?.cancel()
                activeOutgoingPair = null
                pairConfirmedLocally = false
                pairingInlineError = e.message ?: "Could not confirm pairing."
            }
        }
    }

    private fun cancelOutgoingPair(pair: ActiveOutgoingPair) {
        pairPollJob?.cancel()
        activeOutgoingPair = null
        pairConfirmedLocally = false
        lifecycleScope.launch(Dispatchers.IO) {
            runCatching {
                val senderId = PhoneInboxRuntime.loadSenderIdentity(this@MainActivity, store)
                PairingClient.confirm(pair, senderId, accept = false)
            }
        }
    }

    private fun completeAcceptPairing(pair: ActiveOutgoingPair) {
        pairPollJob?.cancel()
        val saved = store.saveDevice(
            ip = pair.ip,
            port = pair.port,
            alias = pair.receiverAlias,
            fingerprint = pair.receiverFingerprint,
            pin = null,
            trustMode = PairedDevice.TRUST_MUTUAL_TLS,
        )
        // Two-way accept pairing means the receiver (e.g. TV) is also trusted to send back via mTLS with no PIN.
        store.trustSender(pair.receiverFingerprint, pair.receiverAlias)
        PhoneInboxRuntime.refreshTrustedSenders(store)
        refreshPairedState()
        onlineDeviceIds = onlineDeviceIds + saved.id
        discovered = discovered.filterNot { TlsPinning.constantTimeHexEquals(it.fingerprint, saved.fingerprint) }
        activeOutgoingPair = null
        pairConfirmedLocally = false
        inPairingScreen = false
        if (pendingUris.isNotEmpty() && pairedDevices.size == 1) {
            maybeSendOrPrompt(saved.id)
        }
    }

    private fun maybeSendOrPrompt(deviceId: String) {
        val device = store.getDevice(deviceId) ?: return
        if (pendingUris.isEmpty()) return
        selectedDeviceId = deviceId
        if (!device.isMutualTls && store.loadPin(deviceId).isNullOrBlank()) {
            pinDialogMessage = "Enter the 6-digit PIN shown on ${device.alias}."
            pinPromptDeviceId = deviceId
            return
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val granted = ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.POST_NOTIFICATIONS,
            ) == PackageManager.PERMISSION_GRANTED
            if (!granted) {
                notificationPermLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                return
            }
        }
        startPendingTransfer(deviceId)
    }

    private fun canReadSharedUri(uri: Uri): Boolean =
        try {
            contentResolver.openAssetFileDescriptor(uri, "r")?.use { true } ?: false
        } catch (_: SecurityException) {
            false
        } catch (_: Exception) {
            false
        }

    private fun startPendingTransfer(deviceId: String) {
        val uris = pendingUris
        val device = store.getDevice(deviceId) ?: return
        if (uris.isEmpty() || (!device.isMutualTls && store.loadPin(deviceId).isNullOrBlank())) return
        val (readable, skipped) = ShareStartGuard.filterReadable(uris) { canReadSharedUri(it) }
        val plan = ShareStartGuard.planStart(uris.size, readable.size)
        if (plan is ShareStartGuard.StartPlan.Abort) {
            if (plan.clearPending) {
                pendingUris = emptyList()
                lastSentUris = emptyList()
                lastSentPreviews = emptyList()
                lastSentDeviceId = null
            }
            TransferState.reset()
            statusMessage = plan.message
            return
        }
        lastSentUris = readable
        lastSentDeviceId = deviceId
        lastSentPreviews = readable.mapIndexed { idx, _ -> QueuedFilePreview("File ${idx + 1}", -1L) }
        TransferState.reset()
        val started = TransferService.startTransfer(this, deviceId, readable)
        pendingUris = emptyList()
        inPairingScreen = false
        if (!started) {
            val abort = ShareStartGuard.onStartFailure()
            lastSentUris = emptyList()
            lastSentPreviews = emptyList()
            lastSentDeviceId = null
            TransferState.reset()
            statusMessage = abort.message
            return
        }
        if (skipped > 0) {
            statusMessage = ShareStartGuard.MSG_UNREADABLE_SOME_SHARED_FILES
        }
        lifecycleScope.launch(Dispatchers.IO) {
            val resolved = readable.mapIndexed { idx, uri ->
                resolveLightPreview(uri, idx)
            }
            withContext(Dispatchers.Main) {
                lastSentPreviews = resolved
            }
        }
    }

    private fun resolveLightPreview(uri: Uri, idx: Int): QueuedFilePreview {
        var name: String? = null
        var size = -1L
        runCatching {
            contentResolver.query(
                uri,
                arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE),
                null,
                null,
                null,
            )?.use { c ->
                if (c.moveToFirst()) {
                    val ni = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    if (ni >= 0 && !c.isNull(ni)) name = c.getString(ni)
                    val si = c.getColumnIndex(OpenableColumns.SIZE)
                    if (si >= 0 && !c.isNull(si)) size = c.getLong(si)
                }
            }
        }
        return QueuedFilePreview(
            name = name?.takeIf { it.isNotBlank() } ?: uri.lastPathSegment ?: "File ${idx + 1}",
            size = size,
        )
    }

    private fun appVersionName(): String = runCatching {
        packageManager.getPackageInfo(packageName, 0).versionName ?: "0.1.0"
    }.getOrDefault("0.1.0")

    @OptIn(ExperimentalMaterial3Api::class)
    @Composable
    private fun CircleDropApp() {
        val tx by TransferState.status.collectAsState()
        val inbox by PhoneInboxRuntime.state.collectAsState()
        val livePeers by PhoneInboxRuntime.peersFlow.collectAsState()
        val ctx = LocalContext.current
        val haptics = LocalHapticFeedback.current
        val scope = rememberCoroutineScope()
        val homeListState = rememberLazyListState()
        val historyListState = rememberLazyListState()
        val settingsListState = rememberLazyListState()

        LaunchedEffect(livePeers, pairedDevices) {
            if (livePeers.isNotEmpty()) {
                applyLivePeers(livePeers)
            }
        }

        var receiveEnabled by remember { mutableStateOf(store.isReceiveEnabled()) }
        var showOwnPin by remember { mutableStateOf(false) }

        val inSendingFocus = tx !is TransferStatus.Idle
        val showTabBar = !inSendingFocus && !inPairingScreen

        // Haptic feedback + immediate local state sync when receiver removed this phone.
        LaunchedEffect(tx) {
            when (val cur = tx) {
                is TransferStatus.Completed -> haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                is TransferStatus.Failed -> {
                    if (cur.removedByReceiver) {
                        cur.deviceId?.let { id ->
                            onlineDeviceIds = onlineDeviceIds - id
                            checkingDeviceIds = checkingDeviceIds - id
                            if (selectedDeviceId == id) {
                                selectedDeviceId = null
                                userPickedDevice = false
                            }
                        }
                        refreshPairedState()
                        applyLivePeers(PhoneInboxRuntime.knownPeers())
                        PhoneInboxRuntime.triggerAnnounceNow()
                    }
                    haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                    delay(90)
                    haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                }
                else -> {}
            }
        }

        BackHandler(enabled = inPairingScreen || (inSendingFocus && tx !is TransferStatus.Running)) {
            if (inPairingScreen) {
                activeOutgoingPair?.let { cancelOutgoingPair(it) }
                pendingPairing = null
                pairingInlineError = null
                inPairingScreen = false
            } else {
                TransferState.reset()
            }
        }

        val dur = animDurationMs(ctx, 220)
        val screenKey = when {
            inSendingFocus -> "sending"
            inPairingScreen -> "pairing"
            activeTab == AppTab.History -> "history"
            activeTab == AppTab.Settings -> "settings"
            else -> "home"
        }

        Column(modifier = Modifier.fillMaxSize()) {
            AnimatedContent(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f),
                targetState = screenKey,
                transitionSpec = {
                    (fadeIn(tween(dur)) + slideInVertically(tween(dur)) { (8 * resources.displayMetrics.density).toInt() }) togetherWith
                        (fadeOut(tween(dur / 2)) + slideOutVertically(tween(dur / 2)) { -(6 * resources.displayMetrics.density).toInt() })
                },
                label = "screenTransition",
            ) { key ->
                when (key) {
                    "sending" -> SendingFocusScreen(tx = tx)
                    "pairing" -> PairingFocusScreen()
                    "history" -> HistoryScreen(
                        entries = inbox.history,
                        listState = historyListState,
                    )
                    "settings" -> SettingsScreen(
                        inbox = inbox,
                        receiveEnabled = receiveEnabled,
                        showOwnPin = showOwnPin,
                        listState = settingsListState,
                        onToggleReceive = { enabled ->
                            receiveEnabled = enabled
                            store.setReceiveEnabled(enabled)
                            if (enabled && ensureLocalNetworkPermission()) {
                                PhoneInboxRuntime.startIfNeeded(this@MainActivity, store)
                                startLiveOnlineLoop()
                            } else {
                                PhoneInboxRuntime.stopAll()
                            }
                        },
                        onToggleShowPin = { showOwnPin = !showOwnPin },
                        onRequestEditName = { showEditNameDialog = true },
                        onRequestRegeneratePin = { showRegenPinConfirm = true },
                    )
                    else -> HomeScreen(
                        inbox = inbox,
                        receiveEnabled = receiveEnabled,
                        listState = homeListState,
                        onToggleReceive = { enabled ->
                            receiveEnabled = enabled
                            store.setReceiveEnabled(enabled)
                            if (enabled && ensureLocalNetworkPermission()) {
                                PhoneInboxRuntime.startIfNeeded(this@MainActivity, store)
                                startLiveOnlineLoop()
                            } else {
                                PhoneInboxRuntime.stopAll()
                            }
                        },
                        onOpenPairing = {
                            pairingInlineError = null
                            pendingPairing = null
                            inPairingScreen = true
                            discoverDevices()
                        },
                    )
                }
            }

            if (showTabBar) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(CircleDropColors.Canvas)
                        .navigationBarsPadding()
                        .padding(top = 6.dp),
                ) {
                    if (activeTab == AppTab.Home) {
                        AnimatedVisibility(
                            visible = inbox.currentReceive != null,
                            enter = fadeIn(tween(150)) + expandVertically(tween(150)),
                            exit = fadeOut(tween(120)) + shrinkVertically(tween(120)),
                        ) {
                            inbox.currentReceive?.let { p ->
                                val frac = if (p.bytesTotal > 0) (p.bytesSent.toFloat() / p.bytesTotal.toFloat()).coerceIn(0f, 1f) else 0f
                                val pct = (frac * 100f).toInt()
                                val countPrefix = if (p.filesTotal > 1) "${p.filesDone}/${p.filesTotal} · " else ""
                                Column(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(
                                            start = CircleDropSpacing.ScreenHorizontal,
                                            end = CircleDropSpacing.ScreenHorizontal,
                                            bottom = 8.dp,
                                        )
                                        .clip(CircleDropShapes.Card)
                                        .background(CircleDropColors.Surface1)
                                        .border(1.dp, CircleDropColors.Border, CircleDropShapes.Card)
                                        .padding(horizontal = 14.dp, vertical = 10.dp),
                                    verticalArrangement = Arrangement.spacedBy(6.dp),
                                ) {
                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                    ) {
                                        Icon(
                                            imageVector = CircleDropIcons.Download,
                                            contentDescription = null,
                                            tint = CircleDropColors.Online,
                                            modifier = Modifier.size(16.dp),
                                        )
                                        Text(
                                            text = "Receiving ${countPrefix}${p.currentFile}",
                                            style = CircleDropType.Secondary.copy(color = CircleDropColors.TextPrimary),
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                            modifier = Modifier.weight(1f),
                                        )
                                        Text(
                                            text = "$pct%",
                                            style = CircleDropType.MonoDetail.copy(
                                                color = CircleDropColors.Online,
                                                fontWeight = FontWeight.Medium,
                                            ),
                                        )
                                    }
                                    ThinProgressBar(progress = frac)
                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        horizontalArrangement = Arrangement.SpaceBetween,
                                        verticalAlignment = Alignment.CenterVertically,
                                    ) {
                                        Text(
                                            text = if (p.bytesTotal > 0) {
                                                "${Protocol.formatBytes(p.bytesSent)} / ${Protocol.formatBytes(p.bytesTotal)}"
                                            } else {
                                                Protocol.formatBytes(p.bytesSent)
                                            },
                                            style = CircleDropType.Tertiary.copy(fontSize = 11.sp),
                                        )
                                        if (p.bytesPerSec > 0.0) {
                                            Text(
                                                text = Protocol.formatSpeedMbPerSec(p.bytesPerSec),
                                                style = CircleDropType.Tertiary.copy(fontSize = 11.sp),
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }

                    if (activeTab == AppTab.Home && pairedDevices.isNotEmpty()) {
                        val selected = pairedDevices.firstOrNull { it.id == selectedDeviceId }
                        val selOnline = selected != null && selected.id in onlineDeviceIds
                        val selChecking = selected != null && !selOnline && selected.id in checkingDeviceIds
                        val btnText = when {
                            selected == null && pendingUris.isNotEmpty() -> "Select a device"
                            selected == null -> "Pick files"
                            selOnline -> "Send to ${selected.alias}"
                            selChecking -> "Checking ${selected.alias}..."
                            else -> "${selected.alias} is offline"
                        }
                        val btnEnabled = when {
                            selected == null -> pendingUris.isEmpty()
                            selOnline -> true
                            else -> false
                        }
                        PrimaryPillButton(
                            text = btnText,
                            enabled = btnEnabled,
                            onClick = {
                                if (pendingUris.isNotEmpty() && selected != null) {
                                    maybeSendOrPrompt(selected.id)
                                } else {
                                    pendingPickTargetId = selected?.id
                                    pendingPickForAny = selected == null
                                    pickFilesLauncher.launch(arrayOf("*/*"))
                                }
                            },
                            modifier = Modifier.padding(
                                horizontal = CircleDropSpacing.ScreenHorizontal,
                                vertical = 4.dp,
                            ),
                        )
                        if (selected != null && pendingUris.isEmpty()) {
                            Spacer(Modifier.height(4.dp))
                            SecondaryPillButton(
                                text = if (clipboardBusy) "Sending clipboard..." else "Send clipboard",
                                enabled = selOnline && !clipboardBusy,
                                onClick = { sendClipboardTo(selected) },
                                modifier = Modifier.padding(
                                    horizontal = CircleDropSpacing.ScreenHorizontal,
                                ),
                            )
                        }
                    }

                    FloatingTabBar(
                        activeTab = activeTab,
                        onSelect = { tab ->
                            if (tab == activeTab) {
                                scope.launch {
                                    val st = when (tab) {
                                        AppTab.Home -> homeListState
                                        AppTab.History -> historyListState
                                        AppTab.Settings -> settingsListState
                                    }
                                    st.animateScrollToItem(0)
                                }
                            } else {
                                activeTab = tab
                            }
                        },
                    )
                }
            }
        }

        // Long-press device action sheet (Details + Forget device; Rename omitted as not persisted).
        deviceSheetTarget?.let { target ->
            ModalBottomSheet(
                onDismissRequest = { deviceSheetTarget = null },
                sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
                containerColor = CircleDropColors.Surface1,
                contentColor = CircleDropColors.TextPrimary,
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 20.dp)
                        .padding(bottom = 28.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(target.alias, style = CircleDropType.ScreenTitle)
                    Text(
                        if (target.id in onlineDeviceIds) "Ready to receive" else "Offline",
                        style = CircleDropType.Secondary,
                    )
                    Spacer(Modifier.height(8.dp))
                    GroupedCard(surfaceColor = CircleDropColors.Surface2) {
                        val isFav = DeviceSelection.isFavorite(target, favoriteFp)
                        SheetActionRow(if (isFav) "Remove favorite" else "Make favorite") {
                            val nextFav = if (isFav) null else target.fingerprint
                            store.setFavoriteFingerprint(nextFav)
                            favoriteFp = store.getFavoriteFingerprint()
                            deviceSheetTarget = null
                            if (!userPickedDevice) applyDefaultSelectionIfNeeded()
                        }
                        HairlineDivider()
                        SheetActionRow("Details") {
                            deviceSheetTarget = null
                            detailsDialogTarget = target
                        }
                        HairlineDivider()
                        SheetActionRow("Forget device", destructive = true) {
                            deviceSheetTarget = null
                            forgetConfirmTarget = target
                        }
                    }
                }
            }
        }

        detailsDialogTarget?.let { target ->
            AlertDialog(
                onDismissRequest = { detailsDialogTarget = null },
                containerColor = CircleDropColors.Surface1,
                titleContentColor = CircleDropColors.TextPrimary,
                textContentColor = CircleDropColors.TextSecondary,
                title = { Text(target.alias, style = CircleDropType.ScreenTitle) },
                text = {
                    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        DetailItem("Last address", "${target.ip}:${target.port}")
                        DetailItem("Fingerprint", TlsPinning.first8(target.fingerprint))
                        DetailItem("Full SHA-256", target.fingerprint.chunked(16).joinToString("\n"))
                    }
                },
                confirmButton = {
                    TextButton(onClick = { detailsDialogTarget = null }) {
                        Text("Close", color = CircleDropColors.TextPrimary)
                    }
                },
            )
        }

        forgetConfirmTarget?.let { target ->
            AlertDialog(
                onDismissRequest = { forgetConfirmTarget = null },
                containerColor = CircleDropColors.Surface1,
                titleContentColor = CircleDropColors.TextPrimary,
                textContentColor = CircleDropColors.TextSecondary,
                title = { Text("Forget ${target.alias}?", style = CircleDropType.ScreenTitle) },
                text = {
                    Text(
                        "This removes ${target.alias} and its saved PIN from this phone. It does not block a sender that still knows this phone's PIN. To revoke access, regenerate the PIN in Settings.",
                        style = CircleDropType.Body.copy(color = CircleDropColors.TextSecondary, fontSize = 14.sp),
                    )
                },
                confirmButton = {
                    TextButton(onClick = {
                        store.forgetDevice(target.id)
                        onlineDeviceIds = onlineDeviceIds - target.id
                        checkingDeviceIds = checkingDeviceIds - target.id
                        refreshPairedState()
                        applyLivePeers(PhoneInboxRuntime.knownPeers())
                        PhoneInboxRuntime.triggerAnnounceNow()
                        // Direct pinned probe ensures a live forgotten device reappears on the very first scan.
                        lifecycleScope.launch {
                            val live = DiscoveryClient.probePeerForPairing(
                                ip = target.ip,
                                port = target.port,
                                fingerprint = target.fingerprint,
                                fallbackAlias = target.alias,
                                timeoutMs = 1200,
                            )
                            if (live != null) {
                                PhoneInboxRuntime.recordLivePeer(live, "forget-probe")
                                applyLivePeers(PhoneInboxRuntime.knownPeers())
                            }
                        }
                        forgetConfirmTarget = null
                        fingerprintWarning = null
                    }) {
                        Text("Forget", color = CircleDropColors.Destructive)
                    }
                },
                dismissButton = {
                    TextButton(onClick = { forgetConfirmTarget = null }) {
                        Text("Cancel", color = CircleDropColors.TextSecondary)
                    }
                },
            )
        }

        // Edit device name dialog.
        if (showEditNameDialog) {
            var draft by remember { mutableStateOf(ownDeviceName.ifBlank { store.getDeviceName() }) }
            var nameError by remember { mutableStateOf<String?>(null) }
            AlertDialog(
                onDismissRequest = { showEditNameDialog = false },
                containerColor = CircleDropColors.Surface1,
                titleContentColor = CircleDropColors.TextPrimary,
                textContentColor = CircleDropColors.TextSecondary,
                title = { Text("Device name", style = CircleDropType.ScreenTitle) },
                text = {
                    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Text(
                            "Shown to laptops and TVs when discovering or pairing with this phone.",
                            style = CircleDropType.Secondary,
                        )
                        OutlinedTextField(
                            value = draft,
                            onValueChange = {
                                draft = it.take(32)
                                nameError = null
                            },
                            singleLine = true,
                            textStyle = CircleDropType.Body,
                            modifier = Modifier.fillMaxWidth(),
                            shape = CircleDropShapes.PinBox,
                            colors = OutlinedTextFieldDefaults.colors(
                                focusedBorderColor = CircleDropColors.TextPrimary,
                                unfocusedBorderColor = CircleDropColors.Border,
                                focusedContainerColor = CircleDropColors.Canvas,
                                unfocusedContainerColor = CircleDropColors.Canvas,
                                focusedTextColor = CircleDropColors.TextPrimary,
                                unfocusedTextColor = CircleDropColors.TextPrimary,
                            ),
                        )
                        nameError?.let {
                            Text(it, style = CircleDropType.Secondary.copy(color = CircleDropColors.Destructive))
                        }
                    }
                },
                confirmButton = {
                    TextButton(onClick = {
                        val saved = store.setDeviceName(draft)
                        if (saved == null) {
                            nameError = "Enter a name between 1 and 32 characters."
                        } else {
                            ownDeviceName = saved
                            PhoneInboxRuntime.triggerAnnounceNow()
                            showEditNameDialog = false
                        }
                    }) {
                        Text("Save", color = CircleDropColors.TextPrimary)
                    }
                },
                dismissButton = {
                    TextButton(onClick = { showEditNameDialog = false }) {
                        Text("Cancel", color = CircleDropColors.TextSecondary)
                    }
                },
            )
        }

        // Incoming two-way accept pairing request dialog.
        inbox.pendingPairRequest?.let { req ->
            var remainingSec by remember(req.pairId) {
                mutableStateOf(((req.expiresAtMs - System.currentTimeMillis()) / 1000L).coerceAtLeast(0L).toInt())
            }
            LaunchedEffect(req.pairId) {
                while (remainingSec > 0) {
                    delay(1000L)
                    remainingSec = ((req.expiresAtMs - System.currentTimeMillis()) / 1000L).coerceAtLeast(0L).toInt()
                }
            }
            AlertDialog(
                onDismissRequest = { PhoneInboxRuntime.rejectPendingPair(req.pairId) },
                containerColor = CircleDropColors.Surface1,
                titleContentColor = CircleDropColors.TextPrimary,
                textContentColor = CircleDropColors.TextSecondary,
                title = { Text("Pairing request", style = CircleDropType.ScreenTitle) },
                text = {
                    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        Text(
                            "${req.senderAlias} wants to pair with this phone.",
                            style = CircleDropType.Body.copy(color = CircleDropColors.TextPrimary),
                        )
                        Text(
                            text = PairingManager.formatCompareCode(req.compareCode),
                            style = CircleDropType.MonoFingerprint.copy(fontSize = 26.sp),
                        )
                        Text(
                            "Device ID: ${TlsPinning.first8(req.senderFingerprint)} · Expires in ${remainingSec}s",
                            style = CircleDropType.MonoDetail.copy(color = CircleDropColors.TextSecondary),
                        )
                        Text(
                            "Only tap Accept if the exact same code appears on ${req.senderAlias}.",
                            style = CircleDropType.Secondary,
                        )
                    }
                },
                confirmButton = {
                    TextButton(onClick = { PhoneInboxRuntime.acceptPendingPair(req.pairId) }) {
                        Text("Accept", color = CircleDropColors.TextPrimary)
                    }
                },
                dismissButton = {
                    TextButton(onClick = { PhoneInboxRuntime.rejectPendingPair(req.pairId) }) {
                        Text("Reject", color = CircleDropColors.TextSecondary)
                    }
                },
            )
        }

        // Forget trusted sender confirmation dialog (warns about global PIN regeneration).
        forgetTrustedTarget?.let { target ->
            AlertDialog(
                onDismissRequest = { forgetTrustedTarget = null },
                containerColor = CircleDropColors.Surface1,
                titleContentColor = CircleDropColors.TextPrimary,
                textContentColor = CircleDropColors.TextSecondary,
                title = { Text("Forget ${target.alias}?", style = CircleDropType.ScreenTitle) },
                text = {
                    Text(
                        "This removes trust and blocks ${target.alias}'s certificate even if it knows a PIN. This phone's global PIN will also regenerate immediately.\n\nOther mutual TLS trusted devices stay connected. PIN-fallback devices (such as official LocalSend) must enter the new PIN once.",
                        style = CircleDropType.Body.copy(color = CircleDropColors.TextSecondary, fontSize = 14.sp),
                    )
                },
                confirmButton = {
                    TextButton(onClick = {
                        PhoneInboxRuntime.forgetTrustedSender(store, target.fingerprint)
                        showOwnPin = true
                        forgetTrustedTarget = null
                    }) {
                        Text("Forget", color = CircleDropColors.Destructive)
                    }
                },
                dismissButton = {
                    TextButton(onClick = { forgetTrustedTarget = null }) {
                        Text("Cancel", color = CircleDropColors.TextSecondary)
                    }
                },
            )
        }

        // Reset corrupt blocklist confirmation dialog.
        if (showResetBlocklistConfirm) {
            AlertDialog(
                onDismissRequest = { showResetBlocklistConfirm = false },
                containerColor = CircleDropColors.Surface1,
                titleContentColor = CircleDropColors.TextPrimary,
                textContentColor = CircleDropColors.TextSecondary,
                title = { Text("Reset damaged blocklist?", style = CircleDropType.ScreenTitle) },
                text = {
                    Text(
                        "This clears only the damaged blocked-device list and regenerates your receiver PIN. Trusted devices, paired devices, and History are preserved.",
                        style = CircleDropType.Body.copy(color = CircleDropColors.TextSecondary, fontSize = 14.sp),
                    )
                },
                confirmButton = {
                    TextButton(onClick = {
                        val next = store.resetCorruptBlocklistAndRegenPin()
                        PhoneInboxRuntime.refreshPin(next)
                        showResetBlocklistConfirm = false
                        android.widget.Toast.makeText(this@MainActivity, "Blocklist reset and PIN regenerated", android.widget.Toast.LENGTH_SHORT).show()
                    }) {
                        Text("Reset & regenerate PIN", color = CircleDropColors.Destructive)
                    }
                },
                dismissButton = {
                    TextButton(onClick = { showResetBlocklistConfirm = false }) {
                        Text("Cancel", color = CircleDropColors.TextSecondary)
                    }
                },
            )
        }

        // Regenerate PIN confirmation dialog.
        if (showRegenPinConfirm) {
            AlertDialog(
                onDismissRequest = { showRegenPinConfirm = false },
                containerColor = CircleDropColors.Surface1,
                titleContentColor = CircleDropColors.TextPrimary,
                textContentColor = CircleDropColors.TextSecondary,
                title = { Text("Regenerate PIN?", style = CircleDropType.ScreenTitle) },
                text = {
                    Text(
                        "Mutual TLS trusted devices are unaffected. PIN-fallback devices (such as official LocalSend) must enter the new PIN once before sending to this phone.",
                        style = CircleDropType.Body.copy(color = CircleDropColors.TextSecondary, fontSize = 14.sp),
                    )
                },
                confirmButton = {
                    TextButton(onClick = {
                        val next = store.regenerateOwnPin()
                        PhoneInboxRuntime.refreshPin(next)
                        showOwnPin = true
                        showRegenPinConfirm = false
                    }) {
                        Text("Regenerate", color = CircleDropColors.Destructive)
                    }
                },
                dismissButton = {
                    TextButton(onClick = { showRegenPinConfirm = false }) {
                        Text("Cancel", color = CircleDropColors.TextSecondary)
                    }
                },
            )
        }

        // Saved-PIN prompt when re-entering PIN during send flow.
        pinPromptDeviceId?.let { targetId ->
            val targetDevice = pairedDevices.firstOrNull { it.id == targetId }
            var pinInput by remember(targetId) { mutableStateOf("") }
            AlertDialog(
                onDismissRequest = { pinPromptDeviceId = null },
                containerColor = CircleDropColors.Surface1,
                titleContentColor = CircleDropColors.TextPrimary,
                textContentColor = CircleDropColors.TextSecondary,
                title = { Text("Enter PIN", style = CircleDropType.ScreenTitle) },
                text = {
                    Column(verticalArrangement = Arrangement.spacedBy(14.dp)) {
                        Text(
                            pinDialogMessage ?: "Enter the 6-digit PIN shown on ${targetDevice?.alias ?: "device"}.",
                            style = CircleDropType.Body.copy(color = CircleDropColors.TextSecondary, fontSize = 14.sp),
                        )
                        PinBoxes(value = pinInput, onValueChange = { pinInput = it })
                    }
                },
                confirmButton = {
                    TextButton(
                        enabled = pinInput.length == 6,
                        onClick = {
                            store.savePin(targetId, pinInput)
                            refreshPairedState()
                            pinPromptDeviceId = null
                            if (pendingUris.isNotEmpty()) startPendingTransfer(targetId)
                        },
                    ) {
                        Text(
                            "Save and send",
                            color = if (pinInput.length == 6) CircleDropColors.TextPrimary else CircleDropColors.TextTertiary,
                        )
                    }
                },
                dismissButton = {
                    TextButton(onClick = { pinPromptDeviceId = null }) {
                        Text("Cancel", color = CircleDropColors.TextSecondary)
                    }
                },
            )
        }

        if (showClearHistoryConfirm) {
            AlertDialog(
                onDismissRequest = { showClearHistoryConfirm = false },
                containerColor = CircleDropColors.Surface1,
                titleContentColor = CircleDropColors.TextPrimary,
                textContentColor = CircleDropColors.TextSecondary,
                title = { Text("Clear history?", style = CircleDropType.ScreenTitle) },
                text = { Text("This removes the local transfer history list only. Your saved files stay on your phone.", style = CircleDropType.Body) },
                dismissButton = { TextButton(onClick = { showClearHistoryConfirm = false }) { Text("Cancel", color = CircleDropColors.TextSecondary) } },
                confirmButton = {
                    TextButton(onClick = {
                        store.clearHistory()
                        historyUiCache.clear()
                        PhoneInboxRuntime.refreshHistory(store)
                        showClearHistoryConfirm = false
                    }) { Text("Clear", color = CircleDropColors.Destructive) }
                },
            )
        }
    }

    @Composable
    private fun HomeScreen(
        inbox: PhoneInboxSnapshot,
        receiveEnabled: Boolean,
        listState: androidx.compose.foundation.lazy.LazyListState,
        onToggleReceive: (Boolean) -> Unit,
        onOpenPairing: () -> Unit,
    ) {
        val compactHeader by remember {
            derivedStateOf { listState.firstVisibleItemIndex > 0 || listState.firstVisibleItemScrollOffset > 72 }
        }
        val onlineCount = pairedDevices.count { it.id in onlineDeviceIds }
        val activeFpWarn = fingerprintWarning

        Column(
            modifier = Modifier
                .fillMaxSize()
                .statusBarsPadding(),
        ) {
            // Compact sticky wordmark bar (shrinks/switches calmly on scroll).
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = CircleDropSpacing.ScreenHorizontal, vertical = 14.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Icon(
                    imageVector = CircleDropIcons.BrandMark,
                    contentDescription = null,
                    tint = CircleDropColors.TextPrimary,
                    modifier = Modifier.size(20.dp),
                )
                Text(
                    text = if (compactHeader) "Send files" else "CircleDrop",
                    style = CircleDropType.DeviceName,
                )
            }

            LazyColumn(
                state = listState,
                modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(
                    start = CircleDropSpacing.ScreenHorizontal,
                    end = CircleDropSpacing.ScreenHorizontal,
                    top = 4.dp,
                    bottom = 24.dp,
                ),
                verticalArrangement = Arrangement.spacedBy(CircleDropSpacing.Section),
            ) {
                item {
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text("Send files", style = CircleDropType.DisplayTitle)
                        Text("To your paired devices", style = CircleDropType.Body.copy(color = CircleDropColors.TextSecondary))
                    }
                }

                if (localNetworkDenied) {
                    item {
                        ErrorBanner(
                            message = com.dropit.core.LocalNetworkPermissionGate.DENIED_MESSAGE,
                            isWarning = true,
                            actionLabel = if (localNetworkPrompted) "Open settings" else "Grant permission",
                            onAction = {
                                if (localNetworkPrompted && !shouldShowRequestPermissionRationale(PERMISSION_LOCAL_NETWORK)) {
                                    openAppSettings()
                                } else {
                                    localNetworkPrompted = true
                                    localNetworkPermLauncher.launch(PERMISSION_LOCAL_NETWORK)
                                }
                            },
                        )
                    }
                }

                if (activeFpWarn != null) {
                    item {
                        ErrorBanner(
                            message = activeFpWarn.second,
                            isWarning = false,
                            actionLabel = "Forget device",
                            onAction = {
                                pairedDevices.firstOrNull { it.id == activeFpWarn.first }?.let {
                                    forgetConfirmTarget = it
                                }
                            },
                        )
                    }
                }

                if (pendingUris.isNotEmpty()) {
                    item {
                        GroupedCard(surfaceColor = CircleDropColors.Surface2) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(16.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(12.dp),
                            ) {
                                Icon(
                                    imageVector = CircleDropIcons.File,
                                    contentDescription = null,
                                    tint = CircleDropColors.TextPrimary,
                                    modifier = Modifier.size(20.dp),
                                )
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        "${pendingUris.size} item(s) ready to send",
                                        style = CircleDropType.DeviceName.copy(fontSize = 15.sp),
                                    )
                                    Text("Select a device below.", style = CircleDropType.Secondary)
                                }
                            }
                        }
                    }
                }

                if (pairedDevices.isEmpty()) {
                    item {
                        EmptyState(
                            title = "No devices yet",
                            subtitle = "Pair your laptop or TV once on Wi-Fi to start sending files.",
                            actionLabel = "Pair your first device",
                            onAction = onOpenPairing,
                        )
                    }
                } else {
                    item {
                        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                            SectionLabel(
                                text = "My devices",
                                trailing = if (onlineCount > 0) "$onlineCount online" else null,
                            )
                            GroupedCard {
                                val sortedDevices = DeviceSelection.sortDevices(pairedDevices, onlineDeviceIds, favoriteFp)
                                sortedDevices.forEachIndexed { idx, device ->
                                    val isOnline = device.id in onlineDeviceIds
                                    val isChecking = !isOnline && device.id in checkingDeviceIds
                                    DeviceRow(
                                        alias = device.alias,
                                        statusText = when {
                                            isOnline -> "Ready to receive"
                                            isChecking -> "Checking..."
                                            else -> "Offline"
                                        },
                                        online = isOnline,
                                        selected = selectedDeviceId == device.id,
                                        onClick = {
                                            selectedDeviceId = device.id
                                            userPickedDevice = true
                                        },
                                        onLongClick = { deviceSheetTarget = device },
                                        onMoreClick = { deviceSheetTarget = device },
                                    )
                                    if (idx < sortedDevices.lastIndex) HairlineDivider(insetStart = true)
                                }
                            }
                            Spacer(Modifier.height(2.dp))
                            SecondaryPillButton(
                                text = "Pair new device",
                                onClick = onOpenPairing,
                            )
                        }
                    }
                }

                // Clear, compact Receive files status & toggle without PIN clutter on Home.
                item {
                    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        SectionLabel("Receive")
                        GroupedCard {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .heightIn(min = 68.dp)
                                    .padding(horizontal = 16.dp, vertical = 12.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(12.dp),
                            ) {
                                Box(
                                    modifier = Modifier
                                        .size(CircleDropSpacing.IconBoxSize)
                                        .clip(CircleDropShapes.IconBox)
                                        .background(CircleDropColors.Surface2)
                                        .border(1.dp, CircleDropColors.Border, CircleDropShapes.IconBox),
                                    contentAlignment = Alignment.Center,
                                ) {
                                    Icon(
                                        imageVector = CircleDropIcons.Download,
                                        contentDescription = null,
                                        tint = CircleDropColors.TextPrimary,
                                        modifier = Modifier.size(19.dp),
                                    )
                                }
                                Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                    Text("Receive files", style = CircleDropType.DeviceName.copy(fontSize = 16.sp))
                                    Row(
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                                    ) {
                                        if (receiveEnabled && inbox.running) {
                                            Box(
                                                modifier = Modifier
                                                    .size(7.dp)
                                                    .clip(CircleDropShapes.Pill)
                                                    .background(CircleDropColors.Online),
                                            )
                                        }
                                        Text(
                                            when {
                                                inbox.lastError != null -> "Unavailable"
                                                receiveEnabled && inbox.running -> "Ready to receive"
                                                receiveEnabled -> "Starting"
                                                else -> "Off"
                                            },
                                            style = CircleDropType.Secondary,
                                        )
                                    }
                                }
                                Switch(
                                    checked = receiveEnabled,
                                    onCheckedChange = onToggleReceive,
                                    colors = SwitchDefaults.colors(
                                        checkedThumbColor = CircleDropColors.Canvas,
                                        checkedTrackColor = CircleDropColors.Online,
                                        uncheckedThumbColor = CircleDropColors.TextSecondary,
                                        uncheckedTrackColor = CircleDropColors.Surface3,
                                        uncheckedBorderColor = CircleDropColors.Border,
                                    ),
                                )
                            }
                            inbox.lastError?.let { err ->
                                HairlineDivider()
                                Text(
                                    err,
                                    style = CircleDropType.Secondary.copy(color = CircleDropColors.Destructive),
                                    modifier = Modifier.padding(16.dp),
                                )
                            }
                        }
                    }
                }
            }
        }
    }

    @Composable
    private fun PairingFocusScreen() {
        val haptics = LocalHapticFeedback.current
        var showManual by remember { mutableStateOf(false) }
        var manualIp by remember { mutableStateOf("") }
        var pinInput by remember(pendingPairing?.fingerprint) { mutableStateOf("") }

        val target = pendingPairing

        Column(
            modifier = Modifier
                .fillMaxSize()
                .statusBarsPadding()
                .navigationBarsPadding()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = CircleDropSpacing.ScreenHorizontal, vertical = 14.dp),
            verticalArrangement = Arrangement.spacedBy(24.dp),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Box(
                    modifier = Modifier
                        .size(CircleDropSpacing.MinTouchTarget)
                        .clip(CircleDropShapes.Pill)
                        .clickable {
                            activeOutgoingPair?.let { cancelOutgoingPair(it) }
                            pendingPairing = null
                            pairingInlineError = null
                            inPairingScreen = false
                        }
                        .semantics { contentDescription = "Back" },
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = CircleDropIcons.ArrowBack,
                        contentDescription = null,
                        tint = CircleDropColors.TextPrimary,
                        modifier = Modifier.size(22.dp),
                    )
                }
                Text("Pair device", style = CircleDropType.ScreenTitle)
            }

            val acceptPair = activeOutgoingPair
            if (acceptPair != null) {
                // Two-way accept pairing compare-code screen.
                Column(verticalArrangement = Arrangement.spacedBy(20.dp)) {
                    GroupedCard {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(20.dp),
                            verticalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            Text(acceptPair.receiverAlias, style = CircleDropType.DeviceName)
                            Text(
                                text = PairingManager.formatCompareCode(acceptPair.compareCode),
                                style = CircleDropType.MonoFingerprint.copy(fontSize = 36.sp),
                            )
                            Text(
                                text = if (pairConfirmedLocally) {
                                    "Waiting for ${acceptPair.receiverAlias} to accept..."
                                } else {
                                    "Check this code matches ${acceptPair.receiverAlias}."
                                },
                                style = CircleDropType.Secondary,
                            )
                        }
                    }

                    PrimaryPillButton(
                        text = if (pairConfirmedLocally) "Waiting..." else "Codes match",
                        enabled = !pairConfirmedLocally,
                        onClick = { confirmOutgoingPair(acceptPair) },
                    )
                    SecondaryPillButton(
                        text = "Cancel",
                        onClick = { cancelOutgoingPair(acceptPair) },
                    )
                    Text(
                        text = "Use PIN instead",
                        style = CircleDropType.Secondary.copy(color = CircleDropColors.TextTertiary),
                        modifier = Modifier
                            .clip(CircleDropShapes.Card)
                            .clickable {
                                val ip = acceptPair.ip
                                val port = acceptPair.port
                                val alias = acceptPair.receiverAlias
                                val fp = acceptPair.receiverFingerprint
                                cancelOutgoingPair(acceptPair)
                                pendingPairing = PendingPairing(ip, port, alias, fp)
                            }
                            .padding(vertical = 8.dp),
                    )
                }
            } else if (target == null) {
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    SectionLabel(
                        text = "Found devices",
                        trailing = if (searching) "Searching" else null,
                    )
                    if (searching && discovered.isEmpty()) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                            modifier = Modifier.padding(vertical = 8.dp),
                        ) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(16.dp),
                                strokeWidth = 2.dp,
                                color = CircleDropColors.TextSecondary,
                                trackColor = CircleDropColors.Border,
                            )
                            Text("Searching local Wi-Fi...", style = CircleDropType.Secondary)
                        }
                    } else if (discovered.isNotEmpty()) {
                        GroupedCard {
                            discovered.forEachIndexed { idx, dev ->
                                DeviceRow(
                                    alias = dev.alias,
                                    statusText = "Ready to pair",
                                    online = true,
                                    onClick = { beginPairing(dev.ip, dev.port, dev.alias, dev.supportsAcceptPair) },
                                )
                                if (idx < discovered.lastIndex) HairlineDivider(insetStart = true)
                            }
                        }
                    } else {
                        Text(
                            statusMessage ?: "Open CircleDrop on your laptop or TV on the same Wi-Fi.",
                            style = CircleDropType.Secondary,
                        )
                    }

                    SecondaryPillButton(
                        text = if (searching) "Searching..." else "Search Wi-Fi",
                        enabled = !searching,
                        onClick = { discoverDevices() },
                    )
                }

                pairingInlineError?.let {
                    ErrorBanner(message = it)
                }

                // Manual IP kept secondary and collapsible so main pairing stays calm.
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text(
                        text = if (showManual) "Hide manual connection" else "Connect by IP address",
                        style = CircleDropType.Secondary.copy(color = CircleDropColors.TextTertiary),
                        modifier = Modifier
                            .clip(CircleDropShapes.Card)
                            .clickable { showManual = !showManual }
                            .padding(vertical = 8.dp),
                    )
                    AnimatedVisibility(visible = showManual) {
                        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                            OutlinedTextField(
                                value = manualIp,
                                onValueChange = { manualIp = it },
                                placeholder = { Text("192.168.1.25", style = CircleDropType.MonoDetail.copy(color = CircleDropColors.TextTertiary)) },
                                textStyle = CircleDropType.MonoDetail,
                                singleLine = true,
                                modifier = Modifier.fillMaxWidth(),
                                shape = CircleDropShapes.PinBox,
                                colors = OutlinedTextFieldDefaults.colors(
                                    focusedBorderColor = CircleDropColors.TextPrimary,
                                    unfocusedBorderColor = CircleDropColors.Border,
                                    focusedContainerColor = CircleDropColors.Surface1,
                                    unfocusedContainerColor = CircleDropColors.Surface1,
                                    focusedTextColor = CircleDropColors.TextPrimary,
                                    unfocusedTextColor = CircleDropColors.TextPrimary,
                                ),
                            )
                            SecondaryPillButton(
                                text = "Connect",
                                enabled = !searching && manualIp.isNotBlank(),
                                onClick = {
                                    val parsed = Protocol.parseManualEndpoint(manualIp)
                                    if (parsed == null) {
                                        pairingInlineError = "Enter a valid IPv4 address."
                                    } else {
                                        beginPairing(parsed.first, parsed.second, "CircleDrop Device")
                                    }
                                },
                            )
                        }
                    }
                }
            } else {
                // Selected device verification + 6-box PIN entry.
                Column(verticalArrangement = Arrangement.spacedBy(20.dp)) {
                    GroupedCard {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(20.dp),
                            verticalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            Text(target.alias, style = CircleDropType.DeviceName)
                            Text(
                                text = TlsPinning.first8(target.fingerprint),
                                style = CircleDropType.MonoFingerprint,
                            )
                            Text(
                                text = "Check this matches the code on the TV or laptop.",
                                style = CircleDropType.Secondary,
                            )
                        }
                    }

                    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        SectionLabel("Enter 6-digit PIN")
                        PinBoxes(
                            value = pinInput,
                            onValueChange = {
                                pinInput = it
                                pairingInlineError = null
                            },
                        )
                        pairingInlineError?.let {
                            Text(
                                text = it,
                                style = CircleDropType.Secondary.copy(color = CircleDropColors.Destructive),
                            )
                        }
                    }

                    PrimaryPillButton(
                        text = "Pair",
                        enabled = pinInput.length == 6,
                        onClick = {
                            val saved = store.saveDevice(target.ip, target.port, target.alias, target.fingerprint, pinInput)
                            refreshPairedState()
                            onlineDeviceIds = onlineDeviceIds + saved.id
                            discovered = discovered.filterNot { it.fingerprint == saved.fingerprint }
                            pendingPairing = null
                            inPairingScreen = false
                            haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                            if (pendingUris.isNotEmpty() && pairedDevices.size == 1) {
                                maybeSendOrPrompt(saved.id)
                            }
                        },
                    )

                    SecondaryPillButton(
                        text = "Choose a different device",
                        onClick = {
                            pendingPairing = null
                            pairingInlineError = null
                        },
                    )
                }
            }
        }
    }

    @Composable
    private fun SendingFocusScreen(tx: TransferStatus) {
        val ctx = LocalContext.current
        val targetDevice = pairedDevices.firstOrNull { it.id == (lastSentDeviceId ?: selectedDeviceId) }
        val deviceName = targetDevice?.alias ?: "device"
        var showErrorDetails by remember { mutableStateOf(false) }

        Column(
            modifier = Modifier
                .fillMaxSize()
                .statusBarsPadding()
                .navigationBarsPadding()
                .padding(horizontal = CircleDropSpacing.ScreenHorizontal, vertical = 14.dp),
            verticalArrangement = Arrangement.SpaceBetween,
        ) {
            Column(
                modifier = Modifier
                    .weight(1f)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(24.dp),
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    if (tx !is TransferStatus.Running) {
                        Box(
                            modifier = Modifier
                                .size(CircleDropSpacing.MinTouchTarget)
                                .clip(CircleDropShapes.Pill)
                                .clickable { TransferState.reset() }
                                .semantics { contentDescription = "Back" },
                            contentAlignment = Alignment.Center,
                        ) {
                            Icon(
                                imageVector = CircleDropIcons.ArrowBack,
                                contentDescription = null,
                                tint = CircleDropColors.TextPrimary,
                                modifier = Modifier.size(22.dp),
                            )
                        }
                    }
                    Column {
                        Text(deviceName, style = CircleDropType.ScreenTitle)
                        val subtitle = when (tx) {
                            is TransferStatus.Running -> if (tx.filesTotal == 1) "Sending 1 file" else "Sending ${tx.filesTotal} files"
                            is TransferStatus.Completed -> "Complete"
                            is TransferStatus.Cancelled -> "Cancelled"
                            is TransferStatus.Failed -> "Could not send"
                            TransferStatus.Idle -> ""
                        }
                        Text(subtitle, style = CircleDropType.Secondary)
                    }
                }

                when (tx) {
                    is TransferStatus.Running -> {
                        val rawFrac = if (tx.bytesTotal > 0) (tx.bytesSent.toFloat() / tx.bytesTotal.toFloat()).coerceIn(0f, 1f) else 0f
                        val animFrac by animateFloatAsState(
                            targetValue = rawFrac,
                            animationSpec = tween(animDurationMs(ctx, 200)),
                            label = "txProgress",
                        )
                        val pct = (rawFrac * 100f).toInt().coerceIn(0, 100)
                        val etaText = if (tx.bytesPerSec > 1.0 && tx.bytesTotal > tx.bytesSent) {
                            formatEtaSeconds(((tx.bytesTotal - tx.bytesSent) / tx.bytesPerSec).toLong())
                        } else {
                            "--"
                        }

                        Column(verticalArrangement = Arrangement.spacedBy(14.dp)) {
                            Text(
                                text = "$pct%",
                                style = CircleDropType.Percentage,
                                modifier = Modifier.semantics { contentDescription = "$pct percent complete" },
                            )
                            ThinProgressBar(progress = animFrac)
                        }

                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(24.dp),
                        ) {
                            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                Text("Speed", style = CircleDropType.Secondary)
                                Text(Protocol.formatSpeedMbPerSec(tx.bytesPerSec), style = CircleDropType.StatValue)
                            }
                            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                Text("Time left", style = CircleDropType.Secondary)
                                Text(etaText, style = CircleDropType.StatValue)
                            }
                        }

                        if (tx.filesTotal > 0) {
                            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                                SectionLabel("Files")
                                GroupedCard {
                                    if (tx.fileStates.isNotEmpty()) {
                                        tx.fileStates.forEachIndexed { idx, fs ->
                                            val rowState = when (fs.status) {
                                                com.dropit.core.OutgoingFileStatus.DONE -> FileRowState.DONE
                                                com.dropit.core.OutgoingFileStatus.SENDING -> FileRowState.ACTIVE
                                                com.dropit.core.OutgoingFileStatus.FAILED -> FileRowState.FAILED
                                                com.dropit.core.OutgoingFileStatus.WAITING -> FileRowState.WAITING
                                            }
                                            val filePct = if (rowState == FileRowState.ACTIVE && fs.size > 0L) {
                                                ((fs.bytesSent * 100L) / fs.size).toInt().coerceIn(0, 100)
                                            } else {
                                                null
                                            }
                                            val sizeLabel = if (fs.size >= 0L) Protocol.formatBytes(fs.size) else ""
                                            FileTransferRow(
                                                name = fs.fileName,
                                                sizeLabel = sizeLabel,
                                                state = rowState,
                                                activePercent = filePct,
                                            )
                                            if (idx < tx.fileStates.lastIndex) HairlineDivider(insetStart = true)
                                        }
                                    } else {
                                        // Pre-session placeholder before UploadClient emits stable per-file states.
                                        val count = maxOf(tx.filesTotal, lastSentPreviews.size)
                                        for (idx in 0 until count) {
                                            val p = lastSentPreviews.getOrNull(idx)
                                            val name = p?.name ?: "File ${idx + 1}"
                                            val sizeLabel = if (p != null && p.size >= 0) Protocol.formatBytes(p.size) else ""
                                            FileTransferRow(
                                                name = name,
                                                sizeLabel = sizeLabel,
                                                state = FileRowState.WAITING,
                                                activePercent = null,
                                            )
                                            if (idx < count - 1) HairlineDivider(insetStart = true)
                                        }
                                    }
                                }
                            }
                        }
                    }

                    is TransferStatus.Completed -> {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(top = 44.dp),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(14.dp),
                        ) {
                            Icon(
                                imageVector = CircleDropIcons.CheckCircle,
                                contentDescription = "Done",
                                tint = CircleDropColors.Online,
                                modifier = Modifier.size(56.dp),
                            )
                            Text("Sent to $deviceName", style = CircleDropType.ScreenTitle)
                            val word = if (tx.filesTotal == 1) "file" else "files"
                            Text(
                                "${tx.filesTotal} $word  ${Protocol.formatBytes(tx.bytesTotal)}",
                                style = CircleDropType.Secondary,
                            )
                            if (tx.skippedCount > 0) {
                                val skipWord = if (tx.skippedCount == 1) "file" else "files"
                                Text(
                                    "${tx.skippedCount} $skipWord could not be sent.",
                                    style = CircleDropType.Tertiary.copy(color = CircleDropColors.Warning),
                                )
                            }
                        }
                    }

                    is TransferStatus.Cancelled -> {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(top = 44.dp),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            Text("Transfer cancelled", style = CircleDropType.ScreenTitle)
                            Text(
                                if (tx.filesCompleted > 0 && tx.filesTotal > 0) {
                                    "${tx.filesCompleted} of ${tx.filesTotal} already sent."
                                } else {
                                    "Nothing was left incomplete."
                                },
                                style = CircleDropType.Secondary,
                            )
                        }
                    }

                    is TransferStatus.Failed -> {
                        Column(verticalArrangement = Arrangement.spacedBy(16.dp)) {
                            ErrorBanner(
                                message = tx.message,
                                isWarning = false,
                            )
                            Text(
                                text = if (showErrorDetails) "Hide details" else "Details",
                                style = CircleDropType.Secondary,
                                modifier = Modifier
                                    .clickable { showErrorDetails = !showErrorDetails }
                                    .padding(vertical = 6.dp),
                            )
                            if (showErrorDetails) {
                                GroupedCard {
                                    Column(
                                        modifier = Modifier.padding(16.dp),
                                        verticalArrangement = Arrangement.spacedBy(6.dp),
                                    ) {
                                        Text("Receiver: $deviceName", style = CircleDropType.MonoDetail)
                                        Text(tx.message, style = CircleDropType.MonoDetail.copy(color = CircleDropColors.TextSecondary))
                                    }
                                }
                            }
                        }
                    }

                    TransferStatus.Idle -> {}
                }
            }

            // Bottom focus-mode actions.
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 12.dp, bottom = 8.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                when (tx) {
                    is TransferStatus.Running -> {
                        SecondaryPillButton(
                            text = "Cancel",
                            destructive = true,
                            onClick = { TransferService.cancelTransfer(this@MainActivity) },
                        )
                    }
                    is TransferStatus.Completed -> {
                        PrimaryPillButton(
                            text = "Done",
                            onClick = { TransferState.reset() },
                        )
                        SecondaryPillButton(
                            text = "Send more",
                            onClick = {
                                TransferState.reset()
                                pendingPickTargetId = lastSentDeviceId ?: selectedDeviceId
                                pendingPickForAny = pendingPickTargetId == null
                                pickFilesLauncher.launch(arrayOf("*/*"))
                            },
                        )
                    }
                    is TransferStatus.Cancelled -> {
                        PrimaryPillButton(
                            text = "Done",
                            onClick = { TransferState.reset() },
                        )
                    }
                    is TransferStatus.Failed -> {
                        if (tx.removedByReceiver) {
                            PrimaryPillButton(
                                text = "Pair again",
                                onClick = {
                                    TransferState.reset()
                                    pairingInlineError = null
                                    pendingPairing = null
                                    inPairingScreen = true
                                    discoverDevices()
                                },
                            )
                        } else if (tx.needsPinRetry && tx.deviceId != null) {
                            PrimaryPillButton(
                                text = "Re-enter PIN",
                                onClick = {
                                    pinDialogMessage = tx.message
                                    pinPromptDeviceId = tx.deviceId
                                    if (pendingUris.isEmpty() && lastSentUris.isNotEmpty()) {
                                        pendingUris = lastSentUris
                                    }
                                    TransferState.reset()
                                },
                            )
                        } else if (lastSentUris.isNotEmpty() && lastSentDeviceId != null && !tx.fingerprintChanged) {
                            PrimaryPillButton(
                                text = "Try again",
                                onClick = {
                                    val targetId = lastSentDeviceId!!
                                    pendingUris = lastSentUris
                                    TransferState.reset()
                                    maybeSendOrPrompt(targetId)
                                },
                            )
                        }
                        SecondaryPillButton(
                            text = if (tx.removedByReceiver) "Done" else "Cancel",
                            onClick = { TransferState.reset() },
                        )
                    }
                    TransferStatus.Idle -> {}
                }
            }
        }
    }

    private fun openHistoryEntry(entry: com.dropit.core.HistoryEntry) {
        fun showOpenError(msg: String) {
            historyMessage = msg
            android.widget.Toast.makeText(this, msg, android.widget.Toast.LENGTH_SHORT).show()
        }

        val raw = entry.pathOrUri.trim()
        if (raw.isEmpty()) {
            showOpenError("File location is not available for ${entry.fileName}.")
            return
        }
        val uri = runCatching { Uri.parse(raw) }.getOrNull()
        if (uri == null || uri.scheme.isNullOrBlank()) {
            showOpenError("Could not open ${entry.fileName}. File link is invalid.")
            return
        }
        // Check readability first for content:// URIs so missing/expired files explain cleanly.
        if (uri.scheme == "content") {
            val probe = runCatching { contentResolver.openAssetFileDescriptor(uri, "r")?.close() }
            if (probe.isFailure) {
                val msg = when (probe.exceptionOrNull()) {
                    is SecurityException -> "Permission expired for ${entry.fileName}. Open it from your Files app."
                    is java.io.FileNotFoundException -> "${entry.fileName} was moved or deleted."
                    else -> "Could not access ${entry.fileName}."
                }
                showOpenError(msg)
                return
            }
        }
        val mime = com.dropit.core.TransferHistoryCodec.resolveMimeType(entry.fileName, entry.mimeType)
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, mime)
            clipData = android.content.ClipData.newRawUri(entry.fileName, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        try {
            historyMessage = null
            startActivity(intent)
        } catch (_: android.content.ActivityNotFoundException) {
            showOpenError("No app available to open ${entry.fileName}.")
        } catch (_: SecurityException) {
            showOpenError("Permission expired for ${entry.fileName}. Open it from your Files app.")
        } catch (_: Exception) {
            showOpenError("Could not open ${entry.fileName}.")
        }
    }

    @Composable
    private fun HistoryScreen(
        entries: List<com.dropit.core.HistoryEntry>,
        listState: androidx.compose.foundation.lazy.LazyListState,
    ) {
        val sections = historyUiCache.sectionsFor(entries, historyFilter)

        Column(
            modifier = Modifier
                .fillMaxSize()
                .statusBarsPadding(),
        ) {
            LazyColumn(
                state = listState,
                modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(
                    start = CircleDropSpacing.ScreenHorizontal,
                    end = CircleDropSpacing.ScreenHorizontal,
                    top = 20.dp,
                    bottom = 24.dp,
                ),
            ) {
                item(key = "hist-header", contentType = "history_header") {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text("History", style = CircleDropType.DisplayTitle)
                        if (entries.isNotEmpty()) {
                            TextButton(onClick = { showClearHistoryConfirm = true }) {
                                Text("Clear", color = CircleDropColors.TextSecondary)
                            }
                        }
                    }
                }

                item(key = "hist-filters", contentType = "history_filters") {
                    Row(
                        modifier = Modifier.padding(top = 20.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        listOf(
                            com.dropit.core.HistoryFilter.ALL to "All",
                            com.dropit.core.HistoryFilter.SENT to "Sent",
                            com.dropit.core.HistoryFilter.RECEIVED to "Received",
                        ).forEach { (f, label) ->
                            val selected = historyFilter == f
                            Box(
                                modifier = Modifier
                                    .clip(CircleDropShapes.Pill)
                                    .background(if (selected) CircleDropColors.TextPrimary else CircleDropColors.Surface1)
                                    .border(1.dp, if (selected) CircleDropColors.TextPrimary else CircleDropColors.Border, CircleDropShapes.Pill)
                                    .clickable { historyFilter = f }
                                    .padding(horizontal = 16.dp, vertical = 8.dp),
                            ) {
                                Text(
                                    label,
                                    style = CircleDropType.Secondary.copy(
                                        color = if (selected) CircleDropColors.Canvas else CircleDropColors.TextSecondary,
                                        fontWeight = if (selected) FontWeight.Medium else FontWeight.Normal,
                                    ),
                                )
                            }
                        }
                    }
                }

                historyMessage?.let { msg ->
                    item(key = "hist-msg", contentType = "history_msg") {
                        Box(modifier = Modifier.padding(top = 20.dp)) {
                            ErrorBanner(
                                message = msg,
                                isWarning = true,
                                actionLabel = "Dismiss",
                                onAction = { historyMessage = null },
                            )
                        }
                    }
                }

                if (sections.isEmpty()) {
                    item(key = "hist-empty", contentType = "history_empty") {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(top = 20.dp)
                                .padding(vertical = 48.dp),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Icon(
                                imageVector = CircleDropIcons.Clock,
                                contentDescription = null,
                                tint = CircleDropColors.TextTertiary,
                                modifier = Modifier.size(32.dp),
                            )
                            Text(
                                when (historyFilter) {
                                    com.dropit.core.HistoryFilter.SENT -> "No sent files yet"
                                    com.dropit.core.HistoryFilter.RECEIVED -> "No received files yet"
                                    com.dropit.core.HistoryFilter.ALL -> "No transfers yet"
                                },
                                style = CircleDropType.Body.copy(color = CircleDropColors.TextSecondary),
                            )
                            Text(
                                "Transfers stay stored locally on this phone.",
                                style = CircleDropType.Tertiary,
                            )
                        }
                    }
                } else {
                    sections.forEach { section ->
                        item(key = "hdr-${section.dayLabel}", contentType = "history_day_header") {
                            SectionLabel(
                                text = section.dayLabel,
                                trailing = section.countLabel,
                                modifier = Modifier.padding(top = 20.dp, bottom = 10.dp),
                            )
                        }
                        items(
                            items = section.rows,
                            key = { it.key },
                            contentType = { "history_row" },
                        ) { row ->
                            HistoryRowItem(
                                row = row,
                                onClick = { openHistoryEntry(row.entry) },
                            )
                        }
                    }
                }
            }
        }
    }

    @Composable
    private fun HistoryRowItem(
        row: HistoryRowModel,
        onClick: () -> Unit,
    ) {
        val r = CircleDropSpacing.CardRadius
        val shape = when {
            row.isFirstInGroup && row.isLastInGroup -> CircleDropShapes.Card
            row.isFirstInGroup -> RoundedCornerShape(topStart = r, topEnd = r)
            row.isLastInGroup -> RoundedCornerShape(bottomStart = r, bottomEnd = r)
            else -> RoundedCornerShape(0.dp)
        }
        val borderColor = CircleDropColors.Border
        val surfaceModifier = if (row.isFirstInGroup && row.isLastInGroup) {
            Modifier
                .fillMaxWidth()
                .clip(shape)
                .background(CircleDropColors.Surface1)
                .border(1.dp, borderColor, shape)
        } else {
            Modifier
                .fillMaxWidth()
                .clip(shape)
                .background(CircleDropColors.Surface1)
                .drawBehind {
                    val strokePx = 1.dp.toPx()
                    val half = strokePx / 2f
                    val radiusPx = r.toPx()
                    when {
                        row.isFirstInGroup -> {
                            val path = Path().apply {
                                moveTo(half, size.height)
                                lineTo(half, radiusPx)
                                quadraticTo(half, half, radiusPx, half)
                                lineTo(size.width - radiusPx, half)
                                quadraticTo(size.width - half, half, size.width - half, radiusPx)
                                lineTo(size.width - half, size.height)
                            }
                            drawPath(path, borderColor, style = Stroke(width = strokePx))
                        }
                        row.isLastInGroup -> {
                            val path = Path().apply {
                                moveTo(half, 0f)
                                lineTo(half, size.height - radiusPx)
                                quadraticTo(half, size.height - half, radiusPx, size.height - half)
                                lineTo(size.width - radiusPx, size.height - half)
                                quadraticTo(size.width - half, size.height - half, size.width - half, size.height - radiusPx)
                                lineTo(size.width - half, 0f)
                            }
                            drawPath(path, borderColor, style = Stroke(width = strokePx))
                        }
                        else -> {
                            drawLine(borderColor, Offset(half, 0f), Offset(half, size.height), strokeWidth = strokePx)
                            drawLine(borderColor, Offset(size.width - half, 0f), Offset(size.width - half, size.height), strokeWidth = strokePx)
                        }
                    }
                }
        }
        Column(modifier = surfaceModifier) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 64.dp)
                    .clickable(onClick = onClick)
                    .padding(horizontal = 16.dp, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Box(
                    modifier = Modifier
                        .size(36.dp)
                        .clip(CircleDropShapes.IconBox)
                        .background(CircleDropColors.Surface2)
                        .border(1.dp, CircleDropColors.Border, CircleDropShapes.IconBox),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = if (row.isSent) CircleDropIcons.File else CircleDropIcons.Download,
                        contentDescription = null,
                        tint = if (row.isSent) CircleDropColors.TextSecondary else CircleDropColors.Online,
                        modifier = Modifier.size(18.dp),
                    )
                }
                Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(
                        row.entry.fileName,
                        style = CircleDropType.Body.copy(fontSize = 15.sp),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        row.subtitle,
                        style = CircleDropType.Tertiary.copy(fontSize = 12.sp),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                Icon(
                    imageVector = CircleDropIcons.ChevronRight,
                    contentDescription = null,
                    tint = CircleDropColors.TextTertiary,
                    modifier = Modifier.size(16.dp),
                )
            }
            if (!row.isLastInGroup) HairlineDivider(insetStart = true)
        }
    }

    @Composable
    private fun SettingsScreen(
        inbox: PhoneInboxSnapshot,
        receiveEnabled: Boolean,
        showOwnPin: Boolean,
        listState: androidx.compose.foundation.lazy.LazyListState,
        onToggleReceive: (Boolean) -> Unit,
        onToggleShowPin: () -> Unit,
        onRequestEditName: () -> Unit,
        onRequestRegeneratePin: () -> Unit,
    ) {
        val displayName = ownDeviceName.ifBlank { store.getDeviceName() }
        val version = remember { appVersionName() }
        val ownFp = inbox.fingerprint.ifBlank { PhoneInboxRuntime.knownOwnFingerprint(this@MainActivity).orEmpty() }

        Column(
            modifier = Modifier
                .fillMaxSize()
                .statusBarsPadding(),
        ) {
            LazyColumn(
                state = listState,
                modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(
                    start = CircleDropSpacing.ScreenHorizontal,
                    end = CircleDropSpacing.ScreenHorizontal,
                    top = 20.dp,
                    bottom = 24.dp,
                ),
                verticalArrangement = Arrangement.spacedBy(CircleDropSpacing.Section),
            ) {
                item {
                    Text("Settings", style = CircleDropType.DisplayTitle)
                }

                item {
                    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        SectionLabel("This phone")
                        GroupedCard {
                            SettingsActionRow(
                                title = "Device name",
                                subtitle = displayName,
                                onClick = onRequestEditName,
                            )
                            HairlineDivider()
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .heightIn(min = 60.dp)
                                    .padding(horizontal = 16.dp, vertical = 12.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween,
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text("Receive files", style = CircleDropType.Body)
                                    Text(
                                        if (receiveEnabled && inbox.running) "Ready while app is open" else "Off",
                                        style = CircleDropType.Secondary,
                                    )
                                }
                                Switch(
                                    checked = receiveEnabled,
                                    onCheckedChange = onToggleReceive,
                                    colors = SwitchDefaults.colors(
                                        checkedThumbColor = CircleDropColors.Canvas,
                                        checkedTrackColor = CircleDropColors.Online,
                                        uncheckedThumbColor = CircleDropColors.TextSecondary,
                                        uncheckedTrackColor = CircleDropColors.Surface3,
                                        uncheckedBorderColor = CircleDropColors.Border,
                                    ),
                                )
                            }
                            HairlineDivider()
                            SettingsActionRow(
                                title = if (showOwnPin) "Hide PIN" else "Show PIN",
                                subtitle = if (showOwnPin) "For one-time pairing from laptop or TV" else "Tap to reveal for pairing",
                                onClick = onToggleShowPin,
                            )
                            if (showOwnPin) {
                                HairlineDivider()
                                Column(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(16.dp),
                                    verticalArrangement = Arrangement.spacedBy(8.dp),
                                ) {
                                    Text(
                                        text = inbox.pin.ifBlank { store.getOrCreateOwnPin() },
                                        style = CircleDropType.MonoFingerprint,
                                    )
                                    if (ownFp.isNotBlank()) {
                                        Text(
                                            text = "Fingerprint: ${TlsPinning.first8(ownFp)}",
                                            style = CircleDropType.MonoDetail.copy(color = CircleDropColors.TextSecondary),
                                        )
                                    }
                                    Text(
                                        text = "Regenerate PIN to revoke access for any forgotten device.",
                                        style = CircleDropType.Tertiary,
                                    )
                                }
                            }
                            HairlineDivider()
                            SettingsActionRow(
                                title = "Regenerate PIN",
                                subtitle = "Creates a new 6-digit PIN",
                                onClick = onRequestRegeneratePin,
                            )
                            if (store.isBlocklistCorrupt()) {
                                HairlineDivider()
                                SettingsActionRow(
                                    title = "Blocked-device list is damaged",
                                    subtitle = "Receiving is paused for safety. Tap to reset and regenerate PIN.",
                                    onClick = { showResetBlocklistConfirm = true },
                                )
                            }
                            HairlineDivider()
                            SettingsInfoRow("Default folder", "Downloads")
                        }
                    }
                }

                if (inbox.trustedSenders.isNotEmpty()) {
                    item {
                        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                            SectionLabel("Trusted senders")
                            GroupedCard {
                                inbox.trustedSenders.forEachIndexed { idx, sender ->
                                    Row(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .heightIn(min = 60.dp)
                                            .padding(horizontal = 16.dp, vertical = 12.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                    ) {
                                        Column(modifier = Modifier.weight(1f)) {
                                            Text(sender.alias, style = CircleDropType.Body, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                            Text(
                                                "ID ${TlsPinning.first8(sender.fingerprint)} · Mutual TLS",
                                                style = CircleDropType.MonoDetail.copy(color = CircleDropColors.TextSecondary),
                                            )
                                        }
                                        TextButton(onClick = { forgetTrustedTarget = sender }) {
                                            Text("Forget", color = CircleDropColors.Destructive)
                                        }
                                    }
                                    if (idx < inbox.trustedSenders.lastIndex) HairlineDivider()
                                }
                            }
                            Text(
                                "Trusted senders connect with certificate verification. Unknown or unblocked senders with the current PIN can still send via PIN fallback.",
                                style = CircleDropType.Tertiary,
                            )
                        }
                    }
                }

                if (inbox.receivedFiles.isNotEmpty()) {
                    item {
                        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                            SectionLabel("Received this session")
                            GroupedCard {
                                inbox.receivedFiles.take(10).forEachIndexed { idx, entry ->
                                    Row(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .heightIn(min = 60.dp)
                                            .clickable {
                                                val openIntent = Intent(Intent.ACTION_VIEW).apply {
                                                    setDataAndType(Uri.parse(entry.uriString), entry.mimeType.ifBlank { "*/*" })
                                                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                                                }
                                                runCatching { startActivity(openIntent) }
                                            }
                                            .padding(horizontal = 16.dp, vertical = 12.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                    ) {
                                        Column(modifier = Modifier.weight(1f)) {
                                            Text(entry.displayName, style = CircleDropType.Body, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                            Text(Protocol.formatBytes(entry.size), style = CircleDropType.Secondary)
                                        }
                                        Text("Open", style = CircleDropType.Secondary.copy(color = CircleDropColors.TextPrimary))
                                    }
                                    if (idx < minOf(inbox.receivedFiles.lastIndex, 9)) HairlineDivider()
                                }
                            }
                        }
                    }
                }

                item {
                    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        SectionLabel("About")
                        GroupedCard {
                            SettingsInfoRow("CircleDrop", "Files stay in your circle.")
                            HairlineDivider()
                            SettingsInfoRow("Version", version)
                        }
                    }
                }
            }
        }
    }

    @Composable
    private fun ThinProgressBar(progress: Float) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(3.dp)
                .clip(CircleDropShapes.Pill)
                .background(CircleDropColors.Border),
        ) {
            Box(
                modifier = Modifier
                    .fillMaxWidth(progress.coerceIn(0f, 1f))
                    .height(3.dp)
                    .clip(CircleDropShapes.Pill)
                    .background(CircleDropColors.Online),
            )
        }
    }

    @Composable
    private fun SheetActionRow(label: String, destructive: Boolean = false, onClick: () -> Unit) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 52.dp)
                .clickable(onClick = onClick)
                .padding(horizontal = 16.dp, vertical = 14.dp),
            contentAlignment = Alignment.CenterStart,
        ) {
            Text(
                text = label,
                style = CircleDropType.Body.copy(
                    color = if (destructive) CircleDropColors.Destructive else CircleDropColors.TextPrimary,
                ),
            )
        }
    }

    @Composable
    private fun DetailItem(label: String, value: String) {
        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(label, style = CircleDropType.Secondary)
            Text(value, style = CircleDropType.MonoDetail)
        }
    }

    @Composable
    private fun SettingsInfoRow(title: String, value: String) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 56.dp)
                .padding(horizontal = 16.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text(title, style = CircleDropType.Body)
            Spacer(Modifier.width(12.dp))
            Text(
                value,
                style = CircleDropType.Secondary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }

    @Composable
    private fun SettingsActionRow(title: String, subtitle: String, onClick: () -> Unit) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 60.dp)
                .clickable(onClick = onClick)
                .padding(horizontal = 16.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(title, style = CircleDropType.Body)
                Text(subtitle, style = CircleDropType.Secondary)
            }
            Icon(
                imageVector = CircleDropIcons.ChevronRight,
                contentDescription = null,
                tint = CircleDropColors.TextTertiary,
                modifier = Modifier.size(18.dp),
            )
        }
    }

    private fun formatEtaSeconds(secs: Long): String = when {
        secs <= 0L -> "< 1s"
        secs < 60L -> "${secs}s"
        secs < 3600L -> "${secs / 60}m ${secs % 60}s"
        else -> "${secs / 3600}h ${(secs % 3600) / 60}m"
    }
}
