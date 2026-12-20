package io.github.mangi.nexo.agent.accessibility

import android.app.Application
import android.graphics.Rect
import android.view.accessibility.AccessibilityNodeInfo
import io.github.mangi.nexo.agent.device.ScrollDirection
import io.github.mangi.nexo.agent.virtualdisplay.VirtualDisplayLease
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.util.ReflectionHelpers

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class AccessibilityModularExtractionTest {

    @Test
    fun nodeCollectorCapturesCachesAndValidatesSnapshots() {
        withConnectedService { service ->
            val root = AccessibilityNodeInfo.obtain().apply {
                packageName = "example.modular"
                className = "android.widget.Button"
                text = "提交订单"
                viewIdResourceName = "example.modular:id/submit"
                isVisibleToUser = true
                isEnabled = true
                isClickable = true
                setBoundsInScreen(Rect(10, 20, 200, 100))
            }
            shadowOf(service).setRootInActiveWindow(root)

            val snapshot = service.captureNodeSnapshot(maxNodes = 20)
            assertNotNull(snapshot)
            assertEquals("example.modular", snapshot!!.packageName)
            assertEquals(1, snapshot.nodes.size)
            assertEquals("提交订单", snapshot.nodes[0].text)
            assertSame(snapshot, service.findCachedSnapshot(snapshot.id))

            val invalidIndex = service.nodeCollector.validateNode(snapshot, index = 99)
            assertTrue(invalidIndex is AccessibilityNodeValidation.Invalid)
            assertEquals("INVALID_NODE_INDEX", (invalidIndex as AccessibilityNodeValidation.Invalid).result.code)
        }
    }

    @Test
    fun scrollEngineRejectsNonScrollableNodeAndSelectsScrollCandidate() {
        withConnectedService { service ->
            val root = AccessibilityNodeInfo.obtain().apply {
                packageName = "example.scroll"
                className = "android.widget.TextView"
                text = "静态标题"
                isVisibleToUser = true
                isEnabled = true
                isScrollable = false
                setBoundsInScreen(Rect(0, 0, 300, 120))
            }
            shadowOf(service).setRootInActiveWindow(root)

            val snapshot = service.captureNodeSnapshot(maxNodes = 20)!!
            val client = requireNotNull(AgentAccessibilityBridge.client(service))
            val scrollRes = client.scrollNode(snapshot, 0, ScrollDirection.DOWN)
            assertFalse(scrollRes.ok)
            assertEquals("NOT_SCROLLABLE", scrollRes.code)

            val best = service.scrollEngine.findBestScrollableNode(root, ScrollDirection.DOWN)
            assertSame(root, best)
        }
    }

    @Test
    fun actionExecutorHandlesClipboardAndGlobalActionsAndMainThreadScreenshotGuard() {
        withConnectedService { service ->
            val copy = service.copyToClipboard("Nexo Stage 4A")
            assertTrue(copy.ok)
            assertEquals("CLIPBOARD_SET", copy.method)

            val read = service.readClipboard()
            assertTrue(read.ok)
            assertEquals("Nexo Stage 4A", read.text)

            val home = service.globalActionResult("HOME")
            assertTrue(home.ok)
            assertEquals("GLOBAL_ACTION_HOME", home.method)

            val badAction = service.globalActionResult("UNKNOWN_ACTION")
            assertFalse(badAction.ok)
            assertEquals("INVALID_ARGUMENT", badAction.code)

            // Main-thread invocation of screenshot capturer returns unavailable cleanly without blocking.
            val mainThreadCap = service.captureDisplayScreenshot(0)
            assertNull(mainThreadCap.bitmap)
            assertFalse(mainThreadCap.complete)

            var submittedCallback = false
            val exclCap = service.captureScreenshotExcludingOverlays(emptySet()) { submittedCallback = true }
            assertTrue(submittedCallback)
            assertNull(exclCap.bitmap)
        }
    }

    @Test
    fun displayGuardRejectsUnownedVirtualTargetsWithoutSubmittingInput() {
        val lease = VirtualDisplayLease("owner", "session", 7)
        var calls = 0
        val guard = accessibilityDispatchGuard(lease, verifyLeaseInProcess = true)
        assertFalse(guard.dispatch(9) { calls++ })
        assertFalse(accessibilityDispatchGuard(null, true).dispatch(9) { calls++ })
        assertEquals(0, calls)
        assertTrue(accessibilityDispatchGuard(null, true).dispatch(0) { calls++ })
        assertTrue(accessibilityDispatchGuard(null, false).dispatch(9) { calls++ })
        assertEquals(2, calls)
    }

    @Test
    fun indexedTextFailureAfterDispatchIsUnknownAndNeverRetried() {
        withConnectedService { service ->
            val root = AccessibilityNodeInfo.obtain().apply {
                packageName = "example.editor"
                className = "android.widget.EditText"
                text = "old"
                isVisibleToUser = true
                isEnabled = true
                isEditable = true
                isFocused = true
                setBoundsInScreen(Rect(10, 20, 200, 100))
            }
            var writes = 0
            shadowOf(root).setRefreshReturnValue(true)
            shadowOf(root).setOnPerformActionListener { action, _ ->
                if (action == AccessibilityNodeInfo.ACTION_SET_TEXT) {
                    writes++
                    error("reply lost after input")
                }
                true
            }
            shadowOf(service).setRootInActiveWindow(root)
            val snapshot = service.captureNodeSnapshot(maxNodes = 20)!!
            assertEquals("INVALID_NODE_INDEX", service.setTextNode(snapshot, 99, "new").code)
            assertEquals(0, writes)
            assertEquals("ACTION_OUTCOME_UNKNOWN", service.setTextNode(snapshot, 0, "new").code)
            assertEquals(1, writes)
        }
    }

    @Test
    fun preInterruptedRequestDoesNotSubmitMainThreadActions() {
        withConnectedService { service ->
            try {
                Thread.currentThread().interrupt()
                var called = false
                assertNull(service.runOnMainSync { called = true })
                assertFalse(called)
                assertTrue(Thread.currentThread().isInterrupted)
            } finally {
                Thread.interrupted()
            }
        }
    }

    private inline fun withConnectedService(block: (AgentAccessibilityService) -> Unit) {
        val controller = Robolectric.buildService(AgentAccessibilityService::class.java).create()
        val service = controller.get()
        try {
            ReflectionHelpers.callInstanceMethod<Unit>(service, "onServiceConnected")
            block(service)
        } finally {
            controller.destroy()
        }
    }
}
