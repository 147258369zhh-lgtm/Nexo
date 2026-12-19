package io.github.mangi.nexo.agent.device.privileged

import android.app.Application
import android.graphics.Bitmap
import android.graphics.Rect
import android.view.accessibility.AccessibilityNodeInfo
import io.github.mangi.nexo.agent.accessibility.AgentAccessibilityService
import io.github.mangi.nexo.agent.device.DeviceRootShellTransport
import io.github.mangi.nexo.agent.device.RootShellDeviceController
import io.github.mangi.nexo.agent.device.ShellTextResult
import io.github.zhh_lgtm.nexo.run.DeviceExecutionChannel
import io.github.zhh_lgtm.nexo.run.DeviceExecutionTrace
import io.github.mangi.nexo.agent.runtime.RuntimeInvocationScope
import io.github.mangi.nexo.core.AgentLogger
import io.github.zhh_lgtm.nexo.kernel.api.PrivilegedOpResult
import io.github.zhh_lgtm.nexo.kernel.api.PrivilegedServerState
import io.github.zhh_lgtm.nexo.kernel.api.PrivilegedTaskInfo
import io.github.zhh_lgtm.nexo.kernel.api.PrivilegedTier
import java.io.ByteArrayOutputStream
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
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
class PrivilegedDeviceBridgeRoutingTest {

    @Test
    fun combinesAccessibilitySemanticTreeWithPrivilegedServerScreenshotAndInput() {
        val pngBytes = buildValidPngBytes()
        val fakeOps = RecordingOps(pngBytes)
        var session: PrivilegedRpcServerSession? = null
        val client = NexoPrivilegedServerClient(
            rootAvailable = { true },
            wirelessAdbAvailable = { false },
            rootLauncher = PrivilegedDaemonLauncher { _, cfg ->
                val s = PrivilegedRpcServerSession(cfg, fakeOps, pid = 8100)
                session = s
                PrivilegedDaemonLaunchResult(ok = true, readyInfo = s.start())
            },
            retryCooldownMs = 0L,
        )
        assertEquals(PrivilegedServerState.CONNECTED, client.ensureConnected(null).state)

        withConnectedService { service ->
            val root = AccessibilityNodeInfo.obtain().apply {
                packageName = "example.target"
                className = "android.widget.Button"
                text = "确认支付"
                isVisibleToUser = true
                isEnabled = true
                isClickable = true
                setBoundsInScreen(Rect(20, 40, 220, 120))
            }
            shadowOf(service).setRootInActiveWindow(root)

            val controller = RootShellDeviceController(
                logger = NoOpLogger,
                screenshotExcludedPackages = { emptySet() },
                rootAvailable = { true },
                privilegedClient = client,
            )
            val trace = DeviceExecutionTrace()
            val observation = RuntimeInvocationScope.withDeviceExecutionTrace(trace) {
                controller.observe(includeScreenshot = true, includeUiTree = true, maxNodes = 40)
            }
            val obsJson = JSONObject(observation.content)
            assertTrue(obsJson.getBoolean("ok"))
            // Semantic UI tree STILL comes from Accessibility even on Tier 1 Root!
            assertEquals("accessibility", obsJson.getString("observation_source"))
            assertEquals("确认支付", obsJson.getJSONArray("ui_nodes").getJSONObject(0).getString("text"))
            // Screenshot comes from NexoPrivilegedServer when no excluded overlays are present!
            assertNotNull(observation.image)
            assertTrue(obsJson.getJSONObject("screenshot").getString("source").startsWith("privileged_server"))

            // Coordinate tap routes through NexoPrivilegedServer and records PRIVILEGED_SERVER trace.
            val tapTrace = DeviceExecutionTrace()
            val tapJson = JSONObject(
                RuntimeInvocationScope.withDeviceExecutionTrace(tapTrace) {
                    controller.tap(50, 60)
                },
            )
            assertTrue(tapJson.getBoolean("ok"))
            assertTrue(tapJson.getString("executor").startsWith("privileged_server"))
            assertEquals(1, fakeOps.taps)
            assertTrue(tapTrace.snapshot().any { it.channel == DeviceExecutionChannel.PRIVILEGED_SERVER })

            // Server disconnect degrades cleanly without crashing.
            client.revoke("test_disconnect")
            assertEquals(PrivilegedServerState.REVOKED, client.currentHealth().state)
        }
        client.close()
        session?.close()
    }

