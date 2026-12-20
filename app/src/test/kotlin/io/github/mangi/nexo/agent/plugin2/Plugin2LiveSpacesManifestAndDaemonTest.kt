package io.github.mangi.nexo.agent.plugin2

import android.content.ComponentCallbacks2
import io.github.zhh_lgtm.nexo.kernel.api.PluginAuditSeverity
import io.github.zhh_lgtm.nexo.kernel.api.PluginTrustTier
import io.github.zhh_lgtm.nexo.kernel.api.UbuntuSubprocessRequest
import io.github.zhh_lgtm.nexo.kernel.api.UbuntuSubprocessResult
import io.github.zhh_lgtm.nexo.kernel.api.UbuntuSubprocessRunner
import java.io.File
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class Plugin2LiveSpacesManifestAndDaemonTest {

    @get:Rule
    val temp = TemporaryFolder()

    private fun makeResidentRecord(
        id: String,
        resident: Boolean = true,
        sourceKind: String = "dev",
    ): Pair<Plugin2Record, Plugin2RuntimeRef> {
        val dir = temp.newFolder(id.replace('.', '_') + "_" + System.nanoTime())
        File(dir, "backend/main.py").apply {
            parentFile?.mkdirs()
            writeText("# resident fixture\n")
        }
        File(dir, "schema.json").writeText("""{"type":"object"}""")
        val manifestJson = """
            {
              "manifestVersion": 1,
              "id": "$id",
              "name": "$id",
              "version": "1.0.0",
              "runtime": { "type": "python", "entry": "backend/main.py", "resident": $resident },
              "requires": { "linuxProfiles": ["python"] },
              "contributes": {
                "tools": [
                  { "id": "run", "title": "Run", "description": "run", "inputSchema": "schema.json", "handler": "tools.run" }
                ]
              }
            }
        """.trimIndent()
        File(dir, "plugin.json").writeText(manifestJson)
        val manifest = Plugin2ManifestParser.parse(manifestJson)
        val record = Plugin2Record(
            id = id,
            version = "1.0.0",
            enabled = true,
            approved = true,
            sourceKind = sourceKind,
            sourcePath = dir.absolutePath,
            installDir = dir.absolutePath,
            installedAt = 1L,
            updatedAt = 1L,
            manifest = manifest,
            trustTier = PluginTrustTier.resolveFromSourceKind(sourceKind),
        )
        return record to requireNotNull(manifest.runtime)
    }

    @Test
    fun manifestParsesWatchersRequiresAndClampsIntervalWhileRejectingInvalidHandlers() {
        val dir = temp.newFolder("live_manifest")
        File(dir, "backend/main.py").apply { parentFile?.mkdirs(); writeText("# py\n") }
        File(dir, "pages/index.html").apply {
            parentFile?.mkdirs()
            writeText("""<!doctype html><script src="/__nexo/nexo.js"></script><h1>Live</h1>""")
        }
        val raw = """
            {
              "manifestVersion": 1,
              "id": "dev.price_watch",
              "appType": "mini_app",
              "name": { "zh-CN": "价格追踪" },
              "version": "1.0.0",
              "runtime": { "type": "python", "entry": "backend/main.py", "resident": true },
              "requires": { "linuxProfiles": ["python", "custom_pack"], "minMemoryMb": 256 },
              "watchers": [
                {
                  "id": "poll",
                  "handler": "watchers.poll",
                  "intervalMinutes": 5,
                  "event": "schedule",
                  "emitProposal": true,
                  "title": { "zh-CN": "价格刷新" }
                }
              ],
              "miniApp": {
                "entry": "pages/index.html",
                "permissions": ["storage", "models.embed", "speech.asr", "speech.tts", "bus.call"]
              },
              "contributes": {}
            }
        """.trimIndent()
        File(dir, "plugin.json").writeText(raw)

        val report = Plugin2Validator.validateDirectory(dir)
        assertTrue("Expected valid manifest: ${report.errors}", report.ok)
        val manifest = requireNotNull(report.manifest)
        assertTrue(manifest.isLiveSpace)
        assertTrue(manifest.runtime?.resident == true)
        assertEquals(1, manifest.watchers.size)
        val watcher = manifest.watchers.single()
        assertEquals("poll", watcher.id)
        assertEquals("watchers.poll", watcher.handler)
        assertEquals(Plugin2WatcherRef.MIN_INTERVAL_MINUTES, watcher.intervalMinutes)
        assertEquals("schedule", watcher.event)
        assertTrue(watcher.emitProposal)
        assertEquals("价格刷新", watcher.title)
        assertEquals(listOf("python", "custom_pack"), manifest.requires.linuxProfiles)
        assertEquals(256, manifest.requires.minMemoryMb)
        assertTrue(report.warnings.any { it.contains("15 分钟") })
        assertTrue(report.warnings.any { it.contains("custom_pack") })

        // Security auditor flags resident, watchers, and elevated broker permissions
        val audit = Plugin2SecurityAuditor.auditDirectory(dir, sourceKind = "zip", manifestOverride = manifest)
        val codes = audit.findings.map { it.code }.toSet()
        assertTrue(Plugin2SecurityAuditor.CODE_RESIDENT_DAEMON in codes)
        assertTrue(Plugin2SecurityAuditor.CODE_BACKGROUND_WATCHER in codes)
        assertTrue(Plugin2SecurityAuditor.CODE_ELEVATED_CAPABILITY in codes)
        assertTrue(audit.findings.any { it.code == Plugin2SecurityAuditor.CODE_ELEVATED_CAPABILITY && it.severity == PluginAuditSeverity.WARN })

        // Invalid watcher handler is rejected
        val badHandler = raw.replace("watchers.poll", "bad handler; rm -rf /")
        assertThrows(IllegalArgumentException::class.java) {
            Plugin2ManifestParser.parse(badHandler)
        }

        // Watchers without runtime fails validator
        val noRuntimeDir = temp.newFolder("no_rt_watcher")
        File(noRuntimeDir, "plugin.json").writeText(
            """
            {
              "manifestVersion": 1,
              "id": "dev.no_rt",
              "name": "No RT",
              "version": "1.0.0",
              "watchers": [{ "id": "w1", "handler": "watchers.tick", "intervalMinutes": 30 }],
              "contributes": {}
            }
            """.trimIndent(),
        )
        val noRtReport = Plugin2Validator.validateDirectory(noRuntimeDir)
        assertFalse(noRtReport.ok)
        assertTrue(noRtReport.errors.any { it.contains("runtime") })

        // Backward compatibility: legacy manifest without watchers/requires parses identically
        val legacy = Plugin2ManifestParser.parse(
            """{"manifestVersion":1,"id":"legacy.app","name":"Legacy","version":"1.0.0","contributes":{"configPage":"index.html"}}""",
        )
        assertTrue(legacy.watchers.isEmpty())
        assertTrue(legacy.requires.isEmpty)
        assertFalse(legacy.isLiveSpace)
    }

    @Test
    fun liveSpaceScaffoldAndForgePromptRecipesAreValid() {
        val dir = temp.newFolder("live_space_scaffold")
        Plugin2Scaffold.create(dir, "dev.live_demo", "价格看板", "live-space")
        val report = Plugin2Validator.validateDirectory(dir)
        assertTrue("live-space scaffold errors: ${report.errors}", report.ok)
        assertTrue(Plugin2Scaffold.isStarterOnly(dir))
        assertTrue(report.manifest?.runtime?.resident == true)
        assertEquals(listOf("python"), report.manifest?.requires?.linuxProfiles)
        assertEquals(1, report.manifest?.watchers?.size)

        assertEquals(4, Plugin2ForgePromptBuilder.LIVE_SPACE_RECIPES.size)
        for (recipe in Plugin2ForgePromptBuilder.LIVE_SPACE_RECIPES) {
            val prompt = Plugin2ForgePromptBuilder.buildPrompt(
                requirement = recipe.defaultRequirement,
                forgeMode = Plugin2ForgePromptBuilder.MODE_LIVE_SPACE,
                recipeId = recipe.id,
            )
            assertTrue(prompt.contains("live-space"))
            assertTrue(prompt.contains("resident"))
            assertTrue(prompt.contains("watchers"))
            assertTrue(prompt.contains("linuxProfiles"))
        }
    }

    @Test
    fun residentPoolReusesDaemonEvictsIdleAndEnforcesMaxSlotCapAndGracefulStop() = runBlocking {
        val now = AtomicLong(1_000_000L)
        val launches = AtomicInteger(0)
        val closedIds = mutableListOf<String>()
        val activeSessions = mutableMapOf<String, FakeResidentSession>()

        val pool = Plugin2ResidentDaemonPool(
            cacheRootProvider = { temp.newFolder("pool_cache_${System.nanoTime()}") },
            dataDirProvider = { id -> File(temp.root, "pool_data_$id").apply { mkdirs() } },
            preferencesProvider = { _, _ -> JSONObject() },
            launcherProvider = {
                ResidentDaemonLauncher { spec ->
                    val ordinal = launches.incrementAndGet()
                    FakeResidentSession(
                        pluginId = spec.record.id,
                        pid = 1000L + ordinal,
                        daemonToken = spec.daemonToken,
                        onClose = { closedIds += spec.record.id },
                    ).also { activeSessions[spec.record.id] = it }
                }
            },
            maxActiveSlots = 3,
            idleTtlMs = 15 * 60_000L,
            clockMs = now::get,
            delayFn = {},
        )

        val (r1, rt1) = makeResidentRecord("dev.space1")
        val (r2, rt2) = makeResidentRecord("dev.space2")
        val (r3, rt3) = makeResidentRecord("dev.space3")
        val (r4, rt4) = makeResidentRecord("dev.space4")

        // 1. Pool reuses same daemon across multiple calls
        val out1 = pool.invoke(Plugin2BackendInvocation(r1, rt1, "tools.run", JSONObject().put("n", 1))) { _, _ -> JSONObject() }
        val out2 = pool.invoke(Plugin2BackendInvocation(r1, rt1, "tools.run", JSONObject().put("n", 2))) { _, _ -> JSONObject() }
        assertEquals("dev.space1:1", out1.getString("echo"))
        assertEquals("dev.space1:2", out2.getString("echo"))
        assertEquals(1, launches.get())
        assertEquals(2L, pool.statusFor(r1.id).callCount)
        assertEquals(ResidentDaemonState.RUNNING, pool.statusFor(r1.id).state)
        assertTrue(pool.ping(r1.id))

        // 2. Active slot cap (max 3) evicts LRU idle daemon when 4th launches
        now.addAndGet(10_000L)
        pool.invoke(Plugin2BackendInvocation(r2, rt2, "tools.run", JSONObject())) { _, _ -> JSONObject() }
        now.addAndGet(10_000L)
        pool.invoke(Plugin2BackendInvocation(r3, rt3, "tools.run", JSONObject())) { _, _ -> JSONObject() }
        assertEquals(3, pool.activeCount())

        now.addAndGet(10_000L)
        pool.invoke(Plugin2BackendInvocation(r4, rt4, "tools.run", JSONObject())) { _, _ -> JSONObject() }
        assertEquals(3, pool.activeCount())
        assertTrue("LRU r1 should be evicted when 4th launches", r1.id in closedIds)
        assertEquals(ResidentDaemonState.STOPPED, pool.statusFor(r1.id).state)

        // 3. Idle TTL eviction (advance clock past 15 min)
        now.addAndGet(16 * 60_000L)
        val evicted = pool.evictIdle()
        assertEquals(setOf(r2.id, r3.id, r4.id), evicted.toSet())
        assertEquals(0, pool.activeCount())

        // 4. Graceful shutdown on stopPlugin & onTrimMemory
        pool.invoke(Plugin2BackendInvocation(r2, rt2, "tools.run", JSONObject())) { _, _ -> JSONObject() }
        assertEquals(1, pool.activeCount())
        pool.stopPlugin(r2.id)
        assertEquals(0, pool.activeCount())
        assertEquals(ResidentDaemonState.STOPPED, pool.statusFor(r2.id).state)

        pool.invoke(Plugin2BackendInvocation(r3, rt3, "tools.run", JSONObject())) { _, _ -> JSONObject() }
        pool.onTrimMemory(ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW)
        assertEquals(0, pool.activeCount())
    }

    @Test
    fun residentPoolCrashCircuitBreakerTripsAfterThreeRestartsAndBackendFallsBackToOneShot() = runBlocking {
        val now = AtomicLong(2_000_000L)
        val backoffs = mutableListOf<Long>()
        val launches = AtomicInteger(0)

        val cbCache = temp.newFolder("cb_cache")
        val pool = Plugin2ResidentDaemonPool(
            cacheRootProvider = { cbCache },
            dataDirProvider = { id -> File(temp.root, "cb_data_$id").apply { mkdirs() } },
            preferencesProvider = { _, _ -> JSONObject() },
            launcherProvider = {
                ResidentDaemonLauncher { spec ->
                    launches.incrementAndGet()
                    FakeResidentSession(
                        pluginId = spec.record.id,
                        pid = 2000L + launches.get(),
                        daemonToken = spec.daemonToken,
                        crashOnSend = true,
                    )
                }
            },
            maxRestartsInWindow = 3,
            crashWindowMs = 5 * 60_000L,
            baseBackoffMs = 500L,
            clockMs = now::get,
            delayFn = { ms -> backoffs += ms },
        )

        val (rec, rt) = makeResidentRecord("dev.crashy")
        val failure = runCatching {
            pool.invoke(Plugin2BackendInvocation(rec, rt, "tools.run", JSONObject())) { _, _ -> JSONObject() }
        }.exceptionOrNull()
        assertTrue("Expected ResidentDaemonCircuitOpenException, got $failure", failure is ResidentDaemonCircuitOpenException)
        assertEquals(listOf(500L, 1000L), backoffs)
        assertEquals(3, launches.get())
        assertEquals(ResidentDaemonState.CIRCUIT_OPEN, pool.statusFor(rec.id).state)
        assertEquals(3, pool.statusFor(rec.id).restartCount)

        // Subsequent call fails fast without spawning while circuit is open
        val fastFail = runCatching {
            pool.invoke(Plugin2BackendInvocation(rec, rt, "tools.run", JSONObject())) { _, _ -> JSONObject() }
        }.exceptionOrNull()
        assertTrue(fastFail is ResidentDaemonCircuitOpenException)
        assertEquals(3, launches.get())

        // UbuntuPluginSubprocessBackend falls back cleanly to one-shot runner when resident pool cannot serve
        var oneShotCalls = 0
        val fakeOneShot = object : UbuntuSubprocessRunner {
            override fun isAvailable(requireRootless: Boolean): Boolean = true
            override suspend fun run(request: UbuntuSubprocessRequest): UbuntuSubprocessResult {
                oneShotCalls++
                val req = JSONObject(request.env.getValue("NEXO_PLUGIN_RPC_REQUEST"))
                val reply = JSONObject()
                    .put("jsonrpc", "2.0")
                    .put("id", req.getInt("id"))
                    .put("result", JSONObject().put("mode", "oneshot_fallback"))
                return UbuntuSubprocessResult(exitCode = 0, stdout = "$reply\n")
            }
        }
        val fbCache = temp.newFolder("fb_cache")
        val backend = UbuntuPluginSubprocessBackend(
            cacheRootProvider = { fbCache },
            dataDirProvider = { id -> File(temp.root, "fb_data_$id").apply { mkdirs() } },
            preferencesProvider = { _, _ -> JSONObject() },
            runnerProvider = { fakeOneShot },
            residentPool = pool,
        )
        val fallbackOut = backend.invoke(Plugin2BackendInvocation(rec, rt, "tools.run", JSONObject())) { _, _ -> JSONObject() }
        assertEquals("oneshot_fallback", fallbackOut.getString("mode"))
        assertEquals(1, oneShotCalls)
    }

    private class FakeResidentSession(
        private val pluginId: String,
        override val pid: Long,
        override val daemonToken: String,
        private val crashOnSend: Boolean = false,
        private val onClose: () -> Unit = {},
    ) : ResidentDaemonSession {
        private val alive = AtomicBoolean(true)
        override val isAlive: Boolean get() = alive.get()

        override suspend fun sendRpc(request: JSONObject, timeoutMs: Long): JSONObject {
            if (crashOnSend) {
                alive.set(false)
                throw IOException("SIMULATED_CRASH")
            }
            val id = request.getInt("id")
            val args = request.optJSONObject("params")?.optJSONObject("args") ?: JSONObject()
            val n = args.optInt("n", 0)
            return JSONObject()
                .put("jsonrpc", "2.0")
                .put("id", id)
                .put("result", JSONObject().put("echo", "$pluginId:$n"))
        }

        override suspend fun ping(timeoutMs: Long): Boolean = alive.get()

        override fun close() {
            if (alive.compareAndSet(true, false)) {
                onClose()
            }
        }
    }
}
