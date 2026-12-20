package io.github.mangi.nexo.agent.accessibility

import io.github.mangi.nexo.agent.virtualdisplay.VirtualDisplayLease
import android.app.Application
import android.content.pm.ProviderInfo
import android.os.Binder
import android.os.Bundle
import android.os.Parcel
import io.github.mangi.nexo.agent.device.GestureFallbackPolicy
import io.github.mangi.nexo.agent.device.ScrollDirection
import io.github.zhh_lgtm.nexo.run.DeviceExecutionChannel
import io.github.zhh_lgtm.nexo.run.DeviceExecutionStage
import io.github.zhh_lgtm.nexo.run.RunExecutionScope
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowContentResolver

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class AccessibilityRemoteActionTest {
    private val context get() = RuntimeEnvironment.getApplication()
    private val client get() = AgentAccessibilityBridge.remoteClient(context)
    private val calls = mutableListOf<String>()

    @After fun cleanUp() = AgentAccessibilityBridge.clearCachedBinder()

    private fun install(respond: (() -> String?)? = null) {
        AgentAccessibilityBridge.clearCachedBinder()
        val fakeBinder = object : Binder() {
            override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
                data.enforceInterface(AccessibilityConnection.DESCRIPTOR)
                calls += JSONObject(requireNotNull(data.readString())).getString("op")
                reply?.writeNoException()
                reply?.writeString(respond?.invoke())
                return true
            }
        }
        val provider = object : AgentAccessibilityBridgeProvider() {
            override fun call(method: String, arg: String?, extras: Bundle?): Bundle =
                Bundle().apply { if (respond != null) putBinder(AccessibilityConnection.KEY_BINDER, fakeBinder) }
        }
        val authority = AgentAccessibilityBridge.authority(context)
        provider.attachInfo(context, ProviderInfo().apply { this.authority = authority })
        ShadowContentResolver.registerProviderInternal(authority, provider)
    }

    @Test fun absentBinderDoesNotClaimDispatch() {
        install()
        assertEquals("ACCESSIBILITY_DISCONNECTED", client.inputTextFocused("a").code)
        assertEquals("GESTURE_NOT_DISPATCHED", client.gestureTap(4f, 5f).code)
        assertTrue(calls.isEmpty())
    }

    @Test fun staleLeaseRejectsBeforeRemoteActionDispatch() {
        install { error("no IPC is permitted") }
        val lease = VirtualDisplayLease("owner", "stale", 7)
        val result = client.gestureTap(4f, 5f, displayId = 9, expectedLease = lease)
        assertEquals("DISPLAY_LEASE_EXPIRED", result.code)
        assertTrue(calls.isEmpty())
    }

    @Test fun missingReplyAfterDispatchBlocksReplayOnEveryWritePath() {
        install { null }
        val snapshot = NodeSnapshot("o1", 2L, "example", 3, 4L, 5L, false, emptyList())
        val actions = listOf(
            client.gestureTap(4f, 5f), client.gestureSwipe(4f, 5f, 12f, 15f, 80L),
            client.inputTextFocused("a"), client.setTextNode(snapshot, 0, "b"),
            client.pasteText("c"), client.imeEnter(), client.globalActionResult("HOME"),
            client.copyToClipboard("d"), client.clickNode(snapshot, 0), client.longClickNode(snapshot, 0, 500L),
        )
        for (result in actions) {
            assertEquals("ACTION_OUTCOME_UNKNOWN", result.code)
            assertFalse(GestureFallbackPolicy.mayFallbackToRoot(result.code))
        }
        val scroll = client.scrollNode(snapshot, 2, ScrollDirection.UP)
        assertEquals("ACTION_OUTCOME_UNKNOWN", scroll.code)
        assertEquals(2, scroll.targetIndex)
        assertEquals(ScrollDirection.UP, scroll.direction)
        assertEquals("ACTION_OUTCOME_UNKNOWN", client.scrollCurrent(ScrollDirection.LEFT).code)
        assertEquals(12, calls.size)
        assertEquals(12, calls.distinct().size)
    }

    @Test fun brokenRepliesDoNotAuthorizeRetryButExplicitRejectionDoes() {
        val rejected = NodeActionResult.failure("GESTURE_NOT_DISPATCHED", "rejected")
        fun envelope() = JSONObject().put("ok", true).put("result", AgentAccessibilityBridgeCodec.encodeNodeActionResult(rejected))
        var response = ""
        install { response }
        for (raw in listOf(
            "{", envelope().toString() + "trailing",
            envelope().put("ok", false).toString(),
            envelope().put("error", "unexpected").toString(),
            JSONObject().put("ok", true).put("error", "ACCESSIBILITY_DISCONNECTED").toString(),
            envelope().apply { getJSONObject("result").remove("ok") }.toString(),
        )) {
            response = raw
            assertEquals("ACTION_OUTCOME_UNKNOWN", client.gestureTap(4f, 5f).code)
        }
        response = envelope().toString()
        assertEquals(rejected, client.gestureTap(4f, 5f))
        val scroll = ScrollActionResult.boundary(ScrollDirection.UP, "", null, 1L)
        response = envelope().put("result", AgentAccessibilityBridgeCodec.encodeScrollActionResult(scroll)).toString()
        assertEquals("ACTION_OUTCOME_UNKNOWN", client.scrollCurrent(ScrollDirection.DOWN).code)
        assertEquals(scroll, client.scrollCurrent(ScrollDirection.UP))
        assertEquals(9, calls.size)
    }

    @Test fun interruptionPreservesFlagAndDoesNotAllowFallback() {
        install { null }
        val remote = client
        try {
            Thread.currentThread().interrupt()
            val failure = runCatching { remote.imeEnter() }.exceptionOrNull()
            assertTrue(failure is InterruptedException)
            assertTrue(Thread.currentThread().isInterrupted)
        } finally {
            Thread.interrupted()
        }
        assertTrue(calls.isEmpty())
    }

    @Test fun stopBetweenTraceAndTransactIsPropagatedBeforeBinderWrite() {
        install { null }
        val aborted = IllegalStateException("aborted")
        val scope = object : RunExecutionScope() {
            var stopped = false
            override fun registerCancel(cancel: () -> Unit): AutoCloseable? = null
            override fun throwIfCancelled() = Unit
            override fun throwIfStopped() { if (stopped) throw aborted }
            override fun recordDeviceExecution(channel: DeviceExecutionChannel, stage: DeviceExecutionStage) {
                if (stage == DeviceExecutionStage.REQUEST_STARTED) stopped = true
            }
        }
        val failure = runCatching { scope.withSyncScope { client.copyToClipboard("x") } }.exceptionOrNull()
        assertSame(aborted, failure)
        assertTrue(calls.isEmpty())
    }
}
