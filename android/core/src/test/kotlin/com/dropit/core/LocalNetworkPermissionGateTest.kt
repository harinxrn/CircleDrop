package com.dropit.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LocalNetworkPermissionGateTest {
    @Test
    fun olderAndroidSkipsRuntimeCheckAndPrompt() {
        assertFalse(LocalNetworkPermissionGate.isRequired(36))
        assertEquals(
            LocalNetworkPermissionGate.Decision.Allow,
            LocalNetworkPermissionGate.evaluate(sdkInt = 36, isGranted = false, alreadyPrompted = false),
        )
        assertEquals(
            LocalNetworkPermissionGate.Decision.Allow,
            LocalNetworkPermissionGate.evaluate(sdkInt = 28, isGranted = false, alreadyPrompted = true),
        )
    }

    @Test
    fun grantedAllowsAndDeniedOrRevokedAfterPairingRequiresPromptOrSettings() {
        assertTrue(LocalNetworkPermissionGate.isRequired(37))

        // Already granted -> allow.
        assertEquals(
            LocalNetworkPermissionGate.Decision.Allow,
            LocalNetworkPermissionGate.evaluate(sdkInt = 37, isGranted = true, alreadyPrompted = false, hasPairedDevices = true),
        )

        // Denied / revoked after pairing -> must NOT skip check; prompt first.
        assertEquals(
            LocalNetworkPermissionGate.Decision.RequestPermission,
            LocalNetworkPermissionGate.evaluate(sdkInt = 37, isGranted = false, alreadyPrompted = false, hasPairedDevices = true),
        )

        // Still denied after prompting -> direct user to App Settings.
        assertEquals(
            LocalNetworkPermissionGate.Decision.OpenSettings,
            LocalNetworkPermissionGate.evaluate(sdkInt = 37, isGranted = false, alreadyPrompted = true, hasPairedDevices = true),
        )

        // Once granted after denial -> receiver start allowed immediately without re-pairing.
        assertEquals(
            LocalNetworkPermissionGate.Decision.Allow,
            LocalNetworkPermissionGate.evaluate(sdkInt = 37, isGranted = true, alreadyPrompted = true, hasPairedDevices = true),
        )
    }
}
