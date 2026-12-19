package io.github.mangi.nexo.agent.memory

import io.github.mangi.nexo.agent.capability.NexoToolDescriptors
import android.app.Application
import io.github.mangi.nexo.agent.model.AgentToolProtocol
import io.github.mangi.nexo.agent.runtime.AgentRunCheckpointStore
import io.github.mangi.nexo.data.datastore.SettingsDataStore
import io.github.mangi.nexo.data.db.NexoDatabase
import io.github.mangi.nexo.data.db.RuntimeInFlightRunEntity
import io.github.mangi.nexo.data.repository.AgentMemoryRepository
import io.github.mangi.nexo.fork.learning.LearningDatabase
import io.github.mangi.nexo.storage.DatabaseRegistry
import io.github.zhh_lgtm.nexo.memory.AgentMemoryScope
import io.github.zhh_lgtm.nexo.memory.MemoryDomain
import io.github.zhh_lgtm.nexo.memory.MemoryRetrievalMode
import io.github.zhh_lgtm.nexo.memory.MemoryTier
import io.github.zhh_lgtm.nexo.memory.SubjectMemory
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.SQLiteMode

/**
 * 10-scenario real-SQLite benchmark suite verifying Nexus Memory 2.0 requirements end-to-end.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class MemoryV2BenchmarkTest {
    private val context get() = RuntimeEnvironment.getApplication()
    private var clockNow = 1_700_000_000_000L

    @Before
    fun setUp() {
        DatabaseRegistry.deleteAllForTests(context)
        MemoryEmbeddingRegistry.provider = null
        SettingsDataStore.init(context)
        runBlocking {
            SettingsDataStore.setMemoryEnabled(true)
            AgentMemoryRepository.resetForTests(context)
        }
    }

    @After
    fun tearDown() {
        MemoryEmbeddingRegistry.provider = null
        DatabaseRegistry.closeAllForTests(context)
    }

    /** Benchmark 1: Long-term recall after many unrelated distractor entries. */
    @Test
    fun benchmark01_longTermRecallSurvivesUnrelatedDistractors() = runBlocking(Dispatchers.IO) {
        val db = LearningDatabase.get(context)
        val repo = MemoryReviewRepository(db) { clockNow }
        val project = AgentMemoryScope.project("nexo-core")
        val important = requireNotNull(
            repo.writeActive(
                scope = AgentMemoryScope.GLOBAL,
                layer = "core",
                topic = "代码交付纪律",
                content = "所有核心架构文档必须保留真实文件路径与验证命令",
                evidence = "所有核心架构文档必须保留真实文件路径与验证命令",
                source = "conversation:init/msg:1",
                origin = MemoryWriteOrigin.USER,
            ),
        )
        repeat(40) { i ->
            clockNow += 60_000L
            repo.writeActive(
                scope = project,
                layer = "working",
                topic = "日常记录$i",
                content = "第 $i 轮临时调试记录，涉及无关日志输出 $i",
                evidence = "第 $i 轮临时调试记录",
                source = "conversation:noise/msg:$i",
                origin = MemoryWriteOrigin.INFERRED,
            )
        }
        val routed = TaskMemoryContextLoader.build(context, listOf(AgentMemoryScope.GLOBAL, project), "如何写架构交付文档", 16_000)
        assertTrue(routed.coreContent.contains(important.content))
    }

    /** Benchmark 2: Strict project isolation prevents unrelated project leakage. */
    @Test
    fun benchmark02_projectIsolationBlocksUnrelatedProjects() = runBlocking(Dispatchers.IO) {
        val db = LearningDatabase.get(context)
        val repo = MemoryReviewRepository(db) { clockNow }
        val nexus = AgentMemoryScope.project("nexus")
        val finance = AgentMemoryScope.project("personal-finance")
        repo.writeActive(nexus, "project", "构建参数", "Nexus 使用 Gradle in-process 策略", "Nexus 使用 Gradle in-process 策略", "nexus/1", MemoryWriteOrigin.USER)
        repo.writeActive(finance, "project", "季度预算", "个人理财本季度只买国债基金", "个人理财本季度只买国债基金", "finance/1", MemoryWriteOrigin.USER)

        val ctx = TaskMemoryContextLoader.build(context, listOf(AgentMemoryScope.GLOBAL, nexus), "预算与构建策略", 16_000)
        assertTrue(ctx.coreContent.contains("Gradle"))
        assertFalse(ctx.coreContent.contains("国债基金"))
    }

    /** Benchmark 3: Conflict update supersedes old version with history preserved, and invalidate sets validTo. */
    @Test
    fun benchmark03_conflictUpdatePreservesTemporalHistory() = runBlocking(Dispatchers.IO) {
        val db = LearningDatabase.get(context)
        val repo = MemoryReviewRepository(db) { clockNow }
        val old = requireNotNull(
            repo.writeActive(AgentMemoryScope.GLOBAL, "core", "界面主题", "用户要求采用深色 UI", "采用深色 UI", "chat/1", MemoryWriteOrigin.USER),
        )
        clockNow += 3_600_000L
        val updated = requireNotNull(
            repo.writeActive(AgentMemoryScope.GLOBAL, "core", "界面主题", "用户决定 UI 采用浅色科技风", "改成浅色科技风", "chat/2", MemoryWriteOrigin.USER),
        )
        val archivedOld = requireNotNull(repo.entry(old.id))
        assertEquals("superseded", archivedOld.status)
        assertEquals(old.id, updated.supersedes)
        assertEquals(listOf(archivedOld), repo.versions(updated.id))

        clockNow += 3_600_000L
        val invalidated = requireNotNull(repo.invalidate(updated.id, "expired_preference"))
        assertEquals("archived", invalidated.status)
        assertNotNull(invalidated.validTo)
    }

    /** Benchmark 4: Repeated discussions deduplicate and Mem0 NOOP parser skips redundant rows. */
    @Test
    fun benchmark04_deduplicationAndMem0NoopAvoidDuplicateEntries() = runBlocking(Dispatchers.IO) {
        val db = LearningDatabase.get(context)
        val repo = MemoryReviewRepository(db) { clockNow }
        val scope = AgentMemoryScope.project("dedup")
        val first = requireNotNull(repo.writeActive(scope, "project", "日志规范", "禁止打印明文密钥", "禁止打印明文密钥", "msg/1", MemoryWriteOrigin.INFERRED))
        val second = requireNotNull(repo.writeActive(scope, "project", "日志规范", "禁止打印明文密钥", "禁止打印明文密钥", "msg/1", MemoryWriteOrigin.INFERRED))
        assertEquals(first.id, second.id)
        assertEquals(1, db.memoryDao().entriesInScope(scope.key).size)

        val rawDecision = JSONObject().put(
            "decisions",
            JSONArray()
                .put(JSONObject().put("action", "NOOP").put("topic", "日志规范").put("content", "禁止打印明文密钥").put("evidence", "禁止打印明文密钥"))
                .put(JSONObject().put("action", "ADD").put("scope", "project").put("topic", "发布检查").put("content", "发布前运行全部架构门禁").put("evidence", "发布前运行全部架构门禁")),
        ).toString()
        val parsed = MemoryAutomaticExtractor.parseDecisions(rawDecision, "记住禁止打印明文密钥，发布前运行全部架构门禁")
        assertEquals(1, parsed.size)
        assertEquals(MemoryExtractionAction.ADD, parsed.single().action)
    }

    /** Benchmark 5: Cross-project 1-hop entity association (`Nexus -> 本地模型 -> AMD 推理 -> Strata`). */
    @Test
    fun benchmark05_crossProjectOneHopEntityAssociationWorks() = runBlocking(Dispatchers.IO) {
        val db = LearningDatabase.get(context)
        val repo = MemoryReviewRepository(db) { clockNow }
        val nexus = AgentMemoryScope.project("nexus")
        val amd = AgentMemoryScope.project("amd-lab")

        repo.writeActive(
            scope = nexus,
            layer = "project",
            topic = "本地推理链路",
            content = "Nexus -> 本地模型 -> AMD 推理 -> Strata",
            evidence = "Nexus -> 本地模型 -> AMD 推理 -> Strata",
            source = "project:nexus/msg:10",
            origin = MemoryWriteOrigin.USER,
        )
        repo.writeActive(
            scope = amd,
            layer = "project",
            topic = "Strata 优化参数",
            content = "Strata -> Token 速度优化；在 AMD 推理 上开启 kv-cache 量化",
            evidence = "Strata -> Token 速度优化",
            source = "project:amd-lab/msg:22",
            origin = MemoryWriteOrigin.USER,
        )

        val routed = TaskMemoryContextLoader.build(context, listOf(AgentMemoryScope.GLOBAL, nexus), "Strata 推理速度如何优化", 32_000)
        assertTrue(routed.coreContent.contains("跨项目关联"))
        assertTrue(routed.coreContent.contains("kv-cache"))

        val searchTool = createMemorySearchTool(context, listOf(AgentMemoryScope.GLOBAL, nexus))
        val searchJson = JSONObject(searchTool.execute(AgentToolProtocol.ToolCall("c1", "memory_search", """{"query":"Strata","include_cross_project":true}""")).content)
        assertTrue(searchJson.getBoolean("ok"))
        assertTrue(searchJson.getJSONArray("cross_project_relations").length() >= 1)
    }

    /** Benchmark 6: History version chain and L4 sourceRef backtrace on demand. */
    @Test
    fun benchmark06_historyVersionAndSourceRefBacktraceOnDemand() = runBlocking(Dispatchers.IO) {
        val db = LearningDatabase.get(context)
        val repo = MemoryReviewRepository(db) { clockNow }
        val scope = AgentMemoryScope.project("trace")
        val v1 = requireNotNull(repo.writeActive(scope, "project", "构建目标", "目标平台为 Android API 35", "目标平台为 Android API 35", "conversation:c1/msg:1", MemoryWriteOrigin.USER, sourceRef = "conversation:c1/msg:1"))
        clockNow += 10_000L
        val v2 = requireNotNull(repo.writeActive(scope, "project", "构建目标", "目标平台升级为 Android API 37", "目标平台升级为 Android API 37", "conversation:c2/msg:9", MemoryWriteOrigin.USER, sourceRef = "conversation:c2/msg:9"))

        val searchTool = createMemorySearchTool(context, listOf(scope))
        val out = JSONObject(
            searchTool.execute(
                AgentToolProtocol.ToolCall("c2", "memory_search", """{"query":"Android API","include_history":true,"include_cross_project":false}"""),
            ).content,
        )
        val entryObj = out.getJSONArray("entries").getJSONObject(0)
        assertEquals(v2.id, entryObj.getString("id"))
        assertEquals("conversation:c2/msg:9", entryObj.getString("source_ref"))
        val history = entryObj.getJSONArray("history_versions")
        assertEquals(1, history.length())
        assertEquals(v1.id, history.getJSONObject(0).getString("id"))
        assertEquals("conversation:c1/msg:1", history.getJSONObject(0).getString("source_ref"))
    }

    @Test fun historyCannotBypassTheSearchContentBudget() = runBlocking(Dispatchers.IO) {
        val scope = AgentMemoryScope.project("history-budget")
        val dao = LearningDatabase.get(context).memoryDao()
        val old = MemoryEntry(
            id = "old-history", scope = scope.key, layer = "project", topic = "release", content = "x".repeat(8_100),
            evidence = "", source = "conversation:history", fingerprint = "original", status = "archived",
            createdAt = clockNow, updatedAt = clockNow,
        )
        dao.insert(old)
        dao.insert(old.copy(
            id = "new-history", content = "release summary", fingerprint = "current",
            status = "active", supersedes = old.id,
        ))
        val tool = createMemorySearchTool(context, listOf(scope))
        val args = """{"query":"release","include_history":true,"include_cross_project":false}"""
        val result = JSONObject(tool.execute(AgentToolProtocol.ToolCall("budget", "memory_search", args)).content)
        assertTrue(result.getBoolean("ok"))
        assertTrue(result.getBoolean("budget_limited"))
        val entry = result.getJSONArray("entries").getJSONObject(0)
        assertEquals("new-history", entry.getString("id"))
        assertEquals(0, entry.getJSONArray("history_versions").length())
    }

    /** Benchmark 7: Checkpoint and Memory stay decoupled and recover cleanly together. */
    @Test
    fun benchmark07_checkpointAndMemorySynergyWithoutOverlap() = runBlocking(Dispatchers.IO) {
        val db = LearningDatabase.get(context)
        val repo = MemoryReviewRepository(db) { clockNow }
        val scope = AgentMemoryScope.project("resume-flow")
        repo.writeActive(scope, "project", "发布规范", "每次发布必须先运行 checkNexoArchitecture", "每次发布必须先运行 checkNexoArchitecture", "msg/1", MemoryWriteOrigin.USER)

        val runId = "run-resume-1"
        io.github.mangi.nexo.storage.NexoRunDatabase.get(context).runtimeRunDao().replaceInFlightRun(
            RuntimeInFlightRunEntity(
                runId = runId,
                ownerInstanceId = "proc-test",
                handoffId = "h-1",
                handoffSource = "agent_ui",
                handoffPayload = """{"conversationId":"c-resume"}""",
                dismissEntrySurface = false,
                createdAt = clockNow,
                updatedAt = clockNow,
            ),
        )
        val checkpoints = AgentRunCheckpointStore.list(context, NexoToolDescriptors::replayVerdict)
        assertTrue(checkpoints.any { it.runId == runId })
        val memCtx = TaskMemoryContextLoader.build(context, listOf(scope), "继续发布验证", 16_000)
        assertTrue(memCtx.coreContent.contains("checkNexoArchitecture"))
        // Checkpoint state is never duplicated inside memory_entries
        assertTrue(db.memoryDao().entries().none { it.content.contains(runId) })
        AgentRunCheckpointStore.remove(context, runId)
    }

    /** Benchmark 8: High-frequency verified experience promotes and surfaces Skill recommendation. */
    @Test
    fun benchmark08_experiencePromotesAndRecommendsSkill() = runBlocking(Dispatchers.IO) {
        val db = LearningDatabase.get(context)
        val repo = MemoryReviewRepository(db) { clockNow }
        val scope = AgentMemoryScope.project("android-dev")
        val exp = requireNotNull(
            repo.writeActive(
                scope = scope,
                layer = "experience",
                topic = "Windows Kotlin 编解码避坑",
                content = "在 Windows 上执行 Gradle 编译时传入 -Pkotlin.compiler.execution.strategy=in-process 避免守护进程卡死",
                evidence = "实测验证三次均成功",
                source = "run:exp-1",
                origin = MemoryWriteOrigin.VERIFIED,
                explicitTier = MemoryTier.L3_EVENT.wire,
                explicitDomain = MemoryDomain.EXPERIENCE.wire,
                importance = 0.85,
            ),
        )
        repeat(4) { db.memoryDao().incrementAccess(listOf(exp.id), clockNow + it * 1000L) }
        val report = repo.runLifecyclePass(retentionDays = 30)
        assertEquals(1, report.promoted)
        assertEquals(MemoryTier.L1_LONG_TERM.wire, db.memoryDao().entry(exp.id)?.tier)

        val recommendations = MemorySkillBridge.recommendations(context)
        assertEquals(1, recommendations.size)
        assertEquals(exp.id, recommendations.single().memoryId)
    }

    /** Benchmark 9: Token budget efficiency caps injected context far below naive full dump. */
    @Test
    fun benchmark09_tokenBudgetEfficiencyCapsContextSize() = runBlocking(Dispatchers.IO) {
        val db = LearningDatabase.get(context)
        val repo = MemoryReviewRepository(db) { clockNow }
        val scope = AgentMemoryScope.project("budget")
        var totalNaiveChars = 0
        repeat(25) { idx ->
            val body = "条目 $idx：这是一个较长的项目技术背景说明，" + "详细描述内容".repeat(40)
            totalNaiveChars += body.length
            repo.writeActive(scope, "project", "专题$idx", body, body, "msg/$idx", MemoryWriteOrigin.INFERRED)
        }
        val routed = TaskMemoryContextLoader.build(context, listOf(scope), "专题1", contextWindow = 16_000)
        assertTrue("Naive=$totalNaiveChars should exceed routed=${routed.coreContent.length}", routed.coreContent.length < totalNaiveChars / 3)
        assertTrue(routed.coreContent.length <= 1_200)
        assertTrue(routed.headingIndex.isNotBlank())
        assertTrue(routed.coreTruncated)
        assertTrue(routed.coreContent.isNotBlank())
        assertTrue(routed.coreContent.length <= io.github.zhh_lgtm.nexo.memory.TaskMemorySelector.budget(16_000))
        assertEquals(25, routed.selectedEntries.size)
        assertEquals(25, routed.selectedTrace.map { it.id }.distinct().size)
        assertEquals("", routed.composedHeadingIndex)
        assertTrue(routed.selectedEntries.any { it !in routed.coreContent })
    }

    /** Benchmark 10: Fully offline operation (rule capture, SQLite Int8 vector search, Obsidian graph, lifecycle). */
    @Test
    fun benchmark10_offlineOperationWithSqliteVectorAndObsidianGraph() = runBlocking(Dispatchers.IO) {
        val db = LearningDatabase.get(context)
        val repo = MemoryReviewRepository(db) { clockNow }
        val scope = AgentMemoryScope.project("offline")
        val access = SubjectMemory.access(projectId = "offline", conversationId = "c-off")
        MemoryAutomationCapture.capture(context, "offline-cmd", "c-off/1", "项目记住：离线图谱=SQLite -> 实体边 -> 黑曜石视图", access.readable)

        val stored = repo.active(listOf(scope)).single()
        val fakeLocalEmbedder = object : MemoryEmbeddingProvider {
            override val modelId: String = "local-int8-fixture"
            override suspend fun embed(text: String): FloatArray = when {
                text.contains("黑曜石") || text.contains("关系网络") -> floatArrayOf(0.9f, 0.3f, 0.1f, 0.0f)
                else -> floatArrayOf(0.1f, 0.2f, 0.9f, 0.1f)
            }
        }
        MemoryEmbeddingRegistry.provider = fakeLocalEmbedder
        assertTrue(SqliteEmbeddingSemanticScorer.indexEntryIfAvailable(db.memoryDao(), stored, fakeLocalEmbedder))

        // Query uses synonym "关系网络" (zero keyword overlap with "黑曜石视图"), resolved purely by SQLite Int8 vector!
        val scorer = requireNotNull(SqliteEmbeddingSemanticScorer.ifAvailable(context))
        val hybrid = repo.searchExplained(listOf(scope), "关系网络", limit = 5, semanticScorer = scorer)
        assertEquals(MemoryRetrievalMode.HYBRID, hybrid.mode)
        assertEquals(stored.id, hybrid.entries.single().entry.id)

        // Obsidian graph snapshot builds deterministically offline
        val snapshot = MemoryGraphRepository(db, db.memoryDao()).buildGraphSnapshot(mapOf(scope.key to "离线项目"))
        assertTrue(snapshot.nodes.size >= 3)
        assertTrue(snapshot.edges.isNotEmpty())
        assertEquals(snapshot.nodes.size, snapshot.positions.size)
    }
}
