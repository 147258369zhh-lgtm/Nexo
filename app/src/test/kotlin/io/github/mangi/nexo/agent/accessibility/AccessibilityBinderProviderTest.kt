package io.github.mangi.nexo.agent.accessibility

import android.app.Application
import android.content.pm.ProviderInfo
import android.os.Binder
import android.os.IBinder
import android.os.Parcel
import android.os.Process
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowBinder
import org.robolectric.util.ReflectionHelpers

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class AccessibilityBinderProviderTest {
    private val context get() = RuntimeEnvironment.getApplication()

    @After fun restoreUid() = ShadowBinder.setCallingUid(Process.myUid())

    private fun provider() = AgentAccessibilityBridgeProvider().also { provider ->
        provider.attachInfo(context, ProviderInfo().apply {
            authority = AgentAccessibilityBridge.authority(context)
        })
    }

    private fun binder(provider: AgentAccessibilityBridgeProvider): IBinder =
        requireNotNull(provider.call(AccessibilityConnection.METHOD_GET_BINDER, null, null)
            .getBinder(AccessibilityConnection.KEY_BINDER))

    private fun transact(binder: IBinder, request: String): JSONObject {
        val input = Parcel.obtain()
        val output = Parcel.obtain()
        try {
            input.writeInterfaceToken(AccessibilityConnection.DESCRIPTOR)
            input.writeString(request)
            assertTrue(binder.transact(AccessibilityConnection.TRANSACT_CALL, input, output, 0))
            output.readException()
            return JSONObject(requireNotNull(output.readString()))
        } finally {
            input.recycle()
            output.recycle()
        }
    }

    @Test fun providerAndAcquiredBinderRejectForeignUid() {
        val provider = provider()
        val endpoint = binder(provider)
        ShadowBinder.setCallingUid(Process.myUid() + 1)
        assertTrue(Binder.getCallingUid() != Process.myUid())
        val lookup = runCatching { binder(provider) }.exceptionOrNull()
        assertEquals("ACCESSIBILITY_BRIDGE_CALLER_DENIED", lookup?.message)
        val call = runCatching { transact(endpoint, """{"op":"ping"}""") }.exceptionOrNull()
        assertEquals("ACCESSIBILITY_BRIDGE_CALLER_DENIED", call?.message)
    }

    @Test fun authenticatedRequestsRespectServiceLifecycleAndCachedSnapshotIdentity() {
        val endpoint = binder(provider())
        fun ping() = transact(endpoint, """{"op":"ping"}""").getBoolean("available")
        assertFalse(ping())
        assertEquals("INVALID_JSON", transact(endpoint, "{").getString("error"))
        val click = """{"op":"clickNode","snapshotId":"missing","index":0}"""
        assertEquals("ACCESSIBILITY_DISCONNECTED", transact(endpoint, click).getString("error"))
        val controller = Robolectric.buildService(AgentAccessibilityService::class.java).create()
        try {
            ReflectionHelpers.callInstanceMethod<Unit>(controller.get(), "onServiceConnected")
            assertTrue(ping())
            val history = transact(endpoint, """{"op":"health_history"}""").getJSONObject("history")
            assertTrue(history.getBoolean("connected"))
            assertEquals("STALE_OBSERVATION", transact(endpoint, click).getJSONObject("result").getString("code"))
        } finally {
            controller.destroy()
        }
        assertFalse(ping())
    }
}
