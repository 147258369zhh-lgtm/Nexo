package io.github.mangi.nexo.agent.runtime

import io.github.zhh_lgtm.nexo.run.input.RunInputForms

import android.app.Application
import io.github.mangi.nexo.agent.control.NexoAppControlConfirmation
import io.github.mangi.nexo.agent.control.NexoControlCapabilityInfo
import io.github.mangi.nexo.agent.control.NexoControlDanger
import io.github.mangi.nexo.agent.control.NexoControlSchema
import io.github.mangi.nexo.agent.memory.EpisodicCapsule
import io.github.mangi.nexo.agent.memory.EpisodicSignalCategory
import io.github.mangi.nexo.agent.memory.MemorySearchTool
import io.github.mangi.nexo.agent.memory.createMemorySearchTool
import io.github.mangi.nexo.agent.model.ModelConfig
import io.github.mangi.nexo.agent.model.AgentToolProtocol
import io.github.mangi.nexo.agent.model.AgentWorkflowToolCatalog
import io.github.mangi.nexo.agent.plugin2.Plugin2BackendInvocation
import io.github.mangi.nexo.agent.plugin2.Plugin2InvocationDenied
import io.github.mangi.nexo.agent.plugin2.Plugin2ManifestParser
import io.github.mangi.nexo.agent.plugin2.Plugin2QuickJsClient
import io.github.mangi.nexo.agent.plugin2.Plugin2Record
import io.github.mangi.nexo.agent.plugin2.Plugin2ResidentDaemonPool
import io.github.mangi.nexo.agent.plugin2.Plugin2ReverseHostBridge
import io.github.mangi.nexo.agent.plugin2.ResidentDaemonLauncher
import io.github.mangi.nexo.agent.plugin2.ResidentDaemonSession
import io.github.zhh_lgtm.nexo.kernel.api.PendingApprovalRequest
import io.github.zhh_lgtm.nexo.kernel.api.PluginInvocationPath
import io.github.zhh_lgtm.nexo.kernel.api.PluginTrustTier
import io.github.zhh_lgtm.nexo.kernel.api.RunId
import io.github.zhh_lgtm.nexo.kernel.api.RunMode
import io.github.zhh_lgtm.nexo.kernel.api.RunSuspendedForApprovalException
import io.github.zhh_lgtm.nexo.memory.AgentMemoryScope
import io.github.zhh_lgtm.nexo.memory.MemoryHybridRetriever
import io.github.zhh_lgtm.nexo.memory.MemoryRetrievalEntry
import io.github.zhh_lgtm.nexo.memory.MemoryRetrievalMode
import io.github.zhh_lgtm.nexo.memory.MemorySemanticScorer
import io.github.zhh_lgtm.nexo.memory.MemorySemanticStatus
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Semaphore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class Pass2RuntimeMemoryPluginAuditTest {
    private val context get() = RuntimeEnvironment.getApplication()

    private data class TestMemoryEntry(
        override val id: String,
        override val scope: String,
        override val status: String = "active",
        override val expiresAt: Long? = null,
        override val topic: String,
        override val content: String,
        override val evidence: String = content,
        override val source: String = "global/test",
        override val updatedAt: Long = 10_000L,
    ) : MemoryRetrievalEntry

    @Test
    fun memorySearchTimeOnlySchemaValidatesAndNonGlobalEmptyQueryExplainsFailure(): Unit = runBlocking {
        val paramsSchema = MemorySearchTool.schema().getJSONObject("function").getJSONObject("parameters")
        val timeOnlyArgs = JSONObject().put("from_date", "2026-12-01").put("to_date", "2026-12-06")
        NexoControlSchema.validate(paramsSchema, timeOnlyArgs)

        val capsule = EpisodicCapsule(
            capsuleKey = "cap-1",
            dateIso = "2026-12-05",
            category = EpisodicSignalCategory.NOTEBOOK_TRANSCRIPT,
            topic = "代码审计",
            summary = "完成计划模式与目标模式审计",
            entities = listOf("Nexo"),
            tags = listOf("audit"),
            rangeStartMs = 1_000L,
            rangeEndMs = 2_000L,
            signalCount = 2,
        )
        val globalTool = createMemorySearchTool(
            context = context,
            scopes = listOf(AgentMemoryScope.GLOBAL),
            isEnabled = { true },
            queryEpisodicTimeline = { _, _, _, _ -> listOf(capsule) },
        )
        val okRes = JSONObject(globalTool.execute(AgentToolProtocol.ToolCall("c1", "memory_search", timeOnlyArgs.toString())).content)
        assertTrue(okRes.toString(), okRes.getBoolean("ok"))
        assertEquals(1, okRes.getJSONArray("episodic_timeline").length())

        val isolatedTool = createMemorySearchTool(
            context = context,
            scopes = listOf(AgentMemoryScope.conversation("isolated-chat")),
            isEnabled = { true },
        )
        val deniedRes = JSONObject(isolatedTool.execute(AgentToolProtocol.ToolCall("c2", "memory_search", timeOnlyArgs.toString())).content)
        assertFalse(deniedRes.getBoolean("ok"))
        assertTrue(deniedRes.optString("message").isNotBlank())
    }

    @Test
    fun memoryHybridRetrieverUsesPartialValidEmbeddingsAndStillFailsClosedOnInvalidScores(): Unit = runBlocking {
        val e1 = TestMemoryEntry("e1", "global", topic = "架构", content = "黑曜石关系图谱视图")
        val e2 = TestMemoryEntry("e2", "global", topic = "构建", content = "刚刚写入尚未建索引的新记忆")
        val partialScorer = MemorySemanticScorer<TestMemoryEntry> { _, _ ->
            mapOf("e1" to 0.92)
        }
        val partial = MemoryHybridRetriever.retrieve(
            entries = listOf(e1, e2),
            query = "关系网络",
            scopes = listOf(AgentMemoryScope.GLOBAL),
            now = 20_000L,
            limit = 5,
            semanticScorer = partialScorer,
        )
        assertEquals(MemoryRetrievalMode.HYBRID, partial.mode)
        assertEquals(MemorySemanticStatus.AVAILABLE, partial.semanticStatus)
        assertEquals(listOf("e1"), partial.entries.map { it.entry.id })
        assertTrue(partial.semanticReason.contains("1/2"))

        val invalidScorer = MemorySemanticScorer<TestMemoryEntry> { _, _ ->
            mapOf("e1" to Double.NaN, "e2" to 0.5)
        }
        val degraded = MemoryHybridRetriever.retrieve(
            entries = listOf(e1, e2),
            query = "关系图谱",
            scopes = listOf(AgentMemoryScope.GLOBAL),
            now = 20_000L,
            limit = 5,
            semanticScorer = invalidScorer,
        )
        assertEquals(MemoryRetrievalMode.KEYWORD_ONLY, degraded.mode)
        assertEquals(MemorySemanticStatus.FAILED, degraded.semanticStatus)
    }

    @Test
    fun runToolRouterSeedsMemorySearchAndNormalizesStructuredUserInputQuestions() {
        val cfg = ModelConfig(
            baseUrl = "https://example.invalid",
            apiKey = "k",
            model = "m",
            systemPrompt = "s",
            supportsTools = true,
            terminalTools = true,
        )
        val req = AgentRuntimeWire.RunRequest("r1", "查看记忆", cfg, emptyList())
        val initial = RunToolSelection.computeInitialToolIds(
            request = req,
            mode = RunMode.CHAT,
            hasWorkflowPolicy = true,
            allowAutoEscalation = true,
            hasWorkflowScope = true,
            hasMeeting = false,
            hasUiPayload = true,
            hasRecoveredInput = false,
            hasRoleplay = false,
            hasProject = false,
            hasInstalledSkills = false,
            memoryEnabled = true,
            hasMemoryScopes = true,
            trustedMemoryTurn = true,
        )
        assertTrue("memory_search" in initial)
        assertTrue("memory_get" in initial)
        assertTrue("memory_write" in initial)

        // LLM emits questions with omitted id/kind, "title" instead of "question", and string options
        val rawCall = AgentToolProtocol.ToolCall(
            id = "ask-1",
            name = "request_user_input",
            argumentsJson = JSONObject()
                .put("question", JSONObject.NULL)
                .put(
                    "questions",
                    JSONArray().put(
                        JSONObject()
                            .put("title", "希望先审计哪一层？")
                            .put("options", JSONArray(listOf("计划与目标模式", "运行时与插件")))
                            .put("allow_other", true),
                    ),
                )
                .toString(),
        )
        val normalized = RunToolArguments.normalizeWorkflowToolCall(rawCall)
        val normalizedArgs = JSONObject(normalized.argumentsJson)
        val schemas = AgentWorkflowToolCatalog.schemas()
        val inputSchema = (0 until schemas.length())
            .map { schemas.getJSONObject(it).getJSONObject("function") }
            .first { it.getString("name") == "request_user_input" }
            .getJSONObject("parameters")
        NexoControlSchema.validate(inputSchema, normalizedArgs)
        val parsed = RunInputForms.parse(normalizedArgs)
        assertEquals(1, parsed.size)
        assertEquals("q1", parsed.single().id)
        assertEquals("希望先审计哪一层？", parsed.single().title)
        assertEquals("single", parsed.single().kind)
        assertEquals(listOf("计划与目标模式", "运行时与插件"), parsed.single().options.map { it.label })
    }

    @Test
    fun deferActiveOnBackgroundDrainsBothActiveAndQueuedApprovalPrompts(): Unit = runBlocking {
        val info = NexoControlCapabilityInfo(
            id = "fixture.bg_defer",
            title = "后台挂起测试",
            category = "fixture",
            summary = "测试队列全部挂起",
            danger = NexoControlDanger.CONFIRM,
            parameters = JSONObject(),
            canRead = false,
        )
        val c1 = AgentRunController()
        val c2 = AgentRunController()
        val j1 = async(Dispatchers.Default) {
            runCatching {
                NexoAppControlConfirmation.awaitApproval(
                    info = info,
                    parameters = JSONObject().put("index", 1),
                    controller = c1,
                    suspendToInboxOnDefer = false,
                )
            }.exceptionOrNull()
        }
        val j2 = async(Dispatchers.Default) {
            runCatching {
                NexoAppControlConfirmation.awaitApproval(
                    info = info,
                    parameters = JSONObject().put("index", 2),
                    controller = c2,
                    suspendToInboxOnDefer = false,
                )
            }.exceptionOrNull()
        }
        try {
            withTimeout(3_000) { NexoAppControlConfirmation.pendingCount.first { it == 2 } }
            assertTrue(NexoAppControlConfirmation.deferActiveOnBackground())
            withTimeout(3_000) { NexoAppControlConfirmation.pendingCount.first { it == 0 } }
            c1.cancel()
            c2.cancel()
            val err1 = withTimeout(3_000) { j1.await() }
            val err2 = withTimeout(3_000) { j2.await() }
            assertNotNull(err1)
            assertNotNull(err2)
            withTimeout(3_000) { NexoAppControlConfirmation.pendingCount.first { it == 0 } }
        } finally {
            c1.cancel()
            c2.cancel()
        }
    }

    @Test
    fun quickJsGateAcquisitionHonorsRunCancellation(): Unit = runBlocking {
        val exhaustedGate = Semaphore(0)
        val controller = AgentRunController()
        val job = async(Dispatchers.IO) {
            runCatching {
                Plugin2QuickJsClient.acquireGateSuspend(exhaustedGate, controller)
            }.exceptionOrNull()
        }
        controller.cancel()
        val err = withTimeout(3_000) { job.await() }
        assertTrue("Expected AgentRunCancelledException, got $err", err is AgentRunCancelledException)
    }

    @Test
    fun residentDaemonPoolTranslatesTimeoutCancellationToPluginTimeoutDenied(): Unit = runBlocking {
        val dir = File(context.cacheDir, "p2-resident-timeout-test").apply {
            deleteRecursively()
            mkdirs()
        }
        val entry = File(dir, "main.py").apply { writeText("print('ok')") }
        File(dir, "schema.json").writeText("""{"type":"object"}""")
        val manifestJson = """
            {
              "manifestVersion": 1,
              "id": "test.resident-timeout",
              "name": "Resident Timeout Test",
              "version": "1.0.0",
              "runtime": { "type": "python", "entry": "main.py", "resident": true },
              "requires": { "linuxProfiles": ["python"] },
              "contributes": {
                "tools": [
                  { "id": "slow", "title": "Slow", "description": "slow", "inputSchema": "schema.json", "handler": "slow" }
                ]
              }
            }
        """.trimIndent()
        val manifest = Plugin2ManifestParser.parse(manifestJson)
        val runtime = requireNotNull(manifest.runtime)
        val record = Plugin2Record(
            id = manifest.id,
            version = manifest.version,
            enabled = true,
            approved = true,
            sourceKind = "dev",
            sourcePath = dir.absolutePath,
            installDir = dir.absolutePath,
            installedAt = 1L,
            updatedAt = 1L,
            manifest = manifest,
            trustTier = PluginTrustTier.resolveFromSourceKind("dev"),
        )
        val fakeSession = object : ResidentDaemonSession {
            override val pid: Long = 1234L
            override val daemonToken: String = "tok"
            override val isAlive: Boolean = true
            override suspend fun sendRpc(request: JSONObject, timeoutMs: Long): JSONObject {
                withTimeout(1L) {
                    kotlinx.coroutines.delay(5_000L)
                }
                return JSONObject()
            }
            override suspend fun ping(timeoutMs: Long): Boolean = true
            override fun close() {}
        }
        val pool = Plugin2ResidentDaemonPool(
            cacheRootProvider = { context.cacheDir },
            dataDirProvider = { File(dir, "data").apply { mkdirs() } },
            preferencesProvider = { _, _ -> JSONObject() },
            launcherProvider = { ResidentDaemonLauncher { fakeSession } },
        )
        try {
            val failure = runCatching {
                pool.invoke(
                    Plugin2BackendInvocation(
                        record = record,
                        runtime = runtime,
                        handler = "slow",
                        args = JSONObject(),
                        timeoutMs = 50L,
                        path = PluginInvocationPath.AGENT_TOOL_OR_CLI,
                    ),
                ) { _, _ -> JSONObject().put("ok", true) }
            }.exceptionOrNull()
            assertTrue("Expected Plugin2InvocationDenied, got $failure", failure is Plugin2InvocationDenied)
            assertEquals("PLUGIN2_TIMEOUT", (failure as Plugin2InvocationDenied).code)
        } finally {
            pool.evictAll()
            dir.deleteRecursively()
        }
    }

    @Test
    fun reverseHostBridgeEscalatesRunSuspendedForApproval() {
        val pendingReq = PendingApprovalRequest(
            approvalId = "apr-1",
            runId = RunId("run-1"),
            toolName = "network.fetch",
            origin = "plugin_runtime",
            riskClass = "external_egress",
            summaryJson = "{}",
            toolCallId = "call-1",
            argumentsDigest = "digest-1",
            createdAtMs = 1L,
            expiresAtMs = 10_000L,
        )
        val bridge = Plugin2ReverseHostBridge(
            isolatedExport = false,
            hostBridge = { _, _ -> throw RunSuspendedForApprovalException(pendingReq) },
        )
        bridge.use {
            val conn = (URL(it.url).openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                doOutput = true
                setRequestProperty("X-Nexo-Plugin-Token", it.token)
                setRequestProperty("Content-Type", "application/json")
            }
            conn.outputStream.use { out ->
                out.write("""{"jsonrpc":"2.0","id":1,"method":"network.fetch","params":{}}""".toByteArray(Charsets.UTF_8))
            }
            assertEquals(200, conn.responseCode)
            val body = conn.inputStream.bufferedReader().readText()
            assertTrue(body.contains("WAITING_FOR_APPROVAL"))
            val escalated = it.consumeEscalatedFailure()
            assertTrue(escalated is RunSuspendedForApprovalException)
            assertEquals("apr-1", (escalated as RunSuspendedForApprovalException).request.approvalId)
        }
    }

    @Test
    fun runInputFormsStillRejectInvalidBoundsAndKinds() {
        assertThrows(IllegalArgumentException::class.java) {
            RunInputForms.parse(
                JSONObject().put(
                    "questions",
                    JSONArray().put(
                        JSONObject().put("id", "q1").put("question", "Test").put("kind", "invalid_kind"),
                    ),
                ),
            )
        }
        assertThrows(IllegalArgumentException::class.java) {
            RunInputForms.parse(
                JSONObject().put(
                    "questions",
                    JSONArray((1..7).map { JSONObject().put("id", "q$it").put("question", "Q$it").put("kind", "text") }),
                ),
            )
        }
    }
}
