package io.github.mangi.nexo.agent.plugin2

import io.github.mangi.nexo.agent.runtime.RunInvocationContext
import android.app.Application
import io.github.mangi.nexo.agent.permission.AgentPermissionPolicy
import io.github.mangi.nexo.agent.runtime.AgentRunController
import io.github.mangi.nexo.agent.runtime.RuntimeInvocationScope
import io.github.mangi.nexo.data.datastore.SettingsDataStore
import io.github.zhh_lgtm.nexo.approval.AgentPermissionMode
import io.github.zhh_lgtm.nexo.kernel.api.CapabilityAuthMode
import io.github.zhh_lgtm.nexo.kernel.api.CapabilityBusKind
import io.github.zhh_lgtm.nexo.kernel.api.DataSensitivity
import io.github.zhh_lgtm.nexo.kernel.api.HardRedLine
import io.github.zhh_lgtm.nexo.kernel.api.PolicyDecision
import io.github.zhh_lgtm.nexo.kernel.api.UnifiedCapabilityRegistration
import java.io.File
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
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
class Plugin2WatcherAndBrokerExtensionsTest {

    @get:Rule
    val temp = TemporaryFolder()

    @Before
    fun initSettings() {
        SettingsDataStore.init(RuntimeEnvironment.getApplication())
    }

    private fun installLivePlugin(
        store: Plugin2Store,
        id: String,
        permissions: List<String> = listOf("storage", "files.private", "notify"),
        watchersJson: String = "[]",
    ): Plugin2Record {
        val dir = temp.newFolder(id.replace('.', '_') + "_" + System.nanoTime())
        File(dir, "backend/main.py").apply { parentFile?.mkdirs(); writeText("# py\n") }
        File(dir, "pages/index.html").apply {
            parentFile?.mkdirs()
            writeText("""<!doctype html><script src="/__nexo/nexo.js"></script><h1>$id</h1>""")
        }
        val permsJson = JSONArray(permissions).toString()
        File(dir, "plugin.json").writeText(
            """
            {
              "manifestVersion": 1,
              "id": "$id",
              "appType": "mini_app",
              "name": "$id",
              "version": "1.0.0",
              "runtime": { "type": "python", "entry": "backend/main.py", "resident": true },
              "watchers": $watchersJson,
              "miniApp": {
                "entry": "pages/index.html",
                "permissions": $permsJson
              },
              "contributes": {}
            }
            """.trimIndent(),
        )
        return runBlocking {
            store.recordPrivilegedApproval(store.installFromDirectory(dir, sourceKind = "dev"), granted = true)
        }
    }