    @Test
    fun overlayExclusionPreventsPrivilegedScreenshotBypassOnApi34() {
        val fakeOps = RecordingOps(buildValidPngBytes())
        var session: PrivilegedRpcServerSession? = null
        val client = NexoPrivilegedServerClient(
            rootAvailable = { true },
            wirelessAdbAvailable = { false },
            rootLauncher = PrivilegedDaemonLauncher { _, cfg ->
                val s = PrivilegedRpcServerSession(cfg, fakeOps, pid = 8101)
                session = s
                PrivilegedDaemonLaunchResult(ok = true, readyInfo = s.start())
            },
            retryCooldownMs = 0L,
        )
        assertEquals(PrivilegedServerState.CONNECTED, client.ensureConnected(null).state)

        withConnectedService { service ->
            val root = AccessibilityNodeInfo.obtain().apply {
                packageName = "example.target"
                className = "android.widget.TextView"
                text = "正文"
                isVisibleToUser = true
                isEnabled = true
                setBoundsInScreen(Rect(0, 0, 200, 200))
            }
            shadowOf(service).setRootInActiveWindow(root)
            val controller = RootShellDeviceController(
                logger = NoOpLogger,
                screenshotExcludedPackages = { setOf("io.github.zhh_lgtm.nexo") },
                rootAvailable = { true },
                privilegedClient = client,
            )
            val obs = controller.observe(includeScreenshot = true, includeUiTree = true, maxNodes = 20)
            // Must NOT bypass excludedPackages via privileged server screenshot.
            assertEquals(0, fakeOps.screenshots)
            assertFalse(JSONObject(obs.content).getJSONObject("screenshot").getString("source").startsWith("privileged_server"))
        }
        client.close()
        session?.close()
    }

    @Test
    fun lazilyWakesPrivilegedServerOnFirstTapLongPressSwipePressKeyAndScreenshot() {
        val pngBytes = buildValidPngBytes()
        val fakeOps = RecordingOps(pngBytes)
        var launches = 0
        var session: PrivilegedRpcServerSession? = null
        // Intentionally DO NOT call client.ensureConnected() beforehand — starts STOPPED!
        val client = NexoPrivilegedServerClient(
            rootAvailable = { true },
            wirelessAdbAvailable = { false },
            rootLauncher = PrivilegedDaemonLauncher { _, cfg ->
                launches++
                val s = PrivilegedRpcServerSession(cfg, fakeOps, pid = 8102)
                session = s
                PrivilegedDaemonLaunchResult(ok = true, readyInfo = s.start())
            },
            retryCooldownMs = 0L,
        )
        assertEquals(PrivilegedServerState.STOPPED, client.currentHealth().state)

        withConnectedService { service ->
            val root = AccessibilityNodeInfo.obtain().apply {
                packageName = "example.target"
                className = "android.widget.Button"
                text = "下一步"
                isVisibleToUser = true
                isEnabled = true
                setBoundsInScreen(Rect(0, 0, 500, 800))
            }
            shadowOf(service).setRootInActiveWindow(root)
            val controller = RootShellDeviceController(
                logger = NoOpLogger,
                screenshotExcludedPackages = { emptySet() },
                rootAvailable = { true },
                privilegedClient = client,
            )

            // First observe() lazily wakes NexoPrivilegedServer from STOPPED state!
            val obs = controller.observe(includeScreenshot = true, includeUiTree = true, maxNodes = 20)
            assertEquals(1, launches)
            assertEquals(PrivilegedServerState.CONNECTED, client.currentHealth().state)
            assertEquals(1, fakeOps.screenshots)
            assertTrue(JSONObject(obs.content).getJSONObject("screenshot").getString("source").startsWith("privileged_server"))

            // Subsequent gestures & keys reuse the running daemon.
            assertTrue(JSONObject(controller.tap(40, 50)).getString("executor").startsWith("privileged_server"))
            assertTrue(JSONObject(controller.longPress(40, 50, 500)).getString("executor").startsWith("privileged_server"))
            assertTrue(JSONObject(controller.swipe(10, 20, 40, 50, 200)).getString("executor").startsWith("privileged_server"))
            assertTrue(JSONObject(controller.pressKey("ENTER")).getString("executor").startsWith("privileged_server"))
            assertEquals(1, launches)
            assertEquals(1, fakeOps.taps)
            assertEquals(1, fakeOps.longPresses)
            assertEquals(1, fakeOps.swipes)
            assertEquals(1, fakeOps.keys)
        }
        client.close()
        session?.close()
    }

