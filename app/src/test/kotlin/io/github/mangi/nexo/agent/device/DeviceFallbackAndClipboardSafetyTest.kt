package io.github.mangi.nexo.agent.device

import android.app.Application
import android.content.ClipData
import android.graphics.Rect
import android.os.Handler
import android.os.HandlerThread
import io.github.mangi.nexo.agent.capability.NexoCapabilityPolicyAdapter
import io.github.mangi.nexo.agent.device.privileged.ClipboardPasteException
import io.github.mangi.nexo.agent.device.privileged.ClipboardWriteOutcome
import io.github.mangi.nexo.agent.device.privileged.NexoPrivilegedServerClient
import io.github.mangi.nexo.agent.device.privileged.PrivilegedDaemonLaunchResult
import io.github.mangi.nexo.agent.device.privileged.PrivilegedDaemonLauncher
import io.github.mangi.nexo.agent.device.privileged.PrivilegedRpcFramingAndDispatchTest
import io.github.mangi.nexo.agent.device.privileged.PrivilegedRpcServerSession
import io.github.mangi.nexo.agent.device.privileged.executeClipboardPaste
import io.github.mangi.nexo.agent.device.wirelessadb.WirelessAdbRuntime
import io.github.mangi.nexo.agent.runtime.AgentRunCancelledException
import io.github.mangi.nexo.agent.tool.AgentToolCapabilities
import io.github.mangi.nexo.agent.tool.AgentToolRequirements
import io.github.mangi.nexo.core.AgentLogger
import io.github.zhh_lgtm.nexo.application.api.CapabilityAuthorization
import io.github.zhh_lgtm.nexo.kernel.api.EffectClass
import io.github.zhh_lgtm.nexo.kernel.api.HostKind
import io.github.zhh_lgtm.nexo.kernel.api.PrivilegedServerState
import io.github.zhh_lgtm.nexo.kernel.api.PrivilegedTier
import io.github.zhh_lgtm.nexo.kernel.api.ReplayPolicy
import io.github.zhh_lgtm.nexo.kernel.api.ToolDescriptor
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class DeviceFallbackAndClipboardSafetyTest {
    @Test
    fun closedControllerStopsBeforeSleepingOrQueryingTheDevice() {
        val controller = RootShellDeviceController(logger = NoOpLogger, rootAvailable = { error("no probe") })
        controller.close()
        assertThrows(AgentRunCancelledException::class.java) { controller.waitMs(100) }
        assertThrows(AgentRunCancelledException::class.java) { controller.waitForPackage("app.test", 500) }
    }


    @Test
    fun capabilityPolicyAuthorizesGuiControlWithTier1RootEvenWhenAccessibilityAndWirelessAdbUnavailable() {
        val guiTool = ToolDescriptor(
            id = "tap",
            namespace = "device",
            shortDescription = "tap",
            modelDescription = "tap",
            inputSchemaRef = "nexo://tool/tap",
            effectClass = EffectClass.GUI_ACTION,
            replayPolicy = ReplayPolicy.REQUIRE_USER,
            timeoutMs = 10_000L,
            hostKind = HostKind.NATIVE_ANDROID,
            requiredCapabilities = setOf("device.gui_control"),
        )
        val rootOnlyCaps = AgentToolCapabilities(
            rootAvailable = true,
            accessibilityAvailable = false,
            accessibilityRecoveryAvailable = false,
            wirelessAdbAvailable = false,
        )
        val rootAuth = NexoCapabilityPolicyAdapter.authorize(
            descriptor = guiTool,
            capabilities = rootOnlyCaps,
            taskId = "task-root-fallback",
            highRiskApproved = true,
        )
        assertTrue(rootAuth is CapabilityAuthorization.Allowed)

        val noChannelsCaps = rootOnlyCaps.copy(rootAvailable = false)
        val deniedAuth = NexoCapabilityPolicyAdapter.authorize(
            descriptor = guiTool,
            capabilities = noChannelsCaps,
            taskId = "task-no-channels",
            highRiskApproved = true,
        )
        assertTrue(deniedAuth is CapabilityAuthorization.Denied)
    }

    @Test
    fun clipboardPasteUsesLoopedHandlerThreadForChineseTextAndRestoresPreviousClip() {
        val thread = HandlerThread("NexoPrivClipboard").apply { start() }
        val handler = Handler(thread.looper)
        val clipboardSlot = AtomicReference("old-secret-clipboard")
        val pastedValues = mutableListOf<String>()
        val workerThreadName = AtomicReference<String>()
        try {
            val startedMs = System.nanoTime() / 1_000_000L
            executeClipboardPaste(
                postOnClipboardThread = { action -> handler.post(action) },
                writeClipboard = {
                    workerThreadName.set(Thread.currentThread().name)
                    val previous = ClipData.newPlainText("prev", clipboardSlot.get())
                    clipboardSlot.set("你好世界，Nexo 2.0")
                    ClipboardWriteOutcome(succeeded = true, previousClip = previous)
                },
                restoreClipboard = { saved ->
                    saved?.getItemAt(0)?.text?.toString()?.let(clipboardSlot::set)
                },
                injectPasteKey = { pastedValues += clipboardSlot.get() },
                timeoutMs = 1_500L,
                prePasteDelayMs = 5L,
                postPasteDelayMs = 5L,
            )
            val elapsedMs = (System.nanoTime() / 1_000_000L) - startedMs
            assertTrue("Expected prompt completion without 1.5s hang, took ${elapsedMs}ms", elapsedMs < 1_000L)
            assertEquals("NexoPrivClipboard", workerThreadName.get())
            assertEquals(listOf("你好世界，Nexo 2.0"), pastedValues)
            assertEquals("old-secret-clipboard", clipboardSlot.get())
        } finally {
            thread.quitSafely()
        }
    }

    @Test
    fun clipboardPasteNeverSendsKeycodePasteOnTimeoutOrFailure() {
        val pasteCount = AtomicInteger(0)

        // Case 1: un-looped / stalled handler where latch.await returns false -> MUST NOT paste stale clipboard!
        val timeoutErr = assertThrows(ClipboardPasteException::class.java) {
            executeClipboardPaste(
                postOnClipboardThread = { true }, // accepted into queue, never executed
                writeClipboard = { ClipboardWriteOutcome(succeeded = true) },
                restoreClipboard = {},
                injectPasteKey = { pasteCount.incrementAndGet() },
                timeoutMs = 30L,
                prePasteDelayMs = 0L,
                postPasteDelayMs = 0L,
            )
        }
        assertEquals("CLIPBOARD_WRITE_TIMEOUT", timeoutErr.code)
        assertEquals(0, pasteCount.get())

        // Case 2: clipboard write throws -> MUST NOT send KEYCODE_PASTE!
        val throwErr = assertThrows(ClipboardPasteException::class.java) {
            executeClipboardPaste(
                postOnClipboardThread = { action -> action(); true },
                writeClipboard = { throw SecurityException("clipboard denied") },
                restoreClipboard = {},
                injectPasteKey = { pasteCount.incrementAndGet() },
                timeoutMs = 100L,
                prePasteDelayMs = 0L,
                postPasteDelayMs = 0L,
            )
        }
        assertEquals("CLIPBOARD_WRITE_FAILED", throwErr.code)
        assertEquals(0, pasteCount.get())

        // Case 3: clipboard verification mismatch -> MUST NOT send KEYCODE_PASTE!
        val mismatchErr = assertThrows(ClipboardPasteException::class.java) {
            executeClipboardPaste(
                postOnClipboardThread = { action -> action(); true },
                writeClipboard = { ClipboardWriteOutcome(succeeded = false, errorMessage = "stale") },
                restoreClipboard = {},
                injectPasteKey = { pasteCount.incrementAndGet() },
                timeoutMs = 100L,
                prePasteDelayMs = 0L,
                postPasteDelayMs = 0L,
            )
        }
        assertEquals("CLIPBOARD_WRITE_FAILED", mismatchErr.code)
        assertEquals(0, pasteCount.get())
    }

    @Test
    fun rootInputTextShellFallbackUsesRootShellAndNeverRoutesToWirelessAdb() {
        val context = RuntimeEnvironment.getApplication()
        val capturedRootCommands = mutableListOf<String>()
        val failingPrivClient = NexoPrivilegedServerClient(
            rootAvailable = { true },
            wirelessAdbAvailable = { false },
            rootLauncher = PrivilegedDaemonLauncher { _, _ ->
                PrivilegedDaemonLaunchResult(ok = false, errorCode = "UNAVAILABLE")
            },
            retryCooldownMs = 60_000L,
        )
        val focusedEditNode = RootShellDeviceController.UiNode(
            index = 0,
            text = "",
            desc = "搜索框",
            className = "android.widget.EditText",
            packageName = "example.target",
            viewId = "example.target:id/search",
            bounds = Rect(10, 10, 300, 90),
            clickable = true,
            longClickable = false,
            scrollable = false,
            focused = true,
            editable = true,
            password = false,
            enabled = true,
        )
        val transport = DeviceRootShellTransport(
            logger = NoOpLogger,
            rootAvailable = { true },
            context = context,
            suTextRunnerOverride = { command, _ ->
                capturedRootCommands += command
                ShellTextResult(exitCode = 0, output = "")
            },
            uiNodesDumperOverride = { _, _ -> listOf(focusedEditNode) },
            rootImeOverride = { _, _ -> ShellTextResult(exitCode = -1, output = "IME_UNAVAILABLE") },
        )
        val controller = RootShellDeviceController(
            logger = NoOpLogger,
            rootAvailable = { true },
            context = context,
            privilegedClient = failingPrivClient,
            shellTransportOverride = transport,
        )
        try {
            val result = JSONObject(controller.inputText("hello_nexo"))
            assertTrue(result.getBoolean("ok"))
            assertEquals("root_shell", result.getString("executor"))
            assertEquals(listOf("input text 'hello_nexo'"), capturedRootCommands)
        } finally {
            controller.close()
            failingPrivClient.close()
        }
    }

    @Test
    fun pressKeyPasteWorksOnTier2WirelessAdbPrivilegedServerMatchingExposurePolicy() {
        val fakeAdbOps = PrivilegedRpcFramingAndDispatchTest.FakeSystemOps(2000, PrivilegedTier.TIER_2_WIRELESS_ADB)
        var adbSession: PrivilegedRpcServerSession? = null
        val adbClient = NexoPrivilegedServerClient(
            rootAvailable = { false },
            wirelessAdbAvailable = { true },
            wirelessAdbLauncher = PrivilegedDaemonLauncher { _, cfg ->
                val s = PrivilegedRpcServerSession(cfg, fakeAdbOps, pid = 8201)
                adbSession = s
                PrivilegedDaemonLaunchResult(ok = true, readyInfo = s.start())
            },
            retryCooldownMs = 0L,
        )
        val controller = RootShellDeviceController(
            logger = NoOpLogger,
            rootAvailable = { false },
            context = null,
            privilegedClient = adbClient,
        )
        try {
            assertFalse(
                AgentToolRequirements.rootDenied(
                    "press_key",
                    JSONObject().put("button", "PASTE"),
                    rootAvailable = false,
                    privilegedServerAvailable = false,
                    wirelessAdbAvailable = true,
                ),
            )
            // Lazy startup on Tier 2 Wireless ADB executes PASTE without requiring Root!
            val result = JSONObject(controller.pressKey("PASTE"))
            assertTrue(result.getBoolean("ok"))
            assertEquals("PASTE", result.getString("button"))
            assertEquals(PrivilegedServerState.CONNECTED, adbClient.currentHealth().state)
            assertEquals(PrivilegedTier.TIER_2_WIRELESS_ADB, adbClient.currentHealth().tier)
        } finally {
            controller.close()
            adbClient.close()
            adbSession?.close()
        }
    }

    @Test
    fun wirelessAdbDisableRevokesOnlyTier2WithoutTouchingRootTierOnDefaultClient() {
        val context = RuntimeEnvironment.getApplication()
        val defaultClient = NexoPrivilegedServerClient.default()
        defaultClient.resetForTests()
        try {
            WirelessAdbRuntime.initialize(context)
            WirelessAdbRuntime.setEnabled(context, false)
            assertTrue(defaultClient.isTierRevoked(PrivilegedTier.TIER_2_WIRELESS_ADB))
            assertFalse(defaultClient.isTierRevoked(PrivilegedTier.TIER_1_ROOT))
            assertFalse(WirelessAdbRuntime.isLastKnownAvailable())

            defaultClient.onTierGranted(PrivilegedTier.TIER_2_WIRELESS_ADB)
            assertFalse(defaultClient.isTierRevoked(PrivilegedTier.TIER_2_WIRELESS_ADB))
        } finally {
            defaultClient.resetForTests()
        }
    }

    private object NoOpLogger : AgentLogger {
        override fun debug(message: () -> String) = Unit
        override fun info(message: String) = Unit
        override fun warn(message: String) = Unit
        override fun error(message: String, throwable: Throwable?) = Unit
    }
}
