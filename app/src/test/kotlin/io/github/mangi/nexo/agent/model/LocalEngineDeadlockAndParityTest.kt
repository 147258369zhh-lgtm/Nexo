package io.github.mangi.nexo.agent.model

import android.app.Application
import android.content.Context
import com.google.ai.edge.litertlm.Backend
import com.google.ai.edge.litertlm.SpeculativeDecodingMode
import io.github.mangi.nexo.agent.runtime.AgentRunCancelledException
import io.github.mangi.nexo.agent.runtime.AgentRunController
import io.github.mangi.nexo.data.model.Model
import io.github.mangi.nexo.data.repository.LocalModelFormat
import io.github.mangi.nexo.data.repository.LocalModelRecord
import io.github.zhh_lgtm.nexo.kernel.api.HostId
import io.github.zhh_lgtm.nexo.kernel.api.RunId
import io.github.zhh_lgtm.nexo.kernel.api.RunMode
import io.github.zhh_lgtm.nexo.kernel.api.RunRequest
import io.github.zhh_lgtm.nexo.kernel.api.RunSource
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class LocalEngineDeadlockAndParityTest {
    private val context get() = RuntimeEnvironment.getApplication()
    private val warmupPrefs get() = context.getSharedPreferences("nexo_local_model_warmup_v2", Context.MODE_PRIVATE)

    @Before
    fun setUp() {
        warmupPrefs.edit().clear().commit()
        NexoLocalEngines.bind(
            context,
            io.github.mangi.nexo.data.repository.LocalModelRepository,
            LocalModelNativeCrashGuard,
            { error("Unexpected text model probe") },
            { error("Unexpected voice eviction") },
        )
        LocalModelNativeCrashGuard.initialize(context)
        NexoLocalEngines.resetForTesting()
    }

    @After
    fun tearDown() {
        warmupPrefs.edit().clear().commit()
        NexoLocalEngines.resetForTesting()
    }

    @Test
    fun textInferenceAndConcurrentEmbeddingWarmupNeverDeadlockUnderStress() = runBlocking {
        val file = File.createTempFile("deadlock-embed", ".litertlm")
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val events = CopyOnWriteArrayList<String>()
        val embedRecord = LocalModelRecord(
            id = "embed-stress",
            displayName = "Embed Stress",
            fileName = file.absolutePath,
            format = LocalModelFormat.LITERT_LM,
            sizeBytes = 1024L,
            sha256 = "e".repeat(64),
            inputModalities = listOf(Model.TEXT_MODALITY),
            outputModalities = listOf("embedding"),
        )
        val fakeEmbedEngine = object : LocalEmbeddingRuntime.Engine {
            override fun initialize() = Unit
            override fun compute(text: String) = floatArrayOf(0.25f, 0.75f)
            override fun close() = Unit
        }
        val hosts = mapOf<LocalEngineKind, LocalEngineHost>(
            LocalEngineKind.LITERT_TEXT to StubHost(LocalEngineKind.LITERT_TEXT, 1100, events),
            LocalEngineKind.GGUF_TEXT to StubHost(LocalEngineKind.GGUF_TEXT, 2100, events),
            LocalEngineKind.MNN_TEXT to StubHost(LocalEngineKind.MNN_TEXT, 3100, events),
            LocalEngineKind.EMBEDDING to EmbeddingLocalEngineHost(),
        )
        val arbiter = LocalEngineSlotArbiter(
            hosts = hosts,
            scope = scope,
            processReaper = { events += "reap($it)" },
        )
        NexoLocalEngines.bindContext(context)
        NexoLocalEngines.overrideForTesting(arbiter)

        val localProvider = BudgetedAgentProvider.wrap(object : SuspendingAgentProviderClient {
            override val id = "llama_cpp_gguf_builtin"
            override val capabilities = OpenAiChatCompletionsProvider.capabilities
            override fun complete(
                request: ProviderRequest,
                runController: AgentRunController,
                onEvent: (ProviderEvent) -> Unit,
            ): ProviderResponse {
                Thread.sleep(10)
                return ProviderResponse(JSONObject().put("content", "sync-ok").put("finish_reason", "stop"))
            }

            override suspend fun completeSuspend(
                request: ProviderRequest,
                runController: AgentRunController,
                onEvent: (ProviderEvent) -> Unit,
            ): ProviderResponse {
                delay(10)
                return ProviderResponse(JSONObject().put("content", "async-ok").put("finish_reason", "stop"))
            }
        })
        val request = ProviderRequest(
            ModelConfig(baseUrl = "local://", apiKey = "", model = "gguf-stress", systemPrompt = ""),
            JSONArray(),
            JSONArray(),
        )

        try {
            LocalEmbeddingRuntime.withTestEngine({ _, _, _: Backend -> fakeEmbedEngine }, {
                // Seed recordCache once, then stop so iteration 0 exercises cold load under contention.
                LocalEmbeddingRuntime.warmUp(context, embedRecord)
                LocalEmbeddingRuntime.stop(embedRecord.id)
                withTimeout(10_000) {
                    repeat(15) { iteration ->
                        val controller = AgentRunController().apply {
                            bindExecutionIdentity(
                                RunRequest(RunId("stress-$iteration"), RunSource.CHAT, RunMode.TASK, HostId("native-android")),
                            )
                        }
                        val jobs = listOf(
                            async(Dispatchers.IO) {
                                localProvider.completeSuspend(request, controller) {}
                            },
                            async(Dispatchers.IO) {
                                LocalEmbeddingRuntime.warmUp(context, embedRecord)
                            },
                            async(Dispatchers.IO) {
                                // Direct arbiter embedding acquire while text inference holds LocalInferenceScheduler
                                // must never wait on LocalInferenceScheduler while holding slotMutex.
                                arbiter.acquireEmbedding(embedRecord.id, NativeLaunchKind.USER)
                            },
                        )
                        jobs.awaitAll()
                        // Evict embedding between rounds so subsequent iterations repeatedly exercise cold warmUp.
                        arbiter.stop(LocalEngineKind.EMBEDDING, embedRecord.id)
                    }
                }
            }, inspect = { 2 }, resolve = { _, _ -> file })
        } finally {
            scope.cancel()
            file.delete()
        }
    }

    @Test
    fun syncCompleteRoutesThroughLocalEngineSlotArbiterAndReleasesOnFailure() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val events = CopyOnWriteArrayList<String>()
        val hosts = mapOf<LocalEngineKind, LocalEngineHost>(
            LocalEngineKind.LITERT_TEXT to StubHost(LocalEngineKind.LITERT_TEXT, 1200, events),
            LocalEngineKind.GGUF_TEXT to StubHost(LocalEngineKind.GGUF_TEXT, 2200, events),
            LocalEngineKind.MNN_TEXT to StubHost(LocalEngineKind.MNN_TEXT, 3200, events),
            LocalEngineKind.EMBEDDING to StubHost(LocalEngineKind.EMBEDDING, 4200, events),
        )
        val arbiter = LocalEngineSlotArbiter(
            hosts = hosts,
            scope = scope,
            processReaper = { events += "reap($it)" },
        )
        NexoLocalEngines.overrideForTesting(arbiter)
        try {
            // Load competing LITERT_TEXT model first.
            arbiter.acquireText(LocalEngineKind.LITERT_TEXT, "litert-existing")
            events.clear()

            var shouldFail = false
            val provider = BudgetedAgentProvider.wrap(object : AgentProviderClient {
                override val id = "llama_cpp_gguf_builtin"
                override val capabilities = OpenAiChatCompletionsProvider.capabilities
                override fun complete(
                    request: ProviderRequest,
                    runController: AgentRunController,
                    onEvent: (ProviderEvent) -> Unit,
                ): ProviderResponse {
                    if (shouldFail) error("sync boom")
                    return ProviderResponse(JSONObject().put("content", "ok").put("finish_reason", "stop"))
                }
            })
            val request = ProviderRequest(
                ModelConfig(baseUrl = "local://", apiKey = "", model = "gguf-sync", systemPrompt = ""),
                JSONArray(),
                JSONArray(),
            )
            val controller = AgentRunController()

            val response = provider.complete(request, controller) {}
            assertEquals("ok", response.assistantMessage.getString("content"))
            assertTrue("Sync complete must evict competing text slot", events.contains("LITERT_TEXT.stop"))
            assertTrue("Sync complete must reap competing PID", events.contains("reap(1201)"))

            shouldFail = true
            assertTrue(runCatching { provider.complete(request, controller) {} }.isFailure)
            // After failed sync complete, arbiter must remain unlocked and usable.
            val reloaded = arbiter.acquireText(LocalEngineKind.MNN_TEXT, "mnn-after-fail")
            assertEquals("mnn-after-fail", reloaded.recordId)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun ggufRequestJournalAndHostProcessValidationEnforceParityContracts() {
        val store = object : GgufRequestJournalPersistence {
            var raw: String? = null
            override fun read(): String? = raw
            override fun write(value: String) { raw = value }
        }
        val journal = GgufRequestJournal(store)
        val runId = GgufRequestJournal.runId("session-1", "req-1")
        val digest = GgufRequestJournal.digest(runId, "gguf-1", "sys", "[{\"role\":\"user\",\"content\":\"secret prompt\"}]", 256)

        assertEquals(GgufRequestAdmission.NEW, journal.admit(runId, "gguf-1", digest))
        assertEquals(GgufRequestAdmission.DUPLICATE_IN_FLIGHT, journal.admit(runId, "gguf-1", digest))
        assertEquals(GgufRequestAdmission.ID_CONFLICT, journal.admit(runId, "gguf-1", "0".repeat(64)))
        assertFalse(store.raw.orEmpty().contains("secret prompt"))

        assertTrue(journal.markUnknown(runId, "BINDER_DIED"))
        assertEquals(GgufRequestOutcome.UNKNOWN, journal.record(runId)?.outcome)
        assertEquals(GgufRequestAdmission.TERMINAL_NO_REPLAY, GgufRequestJournal(store).admit(runId, "gguf-1", digest))

        // Unfinished RUNNING entry after restart becomes UNKNOWN.
        val restartStore = object : GgufRequestJournalPersistence {
            var raw: String? = null
            override fun read(): String? = raw
            override fun write(value: String) { raw = value }
        }
        val run2 = GgufRequestJournal.runId("session-2", "req-2")
        val digest2 = GgufRequestJournal.digest(run2, "gguf-1", "", "[]", null)
        assertEquals(GgufRequestAdmission.NEW, GgufRequestJournal(restartStore).admit(run2, "gguf-1", digest2))
        val recovered = GgufRequestJournal(restartStore)
        assertEquals(GgufRequestOutcome.UNKNOWN, recovered.record(run2)?.outcome)
        assertEquals("PROCESS_RESTARTED", recovered.record(run2)?.detailCode)

        // Process isolation validation for both GGUF and Embedding hosts.
        assertEquals("io.example:gguf", GgufRemoteSession.validateHostProcess(999, "io.example:gguf", "io.example", myPid = 100))
        assertTrue(runCatching { GgufRemoteSession.validateHostProcess(100, "io.example:gguf", "io.example", myPid = 100) }.isFailure)
        assertTrue(runCatching { GgufRemoteSession.validateHostProcess(999, "io.example", "io.example", myPid = 100) }.isFailure)

        EmbeddingRemoteEngine.validateHostProcess(998, "io.example:embedding", "io.example", myPid = 100)
        assertTrue(runCatching { EmbeddingRemoteEngine.validateHostProcess(100, "io.example:embedding", "io.example", myPid = 100) }.isFailure)
        assertTrue(runCatching { EmbeddingRemoteEngine.validateHostProcess(998, "io.example:other", "io.example", myPid = 100) }.isFailure)
    }

    @Test
    fun liteRtWarmupCacheScopesAllDimensionsClampsNativeContextAndInvalidatesOnCrash() {
        val sha = "f".repeat(64)
        val k1 = LiteRtWarmupCache.key(sha, "gpu", 4096, SpeculativeDecodingMode.OFF, "litert-lm@0.19.1")
        val k2 = LiteRtWarmupCache.key(sha, "gpu", 8192, SpeculativeDecodingMode.OFF, "litert-lm@0.19.1")
        val k3 = LiteRtWarmupCache.key(sha, "gpu", 4096, SpeculativeDecodingMode.ADAPTIVE, "litert-lm@0.19.1")
        val k4 = LiteRtWarmupCache.key(sha, "gpu", 4096, SpeculativeDecodingMode.OFF, "litert-lm@0.20.0")
        val otherModel = LiteRtWarmupCache.key("1".repeat(64), "gpu", 4096, SpeculativeDecodingMode.OFF, "litert-lm@0.19.1")

        assertEquals(5, setOf(k1, k2, k3, k4, otherModel).size)

        LiteRtWarmupCache.record(context, k1, nativeContext = 2048)
        LiteRtWarmupCache.record(context, otherModel, nativeContext = 4096)
        val entry = LiteRtWarmupCache.read(context, k1)
        assertNotNull(entry)
        assertEquals(2048, entry!!.nativeContext)
        assertEquals(2048, LiteRtWarmupCache.clampContextWindow(8192, entry.nativeContext))
        assertEquals(1024, LiteRtWarmupCache.clampContextWindow(1024, entry.nativeContext))

        LiteRtWarmupCache.invalidateForModel(context, sha)
        assertNull(LiteRtWarmupCache.read(context, k1))
        assertNotNull(LiteRtWarmupCache.read(context, otherModel))

        // User-initiated cancel detection preserves MTP without treating real JNI failures as user cancel.
        assertTrue(LiteRtWarmupCache.isUserCancellation(AgentRunCancelledException(), controllerCancelled = false))
        assertTrue(LiteRtWarmupCache.isUserCancellation(CancellationException("stop"), controllerCancelled = false))
        assertTrue(LiteRtWarmupCache.isUserCancellation(IllegalStateException("LITERT_RUN_CANCELED"), controllerCancelled = false))
        assertTrue(LiteRtWarmupCache.isUserCancellation(IllegalStateException("other"), controllerCancelled = true))
        assertFalse(LiteRtWarmupCache.isUserCancellation(IllegalStateException("LITERT_GENERATE_FAILED: OOM"), controllerCancelled = false))
    }

    @Test
    fun liteRtSeenRunCacheUses256EntryLruAndStreamBridgeEmitsBlockEndOnFlushPartial() {
        val cache = LiteRtSeenRunCache(maxEntries = 256)
        val digest = "a".repeat(64)
        val activeRunId = "run-0"
        cache.admit(activeRunId, digest) { it == activeRunId }
        for (i in 1..300) {
            cache.admit("run-$i", digest) { it == activeRunId }
        }
        assertEquals(256, cache.size())
        assertTrue("Active run must never be evicted", cache.contains(activeRunId))
        assertTrue(cache.contains("run-300"))
        assertFalse("Oldest inactive entry must be evicted", cache.contains("run-1"))

        val replayError = runCatching { cache.admit("run-300", digest) }.exceptionOrNull()
        assertEquals("LITERT_RUN_NO_REPLAY", replayError?.message)
        val conflictError = runCatching { cache.admit("run-300", "b".repeat(64)) }.exceptionOrNull()
        assertEquals("LITERT_RUN_ID_CONFLICT", conflictError?.message)

        // Stream bridge emits BlockEnd on flushPartial() and is idempotent.
        val partialEvents = mutableListOf<ProviderEvent>()
        val bridge = LocalModelEventStreamBridge(emptySet(), partialEvents::add)
        bridge.accept("<think>plan")
        bridge.flushPartial()
        bridge.flushPartial()
        val partialStarts = partialEvents.filterIsInstance<ProviderEvent.BlockStart>()
        val partialEnds = partialEvents.filterIsInstance<ProviderEvent.BlockEnd>()
        assertEquals(1, partialStarts.size)
        assertEquals(1, partialEnds.size)
        assertEquals(AssistantBlockKind.THINKING, partialEnds.single().kind)
        assertEquals("plan", partialEnds.single().content)

        // Normal completion via finishWithDecoded emits exactly one TEXT BlockStart/BlockEnd (no duplicate).
        val normalEvents = mutableListOf<ProviderEvent>()
        val normalBridge = LocalModelEventStreamBridge(emptySet(), normalEvents::add)
        normalBridge.accept("hello world")
        normalBridge.finishWithDecoded(LocalTextToolProtocol.Decoded("hello world", emptyList(), emptySet()))
        assertEquals(1, normalEvents.filterIsInstance<ProviderEvent.BlockStart>().size)
        assertEquals(1, normalEvents.filterIsInstance<ProviderEvent.BlockEnd>().size)
        assertNotEquals(0, normalEvents.filterIsInstance<ProviderEvent.BlockEnd>().single().content.length)
    }

    private class StubHost(
        override val kind: LocalEngineKind,
        private val pidBase: Int,
        private val events: CopyOnWriteArrayList<String>,
    ) : LocalEngineHost {
        private val mutableStatus = MutableStateFlow(LocalEngineStatus(kind))
        override val status: StateFlow<LocalEngineStatus> = mutableStatus.asStateFlow()
        private var currentId: String? = null
        private var currentPid: Int? = null
        private var seq = 0

        override fun activeRecordId(): String? = currentId
        override fun activeHostPid(): Int? = currentPid
        override fun isBusy(): Boolean = false
        override fun idleTimeoutMs(): Long = 60_000L

        override suspend fun warmUp(recordId: String, launchKind: NativeLaunchKind): LocalEngineStatus {
            events += "${kind.name}.warmUp($recordId)"
            currentId = recordId
            currentPid = pidBase + (++seq)
            return LocalEngineStatus(kind, LocalEnginePhase.READY, recordId, currentPid).also { mutableStatus.value = it }
        }

        override suspend fun stop(recordId: String?) {
            if (currentId == null) return
            if (recordId != null && currentId != recordId) return
            events += "${kind.name}.stop"
            currentId = null
            currentPid = null
            mutableStatus.value = LocalEngineStatus(kind, LocalEnginePhase.STOPPED)
        }

        override suspend fun releaseForMemory(critical: Boolean) = stop(null)
    }
}