    @Test
    fun fallsThroughCleanlyToNextChannelWhenLazyPrivilegedLaunchFails() {
        var launches = 0
        val shellCommands = mutableListOf<String>()
        val failingClient = NexoPrivilegedServerClient(
            rootAvailable = { true },
            wirelessAdbAvailable = { false },
            rootLauncher = PrivilegedDaemonLauncher { _, _ ->
                launches++
                PrivilegedDaemonLaunchResult(ok = false, errorCode = "ROOT_READY_TIMEOUT")
            },
            retryCooldownMs = 60_000L,
        )
        assertEquals(PrivilegedServerState.STOPPED, failingClient.currentHealth().state)

        withConnectedService { service ->
            val root = AccessibilityNodeInfo.obtain().apply {
                packageName = "example.target"
                className = "android.widget.Button"
                text = "按钮"
                isVisibleToUser = true
                isEnabled = true
                setBoundsInScreen(Rect(0, 0, 500, 800))
            }
            shadowOf(service).setRootInActiveWindow(root)
            val stubTransport = DeviceRootShellTransport(
                logger = NoOpLogger,
                rootAvailable = { true },
                context = null,
                suTextRunnerOverride = { command, _ ->
                    shellCommands += command
                    ShellTextResult(exitCode = 0, output = "")
                },
            )
            val controller = RootShellDeviceController(
                logger = NoOpLogger,
                screenshotExcludedPackages = { emptySet() },
                rootAvailable = { true },
                privilegedClient = failingClient,
                shellTransportOverride = stubTransport,
            )
            // First tap attempts lazy launch, fails cleanly to DEGRADED_SHELL_FALLBACK, and falls through cleanly.
            val firstTap = JSONObject(controller.tap(30, 40))
            assertEquals(1, launches)
            assertEquals(PrivilegedServerState.DEGRADED_SHELL_FALLBACK, failingClient.currentHealth().state)
            assertTrue(firstTap.getBoolean("ok"))

            // Second tap during cooldown skips server launch completely (no repeated 5s hang).
            val secondTap = JSONObject(controller.tap(30, 40))
            assertEquals(1, launches)
            assertTrue(secondTap.getBoolean("ok"))
            assertTrue(shellCommands.isEmpty() || shellCommands.all { it == "input tap 30 40" })
        }
        failingClient.close()
    }

    private fun buildValidPngBytes(): ByteArray {
        val bitmap = Bitmap.createBitmap(32, 32, Bitmap.Config.ARGB_8888)
        return try {
            ByteArrayOutputStream().use { out ->
                bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)
                out.toByteArray()
            }
        } finally {
            bitmap.recycle()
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

    private class RecordingOps(private val png: ByteArray) : PrivilegedSystemOperations {
        override val uid = 0
        override val tier = PrivilegedTier.TIER_1_ROOT
        var taps = 0
        var longPresses = 0
        var swipes = 0
        var keys = 0
        var screenshots = 0

        override fun captureScreenshotPng(displayId: Int): Pair<ByteArray?, String> {
            screenshots++
            return png to ""
        }
        override fun injectTap(displayId: Int, x: Int, y: Int): PrivilegedOpResult {
            taps++
            return PrivilegedOpResult(ok = true, executor = "privileged_server_tier1_root")
        }
        override fun injectLongPress(displayId: Int, x: Int, y: Int, durationMs: Int): PrivilegedOpResult {
            longPresses++
            return PrivilegedOpResult(ok = true, executor = "privileged_server_tier1_root")
        }
        override fun injectSwipe(displayId: Int, x1: Int, y1: Int, x2: Int, y2: Int, durationMs: Int): PrivilegedOpResult {
            swipes++
            return PrivilegedOpResult(ok = true, executor = "privileged_server_tier1_root")
        }
        override fun injectKey(displayId: Int, keyCode: Int, metaState: Int): PrivilegedOpResult {
            keys++
            return PrivilegedOpResult(ok = true, executor = "privileged_server_tier1_root")
        }
        override fun injectText(displayId: Int, text: String) =
            PrivilegedOpResult(ok = true, executor = "privileged_server_tier1_root")
        override fun queryTopActivity(displayId: Int) = mapOf("package" to "example.target", "component" to "example.target/.Main")
        override fun queryTasks(displayId: Int?) = emptyList<PrivilegedTaskInfo>()
        override fun moveTaskToDisplay(taskId: Int, targetDisplayId: Int, sourceDisplayId: Int?, packageName: String?) =
            PrivilegedOpResult(ok = true)
        override fun grantPermission(packageName: String, permission: String, userId: Int) = PrivilegedOpResult(ok = true)
        override fun installPackage(apkPath: String, replaceExisting: Boolean, grantPermissions: Boolean) = PrivilegedOpResult(ok = true)
        override fun queryPackages(packageFilter: String?) = emptyList<String>()
        override fun execShell(command: String, timeoutMs: Long, maxOutputBytes: Int) = PrivilegedOpResult(ok = true)
    }

    private object NoOpLogger : AgentLogger {
        override fun debug(message: () -> String) = Unit
        override fun info(message: String) = Unit
        override fun warn(message: String) = Unit
        override fun error(message: String, throwable: Throwable?) = Unit
    }
}
