package com.dropit.tv

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.util.Log
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import android.view.KeyEvent
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import com.dropit.core.DiscoveredDevice
import com.dropit.core.HttpStatusException
import com.dropit.core.LogRedactor
import com.dropit.core.PairedDevice
import com.dropit.core.PairingManager
import com.dropit.core.PlainError
import com.dropit.core.HistoryDirection
import com.dropit.core.HistoryEntry
import com.dropit.core.HistoryFilter
import com.dropit.core.TransferHistoryCodec
import com.dropit.core.Protocol
import com.dropit.core.ReceivedFileEntry
import com.dropit.core.SendOutcome
import com.dropit.core.TlsPinning
import com.dropit.core.TransferCancelController
import com.dropit.core.TrustedSenderRecord
import com.dropit.core.UploadClient
import com.dropit.core.UploadSource
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.FileInputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.concurrent.thread

private enum class TvScreen { MAIN, HISTORY, SETTINGS, SEND_PICKER, PAIR_OUTGOING }
private enum class TvMainFocus { PAIR, SEND, RECEIVED, SETTINGS }

// Darker midnight palette tuned for TV panels (crisp contrast, low glare, zero grey wash).
private object TvTokens {
    val Canvas = Color(0xFF0C0D0F)
    val Surface1 = Color(0xFF141619)
    val Surface2 = Color(0xFF1A1D20)
    val Border = Color(0xFF262A2F)
    val BorderStrong = Color(0xFF343940)
    val TextPrimary = Color(0xFFF4F5F5)
    val TextSecondary = Color(0xFF9BA1A6)
    val TextTertiary = Color(0xFF80868D)
    val Online = Color(0xFF3ECF8E)
    val OnlineSubtle = Color(0xFF12241C)
    val OfflineDot = Color(0xFF5C6068)
    val Warning = Color(0xFFE8B34B)
    val WarningSubtle = Color(0xFF261F12)
    val Destructive = Color(0xFFE5534B)
    val FocusBorder = Color(0xFFF4F5F5)
    const val FocusAnimMs = 150
}

class TvActivity : ComponentActivity() {
    private lateinit var store: TvConfigStore
    private var screen by mutableStateOf(TvScreen.MAIN)
    private var showPinInSettings by mutableStateOf(false)
    private var showRenameDialog by mutableStateOf(false)
    private var showRegenPinConfirm by mutableStateOf(false)
    private var showResetBlocklistConfirm by mutableStateOf(false)
    private var localNetworkDenied by mutableStateOf(false)
    private var localNetworkPrompted = false
    private var tvForeground by mutableStateOf(false)

