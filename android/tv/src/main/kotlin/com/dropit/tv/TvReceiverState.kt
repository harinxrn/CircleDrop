package com.dropit.tv

import com.dropit.core.DiscoveredDevice
import com.dropit.core.HistoryEntry
import com.dropit.core.PendingPairRequest
import com.dropit.core.ReceiveEvent
import com.dropit.core.ReceivedFileEntry
import com.dropit.core.TrustedSenderRecord
import com.dropit.core.UploadProgress
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

data class TvUiSnapshot(
    val running: Boolean = false,
    val status: String = "Starting…",
    val localIp: String = "",
    val port: Int = 53317,
    val deviceName: String = "",
    val fingerprint: String = "",
    val pin: String = "",
    val hasPaired: Boolean = false,
    val trustedSenders: List<TrustedSenderRecord> = emptyList(),
    val authorizedSenders: List<String> = emptyList(),
    val discoveredPeers: List<DiscoveredDevice> = emptyList(),
    val pendingPairRequest: PendingPairRequest? = null,
    val pairingModeActive: Boolean = false,
    val pairingExpiresAtMs: Long = 0L,
    val currentReceive: ReceiveEvent.Progress? = null,
    val currentSend: UploadProgress? = null,
    val lastMessage: String? = null,
    val lastMessageIsError: Boolean = false,
    val receivedFiles: List<ReceivedFileEntry> = emptyList(),
    val history: List<HistoryEntry> = emptyList(),
    val lastReceiveResultCount: Int = 0,
    val lastReceiveLatest: ReceivedFileEntry? = null,
)

object TvReceiverState {
    private val _state = MutableStateFlow(TvUiSnapshot())
    val state: StateFlow<TvUiSnapshot> = _state.asStateFlow()

    fun update(transform: (TvUiSnapshot) -> TvUiSnapshot) {
        _state.value = transform(_state.value)
    }
}