    @Test
    fun watcherEngineRunsScheduledRefreshEmitsProposalPersistsSnapshotAndHonorsCooldown() = runBlocking {
        val app = RuntimeEnvironment.getApplication()
        val store = Plugin2Store(app)
        val snapFile = File(temp.newFolder("watcher_store"), "watcher_snapshots.json")
        val now = AtomicLong(10_000_000L)
        val pluginId = "dev.watcher_test"

        try {
            installLivePlugin(
                store = store,
                id = pluginId,
                watchersJson = """
                    [
                      {
                        "id": "price_drop",
                        "handler": "watchers.checkPrice",
                        "intervalMinutes": 30,
                        "event": "schedule",
                        "emitProposal": true,
                        "title": "价格监控"
                      },
                      {
                        "id": "silent_sync",
                        "handler": "watchers.sync",
                        "intervalMinutes": 15,
                        "event": "schedule",
                        "emitProposal": false,
                        "title": "静默同步"
                      }
                    ]
                """.trimIndent(),
            )

            data class Emitted(
                val pluginId: String,
                val watcherId: String,
                val title: String,
                val summary: String,
                val urgency: String,
                val actionPayloadJson: String,
                val dedupKey: String,
            )
            val emitted = mutableListOf<Emitted>()
            var invokeCount = 0

            val engine = Plugin2WatcherEngine(
                invocationScope = { RunInvocationContext.currentOrEmpty() },
                store = store,
                snapshotFile = snapFile,
                handlerInvoker = { _, handler, _ ->
                    invokeCount++
                    if (handler == "watchers.checkPrice") {
                        JSONObject()
                            .put("changed", true)
                            .put("summary", "耳机降价至 ¥799")
                            .put("urgency", "high")
                            .put("dedupKey", "price-earbuds-799")
                    } else {
                        JSONObject().put("summary", "已同步 12 条")
                    }
                },
                eligibilityCheck = { null },
                clockMs = now::get,
            )
            engine.proposalEmitter = Plugin2ProactiveProposalEmitter { pid, wid, title, summary, urgency, payload, dedup ->
                emitted += Emitted(pid, wid, title, summary, urgency, payload, dedup)
            }

            // 1. Initial scheduled run executes both watchers, emits proposal only for emitProposal=true
            val first = engine.runDueWatchers(pluginIdFilter = pluginId)
            assertEquals(2, first.size)
            assertTrue(first.all { it.ok && it.skippedReason == null })
            assertEquals(2, invokeCount)
            assertEquals(1, emitted.size)
            assertEquals(pluginId, emitted.single().pluginId)
            assertEquals("price_drop", emitted.single().watcherId)
            assertEquals("耳机降价至 ¥799", emitted.single().summary)
            assertEquals("high", emitted.single().urgency)
            assertEquals("price-earbuds-799", emitted.single().dedupKey)

            // 2. Immediate second run is skipped by cooldown (intervalMinutes=30 / 15)
            now.addAndGet(5 * 60_000L)
            val second = engine.runDueWatchers(pluginIdFilter = pluginId)
            assertTrue(second.all { it.skippedReason == "COOLDOWN" })
            assertEquals(2, invokeCount)

            // 3. Snapshot persists cleanly across engine restart
            val reloaded = Plugin2WatcherEngine(
                invocationScope = { RunInvocationContext.currentOrEmpty() },
                store = store,
                snapshotFile = snapFile,
                handlerInvoker = { _, _, _ -> JSONObject() },
                eligibilityCheck = { null },
                clockMs = now::get,
            )
            val snap = reloaded.snapshotFor(pluginId, "price_drop")
            assertNotNull(snap)
            assertEquals("耳机降价至 ¥799", snap!!.lastSummary)
            assertEquals(10_000_000L, snap.lastRunAt)
            assertNull(snap.lastError)

            // 4. Eligibility gate defers execution when device is busy / low battery
            val gated = Plugin2WatcherEngine(
                invocationScope = { RunInvocationContext.currentOrEmpty() },
                store = store,
                snapshotFile = snapFile,
                handlerInvoker = { _, _, _ -> error("must not invoke when gated") },
                eligibilityCheck = { "低电量暂停刷新" },
                clockMs = now::get,
            )
            val deferred = gated.runDueWatchers(pluginIdFilter = pluginId)
            assertEquals("低电量暂停刷新", deferred.single().skippedReason)
        } finally {
            store.uninstall(pluginId)
        }
    }

