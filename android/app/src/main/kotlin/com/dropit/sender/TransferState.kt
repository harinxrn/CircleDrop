package com.dropit.sender

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

sealed class TransferStatus {
    data object Idle : TransferStatus()

    data class Running(
        val filesDone: Int,
        val filesTotal: Int,
        val bytesSent: Long,
        val bytesTotal: Long,
        val bytesPerSec: Double,
        val currentLabel: String,
        val fileStates: List<com.dropit.core.OutgoingFileState> = emptyList(),
    ) : TransferStatus()

    data class Completed(
        val filesTotal: Int,
        val bytesTotal: Long,
        val skippedCount: Int = 0,
    ) : TransferStatus()

    data class Failed(
        val message: String,
        val needsPinRetry: Boolean = false,
        val fingerprintChanged: Boolean = false,
        val removedByReceiver: Boolean = false,
        val deviceId: String? = null,
    ) : TransferStatus()

    data class Cancelled(
        val filesCompleted: Int = 0,
        val filesTotal: Int = 0,
    ) : TransferStatus()
}

object TransferState {
    private val _status = MutableStateFlow<TransferStatus>(TransferStatus.Idle)
    val status: StateFlow<TransferStatus> = _status.asStateFlow()

    fun update(next: TransferStatus) {
        _status.value = next
    }

    fun reset() {
        _status.value = TransferStatus.Idle
    }
}
