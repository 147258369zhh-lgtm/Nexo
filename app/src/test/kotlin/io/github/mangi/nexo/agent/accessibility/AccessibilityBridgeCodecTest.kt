package io.github.mangi.nexo.agent.accessibility

import android.app.Application
import android.graphics.Rect
import io.github.mangi.nexo.AppProcessPolicy
import io.github.mangi.nexo.agent.device.ScrollDirection
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], application = Application::class)
class AccessibilityBridgeCodecTest {
    @Test
    fun nodeAndScrollResultsRoundTripCleanly() {
        val action = NodeActionResult(
            ok = true,
            code = "OK",
            message = "点击成功",
            method = "ACTION_CLICK",
            clipboardWritten = true,
            verified = true,
        )
        val decodedAction = AgentAccessibilityBridgeCodec.decodeNodeActionResult(
            AgentAccessibilityBridgeCodec.encodeNodeActionResult(action),
        )
        assertEquals(action, decodedAction)

        val scroll = ScrollActionResult(
            ok = true,
            direction = ScrollDirection.UP,
            moved = true,
            atBoundary = false,
            code = "",
            message = "",
            method = "ACTION_SCROLL_BACKWARD",
            deltaY = -420,
            verifiedBy = "scroll_event",
            elapsedMs = 123L,
            targetIndex = 7,
        )
        val decodedScroll = AgentAccessibilityBridgeCodec.decodeScrollActionResult(
            AgentAccessibilityBridgeCodec.encodeScrollActionResult(scroll),
        )
        assertEquals(scroll, decodedScroll)
    }

    @Test
    fun snapshotAndScreenshotMetaRoundTripCleanly() {
        val node = UiNode(
            index = 3,
            text = "确认发送",
            desc = "发送按钮",
            className = "android.widget.Button",
            packageName = "com.example.app",
            viewId = "com.example.app:id/send",
            bounds = Rect(10, 20, 110, 80),
            clickable = true,
            longClickable = false,
            scrollable = false,
            focused = true,
            editable = false,
            password = false,
            enabled = true,
            checked = true,
            selected = false,
            hint = "请输入",
        )
        val snap = NodeSnapshot(
            id = "o42",
            serviceToken = 99L,
            packageName = "com.example.app",
            windowId = 12,
            contentGeneration = 5L,
            capturedAtElapsedMs = 888L,
            truncated = true,
            indexedNodes = emptyList(),
            displayId = 2,
            prebuiltNodes = listOf(node),
        )
        val decodedSnap = AgentAccessibilityBridgeCodec.decodeSnapshot(
            AgentAccessibilityBridgeCodec.encodeSnapshot(snap),
        )
        assertEquals("o42", decodedSnap.id)
        assertEquals("com.example.app", decodedSnap.packageName)
        assertEquals(2, decodedSnap.displayId)
        assertTrue(decodedSnap.truncated)
        assertEquals(1, decodedSnap.nodes.size)
        assertEquals(node.bounds, decodedSnap.nodes.single().bounds)
        assertEquals(true, decodedSnap.nodes.single().checked)

        val meta = AgentAccessibilityBridgeCodec.encodeScreenshotMeta(
            ScreenshotCaptureResult(
                bitmap = null,
                complete = false,
                expectedWindows = 3,
                capturedWindows = 2,
                missingWindowIds = listOf(9),
                failureCodes = mapOf(9 to 4),
                timedOut = false,
                criticalWindowMissing = true,
            ),
            pngPath = "/tmp/shot.png",
        )
        val decodedMeta = AgentAccessibilityBridgeCodec.decodeScreenshotResult(meta, bitmap = null)
        assertEquals(3, decodedMeta.expectedWindows)
        assertEquals(2, decodedMeta.capturedWindows)
        assertEquals(listOf(9), decodedMeta.missingWindowIds)
        assertEquals(4, decodedMeta.failureCodes[9])
        assertNull(decodedMeta.bitmap)
    }

    @Test
    fun appProcessPolicyIsolatesAccessibilityAndPluginSandboxes() {
        val pkg = "io.github.zhh_lgtm.nexo"
        assertTrue(AppProcessPolicy.isAccessibilityProcess("$pkg:accessibility", pkg))
        assertTrue(AppProcessPolicy.isPlugin2Sandbox("$pkg:plugin2_sandbox", pkg))
        assertTrue(AppProcessPolicy.isLightweightIsolatedProcess("$pkg:accessibility", pkg))
        assertTrue(AppProcessPolicy.isLightweightIsolatedProcess("$pkg:plugin2_sandbox:p2_abc", pkg))
        assertFalse(AppProcessPolicy.isLightweightIsolatedProcess(pkg, pkg))
        assertTrue(AppProcessPolicy.shouldInitializeFullRuntime(pkg, pkg))
        assertFalse(AppProcessPolicy.shouldInitializeFullRuntime("$pkg:accessibility", pkg))
    }
}