    @Test
    fun brokerExtensionsEnforceDenyByDefaultGrantsSandboxingAndOptionBPolicyEngine() = runBlocking {
        val app = RuntimeEnvironment.getApplication()
        val store = Plugin2Store(app)
        val storage = MiniAppStorageEngine(temp.newFolder("ext_storage"))
        val perms = MiniAppPermissionStore(app)
        val workspaceDir = temp.newFolder("ext_workspace")
        val pluginId = "dev.broker_superpowers"

        val registeredTools = listOf(
            UnifiedCapabilityRegistration(
                registrationId = "mcp:weather",
                kind = CapabilityBusKind.MCP_HTTP,
                displayName = "Weather MCP",
                namespace = "mcp",
                authMode = CapabilityAuthMode.BEARER,
                enabled = true,
                credentialConfigured = true,
                healthStatus = UnifiedCapabilityRegistration.HEALTH_READY,
                toolIds = listOf("weather_forecast"),
            ),
            UnifiedCapabilityRegistration(
                registrationId = "mcp:disabled_srv",
                kind = CapabilityBusKind.MCP_HTTP,
                displayName = "Disabled MCP",
                namespace = "mcp",
                authMode = CapabilityAuthMode.BEARER,
                enabled = false,
                credentialConfigured = false,
                healthStatus = UnifiedCapabilityRegistration.HEALTH_DISABLED,
                toolIds = listOf("disabled_tool"),
            ),
        )

        val broker = MiniAppCapabilityBroker(
            appContext = app,
            store = store,
            storage = storage,
            permissions = perms,
            workspaceRootProvider = { workspaceDir },
            embeddingInvoker = MiniAppEmbeddingInvoker { text ->
                MiniAppEmbeddingOutput(floatArrayOf(0.25f, 0.75f, text.length.toFloat()), "local:bge-mini", "local")
            },
            asrInvoker = MiniAppAsrInvoker { audioBytes, lang ->
                MiniAppAsrOutput("转写完成(${audioBytes.size}B,${lang ?: "auto"})", "local", 42L)
            },
            ttsInvoker = MiniAppTtsInvoker { text, _, _, _ ->
                MiniAppTtsOutput("RIFF____WAVEdata$text".toByteArray(), "local", 24_000)
            },
            busRegistryProvider = MiniAppBusRegistryProvider { registeredTools },
            busToolExecutor = MiniAppBusToolExecutor { reg, toolId, args ->
                JSONObject().put("from", reg.registrationId).put("tool", toolId).put("city", args.optString("city"))
            },
        )

        try {
            val rec = installLivePlugin(
                store = store,
                id = pluginId,
                permissions = listOf(
                    MiniAppPermissions.STORAGE,
                    MiniAppPermissions.FILES_PRIVATE,
                    MiniAppPermissions.MODELS_EMBED,
                    MiniAppPermissions.SPEECH_ASR,
                    MiniAppPermissions.SPEECH_TTS,
                    MiniAppPermissions.BUS_CALL,
                ),
            )
            // Prepare sample sandbox audio file in plugin private data://
            val audioFile = store.resolveDataUri(pluginId, "data://clips/sample.wav")
            audioFile.parentFile?.mkdirs()
            audioFile.writeBytes(ByteArray(128) { 1 })

            // 1. All 4 new capabilities are DENIED by default until explicitly granted
            for ((method, params) in listOf(
                "models.embed" to JSONObject().put("text", "hello"),
                "speech.asr" to JSONObject().put("uri", "data://clips/sample.wav"),
                "speech.tts" to JSONObject().put("text", "你好"),
                "bus.call" to JSONObject().put("target", "weather_forecast"),
            )) {
                val err = runCatching { broker.dispatch(pluginId, method, params) }.exceptionOrNull()
                assertTrue("$method must deny by default", err is Plugin2InvocationDenied)
                assertEquals("PLUGIN2_PERMISSION_NOT_GRANTED", (err as Plugin2InvocationDenied).code)
            }

            // 2. Grant models.embed -> succeeds without exposing API keys
            perms.setGrant(pluginId, MiniAppPermissions.MODELS_EMBED, true)
            val embedOut = broker.dispatch(pluginId, "models.embed", JSONObject().put("text", "Nexo Live Space"))
            assertTrue(embedOut.getBoolean("ok"))
            assertEquals("local:bge-mini", embedOut.getString("model"))
            assertEquals(3, embedOut.getInt("dimensions"))
            assertFalse(embedOut.toString().contains("apiKey", ignoreCase = true))

            // 3. Grant speech.asr -> succeeds on sandbox data://, denies workspacePath without workspace.tools
            perms.setGrant(pluginId, MiniAppPermissions.SPEECH_ASR, true)
            val asrOut = broker.dispatch(
                pluginId,
                "speech.asr",
                JSONObject().put("uri", "data://clips/sample.wav").put("language", "zh-CN"),
            )
            assertTrue(asrOut.getBoolean("ok"))
            assertTrue(asrOut.getString("text").contains("128B"))
            File(workspaceDir, "note.wav").writeBytes(ByteArray(64) { 2 })
            val wsDenied = runCatching {
                broker.dispatch(pluginId, "speech.asr", JSONObject().put("workspacePath", "/workspace/note.wav"))
            }.exceptionOrNull()
            assertEquals("PLUGIN2_PERMISSION_NOT_GRANTED", (wsDenied as? Plugin2InvocationDenied)?.code)

            // 4. Grant speech.tts -> synthesizes into plugin sandbox data://speech/...
            perms.setGrant(pluginId, MiniAppPermissions.SPEECH_TTS, true)
            val ttsOut = broker.dispatch(
                pluginId,
                "speech.tts",
                JSONObject().put("text", "快递已到达驿站").put("fileName", "parcel"),
            )
            assertTrue(ttsOut.getBoolean("ok"))
            assertEquals("data://speech/parcel.wav", ttsOut.getString("uri"))
            assertTrue(store.resolveDataUri(pluginId, "data://speech/parcel.wav").isFile)

            // 5. Grant bus.call -> enforces PolicyEngine, rejects unregistered/disabled/forbidden targets
            perms.setGrant(pluginId, MiniAppPermissions.BUS_CALL, true)
            AgentPermissionPolicy.setMode(AgentPermissionMode.FULL_ACCESS)
            try {
                // Unregistered target rejected
                val unreg = runCatching {
                    broker.dispatch(pluginId, "bus.call", JSONObject().put("target", "nonexistent_tool"))
                }.exceptionOrNull()
                assertEquals("PLUGIN2_BUS_TARGET_UNREGISTERED", (unreg as? Plugin2InvocationDenied)?.code)

                // Disabled / unapproved target rejected
                val unapproved = runCatching {
                    broker.dispatch(pluginId, "bus.call", JSONObject().put("target", "disabled_tool"))
                }.exceptionOrNull()
                assertEquals("PLUGIN2_BUS_TARGET_UNAPPROVED", (unapproved as? Plugin2InvocationDenied)?.code)

                // Forbidden host privilege via bus.call rejected
                val forbidden = runCatching {
                    broker.dispatch(pluginId, "bus.call", JSONObject().put("target", "root.exec"))
                }.exceptionOrNull()
                assertEquals("PLUGIN2_HOST_PRIVILEGE_DENIED", (forbidden as? Plugin2InvocationDenied)?.code)

                // Registered ready target succeeds when allowed
                val busOut = broker.dispatch(
                    pluginId,
                    "bus.call",
                    JSONObject().put("target", "weather_forecast").put("args", JSONObject().put("city", "Shanghai")),
                )
                assertTrue(busOut.getBoolean("ok"))
                assertEquals("mcp:weather", busOut.getString("registrationId"))
                assertEquals("Shanghai", busOut.getJSONObject("result").getString("city"))
            } finally {
                AgentPermissionPolicy.setMode(AgentPermissionMode.SMART_APPROVAL)
            }

            // 6. Option B PolicyEngine & 4 Hard Red Lines ALWAYS interrupt even in FULL_ACCESS!
            val rl1 = MiniAppMethodPolicy.evaluate(
                pluginId = rec.id,
                appName = rec.manifest.name.resolve(),
                method = "bus.call",
                capability = MiniAppPermissions.BUS_CALL,
                params = JSONObject().put("target", "pay_order").put("args", JSONObject().put("orderId", "1")),
                permissionGranted = true,
                permissionDeclared = true,
                permissionMode = AgentPermissionMode.FULL_ACCESS,
            )
            assertTrue(rl1 is PolicyDecision.AskUser)
            assertEquals(HardRedLine.FINANCIAL_TRANSACTION, (rl1 as PolicyDecision.AskUser).redLine)

            val rl3 = MiniAppMethodPolicy.evaluate(
                pluginId = rec.id,
                appName = rec.manifest.name.resolve(),
                method = "bus.call",
                capability = MiniAppPermissions.BUS_CALL,
                params = JSONObject().put("target", "send_email").put("args", JSONObject().put("to", "a@b.com")),
                permissionGranted = true,
                permissionDeclared = true,
                permissionMode = AgentPermissionMode.FULL_ACCESS,
            )
            assertTrue(rl3 is PolicyDecision.AskUser)
            assertEquals(HardRedLine.UNSOLICITED_SOCIAL_MESSAGE, (rl3 as PolicyDecision.AskUser).redLine)

            val rl4 = MiniAppMethodPolicy.evaluate(
                pluginId = rec.id,
                appName = rec.manifest.name.resolve(),
                method = "bus.call",
                capability = MiniAppPermissions.BUS_CALL,
                params = JSONObject().put("target", "weather_forecast"),
                permissionGranted = true,
                permissionDeclared = true,
                permissionMode = AgentPermissionMode.FULL_ACCESS,
                dataSensitivity = DataSensitivity.PRIVATE_READ_ONLY,
            )
            assertTrue(rl4 is PolicyDecision.AskUser)
            assertEquals(HardRedLine.SENSITIVE_DATA_EXTERNAL_EGRESS, (rl4 as PolicyDecision.AskUser).redLine)
        } finally {
            perms.clearForApp(pluginId)
            store.uninstall(pluginId)
        }
    }

