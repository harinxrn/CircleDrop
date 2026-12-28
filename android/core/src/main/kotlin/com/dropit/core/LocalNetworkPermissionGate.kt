package com.dropit.core

/**
 * Shared runtime gate for Android's `ACCESS_LOCAL_NETWORK` permission (API 37+).
 * Ensures phone and TV behave identically and never silently skip receiver startup.
 */
object LocalNetworkPermissionGate {
    const val PERMISSION = "android.permission.ACCESS_LOCAL_NETWORK"
    const val MIN_SDK_REQUIRING_RUNTIME = 37
    const val DENIED_MESSAGE =
        "Local network permission is needed for CircleDrop to find and receive from devices."

    sealed class Decision {
        data object Allow : Decision()
        data object RequestPermission : Decision()
        data object OpenSettings : Decision()
    }

    fun isRequired(sdkInt: Int): Boolean = sdkInt >= MIN_SDK_REQUIRING_RUNTIME

    fun evaluate(
        sdkInt: Int,
        isGranted: Boolean,
        alreadyPrompted: Boolean,
        hasPairedDevices: Boolean = false,
    ): Decision {
        // Existing paired devices must NEVER bypass the local-network permission check.
        @Suppress("UNUSED_EXPRESSION")
        hasPairedDevices
        if (!isRequired(sdkInt)) return Decision.Allow
        if (isGranted) return Decision.Allow
        return if (!alreadyPrompted) Decision.RequestPermission else Decision.OpenSettings
    }
}
