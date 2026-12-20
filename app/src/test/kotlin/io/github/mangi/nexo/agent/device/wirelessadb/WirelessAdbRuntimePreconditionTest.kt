package io.github.mangi.nexo.agent.device.wirelessadb

import io.github.mangi.nexo.agent.device.deviceRuntime
import android.app.Application
import android.content.Context
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class WirelessAdbRuntimePreconditionTest {
    @Test fun inputAndReadsPreservePreflightFailureReasons() {
        val context = RuntimeEnvironment.getApplication()
        WirelessAdbRuntime.initialize(context)
        val preferences = context.getSharedPreferences("wireless_adb", Context.MODE_PRIVATE)
        preferences.edit().clear().commit()
        assertUnavailable(context, WirelessAdbRuntime.ConnectionResult.NotPaired)

        WirelessAdbIdentityStore(context).markPaired("adb-0123456789ABCD")
        assertUnavailable(context, WirelessAdbRuntime.ConnectionResult.IdentityUnavailable)

        WirelessAdbRuntime.setEnabled(context, false)
        assertUnavailable(context, WirelessAdbRuntime.ConnectionResult.Disabled)
    }

    private fun assertUnavailable(context: Context, expected: WirelessAdbRuntime.ConnectionResult) {
        assertFalse(WirelessAdbRuntime.canAttemptConnection(context))
        val snapshot = deviceRuntime.capture(context).wirelessAdb
        assertFalse(snapshot.connected)
        assertFalse(snapshot.canAttempt)
        assertEquals(expected, snapshot.unavailableReason)
        assertEquals(expected, WirelessAdbRuntime.checkConnection(context))
        assertEquals(expected.code, WirelessAdbRuntime.inputText(context, "fixture").errorCode)
        assertEquals(expected.code, WirelessAdbRuntime.readUiTree(context).readFailureCode())
        assertEquals(expected.code, WirelessAdbRuntime.readWindowState(context).readFailureCode())
        assertEquals(expected.code, WirelessAdbRuntime.readDisplaySize(context).readFailureCode())
        assertEquals(expected.code, WirelessAdbRuntime.captureScreenshot(context).readFailureCode())
    }
}