    private val localNetworkPermLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted ->
        localNetworkDenied = !granted
        if (granted) {
            TvRuntime.startIfNeeded(this)
        } else {
            TvRuntime.stopAll()
            TvReceiverState.update {
                it.copy(
                    running = false,
                    status = "Unavailable",
                    lastMessage = com.dropit.core.LocalNetworkPermissionGate.DENIED_MESSAGE,
                    lastMessageIsError = true,
                )
            }
        }
    }

    private fun ensureLocalNetworkPermissionForReceiver(promptIfNeeded: Boolean): Boolean {
        val perm = com.dropit.core.LocalNetworkPermissionGate.PERMISSION
        val granted = !com.dropit.core.LocalNetworkPermissionGate.isRequired(Build.VERSION.SDK_INT) ||
            androidx.core.content.ContextCompat.checkSelfPermission(this, perm) == PackageManager.PERMISSION_GRANTED
        return when (
            com.dropit.core.LocalNetworkPermissionGate.evaluate(
                sdkInt = Build.VERSION.SDK_INT,
                isGranted = granted,
                alreadyPrompted = localNetworkPrompted,
                hasPairedDevices = store.hasAnyPairedSender(),
            )
        ) {
            com.dropit.core.LocalNetworkPermissionGate.Decision.Allow -> {
                localNetworkDenied = false
                true
            }
            com.dropit.core.LocalNetworkPermissionGate.Decision.RequestPermission -> {
                localNetworkDenied = true
                TvReceiverState.update {
                    it.copy(
                        running = false,
                        status = "Unavailable",
                        lastMessage = com.dropit.core.LocalNetworkPermissionGate.DENIED_MESSAGE,
                        lastMessageIsError = true,
                    )
                }
                if (promptIfNeeded) {
                    localNetworkPrompted = true
                    localNetworkPermLauncher.launch(perm)
                }
                false
            }
            com.dropit.core.LocalNetworkPermissionGate.Decision.OpenSettings -> {
                localNetworkDenied = true
                TvReceiverState.update {
                    it.copy(
                        running = false,
                        status = "Unavailable",
                        lastMessage = com.dropit.core.LocalNetworkPermissionGate.DENIED_MESSAGE,
                        lastMessageIsError = true,
                    )
                }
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
    private var showClearHistoryConfirm by mutableStateOf(false)
    private var pendingOutgoingPair by mutableStateOf<Pair<DiscoveredDevice, String>?>(null)
    private var outgoingPinTarget by mutableStateOf<PairedDevice?>(null)
    private var forgetTrustedTarget by mutableStateOf<TrustedSenderRecord?>(null)
    private var selectedSendFile by mutableStateOf<LocalTvFile?>(null)
    private var localFiles by mutableStateOf<List<LocalTvFile>>(emptyList())
    private var storagePermDenied by mutableStateOf(false)
    private var activeSendController: TransferCancelController? = null
    private val primaryFocus = FocusRequester()
    private val pairTileFocus = FocusRequester()
    private val sendTileFocus = FocusRequester()
    private val receivedTileFocus = FocusRequester()
    private val settingsTileFocus = FocusRequester()
    private val resultOpenFocus = FocusRequester()
    private val resultDoneFocus = FocusRequester()
    private val resultViewAllFocus = FocusRequester()
    private val rejectPairFocus = FocusRequester()
    private var pendingMainTileFocus: TvMainFocus? = null

    private val mediaPermLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions(),
    ) { results ->
        val anyGranted = results.values.any { it }
        storagePermDenied = !anyGranted
        if (anyGranted) {
            lifecycleScope.launch(Dispatchers.IO) {
                val found = TvFileScanner.listCandidateFiles()
                withContext(Dispatchers.Main) { localFiles = found }
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        store = TvConfigStore(this)
        store.pruneLegacyDuplicates()
        // Seed paired flag synchronously before first Compose frame so initial focus never jumps Pair -> Send.
        val initialHasPaired = store.hasAnyPairedSender()
        TvReceiverState.update {
            it.copy(
                hasPaired = initialHasPaired,
                trustedSenders = store.loadTrustedSenders(),
                authorizedSenders = store.loadAuthorizedSenders(),
                history = store.loadHistory(),
            )
        }
        TvRuntime.uiVisible = true
        if (ensureLocalNetworkPermissionForReceiver(promptIfNeeded = true)) {
            TvRuntime.startIfNeeded(this)
        }

        onBackPressedDispatcher.addCallback(
            this,
            object : OnBackPressedCallback(true) {
                override fun handleOnBackPressed() {
                    handleBackNavigation()
                }
            },
        )

        setContent {
            MaterialTheme(
                colorScheme = darkColorScheme(
                    primary = TvTokens.TextPrimary,
                    background = TvTokens.Canvas,
                    surface = TvTokens.Surface1,
                ),
            ) {
                Surface(modifier = Modifier.fillMaxSize(), color = TvTokens.Canvas) {
                    TvRoot()
                }
            }
        }
    }

    private fun handleBackNavigation() {
        when {
            TvReceiverState.state.value.pendingPairRequest != null -> {
                TvRuntime.rejectPendingPair(TvReceiverState.state.value.pendingPairRequest!!.pairId)
            }
            forgetTrustedTarget != null -> forgetTrustedTarget = null
            showClearHistoryConfirm -> showClearHistoryConfirm = false
            showRegenPinConfirm -> showRegenPinConfirm = false
            showResetBlocklistConfirm -> showResetBlocklistConfirm = false
            showRenameDialog -> showRenameDialog = false
            pendingOutgoingPair != null -> pendingOutgoingPair = null
            outgoingPinTarget != null -> outgoingPinTarget = null
            selectedSendFile != null -> selectedSendFile = null
            TvReceiverState.state.value.lastReceiveResultCount > 0 && screen == TvScreen.MAIN -> {
                pendingMainTileFocus = if (TvReceiverState.state.value.hasPaired) TvMainFocus.SEND else TvMainFocus.PAIR
                TvReceiverState.update { it.copy(lastReceiveResultCount = 0, lastReceiveLatest = null) }
            }
            TvReceiverState.state.value.pairingModeActive && screen == TvScreen.MAIN -> {
                pendingMainTileFocus = TvMainFocus.PAIR
                TvReceiverState.update { it.copy(pairingModeActive = false, pairingExpiresAtMs = 0L) }
            }
            screen != TvScreen.MAIN -> {
                pendingMainTileFocus = when (screen) {
                    TvScreen.HISTORY -> TvMainFocus.RECEIVED
                    TvScreen.SETTINGS -> TvMainFocus.SETTINGS
                    TvScreen.SEND_PICKER -> TvMainFocus.SEND
                    else -> null
                }
                showPinInSettings = false
                screen = TvScreen.MAIN
            }
            TvRuntime.hasActiveTransfer() || activeSendController != null -> moveTaskToBack(true)
            else -> {
                // Back on Ready exits the app and stops the receiver immediately.
                TvRuntime.stopAll()
                finish()
            }
        }
    }

    override fun onStart() {
        super.onStart()
        tvForeground = true
        TvRuntime.uiVisible = true
        if (ensureLocalNetworkPermissionForReceiver(promptIfNeeded = false)) {
            TvRuntime.startIfNeeded(this)
        } else {
            TvRuntime.stopAll()
        }
    }

    override fun onStop() {
        super.onStop()
        tvForeground = false
        TvRuntime.onUiBackgrounded(this)
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (level >= TRIM_MEMORY_UI_HIDDEN) {
            localFiles = emptyList()
        }
    }

    private fun formatShortTime(tsMs: Long): String =
        runCatching { SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date(tsMs)) }.getOrDefault("")

    private fun openSendPicker() {
        screen = TvScreen.SEND_PICKER
        val perms = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            arrayOf(
                Manifest.permission.READ_MEDIA_IMAGES,
                Manifest.permission.READ_MEDIA_VIDEO,
                Manifest.permission.READ_MEDIA_AUDIO,
            )
        } else {
            arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE)
        }
        val hasAny = perms.any { ContextCompat.checkSelfPermission(this, it) == PackageManager.PERMISSION_GRANTED }
        if (hasAny) {
            storagePermDenied = false
            lifecycleScope.launch(Dispatchers.IO) {
                val found = TvFileScanner.listCandidateFiles()
                withContext(Dispatchers.Main) { localFiles = found }
            }
        } else {
            mediaPermLauncher.launch(perms)
        }
    }

    private fun startSend(file: LocalTvFile, target: PairedDevice) {
        val pin = if (target.isMutualTls) "" else store.loadTargetPin(target.id).orEmpty()
        if (!target.isMutualTls && pin.isBlank()) {
            selectedSendFile = file
            outgoingPinTarget = target
            return
        }
        val controller = TransferCancelController()
        activeSendController = controller
        selectedSendFile = null
        screen = TvScreen.MAIN

        lifecycleScope.launch {
            val senderIdentity = if (target.isMutualTls) {
                withContext(Dispatchers.IO) { TvRuntime.deviceIdentity(this@TvActivity) }
            } else {
                null
            }
            val source = UploadSource(
                fileName = file.name,
                size = file.size,
                mimeType = file.mimeType,
                openStream = { FileInputStream(file.file) },
            )
            val outcome = UploadClient.sendFiles(
                device = target,
                senderAlias = store.deviceName(),
                senderModel = TvConfigStore.defaultDeviceName(),
                pin = pin,
                files = listOf(source),
                controller = controller,
                senderIdentity = senderIdentity,
                onProgress = { p -> TvReceiverState.update { it.copy(currentSend = p) } },
            )
            activeSendController = null
            when (outcome) {
                is SendOutcome.Completed -> {
                    val updatedHistory = store.appendHistory(
                        HistoryEntry(
                            fileName = file.name,
                            sizeBytes = file.size,
                            timestampMs = System.currentTimeMillis(),
                            direction = HistoryDirection.SENT,
                            deviceAlias = target.alias,
                            pathOrUri = file.file.absolutePath,
                            mimeType = file.mimeType,
                        ),
                    )
                    TvReceiverState.update {
                        it.copy(
                            currentSend = null,
                            history = updatedHistory,
                            lastMessage = "Sent ${file.name} to ${target.alias}.",
                            lastMessageIsError = false,
                        )
                    }
                }
                is SendOutcome.Cancelled -> TvReceiverState.update {
                    it.copy(currentSend = null, lastMessage = "Send cancelled.", lastMessageIsError = false)
                }
                is SendOutcome.Failed -> {
                    val err = outcome.error
                    if (err is HttpStatusException && err.code == 401 && !target.isMutualTls) {
                        store.clearTargetPin(target.id)
                        TvReceiverState.update {
                            it.copy(currentSend = null, lastMessage = "PIN rejected by ${target.alias}. Re-enter PIN.", lastMessageIsError = true)
                        }
                    } else if (err is HttpStatusException && err.code == 403) {
                        TvReceiverState.update {
                            it.copy(currentSend = null, lastMessage = "${target.alias} removed this TV. Pair again to send.", lastMessageIsError = true)
                        }
                    } else {
                        Log.w("DropIT-TV", "Send failed: ${LogRedactor.safeExceptionLabel(err)}")
                        val msg = if (err is HttpStatusException) err.message ?: "Send failed." else PlainError.forPairing(err)
                        TvReceiverState.update { it.copy(currentSend = null, lastMessage = msg, lastMessageIsError = true) }
                    }
                }
            }
        }
    }

    private fun openReceivedFile(entry: ReceivedFileEntry) {
        val uri = Uri.parse(entry.uriString)
        val mime = if (entry.displayName.endsWith(".apk", ignoreCase = true)) {
            "application/vnd.android.package-archive"
        } else {
            entry.mimeType.ifBlank { "*/*" }
        }
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, mime)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        runCatching { startActivity(intent) }.onFailure {
            TvReceiverState.update {
                it.copy(lastMessage = "No app found to open ${entry.displayName}.", lastMessageIsError = true)
            }
        }
    }

    @Composable
    private fun TvRoot() {
        val state by TvReceiverState.state.collectAsState()

        LaunchedEffect(state.pairingModeActive, state.pairingExpiresAtMs) {
            if (state.pairingModeActive && state.pairingExpiresAtMs > 0L) {
                val wait = state.pairingExpiresAtMs - System.currentTimeMillis()
                if (wait > 0L) delay(wait)
                TvReceiverState.update { it.copy(pairingModeActive = false, pairingExpiresAtMs = 0L) }
            }
        }

        LaunchedEffect(screen, showRenameDialog, showRegenPinConfirm, showResetBlocklistConfirm, showClearHistoryConfirm, pendingOutgoingPair, outgoingPinTarget, forgetTrustedTarget, state.pairingModeActive, state.hasPaired, state.lastReceiveResultCount) {
            if (state.pendingPairRequest == null && !showRenameDialog && !showRegenPinConfirm && !showResetBlocklistConfirm && !showClearHistoryConfirm && pendingOutgoingPair == null && outgoingPinTarget == null && forgetTrustedTarget == null) {
                // Request focus immediately on the first laid-out frame (no delay -> no visible jump).
                withFrameNanos { }
                val targetRequester = when {
                    screen == TvScreen.MAIN && state.currentSend != null -> primaryFocus
                    screen == TvScreen.MAIN && state.lastReceiveResultCount > 0 ->
                        if (state.lastReceiveLatest != null) resultOpenFocus else resultDoneFocus
                    screen == TvScreen.MAIN && state.pairingModeActive -> pairTileFocus
                    screen == TvScreen.MAIN -> {
                        val chosen = pendingMainTileFocus
                        pendingMainTileFocus = null
                        when (chosen) {
                            TvMainFocus.PAIR -> pairTileFocus
                            TvMainFocus.SEND -> sendTileFocus
                            TvMainFocus.RECEIVED -> receivedTileFocus
                            TvMainFocus.SETTINGS -> settingsTileFocus
                            null -> if (state.hasPaired) sendTileFocus else pairTileFocus
                        }
                    }
                    else -> primaryFocus
                }
                runCatching { targetRequester.requestFocus() }
            }
        }

        LaunchedEffect(state.pendingPairRequest?.pairId) {
            if (state.pendingPairRequest != null) {
                delay(80)
                runCatching { rejectPairFocus.requestFocus() }
            }
        }

        when (screen) {
            TvScreen.MAIN -> MainTvScreen(state)
            TvScreen.HISTORY -> HistoryTvScreen(state)
            TvScreen.SETTINGS -> SettingsTvScreen(state)
            TvScreen.SEND_PICKER -> SendPickerScreen(state)
            TvScreen.PAIR_OUTGOING -> PairOutgoingScreen(state)
        }

        if (showClearHistoryConfirm) {
            AlertDialog(
                onDismissRequest = { showClearHistoryConfirm = false },
                containerColor = TvTokens.Surface1,
                titleContentColor = TvTokens.TextPrimary,
                textContentColor = TvTokens.TextSecondary,
                title = { Text("Clear history?", fontSize = 24.sp, fontWeight = FontWeight.SemiBold) },
                text = {
                    Text(
                        "This removes the local history list only. Your saved files in Downloads/DropIT stay untouched.",
                        fontSize = 17.sp,
                        lineHeight = 24.sp,
                    )
                },
                dismissButton = { TvButton("Cancel", primary = false) { showClearHistoryConfirm = false } },
                confirmButton = {
                    TvButton("Clear", destructive = true) {
                        store.clearHistory()
                        TvReceiverState.update { it.copy(history = emptyList(), lastReceiveResultCount = 0, lastReceiveLatest = null) }
                        showClearHistoryConfirm = false
                    }
                },
            )
        }

        if (showRenameDialog) {
            var draft by remember { mutableStateOf(state.deviceName.ifBlank { store.deviceName() }) }
            AlertDialog(
                onDismissRequest = { showRenameDialog = false },
                containerColor = TvTokens.Surface1,
                titleContentColor = TvTokens.TextPrimary,
                textContentColor = TvTokens.TextSecondary,
                title = { Text("Rename TV", fontSize = 24.sp, fontWeight = FontWeight.SemiBold) },
                text = {
                    OutlinedTextField(
                        value = draft,
                        onValueChange = { draft = it.take(32) },
                        singleLine = true,
                        colors = OutlinedTextFieldDefaults.colors(
                            focusedBorderColor = TvTokens.TextPrimary,
                            unfocusedBorderColor = TvTokens.BorderStrong,
                            focusedTextColor = TvTokens.TextPrimary,
                            unfocusedTextColor = TvTokens.TextPrimary,
                        ),
                    )
                },
                dismissButton = { TvButton("Cancel", primary = false) { showRenameDialog = false } },
                confirmButton = {
                    TvButton("Save", primary = true) {
                        val trimmed = draft.trim()
                        if (trimmed.isNotEmpty()) {
                            store.setDeviceName(trimmed)
                            TvReceiverState.update { it.copy(deviceName = trimmed) }
                        }
                        showRenameDialog = false
                    }
                },
            )
        }

        if (showResetBlocklistConfirm) {
            AlertDialog(
                onDismissRequest = { showResetBlocklistConfirm = false },
                containerColor = TvTokens.Surface1,
                titleContentColor = TvTokens.TextPrimary,
                textContentColor = TvTokens.TextSecondary,
                title = { Text("Reset damaged blocklist?", fontSize = 24.sp, fontWeight = FontWeight.SemiBold) },
                text = {
                    Text(
                        "This clears only the damaged blocked-device list and regenerates the TV PIN. Paired devices and History stay intact.",
                        fontSize = 17.sp,
                        lineHeight = 24.sp,
                    )
                },
                dismissButton = { TvButton("Cancel", primary = false) { showResetBlocklistConfirm = false } },
                confirmButton = {
                    TvButton("Reset & regenerate PIN", destructive = true) {
                        val newPin = store.resetCorruptBlocklistAndRegenPin()
                        TvRuntime.announceNow()
                        TvReceiverState.update { it.copy(pin = newPin, lastMessage = "Blocklist reset and PIN regenerated.", lastMessageIsError = false) }
                        showResetBlocklistConfirm = false
                    }
                },
            )
        }

        if (showRegenPinConfirm) {
            AlertDialog(
                onDismissRequest = { showRegenPinConfirm = false },
                containerColor = TvTokens.Surface1,
                titleContentColor = TvTokens.TextPrimary,
                textContentColor = TvTokens.TextSecondary,
                title = { Text("Regenerate PIN?", fontSize = 24.sp, fontWeight = FontWeight.SemiBold) },
                text = {
                    Text(
                        "Trusted paired devices stay connected. Any PIN fallback device (such as official LocalSend) will need to enter the new PIN once.",
                        fontSize = 17.sp,
                        lineHeight = 24.sp,
                    )
                },
                dismissButton = { TvButton("Cancel", primary = false) { showRegenPinConfirm = false } },
                confirmButton = {
                    TvButton("Regenerate", destructive = true) {
                        val newPin = store.regeneratePin()
                        TvRuntime.announceNow()
                        showPinInSettings = true
                        TvReceiverState.update { it.copy(pin = newPin, lastMessage = "PIN regenerated.", lastMessageIsError = false) }
                        showRegenPinConfirm = false
                    }
                },
            )
        }

        pendingOutgoingPair?.let { (dev, fp) ->
            var pinInput by remember { mutableStateOf("") }
            var confirmedFp by remember { mutableStateOf(false) }
            AlertDialog(
                onDismissRequest = { pendingOutgoingPair = null },
                containerColor = TvTokens.Surface1,
                titleContentColor = TvTokens.TextPrimary,
                textContentColor = TvTokens.TextSecondary,
                title = { Text(if (!confirmedFp) "Verify device code" else "Enter PIN for ${dev.alias}", fontSize = 22.sp, fontWeight = FontWeight.SemiBold) },
                text = {
                    if (!confirmedFp) {
                        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                            Text("Confirm the first 8 characters match ${dev.alias}:", fontSize = 16.sp)
                            Text(TlsPinning.first8(fp), fontSize = 30.sp, fontFamily = FontFamily.Monospace, fontWeight = FontWeight.Medium, color = TvTokens.TextPrimary)
                        }
                    } else {
                        OutlinedTextField(
                            value = pinInput,
                            onValueChange = { pinInput = it.filter(Char::isDigit).take(6) },
                            singleLine = true,
                            label = { Text("6-digit PIN") },
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword),
                        )
                    }
                },
                dismissButton = { TvButton("Cancel", primary = false) { pendingOutgoingPair = null } },
                confirmButton = {
                    if (!confirmedFp) {
                        TvButton("Matches", primary = true) { confirmedFp = true }
                    } else {
                        TvButton("Pair", primary = true) {
                            if (pinInput.length == 6) {
                                val saved = store.savePairedTarget(dev.ip, dev.port, dev.alias, fp, pinInput)
                                pendingOutgoingPair = null
                                TvReceiverState.update {
                                    it.copy(hasPaired = true, lastMessage = "Paired with ${saved.alias}.", lastMessageIsError = false)
                                }
                                screen = TvScreen.SEND_PICKER
                            }
                        }
                    }
                },
            )
        }

        outgoingPinTarget?.let { target ->
            var pinInput by remember { mutableStateOf("") }
            AlertDialog(
                onDismissRequest = { outgoingPinTarget = null },
                containerColor = TvTokens.Surface1,
                titleContentColor = TvTokens.TextPrimary,
                textContentColor = TvTokens.TextSecondary,
                title = { Text("Enter PIN for ${target.alias}", fontSize = 22.sp, fontWeight = FontWeight.SemiBold) },
                text = {
                    OutlinedTextField(
                        value = pinInput,
                        onValueChange = { pinInput = it.filter(Char::isDigit).take(6) },
                        singleLine = true,
                        label = { Text("6-digit PIN") },
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword),
                    )
                },
                dismissButton = { TvButton("Cancel", primary = false) { outgoingPinTarget = null } },
                confirmButton = {
                    TvButton("Send", primary = true) {
                        if (pinInput.length == 6) {
                            store.savePairedTarget(target.ip, target.port, target.alias, target.fingerprint, pinInput)
                            val f = selectedSendFile
                            outgoingPinTarget = null
                            if (f != null) startSend(f, target)
                        }
                    }
                },
            )
        }

        state.pendingPairRequest?.let { req ->
            var secondsLeft by remember(req.pairId) {
                mutableStateOf(((req.expiresAtMs - System.currentTimeMillis()) / 1000L).coerceAtLeast(0L).toInt())
            }
            LaunchedEffect(req.pairId, req.expiresAtMs) {
                while (secondsLeft > 0) {
                    delay(1000L)
                    secondsLeft = ((req.expiresAtMs - System.currentTimeMillis()) / 1000L).coerceAtLeast(0L).toInt()
                }
            }
            AlertDialog(
                onDismissRequest = { TvRuntime.rejectPendingPair(req.pairId) },
                containerColor = TvTokens.Surface1,
                titleContentColor = TvTokens.TextPrimary,
                textContentColor = TvTokens.TextSecondary,
                title = { Text("Pairing request", fontSize = 24.sp, fontWeight = FontWeight.SemiBold) },
                text = {
                    Column(verticalArrangement = Arrangement.spacedBy(14.dp)) {
                        Text("${req.senderAlias} wants to pair with this TV.", fontSize = 18.sp, color = TvTokens.TextPrimary)
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .background(TvTokens.Surface2, RoundedCornerShape(12.dp))
                                .border(1.dp, TvTokens.Border, RoundedCornerShape(12.dp))
                                .padding(vertical = 18.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            Text(
                                text = PairingManager.formatCompareCode(req.compareCode),
                                fontSize = 46.sp,
                                fontWeight = FontWeight.Medium,
                                fontFamily = FontFamily.Monospace,
                                color = TvTokens.TextPrimary,
                                letterSpacing = 4.sp,
                            )
                        }
                        Text(
                            text = "Device ID ${TlsPinning.first8(req.senderFingerprint)}   Expires in ${secondsLeft}s",
                            fontSize = 14.sp,
                            fontFamily = FontFamily.Monospace,
                            color = TvTokens.TextTertiary,
                        )
                    }
                },
                dismissButton = {
                    TvButton("Reject", primary = false, modifier = Modifier.focusRequester(rejectPairFocus)) {
                        TvRuntime.rejectPendingPair(req.pairId)
                    }
                },
                confirmButton = {
                    TvButton("Accept", primary = true) {
                        TvRuntime.acceptPendingPair(req.pairId)
                    }
                },
            )
        }

        forgetTrustedTarget?.let { target ->
            AlertDialog(
                onDismissRequest = { forgetTrustedTarget = null },
                containerColor = TvTokens.Surface1,
                titleContentColor = TvTokens.TextPrimary,
                textContentColor = TvTokens.TextSecondary,
                title = { Text("Forget ${target.alias}?", fontSize = 24.sp, fontWeight = FontWeight.SemiBold) },
                text = {
                    Text(
                        "This removes trust, blocks ${target.alias} even with a PIN, and regenerates this TV's PIN. Any other PIN fallback devices (such as official LocalSend) must enter the new PIN once.",
                        fontSize = 17.sp,
                        lineHeight = 24.sp,
                    )
                },
                dismissButton = { TvButton("Cancel", primary = false) { forgetTrustedTarget = null } },
                confirmButton = {
                    TvButton("Forget", destructive = true) {
                        val newPin = store.forgetTrustedSenderAndRegenPin(target.fingerprint)
                        TvRuntime.announceNow()
                        TvReceiverState.update {
                            it.copy(
                                pin = newPin,
                                trustedSenders = store.loadTrustedSenders(),
                                authorizedSenders = store.loadAuthorizedSenders(),
                                hasPaired = store.hasAnyPairedSender(),
                                lastMessage = "Forgot ${target.alias}. PIN regenerated.",
                                lastMessageIsError = false,
                            )
                        }
                        forgetTrustedTarget = null
                    }
                },
            )
        }
    }

    private fun openHistoryItem(entry: HistoryEntry) {
        val target = TvHistoryOpener.resolve(
            entry = entry,
            fileExists = { it.isFile },
            lookupMediaStoreUri = { file -> queryMediaStoreContentUri(file) },
            createFileProviderUri = { file ->
                runCatching {
                    androidx.core.content.FileProvider.getUriForFile(
                        this,
                        "$packageName.fileprovider",
                        file,
                    ).toString()
                }.getOrNull()
            },
        )
        when (target) {
            is HistoryOpenTarget.Unavailable -> {
                TvReceiverState.update {
                    it.copy(lastMessage = target.message, lastMessageIsError = true)
                }
            }
            is HistoryOpenTarget.ContentUri -> {
                val intent = Intent(Intent.ACTION_VIEW).apply {
                    setDataAndType(Uri.parse(target.uriString), target.mimeType)
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                runCatching { startActivity(intent) }.onFailure {
                    TvReceiverState.update {
                        it.copy(lastMessage = "No app found to open ${entry.fileName}.", lastMessageIsError = true)
                    }
                }
            }
        }
    }

    private fun queryMediaStoreContentUri(file: java.io.File): String? {
        return runCatching {
            val collection = android.provider.MediaStore.Files.getContentUri("external")
            val projection = arrayOf(android.provider.MediaStore.MediaColumns._ID)
            val selection = "${android.provider.MediaStore.MediaColumns.DATA} = ?"
            val args = arrayOf(file.absolutePath)
            contentResolver.query(collection, projection, selection, args, null)?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val id = cursor.getLong(0)
                    android.content.ContentUris.withAppendedId(collection, id).toString()
                } else {
                    null
                }
            }
        }.getOrNull()
    }

    @Composable
    private fun TvHeader(alias: String, isReady: Boolean, statusLabel: String) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .height(48.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(14.dp),
            ) {
                Image(
                    painter = painterResource(R.drawable.ic_stat_dropit),
                    contentDescription = "CircleDrop",
                    colorFilter = ColorFilter.tint(TvTokens.TextPrimary),
                    modifier = Modifier.size(36.dp),
                )
                Column(verticalArrangement = Arrangement.Center) {
                    Text(
                        "CircleDrop",
                        fontSize = 21.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = TvTokens.TextPrimary,
                        letterSpacing = (-0.4).sp,
                        lineHeight = 23.sp,
                    )
                    Text(
                        alias,
                        fontSize = 13.sp,
                        color = TvTokens.TextSecondary,
                        lineHeight = 15.sp,
                    )
                }
            }
            Row(
                modifier = Modifier
                    .background(if (isReady) TvTokens.OnlineSubtle else TvTokens.WarningSubtle, RoundedCornerShape(99.dp))
                    .border(1.dp, TvTokens.Border, RoundedCornerShape(99.dp))
                    .padding(horizontal = 14.dp, vertical = 7.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Box(
                    modifier = Modifier
                        .size(8.dp)
                        .clip(CircleShape)
                        .background(if (isReady) TvTokens.Online else TvTokens.Warning),
                )
                Text(
                    statusLabel,
                    fontSize = 14.sp,
                    fontWeight = FontWeight.Medium,
                    color = if (isReady) TvTokens.Online else TvTokens.Warning,
                )
            }
        }
    }

    @Composable
    private fun MainTvScreen(state: TvUiSnapshot) {
        val showPairingCard = state.pairingModeActive
        val hasPaired = state.hasPaired
        var pairSecondsLeft by remember(state.pairingExpiresAtMs) {
            mutableStateOf(
                if (state.pairingExpiresAtMs > 0L) {
                    ((state.pairingExpiresAtMs - System.currentTimeMillis()) / 1000L).coerceAtLeast(0L).toInt()
                } else 0,
            )
        }
        LaunchedEffect(state.pairingModeActive, state.pairingExpiresAtMs) {
            while (state.pairingModeActive && pairSecondsLeft > 0) {
                delay(1000L)
                pairSecondsLeft = ((state.pairingExpiresAtMs - System.currentTimeMillis()) / 1000L).coerceAtLeast(0L).toInt()
            }
        }
        val isReady = state.status.contains("use", ignoreCase = true).not()
        val tvOnlineTracker = remember { com.dropit.core.OnlineStatusTracker() }
        var onlineFps by remember { mutableStateOf<Set<String>>(emptySet()) }
        val pairedTargetsSnapshot = store.loadPairedTargets()
        LaunchedEffect(state.discoveredPeers, state.currentReceive, state.currentSend, pairedTargetsSnapshot.size) {
            var changed = false
            for (peer in state.discoveredPeers) {
                if (tvOnlineTracker.markSeenOnline(peer.fingerprint)) changed = true
            }
            val activeRecvAlias = state.currentReceive?.senderAlias
            for (t in pairedTargetsSnapshot) {
                val active = !activeRecvAlias.isNullOrBlank() && t.alias.equals(activeRecvAlias, ignoreCase = true)
                if (tvOnlineTracker.setActiveTransfer(t.fingerprint, active)) changed = true
            }
            if (changed) {
                onlineFps = tvOnlineTracker.onlineIds()
            }
        }
        LaunchedEffect(tvForeground) {
            if (!tvForeground) return@LaunchedEffect
            while (tvForeground) {
                val targets = store.loadPairedTargets()
                tvOnlineTracker.retainOnly(targets.map { it.fingerprint }.toSet() + state.discoveredPeers.map { it.fingerprint }.toSet())
                val activeRecvAlias = TvReceiverState.state.value.currentReceive?.senderAlias
                val probeResults = withContext(Dispatchers.IO) {
                    targets.map { target ->
                        val active = !activeRecvAlias.isNullOrBlank() && target.alias.equals(activeRecvAlias, ignoreCase = true)
                        tvOnlineTracker.setActiveTransfer(target.fingerprint, active)
                        val ok = target.ip.isNotBlank() && runCatching {
                            val url = java.net.URL("https://${target.ip}:${target.port}${Protocol.PATH_INFO}")
                            val conn = (url.openConnection() as javax.net.ssl.HttpsURLConnection).apply {
                                requestMethod = "GET"
                                connectTimeout = 1200
                                readTimeout = 1200
                                sslSocketFactory = TlsPinning.pinnedSocketFactory(target.fingerprint)
                                hostnameVerifier = TlsPinning.ipBoundHostnameVerifier(target.ip)
                            }
                            try {
                                conn.responseCode == 200
                            } finally {
                                conn.disconnect()
                            }
                        }.getOrDefault(false)
                        target.fingerprint to ok
                    }
                }
                var changed = false
                for ((fp, ok) in probeResults) {
                    if (tvOnlineTracker.recordProbe(fp, ok)) changed = true
                }
                val next = tvOnlineTracker.onlineIds()
                if (changed || next != onlineFps) {
                    onlineFps = next
                }
                delay(2000L)
            }
        }
        val mergedDevices = TvDeviceDeduper.merge(
            trusted = state.trustedSenders,
            targets = pairedTargetsSnapshot,
            legacyAliases = state.authorizedSenders,
            onlineFingerprints = onlineFps,
        )
        val (tileW, tileH) = TransferHistoryCodec.tvTileSizeDp(mergedDevices.size)

        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(start = 48.dp, end = 48.dp, top = 32.dp, bottom = 40.dp),
            verticalArrangement = Arrangement.SpaceBetween,
        ) {
            TvHeader(
                alias = state.deviceName.ifBlank { store.deviceName() },
                isReady = isReady,
                statusLabel = if (isReady) "Ready" else "Unavailable",
            )

            // CENTER STAGE: nudged upward 16dp for balanced TV vertical rhythm.
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f)
                    .padding(bottom = 16.dp),
                contentAlignment = Alignment.Center,
            ) {
                when {
                    state.currentReceive != null -> {
                        val p = state.currentReceive
                        Column(
                            modifier = Modifier.fillMaxWidth(0.68f),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            Text("Receiving", fontSize = 40.sp, fontWeight = FontWeight.SemiBold, color = TvTokens.TextPrimary, letterSpacing = (-0.8).sp)
                            Text("From ${p.senderAlias}", fontSize = 16.sp, color = TvTokens.TextSecondary)
                            TransferProgressBox(
                                title = "File ${p.filesDone} of ${p.filesTotal}",
                                fileName = p.currentFile,
                                bytesSent = p.bytesSent,
                                bytesTotal = p.bytesTotal,
                                bytesPerSec = p.bytesPerSec,
                            )
                        }
                    }

                    state.currentSend != null -> {
                        val p = state.currentSend
                        Column(
                            modifier = Modifier.fillMaxWidth(0.68f),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            Text("Sending", fontSize = 40.sp, fontWeight = FontWeight.SemiBold, color = TvTokens.TextPrimary, letterSpacing = (-0.8).sp)
                            TransferProgressBox(
                                title = "File ${p.filesDone} of ${p.filesTotal}",
                                fileName = p.currentLabel,
                                bytesSent = p.bytesSent,
                                bytesTotal = p.bytesTotal,
                                bytesPerSec = p.bytesPerSec,
                            ) {
                                TvButton("Cancel send", destructive = true, compact = true, modifier = Modifier.focusRequester(primaryFocus)) {
                                    activeSendController?.let { ctrl ->
                                        thread(isDaemon = true) { ctrl.cancel() }
                                    }
                                }
                            }
                        }
                    }

                    state.lastReceiveResultCount > 0 -> {
                        val count = state.lastReceiveResultCount
                        val latest = state.lastReceiveLatest
                        Column(
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(18.dp),
                        ) {
                            Column(
                                horizontalAlignment = Alignment.CenterHorizontally,
                                verticalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                CheckCircleIcon(TvTokens.Online, Modifier.size(44.dp))
                                Text(
                                    TvDeviceDeduper.formatReceivedBanner(count),
                                    fontSize = 36.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    color = TvTokens.TextPrimary,
                                    letterSpacing = (-0.6).sp,
                                )
                                if (latest != null) {
                                    Text(
                                        "${latest.displayName}  ·  ${Protocol.formatBytes(latest.size)}",
                                        fontSize = 16.sp,
                                        color = TvTokens.TextSecondary,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                            }
                            Row(horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                                val openLeft = FocusRequester.Cancel
                                val doneLeft = if (latest != null) resultOpenFocus else FocusRequester.Cancel
                                if (latest != null) {
                                    TvButton(
                                        label = "Open",
                                        primary = false,
                                        modifier = Modifier
                                            .focusRequester(resultOpenFocus)
                                            .focusProperties {
                                                left = openLeft
                                                right = resultDoneFocus
                                                up = FocusRequester.Cancel
                                                down = sendTileFocus
                                            },
                                    ) {
                                        openReceivedFile(latest)
                                    }
                                }
                                TvButton(
                                    label = "Done",
                                    primary = false,
                                    modifier = Modifier
                                        .focusRequester(resultDoneFocus)
                                        .focusProperties {
                                            left = doneLeft
                                            right = resultViewAllFocus
                                            up = FocusRequester.Cancel
                                            down = sendTileFocus
                                        },
                                ) {
                                    pendingMainTileFocus = if (state.hasPaired) TvMainFocus.SEND else TvMainFocus.PAIR
                                    TvReceiverState.update { it.copy(lastReceiveResultCount = 0, lastReceiveLatest = null) }
                                }
                                TvButton(
                                    label = "View all",
                                    primary = false,
                                    modifier = Modifier
                                        .focusRequester(resultViewAllFocus)
                                        .focusProperties {
                                            left = resultDoneFocus
                                            right = FocusRequester.Cancel
                                            up = FocusRequester.Cancel
                                            down = sendTileFocus
                                        },
                                ) {
                                    TvReceiverState.update { it.copy(lastReceiveResultCount = 0, lastReceiveLatest = null) }
                                    screen = TvScreen.HISTORY
                                }
                            }
                        }
                    }

                    showPairingCard -> {
                        Column(
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(16.dp),
                        ) {
                            Column(
                                horizontalAlignment = Alignment.CenterHorizontally,
                                verticalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                Text("Pair device", fontSize = 40.sp, fontWeight = FontWeight.SemiBold, color = TvTokens.TextPrimary, letterSpacing = (-0.8).sp)
                                Text("Enter this PIN on your phone or laptop.", fontSize = 16.sp, color = TvTokens.TextSecondary)
                            }
                            Column(
                                modifier = Modifier
                                    .background(TvTokens.Surface1, RoundedCornerShape(20.dp))
                                    .border(1.dp, TvTokens.Border, RoundedCornerShape(20.dp))
                                    .padding(horizontal = 36.dp, vertical = 22.dp),
                                horizontalAlignment = Alignment.CenterHorizontally,
                                verticalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                Text("PIN", fontSize = 11.sp, fontWeight = FontWeight.SemiBold, letterSpacing = 1.4.sp, color = TvTokens.TextTertiary)
                                Text(
                                    state.pin.ifBlank { "------" },
                                    fontSize = 42.sp,
                                    fontWeight = FontWeight.Medium,
                                    fontFamily = FontFamily.Monospace,
                                    color = TvTokens.TextPrimary,
                                    letterSpacing = 5.sp,
                                )
                                Text(
                                    "Device ID  ${if (state.fingerprint.isNotBlank()) TlsPinning.first8(state.fingerprint) else "--------"}",
                                    fontSize = 14.sp,
                                    fontFamily = FontFamily.Monospace,
                                    color = TvTokens.TextSecondary,
                                )
                                if (state.pairingModeActive && pairSecondsLeft > 0) {
                                    Text(
                                        "Hides in ${pairSecondsLeft / 60}:%02d".format(pairSecondsLeft % 60),
                                        fontSize = 13.sp,
                                        color = TvTokens.TextTertiary,
                                    )
                                }
                            }
                        }
                    }

                    !hasPaired || mergedDevices.isEmpty() -> {
                        Column(
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Text("Pair your first device", fontSize = 36.sp, fontWeight = FontWeight.SemiBold, color = TvTokens.TextPrimary, letterSpacing = (-0.6).sp)
                            Text(
                                state.lastMessage ?: "Select Pair below to show a pairing PIN.",
                                fontSize = 16.sp,
                                color = if (state.lastMessageIsError) TvTokens.Destructive else TvTokens.TextSecondary,
                            )
                            if (localNetworkDenied) {
                                Spacer(Modifier.height(6.dp))
                                TvButton("Open settings", primary = false) { openAppSettings() }
                            }
                        }
                    }

                    else -> {
                        Column(
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(20.dp),
                        ) {
                            Column(
                                horizontalAlignment = Alignment.CenterHorizontally,
                                verticalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                Text("Ready", fontSize = 40.sp, fontWeight = FontWeight.SemiBold, color = TvTokens.TextPrimary, letterSpacing = (-0.8).sp)
                                Text(
                                    state.lastMessage ?: "Send files from paired devices.",
                                    fontSize = 16.sp,
                                    color = if (state.lastMessageIsError) TvTokens.Destructive else TvTokens.TextSecondary,
                                )
                                if (localNetworkDenied) {
                                    Spacer(Modifier.height(6.dp))
                                    TvButton("Open settings", primary = false) { openAppSettings() }
                                }
                            }

                            if (mergedDevices.size <= 3) {
                                Row(
                                    horizontalArrangement = Arrangement.spacedBy(20.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    mergedDevices.forEach { d ->
                                        CenteredDeviceTile(d, tileW, tileH)
                                    }
                                }
                            } else {
                                LazyRow(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.spacedBy(20.dp, Alignment.CenterHorizontally),
                                ) {
                                    items(mergedDevices, key = { it.id }) { d ->
                                        CenteredDeviceTile(d, tileW, tileH)
                                    }
                                }
                            }
                        }
                    }
                }
            }

            // BOTTOM ACTION TILES: ALL dark when unfocused; ONLY the focused tile turns white with black icon/label.
            val resultVisible = state.lastReceiveResultCount > 0 && state.currentReceive == null && state.currentSend == null
            val upToResult = when {
                !resultVisible -> FocusRequester.Cancel
                state.lastReceiveLatest != null -> resultOpenFocus
                else -> resultDoneFocus
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(16.dp),
            ) {
                TvActionTile(
                    label = if (showPairingCard) "Cancel pairing" else "Pair",
                    icon = TvActionIcon.PAIR,
                    modifier = Modifier
                        .weight(1f)
                        .focusRequester(pairTileFocus)
                        .focusProperties {
                            left = FocusRequester.Cancel
                            right = sendTileFocus
                            up = upToResult
                            down = FocusRequester.Cancel
                        },
                ) {
                    if (showPairingCard) {
                        pendingMainTileFocus = TvMainFocus.PAIR
                        TvReceiverState.update { it.copy(pairingModeActive = false, pairingExpiresAtMs = 0L) }
                    } else {
                        pendingMainTileFocus = TvMainFocus.PAIR
                        TvReceiverState.update {
                            it.copy(
                                pairingModeActive = true,
                                pairingExpiresAtMs = System.currentTimeMillis() + 120_000L,
                                lastMessage = null,
                                lastReceiveResultCount = 0,
                                lastReceiveLatest = null,
                            )
                        }
                    }
                }
                TvActionTile(
                    label = "Send",
                    icon = TvActionIcon.SEND,
                    modifier = Modifier
                        .weight(1f)
                        .focusRequester(sendTileFocus)
                        .focusProperties {
                            left = pairTileFocus
                            right = receivedTileFocus
                            up = upToResult
                            down = FocusRequester.Cancel
                        },
                ) { openSendPicker() }
                TvActionTile(
                    label = "Received",
                    icon = TvActionIcon.RECEIVED,
                    modifier = Modifier
                        .weight(1f)
                        .focusRequester(receivedTileFocus)
                        .focusProperties {
                            left = sendTileFocus
                            right = settingsTileFocus
                            up = upToResult
                            down = FocusRequester.Cancel
                        },
                ) { screen = TvScreen.HISTORY }
                TvActionTile(
                    label = "Settings",
                    icon = TvActionIcon.SETTINGS,
                    modifier = Modifier
                        .weight(1f)
                        .focusRequester(settingsTileFocus)
                        .focusProperties {
                            left = receivedTileFocus
                            right = FocusRequester.Cancel
                            up = upToResult
                            down = FocusRequester.Cancel
                        },
                ) {
                    showPinInSettings = false
                    screen = TvScreen.SETTINGS
                }
            }
        }
    }

    @Composable
    private fun CenteredDeviceTile(d: TvDisplayDevice, widthDp: Int, heightDp: Int) {
        val kind = TvDeviceDeduper.guessDeviceKind(d.alias)
        Column(
            modifier = Modifier
                .size(width = widthDp.dp, height = heightDp.dp)
                .background(TvTokens.Surface1, RoundedCornerShape(20.dp))
                .border(1.dp, TvTokens.Border, RoundedCornerShape(20.dp))
                .padding(24.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center,
        ) {
            DeviceVectorIcon(kind, TvTokens.TextPrimary, Modifier.size(56.dp))
            Spacer(Modifier.height(14.dp))
            Text(
                d.alias,
                fontSize = 18.sp,
                fontWeight = FontWeight.Medium,
                color = TvTokens.TextPrimary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Spacer(Modifier.height(6.dp))
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Box(
                    modifier = Modifier
                        .size(8.dp)
                        .clip(CircleShape)
                        .background(if (d.isOnline) TvTokens.Online else TvTokens.OfflineDot),
                )
                Text(
                    if (d.isOnline) "Online" else "Offline",
                    fontSize = 14.sp,
                    color = if (d.isOnline) TvTokens.TextSecondary else TvTokens.TextTertiary,
                )
            }
        }
    }

    @Composable
    private fun TvActionTile(
        label: String,
        icon: TvActionIcon,
        modifier: Modifier = Modifier,
        onClick: () -> Unit,
    ) {
        var focused by remember { mutableStateOf(false) }
        val activator = remember { TvKeyActivator() }
        val scale by animateFloatAsState(
            targetValue = if (focused) 1.02f else 1f,
            animationSpec = tween(durationMillis = TvTokens.FocusAnimMs),
            label = "tvActionTile",
        )
        val shape = RoundedCornerShape(18.dp)
        // Strictly dark when unfocused; ONLY the focused tile turns white with black icon & label.
        val bg = if (focused) TvTokens.TextPrimary else TvTokens.Surface1
        val fg = if (focused) TvTokens.Canvas else TvTokens.TextPrimary
        val borderColor = if (focused) TvTokens.TextPrimary else TvTokens.Border

        Box(
            modifier = modifier
                .height(84.dp)
                .graphicsLayer {
                    scaleX = scale
                    scaleY = scale
                }
                .background(bg, shape)
                .border(BorderStroke(if (focused) 2.dp else 1.dp, borderColor), shape)
                .tvInteractive(activator, { focused = it }, onClick),
            contentAlignment = Alignment.Center,
        ) {
            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                ActionVectorIcon(icon, fg, Modifier.size(28.dp))
                Text(label, fontSize = 15.sp, fontWeight = FontWeight.Medium, color = fg, maxLines = 1)
            }
        }
    }

    @Composable
    private fun HistoryTvScreen(state: TvUiSnapshot) {
        val entries = state.history
        val listState = rememberLazyListState()
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(horizontal = 48.dp, vertical = 32.dp),
            verticalArrangement = Arrangement.spacedBy(18.dp),
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(48.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Text("Received history", fontSize = 28.sp, fontWeight = FontWeight.SemiBold, color = TvTokens.TextPrimary)
                Text(
                    TransferHistoryCodec.formatCount(entries.size),
                    fontSize = 15.sp,
                    color = TvTokens.TextSecondary,
                    modifier = Modifier.padding(top = 4.dp),
                )
                Spacer(Modifier.weight(1f))
                if (entries.isNotEmpty()) {
                    TvButton("Clear", destructive = true, compact = true) {
                        showClearHistoryConfirm = true
                    }
                }
                TvButton("Back", primary = false, compact = true, modifier = Modifier.focusRequester(primaryFocus)) {
                    pendingMainTileFocus = TvMainFocus.RECEIVED
                    screen = TvScreen.MAIN
                }
            }

            if (entries.isEmpty()) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f)
                        .background(TvTokens.Surface1, RoundedCornerShape(16.dp))
                        .border(1.dp, TvTokens.Border, RoundedCornerShape(16.dp)),
                    contentAlignment = Alignment.Center,
                ) {
                    Text("No transfer history yet.", fontSize = 18.sp, color = TvTokens.TextTertiary)
                }
            } else {
                LazyColumn(
                    state = listState,
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f),
                    contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 8.dp, vertical = 6.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    items(entries, key = { it.id }) { entry ->
                        val (kind, label) = TvDeviceDeduper.classifyFile(entry.fileName, entry.mimeType)
                        val dirWord = if (entry.direction == HistoryDirection.SENT) "Sent to ${entry.deviceAlias}" else "From ${entry.deviceAlias}"
                        val sub = "$dirWord  ·  $label  ·  ${Protocol.formatBytes(entry.sizeBytes)}  ·  ${formatShortTime(entry.timestampMs)}"
                        ReceivedFileRow(entry.fileName, sub, kind) {
                            openHistoryItem(entry)
                        }
                    }
                }
            }
        }
    }

    @Composable
    private fun ReceivedFileRow(
        name: String,
        subtitle: String,
        kind: TvFileKind,
        modifier: Modifier = Modifier,
        onFocused: (Boolean) -> Unit = {},
        onClick: () -> Unit,
    ) {
        var focused by remember { mutableStateOf(false) }
        val activator = remember { TvKeyActivator() }
        val scale by animateFloatAsState(
            targetValue = if (focused) 1.015f else 1f,
            animationSpec = tween(durationMillis = TvTokens.FocusAnimMs),
            label = "tvFileRow",
        )
        Row(
            modifier = modifier
                .fillMaxWidth()
                .graphicsLayer {
                    scaleX = scale
                    scaleY = scale
                }
                .background(TvTokens.Surface2, RoundedCornerShape(10.dp))
                .border(BorderStroke(if (focused) 2.5.dp else 1.dp, if (focused) TvTokens.FocusBorder else TvTokens.Border), RoundedCornerShape(10.dp))
                .tvInteractive(activator, {
                    focused = it
                    onFocused(it)
                }, onClick)
                .padding(horizontal = 14.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Box(
                modifier = Modifier
                    .size(36.dp)
                    .background(TvTokens.Surface1, RoundedCornerShape(8.dp))
                    .border(1.dp, TvTokens.Border, RoundedCornerShape(8.dp)),
                contentAlignment = Alignment.Center,
            ) {
                FileVectorIcon(kind, TvTokens.TextPrimary, Modifier.size(18.dp))
            }
            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(name, fontSize = 15.sp, fontWeight = FontWeight.Medium, color = TvTokens.TextPrimary, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(subtitle, fontSize = 12.sp, color = TvTokens.TextSecondary)
            }
            Row(
                modifier = Modifier
                    .background(if (focused) TvTokens.TextPrimary else TvTokens.Surface1, RoundedCornerShape(8.dp))
                    .border(1.dp, if (focused) TvTokens.TextPrimary else TvTokens.BorderStrong, RoundedCornerShape(8.dp))
                    .padding(horizontal = 12.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                CheckCircleIcon(if (focused) TvTokens.Canvas else TvTokens.Online, Modifier.size(14.dp))
                Text(
                    "Open",
                    fontSize = 13.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = if (focused) TvTokens.Canvas else TvTokens.TextPrimary,
                )
            }
        }
    }

    @Composable
    private fun SettingsTvScreen(state: TvUiSnapshot) {
        val onlineFps = state.discoveredPeers.map { it.fingerprint }.toSet()
        val mergedDevices = TvDeviceDeduper.merge(
            trusted = state.trustedSenders,
            targets = store.loadPairedTargets(),
            legacyAliases = state.authorizedSenders,
            onlineFingerprints = onlineFps,
        )
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(horizontal = 44.dp, vertical = 24.dp),
            verticalArrangement = Arrangement.spacedBy(18.dp),
        ) {
            TvHeader(alias = state.deviceName.ifBlank { store.deviceName() }, isReady = true, statusLabel = "Settings")

            // Settings rows card
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(TvTokens.Surface1, RoundedCornerShape(14.dp))
                    .border(1.dp, TvTokens.Border, RoundedCornerShape(14.dp))
                    .padding(18.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    TvButton(
                        label = if (showPinInSettings) "Hide PIN" else "Show PIN",
                        primary = true,
                        modifier = Modifier.focusRequester(primaryFocus),
                    ) { showPinInSettings = !showPinInSettings }
                    TvButton("Regenerate PIN", primary = false) { showRegenPinConfirm = true }
                    TvButton("Rename TV", primary = false) { showRenameDialog = true }
                    Spacer(Modifier.weight(1f))
                    TvButton("Back", primary = false) {
                        pendingMainTileFocus = TvMainFocus.SETTINGS
                        showPinInSettings = false
                        screen = TvScreen.MAIN
                    }
                }
                if (showPinInSettings) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .background(TvTokens.Surface2, RoundedCornerShape(10.dp))
                            .border(1.dp, TvTokens.Border, RoundedCornerShape(10.dp))
                            .padding(horizontal = 18.dp, vertical = 14.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text("PIN  ${state.pin}", fontSize = 28.sp, fontFamily = FontFamily.Monospace, fontWeight = FontWeight.Medium, color = TvTokens.TextPrimary)
                        Text("Device ID  ${TlsPinning.first8(state.fingerprint)}", fontSize = 16.sp, fontFamily = FontFamily.Monospace, color = TvTokens.TextSecondary)
                    }
                }
                Text("Receive folder: Downloads/DropIT", fontSize = 15.sp, color = TvTokens.TextSecondary)
                if (store.isBlocklistCorrupt()) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .background(TvTokens.Surface2, RoundedCornerShape(10.dp))
                            .border(1.dp, TvTokens.Destructive, RoundedCornerShape(10.dp))
                            .padding(horizontal = 16.dp, vertical = 12.dp),
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            "Blocked-device list is damaged. Receiving is paused for safety.",
                            fontSize = 15.sp,
                            color = TvTokens.TextPrimary,
                            modifier = Modifier.weight(1f),
                        )
                        TvButton("Reset blocklist", destructive = true) { showResetBlocklistConfirm = true }
                    }
                }
            }

            Text("PAIRED DEVICES", fontSize = 11.sp, fontWeight = FontWeight.SemiBold, letterSpacing = 1.4.sp, color = TvTokens.TextTertiary)
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f)
                    .background(TvTokens.Surface1, RoundedCornerShape(14.dp))
                    .border(1.dp, TvTokens.Border, RoundedCornerShape(14.dp))
                    .padding(18.dp),
            ) {
                if (mergedDevices.isEmpty()) {
                    Text("No paired devices.", fontSize = 17.sp, color = TvTokens.TextSecondary)
                } else {
                    LazyColumn(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        items(mergedDevices, key = { it.id }) { dev ->
                            val sub = if (dev.isTrustedSecure) "Paired securely" else "PIN paired"
                            TvRowCard(dev.alias, sub, "Forget") {
                                if (dev.isTrustedSecure && dev.fingerprint.isNotEmpty()) {
                                    forgetTrustedTarget = TrustedSenderRecord(dev.fingerprint, dev.alias, 0L, null)
                                } else if (dev.isSendTarget) {
                                    store.forgetPairedTarget(dev.fingerprint)
                                    TvReceiverState.update { it.copy(hasPaired = store.hasAnyPairedSender()) }
                                } else {
                                    store.forgetAuthorizedSender(dev.alias)
                                    TvReceiverState.update {
                                        it.copy(
                                            authorizedSenders = store.loadAuthorizedSenders(),
                                            hasPaired = store.hasAnyPairedSender(),
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    @Composable
    private fun SendPickerScreen(state: TvUiSnapshot) {
        val targets = TvDeviceDeduper.resolveSendTargets(
            trusted = state.trustedSenders,
            targets = store.loadPairedTargets(),
            peers = state.discoveredPeers,
        )
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(horizontal = 44.dp, vertical = 24.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
                Text("Send file", fontSize = 28.sp, fontWeight = FontWeight.SemiBold, color = TvTokens.TextPrimary)
                Spacer(Modifier.weight(1f))
                if (targets.isEmpty()) {
                    TvButton("Pair device", primary = true) { screen = TvScreen.PAIR_OUTGOING }
                }
                TvButton("Back", primary = false, modifier = Modifier.focusRequester(primaryFocus)) {
                    pendingMainTileFocus = TvMainFocus.SEND
                    screen = TvScreen.MAIN
                }
            }
            if (storagePermDenied) {
                Text("Storage permission is needed to browse Downloads.", fontSize = 18.sp, color = TvTokens.Destructive)
                TvButton("Grant permission", primary = true) { openSendPicker() }
            } else if (selectedSendFile != null) {
                val f = selectedSendFile!!
                Text("Send \"${f.name}\" (${Protocol.formatBytes(f.size)}) to:", fontSize = 20.sp, color = TvTokens.TextPrimary)
                if (targets.isEmpty()) {
                    Text("No paired receiver yet. Select Pair device first.", fontSize = 17.sp, color = TvTokens.TextSecondary)
                } else {
                    LazyColumn(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        items(targets, key = { it.id }) { t ->
                            val sub = when {
                                t.isMutualTls && t.ip.isNotBlank() -> "Paired securely · No PIN needed"
                                t.isMutualTls -> "Paired securely · Open receiver on Wi-Fi"
                                else -> "PIN paired"
                            }
                            TvRowCard(t.alias, sub, "Send") {
                                if (t.ip.isBlank()) {
                                    TvReceiverState.update {
                                        it.copy(lastMessage = "Open CircleDrop on ${t.alias} on this Wi-Fi first.", lastMessageIsError = true)
                                    }
                                    screen = TvScreen.MAIN
                                } else {
                                    startSend(f, t)
                                }
                            }
                        }
                    }
                }
            } else if (localFiles.isEmpty()) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(TvTokens.Surface1, RoundedCornerShape(14.dp))
                        .border(1.dp, TvTokens.Border, RoundedCornerShape(14.dp))
                        .padding(24.dp),
                ) {
                    Text("No files found in Downloads/DropIT or media folders.", fontSize = 18.sp, color = TvTokens.TextSecondary)
                }
            } else {
                LazyColumn(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    items(localFiles, key = { it.file.absolutePath }) { f ->
                        TvRowCard(f.name, Protocol.formatBytes(f.size), "Select") {
                            if (targets.size == 1) startSend(f, targets[0]) else selectedSendFile = f
                        }
                    }
                }
            }
        }
    }

    @Composable
    private fun PairOutgoingScreen(state: TvUiSnapshot) {
        val peers = state.discoveredPeers
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(horizontal = 44.dp, vertical = 24.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
                Text("Pair device to send to", fontSize = 28.sp, fontWeight = FontWeight.SemiBold, color = TvTokens.TextPrimary)
                Spacer(Modifier.weight(1f))
                TvButton("Back", primary = false, modifier = Modifier.focusRequester(primaryFocus)) { screen = TvScreen.MAIN }
            }
            if (peers.isEmpty()) {
                Text("Open CircleDrop on your laptop or phone on the same Wi-Fi.", fontSize = 18.sp, color = TvTokens.TextSecondary)
            } else {
                LazyColumn(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    items(peers.filter { it.protocol == "https" }, key = { it.fingerprint }) { dev ->
                        TvRowCard(dev.alias, "Available on Wi-Fi", "Pair") {
                            lifecycleScope.launch {
                                val fp = withContext(Dispatchers.IO) {
                                    runCatching { TlsPinning.probeServerFingerprint(dev.ip, dev.port) }.getOrNull()
                                }
                                if (fp != null) {
                                    pendingOutgoingPair = dev to fp
                                } else {
                                    TvReceiverState.update {
                                        it.copy(lastMessage = "Could not connect securely to ${dev.alias}.", lastMessageIsError = true)
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    @Composable
    private fun TransferProgressBox(
        title: String,
        fileName: String,
        bytesSent: Long,
        bytesTotal: Long,
        bytesPerSec: Double,
        action: @Composable () -> Unit = {},
    ) {
        val frac = if (bytesTotal > 0) (bytesSent.toFloat() / bytesTotal.toFloat()).coerceIn(0f, 1f) else 0f
        val pct = (frac * 100f).toInt()
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .background(TvTokens.Surface2, RoundedCornerShape(12.dp))
                .border(1.dp, TvTokens.Border, RoundedCornerShape(12.dp))
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                Text(title, fontSize = 17.sp, fontWeight = FontWeight.Medium, color = TvTokens.TextPrimary)
                Text("$pct%", fontSize = 26.sp, fontWeight = FontWeight.Light, color = TvTokens.TextPrimary)
            }
            Text(fileName, fontSize = 15.sp, color = TvTokens.TextSecondary, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(4.dp)
                    .clip(RoundedCornerShape(99.dp))
                    .background(TvTokens.Border),
            ) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth(frac)
                        .height(4.dp)
                        .clip(RoundedCornerShape(99.dp))
                        .background(TvTokens.Online),
                )
            }
            Text(
                "${Protocol.formatBytes(bytesSent)} / ${Protocol.formatBytes(bytesTotal)}  ·  ${Protocol.formatSpeedMbPerSec(bytesPerSec)}",
                fontSize = 14.sp,
                fontFamily = FontFamily.Monospace,
                color = TvTokens.TextSecondary,
            )
            action()
        }
    }

    private fun Modifier.tvInteractive(
        activator: TvKeyActivator,
        onFocused: (Boolean) -> Unit,
        onClick: () -> Unit,
    ): Modifier = this
        .onFocusChanged {
            if (!it.isFocused) activator.reset()
            onFocused(it.isFocused)
        }
        .onKeyEvent { ev ->
            val native = ev.nativeKeyEvent
            when (activator.onKey(native.keyCode, native.action, native.repeatCount)) {
                KeyDecision.IGNORED -> false
                KeyDecision.CONSUMED -> true
                KeyDecision.ACTIVATE -> {
                    onClick()
                    true
                }
            }
        }
        .clickable(onClick = onClick)

    @Composable
    private fun TvButton(
        label: String,
        primary: Boolean = false,
        destructive: Boolean = false,
        compact: Boolean = false,
        modifier: Modifier = Modifier,
        onClick: () -> Unit,
    ) {
        var focused by remember { mutableStateOf(false) }
        val activator = remember { TvKeyActivator() }
        val scale by animateFloatAsState(
            targetValue = if (focused) 1.02f else 1f,
            animationSpec = tween(durationMillis = TvTokens.FocusAnimMs),
            label = "tvBtnScale",
        )
        val bg = when {
            primary -> TvTokens.TextPrimary
            else -> TvTokens.Surface2
        }
        val fg = when {
            primary -> TvTokens.Canvas
            destructive -> TvTokens.Destructive
            else -> TvTokens.TextPrimary
        }
        val outerBorderColor = when {
            focused -> TvTokens.FocusBorder
            primary -> Color.Transparent
            else -> TvTokens.BorderStrong
        }
        val shape = RoundedCornerShape(10.dp)
        val innerShape = RoundedCornerShape(8.dp)

        // Outer white border + dark gap reserved on primary pills so focus is unmistakable with zero jitter.
        Box(
            modifier = modifier
                .graphicsLayer {
                    scaleX = scale
                    scaleY = scale
                }
                .then(
                    if (primary) {
                        Modifier
                            .border(
                                BorderStroke(2.5.dp, if (focused) TvTokens.FocusBorder else Color.Transparent),
                                shape,
                            )
                            .padding(3.dp)
                            .background(bg, innerShape)
                    } else {
                        Modifier
                            .background(bg, shape)
                            .border(BorderStroke(if (focused) 2.5.dp else 1.dp, outerBorderColor), shape)
                    },
                )
                .tvInteractive(activator, { focused = it }, onClick)
                .padding(horizontal = if (compact) 14.dp else 20.dp, vertical = if (compact) 9.dp else 12.dp),
            contentAlignment = Alignment.Center,
        ) {
            Text(label, fontSize = if (compact) 15.sp else 17.sp, fontWeight = FontWeight.Medium, color = fg)
        }
    }

    @Composable
    private fun TvRowCard(title: String, subtitle: String, badge: String, onClick: () -> Unit) {
        var focused by remember { mutableStateOf(false) }
        val activator = remember { TvKeyActivator() }
        val scale by animateFloatAsState(
            targetValue = if (focused) 1.015f else 1f,
            animationSpec = tween(durationMillis = TvTokens.FocusAnimMs),
            label = "tvRowScale",
        )
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .graphicsLayer {
                    scaleX = scale
                    scaleY = scale
                }
                .background(TvTokens.Surface2, RoundedCornerShape(10.dp))
                .border(BorderStroke(if (focused) 2.dp else 1.dp, if (focused) TvTokens.FocusBorder else TvTokens.Border), RoundedCornerShape(10.dp))
                .tvInteractive(activator, { focused = it }, onClick)
                .padding(horizontal = 16.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(title, fontSize = 17.sp, fontWeight = FontWeight.Medium, color = TvTokens.TextPrimary, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(subtitle, fontSize = 14.sp, color = TvTokens.TextSecondary)
            }
            Text(
                badge,
                fontSize = 15.sp,
                fontWeight = FontWeight.Medium,
                color = if (badge == "Forget") TvTokens.Destructive else TvTokens.TextPrimary,
                modifier = Modifier.padding(start = 12.dp),
            )
        }
    }
}

// --- Zero-overhead crisp Canvas vector icons ---

private enum class TvActionIcon { PAIR, SEND, RECEIVED, SETTINGS }

@Composable
private fun ActionVectorIcon(icon: TvActionIcon, tint: Color, modifier: Modifier) {
    Canvas(modifier = modifier) {
        val w = size.width
        val h = size.height
        val s = Stroke(width = w * 0.08f, cap = StrokeCap.Round, join = StrokeJoin.Round)
        when (icon) {
            TvActionIcon.PAIR -> {
                drawCircle(tint, radius = w * 0.34f, style = s)
                drawLine(tint, Offset(w * 0.5f, h * 0.33f), Offset(w * 0.5f, h * 0.67f), strokeWidth = w * 0.08f, cap = StrokeCap.Round)
                drawLine(tint, Offset(w * 0.33f, h * 0.5f), Offset(w * 0.67f, h * 0.5f), strokeWidth = w * 0.08f, cap = StrokeCap.Round)
            }
            TvActionIcon.SEND -> {
                drawLine(tint, Offset(w * 0.5f, h * 0.68f), Offset(w * 0.5f, h * 0.18f), strokeWidth = w * 0.08f, cap = StrokeCap.Round)
                val p = Path().apply {
                    moveTo(w * 0.28f, h * 0.39f)
                    lineTo(w * 0.5f, h * 0.17f)
                    lineTo(w * 0.72f, h * 0.39f)
                }
                drawPath(p, tint, style = s)
                drawLine(tint, Offset(w * 0.2f, h * 0.82f), Offset(w * 0.8f, h * 0.82f), strokeWidth = w * 0.08f, cap = StrokeCap.Round)
            }
            TvActionIcon.RECEIVED -> {
                drawLine(tint, Offset(w * 0.5f, h * 0.18f), Offset(w * 0.5f, h * 0.66f), strokeWidth = w * 0.08f, cap = StrokeCap.Round)
                val p = Path().apply {
                    moveTo(w * 0.28f, h * 0.45f)
                    lineTo(w * 0.5f, h * 0.67f)
                    lineTo(w * 0.72f, h * 0.45f)
                }
                drawPath(p, tint, style = s)
                drawLine(tint, Offset(w * 0.2f, h * 0.82f), Offset(w * 0.8f, h * 0.82f), strokeWidth = w * 0.08f, cap = StrokeCap.Round)
            }
            TvActionIcon.SETTINGS -> {
                drawCircle(tint, radius = w * 0.17f, style = s)
                for (i in 0 until 8) {
                    val ang = Math.toRadians(i * 45.0)
                    val x1 = (w * 0.5f + kotlin.math.cos(ang) * w * 0.28f).toFloat()
                    val y1 = (h * 0.5f + kotlin.math.sin(ang) * h * 0.28f).toFloat()
                    val x2 = (w * 0.5f + kotlin.math.cos(ang) * w * 0.4f).toFloat()
                    val y2 = (h * 0.5f + kotlin.math.sin(ang) * h * 0.4f).toFloat()
                    drawLine(tint, Offset(x1, y1), Offset(x2, y2), strokeWidth = w * 0.085f, cap = StrokeCap.Round)
                }
            }
        }
    }
}

@Composable
private fun DeviceVectorIcon(kind: TvDeviceKind, tint: Color, modifier: Modifier) {
    Canvas(modifier = modifier) {
        val w = size.width
        val h = size.height
        val s = Stroke(width = w * 0.09f, cap = StrokeCap.Round, join = StrokeJoin.Round)
        when (kind) {
            TvDeviceKind.PHONE -> {
                drawRoundRect(tint, Offset(w * 0.24f, h * 0.08f), Size(w * 0.52f, h * 0.84f), CornerRadius(w * 0.1f), style = s)
                drawLine(tint, Offset(w * 0.42f, h * 0.78f), Offset(w * 0.58f, h * 0.78f), strokeWidth = w * 0.09f, cap = StrokeCap.Round)
            }
            TvDeviceKind.LAPTOP -> {
                drawRoundRect(tint, Offset(w * 0.12f, h * 0.2f), Size(w * 0.76f, h * 0.52f), CornerRadius(w * 0.08f), style = s)
                drawLine(tint, Offset(w * 0.04f, h * 0.8f), Offset(w * 0.96f, h * 0.8f), strokeWidth = w * 0.09f, cap = StrokeCap.Round)
            }
            TvDeviceKind.TV -> {
                drawRoundRect(tint, Offset(w * 0.08f, h * 0.18f), Size(w * 0.84f, h * 0.56f), CornerRadius(w * 0.08f), style = s)
                drawLine(tint, Offset(w * 0.3f, h * 0.86f), Offset(w * 0.7f, h * 0.86f), strokeWidth = w * 0.09f, cap = StrokeCap.Round)
                drawLine(tint, Offset(w * 0.5f, h * 0.74f), Offset(w * 0.5f, h * 0.86f), strokeWidth = w * 0.09f, cap = StrokeCap.Round)
            }
        }
    }
}

@Composable
private fun FileVectorIcon(kind: TvFileKind, tint: Color, modifier: Modifier) {
    Canvas(modifier = modifier) {
        val w = size.width
        val h = size.height
        val s = Stroke(width = w * 0.09f, cap = StrokeCap.Round, join = StrokeJoin.Round)
        when (kind) {
            TvFileKind.VIDEO -> {
                drawRoundRect(tint, Offset(w * 0.08f, h * 0.2f), Size(w * 0.84f, h * 0.6f), CornerRadius(w * 0.1f), style = s)
                val p = Path().apply {
                    moveTo(w * 0.42f, h * 0.36f)
                    lineTo(w * 0.66f, h * 0.5f)
                    lineTo(w * 0.42f, h * 0.64f)
                    close()
                }
                drawPath(p, tint)
            }
            TvFileKind.IMAGE -> {
                drawRoundRect(tint, Offset(w * 0.1f, h * 0.16f), Size(w * 0.8f, h * 0.68f), CornerRadius(w * 0.1f), style = s)
                drawCircle(tint, radius = w * 0.08f, center = Offset(w * 0.33f, h * 0.37f))
                val p = Path().apply {
                    moveTo(w * 0.18f, h * 0.74f)
                    lineTo(w * 0.46f, h * 0.48f)
                    lineTo(w * 0.64f, h * 0.65f)
                    lineTo(w * 0.76f, h * 0.54f)
                    lineTo(w * 0.86f, h * 0.74f)
                }
                drawPath(p, tint, style = s)
            }
            TvFileKind.AUDIO -> {
                drawCircle(tint, radius = w * 0.13f, center = Offset(w * 0.34f, h * 0.72f), style = s)
                drawLine(tint, Offset(w * 0.47f, h * 0.72f), Offset(w * 0.47f, h * 0.2f), strokeWidth = w * 0.09f, cap = StrokeCap.Round)
                drawLine(tint, Offset(w * 0.47f, h * 0.2f), Offset(w * 0.76f, h * 0.32f), strokeWidth = w * 0.09f, cap = StrokeCap.Round)
            }
            TvFileKind.APK -> {
                drawRoundRect(tint, Offset(w * 0.18f, h * 0.34f), Size(w * 0.64f, h * 0.5f), CornerRadius(w * 0.1f), style = s)
                drawLine(tint, Offset(w * 0.5f, h * 0.12f), Offset(w * 0.5f, h * 0.34f), strokeWidth = w * 0.09f, cap = StrokeCap.Round)
                drawLine(tint, Offset(w * 0.34f, h * 0.54f), Offset(w * 0.5f, h * 0.7f), strokeWidth = w * 0.09f, cap = StrokeCap.Round)
                drawLine(tint, Offset(w * 0.66f, h * 0.54f), Offset(w * 0.5f, h * 0.7f), strokeWidth = w * 0.09f, cap = StrokeCap.Round)
            }
            TvFileKind.DOCUMENT, TvFileKind.GENERIC -> {
                drawRoundRect(tint, Offset(w * 0.18f, h * 0.1f), Size(w * 0.64f, h * 0.8f), CornerRadius(w * 0.08f), style = s)
                drawLine(tint, Offset(w * 0.32f, h * 0.38f), Offset(w * 0.68f, h * 0.38f), strokeWidth = w * 0.08f, cap = StrokeCap.Round)
                drawLine(tint, Offset(w * 0.32f, h * 0.56f), Offset(w * 0.68f, h * 0.56f), strokeWidth = w * 0.08f, cap = StrokeCap.Round)
                if (kind == TvFileKind.DOCUMENT) {
                    drawLine(tint, Offset(w * 0.32f, h * 0.72f), Offset(w * 0.54f, h * 0.72f), strokeWidth = w * 0.08f, cap = StrokeCap.Round)
                }
            }
        }
    }
}

@Composable
private fun CheckCircleIcon(tint: Color, modifier: Modifier) {
    Canvas(modifier = modifier) {
        val w = size.width
        val h = size.height
        val s = Stroke(width = w * 0.12f, cap = StrokeCap.Round, join = StrokeJoin.Round)
        drawCircle(tint, radius = w * 0.44f, style = s)
        val p = Path().apply {
            moveTo(w * 0.3f, h * 0.52f)
            lineTo(w * 0.44f, h * 0.66f)
            lineTo(w * 0.72f, h * 0.36f)
        }
        drawPath(p, tint, style = s)
    }
}
