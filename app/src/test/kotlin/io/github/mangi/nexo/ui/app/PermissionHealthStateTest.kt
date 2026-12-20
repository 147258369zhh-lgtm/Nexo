package io.github.mangi.nexo.ui.app

import io.github.mangi.nexo.ui.model.PermissionHealthItemUi
import io.github.mangi.nexo.ui.model.PermissionHealthUiState
import io.github.mangi.nexo.ui.model.PermissionStatusUi
import io.github.mangi.nexo.ui.model.PrivilegedControlUi
import io.github.mangi.nexo.ui.model.WirelessAdbUi
import io.github.mangi.nexo.ui.components.channelSummary
import io.github.zhh_lgtm.nexo.kernel.api.PrivilegedServerState
import io.github.zhh_lgtm.nexo.kernel.api.PrivilegedTier
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PermissionHealthStateTest {
    @Test
    fun notificationPolicyActionOnlyAppearsWhileAccessIsMissing() {
        val missing = notificationPolicyPermissionHealthItem(granted = false)
        assertEquals(PermissionStatusUi.Missing, missing.status)
        assertEquals("设置", missing.primaryActionLabel)

        val granted = notificationPolicyPermissionHealthItem(granted = true)
        assertEquals(PermissionStatusUi.Available, granted.status)
        assertEquals(null, granted.primaryActionLabel)
    }

    @Test
    fun optionalRootIsNotCountedAsAFaultButDisconnectedAccessibilityIs() {
        val root = PermissionHealthItemUi("root", "Root", "", PermissionStatusUi.Disabled, null, requiredForCore = false)
        val accessibility = PermissionHealthItemUi("accessibility", "Accessibility", "", PermissionStatusUi.Warning, "Settings")
        assertEquals(0, PermissionHealthUiState(listOf(root)).issueCount)
        assertEquals(1, PermissionHealthUiState(listOf(root, accessibility)).issueCount)
        assertEquals(0, PermissionHealthUiState(listOf(root, accessibility.copy(status = PermissionStatusUi.Available))).issueCount)
    }

    @Test
    fun channelSummaryRejectsWrongUidAndShowsRevocationAndAdbActivation() {
        val wrongUid = PermissionHealthUiState(
            items = emptyList(),
            privilegedControl = PrivilegedControlUi(
                serverState = PrivilegedServerState.CONNECTED,
                serverTier = PrivilegedTier.TIER_1_ROOT,
                rootGranted = true,
                uid = 2000,
            ),
        ).channelSummary()
        assertTrue(wrongUid.contains("Root (uid=0) 已授权"))
        assertTrue(!wrongUid.contains("Root (uid=0) 激活中"))

        val revoked = PermissionHealthUiState(
            items = emptyList(),
            privilegedControl = PrivilegedControlUi(rootRevoked = true, wirelessAdbRevoked = true),
        ).channelSummary()
        assertTrue(revoked.contains("Root (uid=0) 已撤销"))
        assertTrue(revoked.contains("Wireless ADB (uid=2000) 已撤销"))

        val adbActive = PermissionHealthUiState(
            items = emptyList(),
            wirelessAdb = WirelessAdbUi(paired = true, enabled = true, connected = true),
            privilegedControl = PrivilegedControlUi(
                serverState = PrivilegedServerState.CONNECTED,
                serverTier = PrivilegedTier.TIER_2_WIRELESS_ADB,
                wirelessAdbReady = true,
                uid = 2000,
            ),
        ).channelSummary()
        assertTrue(adbActive.contains("Wireless ADB (uid=2000) 激活中"))
    }
}
