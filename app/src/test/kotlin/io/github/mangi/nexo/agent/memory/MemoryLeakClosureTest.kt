package io.github.mangi.nexo.agent.memory

import android.app.Application
import android.content.Context
import androidx.room.withTransaction
import org.robolectric.RuntimeEnvironment
import io.github.mangi.nexo.agent.tool.AgentMemoryToolHandler
import io.github.mangi.nexo.agent.tool.InvalidToolArgumentException
import io.github.mangi.nexo.agent.workflow.NotebookExtractedMemory
import io.github.mangi.nexo.agent.workflow.NotebookExtractionDispatcher
import io.github.mangi.nexo.data.repository.AgentMemoryRepository
import io.github.mangi.nexo.fork.learning.LearningDatabase
import io.github.zhh_lgtm.nexo.memory.AgentMemoryScope
import io.github.zhh_lgtm.nexo.memory.LayeredMemoryRouting
import io.github.zhh_lgtm.nexo.memory.MemoryDomain
import io.github.zhh_lgtm.nexo.memory.MemoryTier
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class MemoryLeakClosureTest {
    private lateinit var context: Context
    private lateinit var db: LearningDatabase
    private lateinit var repo: MemoryReviewRepository
    private var now = 1_750_000_000_000L

    @Before
    fun setUp() {
        context = RuntimeEnvironment.getApplication()
        io.github.mangi.nexo.data.datastore.SettingsDataStore.init(context)
        AgentMemoryRepository.init(context)
        db = LearningDatabase.get(context)
        runBlocking {
            AgentMemoryRepository.setEnabled(true)
            db.memoryDao().clearEntries()
            db.memoryDao().clearJobs()
        }
        repo = MemoryReviewRepository(db) { now }
        ColorOsBreenoMemorySyncService.Store.resetForTests(context)
        context.getSharedPreferences("nexo_memory_projects", Context.MODE_PRIVATE).edit().clear().commit()
    }

    @After
    fun tearDown() {
        runBlocking {
            db.memoryDao().clearEntries()
            db.memoryDao().clearJobs()
        }
        ColorOsBreenoMemorySyncService.Store.resetForTests(context)
        context.getSharedPreferences("nexo_memory_projects", Context.MODE_PRIVATE).edit().clear().commit()
    }

    @Test
    fun leakPath1_unboundProjectNeverFallsBackToGlobalAndLegacyBindingAndStrictInferenceWork() = runBlocking(Dispatchers.IO) {
        val projDecision = MemoryExtractionDecision(
            action = MemoryExtractionAction.ADD,
            item = ExtractedMemory(
                target = "memory", scope = "project", layer = "project", kind = "fact",
                topic = "架构约定", content = "本项目使用 Room 持久化数据",
                evidence = "本项目使用 Room 持久化数据",
            ),
            domain = "project",
        )
        // With only GLOBAL available, unbound project memory is dropped (returns null)
        assertNull(MemoryExtractionRouting.resolveDecisionTarget(projDecision, listOf("global"), emptyMap()))
        // With conversation scope available, falls back to conversation scope (never GLOBAL)
        val convFallback = requireNotNull(
            MemoryExtractionRouting.resolveDecisionTarget(projDecision, listOf("global", "conversation:c-9"), emptyMap()),
        )
        assertEquals("conversation:c-9", convFallback.scope.key)

        // inferProjectIdByName ignores short <3 substrings and noisy contextText
        val noisyContext = "刚提到一下 Alpha 项目，但当前聊的是另一回事"
        val shortNameProjects = mapOf("p-ai" to "AI", "p-alpha" to "Alpha")
        val noCrossMatch = MemoryExtractionRouting.resolveDecisionTarget(
            decision = projDecision.copy(
                item = projDecision.item.copy(topic = "RAIL 调试", content = "检查 rail 路径配置"),
            ),
            scopeKeys = listOf("global", "conversation:c-9"),
            knownProjects = shortNameProjects,
            contextText = noisyContext,
        )
        assertEquals("conversation:c-9", noCrossMatch?.scope?.key)

        // Legacy SharedPreferences project binding is honored by resolveEffectiveScopes
        val convScope = AgentMemoryScope.conversation("legacy-conv")
        NexoMemoryWorkspace.assignProject(context, convScope, "NexoCore")
        val effective = MemoryExtractionApplier.resolveEffectiveScopes(context, listOf(AgentMemoryScope.GLOBAL, convScope))
        assertTrue("Legacy project binding must be resolved", effective.any { it.key.startsWith("project:mem-") })

        // Targeted UPDATE targeting a GLOBAL entry with a project target inserts into project scope instead of overwriting GLOBAL
        val globalEntry = requireNotNull(
            repo.writeActive(
                scope = AgentMemoryScope.GLOBAL,
                layer = "long_term",
                topic = "代码偏好",
                content = "全局喜欢简洁代码风格",
                evidence = "我喜欢简洁代码风格",
                source = "conversation:c-1",
                origin = MemoryWriteOrigin.USER,
            ),
        )
        val projectUpdate = MemoryExtractionDecision(
            action = MemoryExtractionAction.UPDATE,
            targetId = globalEntry.id,
            item = ExtractedMemory(
                target = "memory", scope = "project", layer = "project", kind = "fact",
                topic = "代码偏好", content = "本项目强制使用 Kotlin 2.0 编译器",
                evidence = "本项目强制使用 Kotlin 2.0 编译器", correction = true,
            ),
            domain = "project",
        )
        val settings = MemoryAutomationSettings(capturePreferences = true, captureDecisions = true, captureProcedures = true)
        val applied = requireNotNull(
            db.withTransaction {
                MemoryDecisionWriter.applyDecisionInTx(
                    db = db, dao = db.memoryDao(),
                    repo = repo,
                    decision = projectUpdate,
                    presentedTarget = globalEntry,
                    settings = settings,
                    scopeKeys = listOf("global", "project:p-nexo", "conversation:c-1"),
                    knownProjects = emptyMap(),
                    jobSource = "conversation:c-1/msg:2",
                    jobCreatedAt = now,
                    contextText = projectUpdate.item.evidence,
                    now = now + 1000L,
                )
            },
        )
        assertEquals("project:p-nexo", applied.scope)
        assertEquals("active", db.memoryDao().entry(globalEntry.id)?.status)
    }

    @Test
    fun leakPath2_resolveAutomaticScopeProtectsProjectBoundRunsFromGlobalLeak() {
        val projectRunScopes = listOf("global", "project:p-1", "conversation:c-1")
        assertEquals(
            "project:p-1",
            MemoryAutomaticExtractor.resolveAutomaticScope(
                value = "global",
                keys = projectRunScopes,
                evidence = "仓库使用 Jetpack Compose 和 Room",
                layer = "long_term",
                domain = "knowledge",
            ),
        )
        assertEquals(
            "global",
            MemoryAutomaticExtractor.resolveAutomaticScope(
                value = "global",
                keys = projectRunScopes,
                evidence = "我平时喜欢简洁直接的中文回复",
                layer = "core",
                domain = "user",
            ),
        )
        assertEquals(
            "conversation:c-1",
            MemoryAutomaticExtractor.resolveAutomaticScope(
                value = "global",
                keys = listOf("global", "conversation:c-1"),
                evidence = "把接口改成异步返回",
                layer = "project",
                domain = "project",
            ),
        )
    }

    @Test
    fun notebookAdditionsKeepTheirSectionScopeAndRejectStaleAnchors() = runBlocking(Dispatchers.IO) {
        val global = requireNotNull(repo.writeActive(
            AgentMemoryScope.GLOBAL, "long_term", "回复偏好", "回复保持简洁清晰",
            "回复保持简洁清晰", "user", MemoryWriteOrigin.USER,
        ))
        val project = requireNotNull(repo.writeActive(
            AgentMemoryScope.project("p-two"), "project", "开发计划", "计划周三完成接口迁移",
            "计划周三完成接口迁移", "user", MemoryWriteOrigin.USER, expiresAt = now + 86_400_000L,
        ))
        val original = listOf(global, project)
        val text = MemoryNotebookDocument.render(original)
        assertNull(repo.saveNotebook(original, text + "\n\n## 项目进展\n\n目前已经完成接口联调"))
        val dao = db.memoryDao()
        val added = dao.entries().single { it.topic == "项目进展" }
        assertEquals(project.scope, added.scope)
        assertEquals(project.layer, added.layer)
        assertEquals(project.expiresAt, added.expiresAt)

        dao.update(project.copy(updatedAt = project.updatedAt + 1))
        assertNotNull(repo.saveNotebook(original, text + "\n\n## 后续安排\n\n计划周五复核迁移结果"))
        assertTrue(dao.entries().none { it.topic == "后续安排" })
    }

    @Test
    fun leakPath3_activeResidentAndToolHandlerBlockGlobalProjectLeak() = runBlocking(Dispatchers.IO) {
        val leakedGlobalProject = requireNotNull(
            repo.writeActive(
                scope = AgentMemoryScope.GLOBAL,
                layer = "project",
                topic = "旧项目残留",
                content = "旧项目使用 Gradle 8.9",
                evidence = "旧项目使用 Gradle 8.9",
                source = "legacy",
                origin = MemoryWriteOrigin.INFERRED,
                explicitDomain = MemoryDomain.PROJECT.wire,
            ),
        )
        val globalUserPref = requireNotNull(
            repo.writeActive(
                scope = AgentMemoryScope.GLOBAL,
                layer = "long_term",
                topic = "回复偏好",
                content = "回复保持简洁清晰",
                evidence = "回复保持简洁清晰",
                source = "user",
                origin = MemoryWriteOrigin.USER,
                explicitDomain = MemoryDomain.USER.wire,
            ),
        )
        val resident = db.memoryDao().activeResident(AgentMemoryScope.GLOBAL.key, now, 24)
        assertTrue(resident.any { it.id == globalUserPref.id })
        assertTrue("activeResident must exclude global project entries", resident.none { it.id == leakedGlobalProject.id })

        // AgentMemoryToolHandler redirects scope="global" + layer="project" to bound project, or rejects when unbound
        val unboundHandler = AgentMemoryToolHandler(
            context = context,
            enabled = { true },
            writable = true,
            memoryScope = AgentMemoryScope.GLOBAL,
            allowGlobalScope = true,
            writeSource = "conversation:c-1",
            writeEvidence = "请记住本项目架构约定是 MVVM",
            projectScope = null,
            runScope = AgentMemoryScope.conversation("c-1"),
        )
        var rejected = false
        try {
            unboundHandler.write(
                JSONObject()
                    .put("scope", "global")
                    .put("layer", "project")
                    .put("domain", "project")
                    .put("topic", "架构约定")
                    .put("content", "本项目架构约定是 MVVM")
                    .put("evidence", "请记住本项目架构约定是 MVVM")
                    .put("kind", "requested"),
            )
        } catch (_: InvalidToolArgumentException) {
            rejected = true
        }
        assertTrue("Unbound memory_write(scope=global, layer=project) must be rejected", rejected)

        val boundHandler = AgentMemoryToolHandler(
            context = context,
            enabled = { true },
            writable = true,
            memoryScope = AgentMemoryScope.GLOBAL,
            allowGlobalScope = true,
            writeSource = "conversation:c-1",
            writeEvidence = "请记住本项目架构约定是 MVVM",
            projectScope = AgentMemoryScope.project("p-bound"),
            runScope = AgentMemoryScope.conversation("c-1"),
        )
        val boundResult = JSONObject(
            boundHandler.write(
                JSONObject()
                    .put("scope", "global")
                    .put("layer", "project")
                    .put("topic", "架构约定")
                    .put("content", "本项目架构约定是 MVVM")
                    .put("evidence", "请记住本项目架构约定是 MVVM")
                    .put("kind", "requested"),
            ),
        )
        assertTrue(boundResult.optBoolean("ok"))
        assertEquals("project:p-bound", boundResult.optString("scope"))
    }

    @Test
    fun leakPath4_lifecyclePassNeverPromotesGlobalEpisodicEventsToLongTerm() = runBlocking(Dispatchers.IO) {
        val capsule = requireNotNull(
            repo.writeActive(
                scope = AgentMemoryScope.GLOBAL,
                layer = LayeredMemoryRouting.EPISODIC,
                topic = "[2026-12-06] 通知摘要·快递",
                content = "顺丰快递已到达丰巢柜",
                evidence = "[range36:1..2][count:1][cat:notification_digest] 顺丰快递",
                source = "episodic:2026-12-06:notification_digest:k1",
                origin = MemoryWriteOrigin.VERIFIED,
                explicitTier = MemoryTier.L3_EVENT.wire,
                explicitDomain = MemoryDomain.EVENT.wire,
                importance = 0.85,
                sourceRef = "episodic:2026-12-06:notification_digest:k1",
            ),
        )
        repeat(5) { db.memoryDao().incrementAccess(listOf(capsule.id), now + it * 1000L) }
        repo.runLifecyclePass(retentionDays = 30)
        val updated = requireNotNull(db.memoryDao().entry(capsule.id))
        assertEquals(LayeredMemoryRouting.EPISODIC, updated.layer)
        assertEquals(MemoryTier.L3_EVENT.wire, updated.tier)
        assertTrue(db.memoryDao().activeResident(AgentMemoryScope.GLOBAL.key, now, 24).none { it.id == capsule.id })
    }

    @Test
    fun leakPath5_notebookProjectAndBreenoSyncStayOutOfGlobalLongTermResident() = runBlocking(Dispatchers.IO) {
        // Notebook project item stays non-resident / project-scoped
        NotebookExtractionDispatcher.commitMemory(
            context,
            NotebookExtractedMemory(
                id = "nb-1",
                layer = "project",
                topic = "独立项目排期",
                content = "本周完成数据库迁移与架构测试",
                sourceNoteId = "note-1",
            ),
        )
        val residentAfterNotebook = db.memoryDao().activeResident(AgentMemoryScope.GLOBAL.key, now, 24)
        assertTrue(residentAfterNotebook.none { it.topic == "独立项目排期" })

        // Breeno sync writes to episodic layer / L3_EVENT tier
        val breenoService = ColorOsBreenoMemorySyncService(
            context = context,
            database = db,
            source = BreenoIncrementalSource { _, _, _ ->
                JSONObject()
                    .put("ok", true)
                    .put("has_more", false)
                    .put(
                        "items",
                        JSONArray().put(
                            JSONObject()
                                .put("memory_id", "b-1")
                                .put("scene_name", "出行")
                                .put("data_text", "明天上午十点高铁前往上海虹桥")
                                .put("update_time", 2_000L),
                        ),
                    ).toString()
            },
            isHookEnabled = { true },
            isMemoryEnabled = { true },
            clock = { now },
        )
        val outcome = breenoService.syncNow()
        assertEquals(1, outcome.importedCount)
        val synced = db.memoryDao().entries().firstOrNull { it.sourceRef == "coloros:breeno:b-1" }
        assertNotNull(synced)
        assertEquals(LayeredMemoryRouting.EPISODIC, synced?.layer)
        assertEquals(MemoryTier.L3_EVENT.wire, synced?.tier)
        assertTrue(db.memoryDao().activeResident(AgentMemoryScope.GLOBAL.key, now, 24).none { it.id == synced?.id })
    }
}