    @Test
    fun synchronousOnDeviceScopeIsStillPresentAfterWatcherIoHandoff() {
        val app = RuntimeEnvironment.getApplication()
        val owner = AgentRunController().apply { requireOnDeviceProcessing() }
        val engine = Plugin2WatcherEngine(
            invocationScope = { RunInvocationContext.currentOrEmpty() },
            store = Plugin2Store(app),
            snapshotFile = File(temp.root, "watchers.json"),
            handlerInvoker = { _, _, _ -> error("on-device scope must block invocation") },
            eligibilityCheck = { "eligibility was evaluated before the on-device fence" },
        )
        val outcomes = RuntimeInvocationScope.withController(owner) {
            runBlocking { engine.runDueWatchers() }
        }
        assertTrue(outcomes.isEmpty())
    }

    @Test
    fun nonFinitePreferenceNumbersUseTheSameFallbackAsMalformedNumbers() {
        val prefs = Plugin2PreferenceStore(RuntimeEnvironment.getApplication())
        val manifest = Plugin2ManifestParser.parse(
            """{"manifestVersion":1,"id":"dev.finite","name":"Demo","version":"1.0.0",
                "contributes":{"preferences":[{"key":"count","type":"number","default":"NaN"}]}}""",
        )
        try {
            assertEquals(0.0, prefs.getAll(manifest.id, manifest).getDouble("count"), 0.0)
            for (bad in listOf("Infinity", "-Infinity", "1e999", "invalid")) {
                prefs.set(manifest.id, "count", bad)
                assertEquals(0.0, prefs.getAll(manifest.id, manifest).getDouble("count"), 0.0)
            }
            prefs.set(manifest.id, "count", "7.25")
            assertEquals(7.25, prefs.getAll(manifest.id, manifest).getDouble("count"), 0.0)
        } finally {
            prefs.set(manifest.id, "count", null)
        }
    }
}
