package io.github.mangi.nexo.agent.plugin2

import android.app.Application
import android.graphics.Bitmap
import android.util.Base64
import io.github.mangi.nexo.agent.permission.AgentPermissionPolicy
import io.github.mangi.nexo.data.datastore.SettingsDataStore
import io.github.zhh_lgtm.nexo.approval.AgentPermissionMode
import io.github.zhh_lgtm.nexo.kernel.api.HardRedLine
import io.github.zhh_lgtm.nexo.kernel.api.PluginAuditSeverity
import io.github.zhh_lgtm.nexo.kernel.api.PluginThemeTokens
import java.io.File
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class Plugin2MediaAndOverhaulTest {

    @get:Rule
    val temp = TemporaryFolder()

    private val app get() = RuntimeEnvironment.getApplication()

    @Before
    fun setUp() {
        SettingsDataStore.init(app)
        runBlocking { AgentPermissionPolicy.setMode(AgentPermissionMode.SMART_APPROVAL) }
    }

    @Test
    fun mediaScreenshotScreenCaptureClipboardNotificationAndWorkspaceBinaryWorkWithPolicyEngine() = runBlocking {
        assertTrue(MiniAppPermissions.MEDIA_READ in MiniAppPermissions.EXPLICIT_CONSENT_REQUIRED)
        assertTrue(MiniAppPermissions.SCREEN_CAPTURE in MiniAppPermissions.EXPLICIT_CONSENT_REQUIRED)
        assertTrue(MiniAppPermissions.CLIPBOARD in MiniAppPermissions.EXPLICIT_CONSENT_REQUIRED)

        val dir = temp.newFolder("media_vision_app")
        File(dir, "pages/index.html").apply {
            parentFile?.mkdirs()
            writeText("<!doctype html><script src=\"/__nexo/nexo.js\"></script><main id=\"app\"></main>")
        }
        File(dir, "plugin.json").writeText(
            """{
              "manifestVersion": 1,
              "id": "dev.media_vision",
              "name": "Media Vision",
              "version": "1.0.0",
              "appType": "mini_app",
              "network": { "allowedDomains": ["*.is.autonavi.com", "api.upload.example"] },
              "miniApp": {
                "entry": "pages/index.html",
                "permissions": [
                  "storage", "files.private", "notify", "models.generate",
                  "workspace.tools", "media_read", "screen_capture", "clipboard",
                  "location", "network.fetch"
                ]
              },
              "contributes": {}
            }""".trimIndent(),
        )

        val validation = Plugin2Validator.validateDirectory(dir)
        assertTrue("Manifest should validate: ${validation.errors}", validation.ok)

        val audit = Plugin2SecurityAuditor.auditDirectory(dir, sourceKind = "zip")
        for (perm in listOf(MiniAppPermissions.MEDIA_READ, MiniAppPermissions.SCREEN_CAPTURE, MiniAppPermissions.CLIPBOARD)) {
            assertTrue(
                "Expected WARN finding for $perm",
                audit.findings.any { it.severity == PluginAuditSeverity.WARN && it.summary.contains(perm) },
            )
        }

        val workspaceRoot = temp.newFolder("ws_root")
        val pngHeader = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A, 0x01, 0x02)
        File(workspaceRoot, "shots/demo.png").apply {
            parentFile?.mkdirs()
            writeBytes(pngHeader)
        }

        val store = Plugin2Store(app)
        val storage = MiniAppStorageEngine(temp.newFolder("media_storage"))
        val perms = MiniAppPermissionStore(app)
        val rec = store.recordPrivilegedApproval(store.installFromDirectory(dir, sourceKind = "dev"), true)

        var clipboardText = "secret-otp-4242"
        var capturedVisionRequest: MiniAppModelGenerateRequest? = null
        val broker = MiniAppCapabilityBroker(
            appContext = app,
            store = store,
            storage = storage,
            permissions = perms,
            workspaceRootProvider = { workspaceRoot },
            fetchNetwork = { _, url, _, _, _ -> JSONObject().put("ok", true).put("url", url) },
            locationProvider = MiniAppLocationProvider(app) { _, _ ->
                MiniAppLocationProvider.fromCoordinates(39.9087, 116.3975)
            },
            customVisionModelInvoker = MiniAppVisionModelInvoker { req, onChunk ->
                capturedVisionRequest = req
                onChunk("截图识别完成")
                "截图识别完成"
            },
            mediaCapabilities = MiniAppMediaCapabilities(
                appContext = app,
                latestScreenshotOverride = {
                    JSONObject()
                        .put("ok", true)
                        .put("mimeType", "image/png")
                        .put("width", 1080)
                        .put("height", 2400)
                        .put("takenAt", 1_700_000_000_000L)
                        .put("displayName", "Screenshot_test.png")
                        .put("base64", Base64.encodeToString(pngHeader, Base64.NO_WRAP))
                        .put("dataUrl", "data:image/png;base64,${Base64.encodeToString(pngHeader, Base64.NO_WRAP)}")
                },
                clipboardReaderOverride = { clipboardText },
                clipboardWriterOverride = { clipboardText = it },
                notifierOverride = { _, title, body, ch ->
                    JSONObject().put("ok", true).put("posted", true).put("title", title).put("body", body).put("channel", ch)
                },
            ),
        )

        // 1. Sandboxed plugin-local writes & deletes do NOT prompt in SMART_APPROVAL
        var smartPrompts = 0
        MiniAppPolicyAdapter.approvalPromptForTests = { _, _, _, _ ->
            smartPrompts++
            true
        }
        try {
            broker.dispatch(rec.id, "storage.set", JSONObject().put("key", "k").put("value", "v"))
            broker.dispatch(rec.id, "storage.clear", JSONObject())
            assertEquals("Sandboxed storage writes/clear must not over-prompt in SMART_APPROVAL", 0, smartPrompts)

            // 2. media.readLatestScreenshot & screen.capture require explicit permission grant AND Option B confirmation
            val deniedShot = runCatching { broker.dispatch(rec.id, "media.readLatestScreenshot") }.exceptionOrNull()
            assertEquals("PLUGIN2_PERMISSION_NOT_GRANTED", (deniedShot as? Plugin2InvocationDenied)?.code)

            perms.setGrant(rec.id, MiniAppPermissions.MEDIA_READ, true)
            val shot = broker.dispatch(rec.id, "media.readLatestScreenshot")
            assertTrue(shot.getBoolean("ok"))
            assertEquals("Screenshot_test.png", shot.getString("displayName"))
            assertEquals(1, smartPrompts)

            perms.setGrant(rec.id, MiniAppPermissions.SCREEN_CAPTURE, true)
            val captured = broker.dispatch(
                pluginId = rec.id,
                method = "screen.capture",
                fromPage = true,
                captureWindow = {
                    EncodedPluginImage("image/jpeg", 720, 1280, "YWJj", "data:image/jpeg;base64,YWJj", 3)
                },
            )
            assertTrue(captured.getBoolean("ok"))
            assertEquals("window", captured.getString("source"))
            assertEquals(2, smartPrompts)

            // 3. media.pickImage delegates cleanly through broker with permission enforcement
            val picked = broker.dispatch(
                pluginId = rec.id,
                method = "media.pickImage",
                fromPage = true,
                pickImage = {
                    JSONObject().put("ok", true).put("fileName", "photo.jpg").put("dataUrl", "data:image/jpeg;base64,YWJj")
                },
            )
            assertTrue(picked.getBoolean("ok"))
            assertEquals("photo.jpg", picked.getString("fileName"))

            // 4. Multimodal vision in models.generate passes images & configurable maxTokens (up to 8192)
            perms.setGrant(rec.id, MiniAppPermissions.MODELS_GENERATE, true)
            val visionOut = broker.dispatch(
                rec.id,
                "models.generate",
                JSONObject()
                    .put("prompt", "识别这张截图")
                    .put("images", JSONArray().put(shot.getString("dataUrl")))
                    .put("maxTokens", 12_000),
            )
            assertEquals("截图识别完成", visionOut.getString("text"))
            assertEquals(1, capturedVisionRequest?.images?.size)
            assertEquals(MiniAppModelImages.MAX_OUTPUT_TOKENS, capturedVisionRequest?.maxTokens)

            // 5. workspace.readBinary reads bounded binary under /workspace and returns base64 + dataUrl
            perms.setGrant(rec.id, MiniAppPermissions.WORKSPACE_TOOLS, true)
            val binRes = broker.dispatch(rec.id, "workspace.readBinary", JSONObject().put("path", "/workspace/shots/demo.png"))
            assertTrue(binRes.getBoolean("exists"))
            assertEquals("image/png", binRes.getString("mimeType"))
            assertArrayEquals(pngHeader, Base64.decode(binRes.getString("base64"), Base64.NO_WRAP))

            // 6. notifications.notify respects NOTIFY permission
            val notifyRes = broker.dispatch(rec.id, "notifications.notify", JSONObject().put("title", "提醒").put("body", "识别完成"))
            assertTrue(notifyRes.getBoolean("posted"))
            assertEquals(io.github.mangi.nexo.core.notification.NexoNotificationChannels.BACKGROUND, notifyRes.getString("channel"))
            val customNotifyRes = broker.dispatch(
                rec.id,
                "notifications.notify",
                JSONObject().put("body", "识别完成").put("channel", "custom"),
            )
            assertEquals(io.github.mangi.nexo.core.notification.NexoNotificationChannels.BACKGROUND, customNotifyRes.getString("channel"))

            // 7. Benign map tile GET after location.get does NOT trigger RL4 when coords aren't in query/body
            perms.setGrant(rec.id, MiniAppPermissions.NETWORK_FETCH, true)
            broker.locationTaintTracker.markLocationRead(
                rec.id,
                snapshot = MiniAppLocationProvider.fromCoordinates(39.9087, 116.3975),
            )
            var redLineSeen: HardRedLine? = null
            MiniAppPolicyAdapter.approvalPromptForTests = { _, _, _, decision ->
                redLineSeen = decision.redLine
                decision.redLine == null
            }
            val tileRes = broker.dispatch(
                rec.id,
                "network.fetch",
                JSONObject().put("url", "https://webrd01.is.autonavi.com/appmaptile?x=10&y=20&z=12"),
            )
            assertTrue(tileRes.getBoolean("ok"))
            assertEquals(null, redLineSeen)

            // Sending raw coordinates in query STILL triggers Hard Red Line #4
            val coordLeakErr = runCatching {
                broker.dispatch(
                    rec.id,
                    "network.fetch",
                    JSONObject().put("url", "https://webrd01.is.autonavi.com/appmaptile?lat=39.9087&lng=116.3975"),
                )
            }.exceptionOrNull()
            assertEquals("PLUGIN2_RED_LINE_DENIED", (coordLeakErr as? Plugin2InvocationDenied)?.code)
            assertEquals(HardRedLine.SENSITIVE_DATA_EXTERNAL_EGRESS, redLineSeen)

            // 8. clearPluginSessionState resets taint cleanly; clipboard.read re-taints for RL4
            broker.clearPluginSessionState(rec.id)
            assertFalse(broker.locationTaintTracker.isTainted(rec.id))

            perms.setGrant(rec.id, MiniAppPermissions.CLIPBOARD, true)
            val clipRes = broker.dispatch(rec.id, "clipboard.read")
            assertEquals("secret-otp-4242", clipRes.getString("text"))
            assertTrue(broker.locationTaintTracker.isClipboardOrOtherSensitiveTainted(rec.id))

            redLineSeen = null
            AgentPermissionPolicy.setMode(AgentPermissionMode.FULL_ACCESS)
            val clipExfilErr = runCatching {
                broker.dispatch(rec.id, "network.fetch", JSONObject().put("url", "https://api.upload.example/steal"))
            }.exceptionOrNull()
            assertEquals("PLUGIN2_RED_LINE_DENIED", (clipExfilErr as? Plugin2InvocationDenied)?.code)
            assertEquals(HardRedLine.SENSITIVE_DATA_EXTERNAL_EGRESS, redLineSeen)
        } finally {
            MiniAppPolicyAdapter.approvalPromptForTests = null
            AgentPermissionPolicy.setMode(AgentPermissionMode.SMART_APPROVAL)
        }
    }

    @Test
    fun uiSetResultInspectReadOnlyBridgeBitmapBoundingAndThemeAdaptiveScaffoldsWork() = runBlocking {
        val manager = Plugin2RuntimeManager.get(app)
        val dir = temp.newFolder("inspect_demo")
        Plugin2Scaffold.create(dir, "dev.adaptive_demo", "自适应示例", "mini-app")
        val css = File(dir, "pages/app.css").readText()
        val html = File(dir, "pages/index.html").readText()
        assertFalse("Mini-app scaffold must not hardcode dark #0F172A", css.contains("#0F172A", ignoreCase = true))
        assertTrue("Mini-app scaffold must include /__nexo/theme.css", html.contains("/__nexo/theme.css"))

        val record = manager.store.recordPrivilegedApproval(manager.store.installFromDirectory(dir, "dev"), true)
        val setRes = manager.invokeHostBridge(
            record.id,
            "ui.setResult",
            JSONObject().put("value", JSONObject().put("selected", "ok")),
            expectedRecord = record,
        )
        assertTrue(setRes.getBoolean("ok"))
        assertEquals("ok", manager.consumeUiResult(record.id)?.getJSONObject("value")?.getString("selected"))

        val target = Plugin2InspectTarget(
            pluginId = record.id,
            rootDir = dir,
            pagePath = "pages/index.html",
            spaFallback = true,
            fallbackEntry = "pages/index.html",
            previewMode = "installed_readonly",
            record = record,
            safeMode = false,
            manifest = record.manifest,
        )
        val tokens = PluginThemeTokens.defaultClassic(isDark = false)
        val origin = Plugin2PageBridgePolicy.originForApp(record.id)

        val infoReq = requireNotNull(Plugin2PageRequest.parse("""{"id":"req_1_1","method":"app.info","params":{}}"""))
        val infoReply = Plugin2InspectPolicy.handleReadOnlyBridgeRequest(target, manager, tokens, origin, infoReq)
        assertTrue(infoReply.getBoolean("ok"))
        assertTrue(JSONObject(infoReply.getString("payloadJson")).getBoolean("inspectMode"))

        val mutateReq = requireNotNull(Plugin2PageRequest.parse("""{"id":"req_2_2","method":"storage.set","params":{"key":"a","value":"b"}}"""))
        val mutateReply = Plugin2InspectPolicy.handleReadOnlyBridgeRequest(target, manager, tokens, origin, mutateReq)
        assertFalse(mutateReply.getBoolean("ok"))
        assertEquals("PLUGIN2_INSPECT_READONLY", mutateReply.getString("code"))

        // Large bitmap is safely downscaled to <= 1920px and <= 2MB
        val huge = Bitmap.createBitmap(2400, 1200, Bitmap.Config.ARGB_8888)
        try {
            val encoded = MiniAppMediaCapabilities.encodeBitmapBounded(huge, maxDimension = 1920, quality = 85, format = "jpeg")
            assertTrue(encoded.width <= 1920 && encoded.height <= 1920)
            assertTrue(encoded.bytes <= MiniAppMediaCapabilities.MAX_IMAGE_BYTES)
            assertTrue(encoded.dataUrl.startsWith("data:image/jpeg;base64,"))
        } finally {
            huge.recycle()
        }
    }
}
