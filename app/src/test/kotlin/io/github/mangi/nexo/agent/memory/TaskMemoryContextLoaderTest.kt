package io.github.mangi.nexo.agent.memory

import androidx.room.support.getSupportWrapper
import android.app.Application
import android.database.SQLException
import io.github.mangi.nexo.data.datastore.SettingsDataStore
import io.github.mangi.nexo.data.repository.AgentMemoryException
import io.github.mangi.nexo.data.repository.AgentMemoryRepository
import io.github.mangi.nexo.fork.learning.LearningDatabase
import io.github.mangi.nexo.fork.learning.LearningRuleEntity
import io.github.zhh_lgtm.nexo.memory.AgentMemoryScope
import io.github.zhh_lgtm.nexo.memory.TaskMemorySelector
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.SQLiteMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class TaskMemoryContextLoaderTest {
    private val context get() = RuntimeEnvironment.getApplication()

    @After fun close() { LearningDatabase.closeForTests() }

    private suspend fun seed(
        scope: AgentMemoryScope, id: String, layer: String, content: String, topic: String = "fixture topic",
    ): MemoryEntry {
        val entry = MemoryEntry(
            id = id, scope = scope.key, layer = layer, topic = topic, content = content,
            evidence = "confirmed fixture", source = "${scope.key}/message:fixture", fingerprint = id,
            status = "active", createdAt = 1, updatedAt = 1,
        )
        LearningDatabase.get(context).memoryDao().insert(entry)
        return entry
    }

    private fun trace(entry: MemoryEntry) =
        SelectedMemoryTrace(entry.id, entry.scope, entry.layer, "reviewed", entry.updatedAt.toString())

    @Test fun unreadableArchiveDoesNotDiscardStructuredMemoryOrReenableLegacyExperience() = runBlocking(Dispatchers.IO) {
        SettingsDataStore.init(context)
        AgentMemoryRepository.resetForTests(context)
        SettingsDataStore.updateSettings { it.copy(memoryEnabled = true) }
        context.getSharedPreferences("nexo_learning_settings", 0).edit().putBoolean("enabled", true).commit()
        val global = AgentMemoryScope.GLOBAL
        val globalEntry = seed(global, "global-current", "core", "默认中文回答")
        val badScope = AgentMemoryScope.project("oversized")
        val projectEntry = seed(badScope, "project-current", "project", "当前项目使用编号列表")
        val archiveOnly = "Gradle archive-only handbook"
        val archive = AgentMemoryRepository.replaceAll(global, "# 核心记忆\n$archiveOnly")
        val badFile = java.io.File(context.filesDir, "memory/scopes/project/oversized/MEMORY.md")
        val oversized = "x".repeat(1024 * 1024 + 1)
        badFile.parentFile!!.mkdirs()
        badFile.writeText(oversized)
        val legacyRule = "Gradle 先查看日志"
        LearningDatabase.get(context).learningDao().insertRule(LearningRuleEntity(
            "failure-test", "procedure", "Gradle", legacyRule, 1, "active",
            createdAt = 1, updatedAt = 1, scope = global.key))
        try {
            val readFailure = assertThrows(AgentMemoryException::class.java) { AgentMemoryRepository.snapshot(badScope) }
            assertEquals("MEMORY_TOO_LARGE", readFailure.code)
            val result = TaskMemoryContextLoader.build(context, listOf(global, badScope), "Gradle", 128000)
            assertTrue(result.enabled)
            assertEquals(2, result.selectedEntries.size)
            assertEquals(setOf(trace(globalEntry), trace(projectEntry)), result.selectedTrace.toSet())
            assertTrue(globalEntry.content in result.coreContent)
            assertTrue(projectEntry.content in result.coreContent)
            assertFalse(archiveOnly in result.coreContent)
            assertFalse(legacyRule in result.coreContent)
            assertTrue(result.learnedContent.isBlank())
            assertTrue(result.sourceRevisions.isEmpty())
            assertEquals(archive, AgentMemoryRepository.snapshot(global))
            assertEquals(oversized.length.toLong(), badFile.length())
        } finally {
            badFile.delete()
        }
    }

    @Test fun structuredContextUsesTheCurrentOwnerRevisionAndNeverPinsQueryResults() = runBlocking(Dispatchers.IO) {
        SettingsDataStore.init(context)
        AgentMemoryRepository.resetForTests(context)
        SettingsDataStore.updateSettings { it.copy(memoryEnabled = true) }
        val chat = AgentMemoryScope.conversation("doc-cache-owner")
        val meeting = AgentMemoryScope.meeting("doc-cache-owner")
        val first = seed(chat, "chat-cedar", "long_term", "cedar finish", topic = "primary material")
        val second = seed(chat, "chat-spruce", "long_term", "spruce finish", topic = "secondary material")
        val meetingEntry = seed(meeting, "meeting-cedar", "long_term", first.content, topic = first.topic)
        val archive = AgentMemoryRepository.replaceAll(chat, "# 核心记忆\ncedar archive-only attachment")
        assertEquals(archive.revision, AgentMemoryRepository.replaceAll(meeting, archive.content).revision)
        suspend fun build(scope: AgentMemoryScope, query: String) =
            TaskMemoryContextLoader.build(context, listOf(scope), query, 16000)
        suspend fun expectOnly(scope: AgentMemoryScope, query: String, entry: MemoryEntry) {
            val result = build(scope, query)
            assertEquals(listOf(trace(entry)), result.selectedTrace)
            assertEquals(result.selectedEntries.single(), result.coreContent)
            assertTrue(entry.content in result.coreContent)
            assertFalse("archive-only attachment" in result.coreContent)
            assertTrue(result.sourceRevisions.isEmpty())
        }
        expectOnly(chat, "cedar", first)
        expectOnly(chat, "spruce", second)
        expectOnly(meeting, "cedar", meetingEntry)
        assertTrue(build(meeting, "spruce").coreContent.isBlank())

        val db = LearningDatabase.get(context)
        val repo = MemoryReviewRepository(db)
        val sql = db.getSupportWrapper()
        // Fail the successor insert after the correction has attempted to supersede the old row.
        sql.execSQL("""CREATE TRIGGER reject_context_revision BEFORE INSERT ON memory_entries
            WHEN NEW.supersedes = '${first.id}' BEGIN SELECT RAISE(ABORT, 'fixture revision rejected'); END""")
        try {
            repo.correct(first.id, first.updatedAt, "juniper finish")
            fail("Expected the successor insert to fail")
        } catch (failure: SQLException) {
            assertTrue(failure.toString(), failure.message.orEmpty().contains("Error code: 1811"))
            assertTrue(failure.toString(), failure.message.orEmpty().contains("fixture revision rejected"))
        } finally {
            sql.execSQL("DROP TRIGGER reject_context_revision")
        }
        assertEquals(first, repo.entry(first.id))
        assertEquals(setOf(first, second), db.memoryDao().entriesInScope(chat.key).toSet())
        expectOnly(chat, "cedar", first)
        assertTrue(build(chat, "juniper").coreContent.isBlank())

        assertNull(repo.correct(first.id, first.updatedAt, "juniper finish"))
        LearningDatabase.closeForTests()
        val reopened = MemoryReviewRepository.open(context)
        val edited = reopened.active(listOf(chat)).single { it.supersedes == first.id }
        assertNotEquals(first.id, edited.id)
        assertEquals("juniper finish", edited.content)
        assertEquals(
            listOf(first.copy(status = "superseded", validTo = edited.createdAt, updatedAt = edited.createdAt)),
            reopened.versions(edited.id),
        )
        assertEquals(meetingEntry, reopened.entry(meetingEntry.id))
        expectOnly(chat, "juniper", edited)
        assertTrue(build(chat, "cedar").coreContent.isBlank())
        expectOnly(chat, "spruce", second)
        expectOnly(meeting, "cedar", meetingEntry)

        assertEquals(2, reopened.forget(chat, first.topic))
        assertTrue(build(chat, "juniper").coreContent.isBlank())
        expectOnly(chat, "spruce", second)
        assertEquals(1, reopened.forget(chat, second.topic))
        assertTrue(build(chat, "spruce").coreContent.isBlank())
        expectOnly(meeting, "cedar", meetingEntry)
        assertEquals(archive, AgentMemoryRepository.snapshot(chat))
        assertEquals(archive, AgentMemoryRepository.snapshot(meeting))
    }

    @Test fun legacyExperienceIsNotInjectedWhenFactualMemoryIsOff() = runBlocking(Dispatchers.IO) {
        SettingsDataStore.init(context)
        AgentMemoryRepository.resetForTests(context)
        SettingsDataStore.updateSettings { it.copy(memoryEnabled = false) }
        context.getSharedPreferences("nexo_learning_settings", 0).edit().putBoolean("enabled", true).commit()
        val dao = LearningDatabase.get(context).learningDao()
        suspend fun insert(id: String, scope: String, body: String) = dao.insertRule(LearningRuleEntity(
            id, "procedure", id, body, 1, "active", createdAt = 1, updatedAt = 1, scope = scope))
        insert("gradle", "project:a", "Gradle 超时后先检查代理日志")
        insert("apk", "project:a", "APK 安装前先检查签名")
        insert("private", "project:b", "Gradle 不属于当前项目的私有配置")
        val scopes = listOf(AgentMemoryScope.GLOBAL, AgentMemoryScope.project("a"))
        seed(scopes.last(), "disabled-current", "project", "Gradle 默认检查代理日志")
        val parent = TaskMemoryContextLoader.build(context, scopes, "Gradle", 128000)
        assertFalse(parent.enabled)
        assertTrue(parent.selectedTrace.isEmpty())
        assertTrue(parent.selectedEntries.isEmpty())
        assertTrue(parent.coreContent.isBlank())
        assertTrue(parent.learnedContent.isBlank())
        assertFalse(parent.learnedContent.contains("私有配置"))
        assertFalse(parent.learnedContent.contains("APK"))
        val child = TaskMemoryContextLoader.build(context, scopes, "APK", 128000)
        assertTrue(child.learnedContent.isBlank())
        assertFalse(child.learnedContent.contains("Gradle"))
        assertTrue(TaskMemoryContextLoader.build(context, scopes, "", 128000).learnedContent.isBlank())
        assertTrue(child.selectedEntries.sumOf { it.length + 2 } <= TaskMemorySelector.budget(128000))
    }

    @Test fun graphOnlyNonResidentL1L2EntryRecallsWithZeroLexicalOverlap() = runBlocking(Dispatchers.IO) {
        SettingsDataStore.init(context)
        AgentMemoryRepository.resetForTests(context)
        SettingsDataStore.updateSettings { it.copy(memoryEnabled = true) }
        val db = LearningDatabase.get(context)
        val now = System.currentTimeMillis()
        val repo = MemoryReviewRepository(db) { now }
        val chatScope = AgentMemoryScope.conversation("graph-zero-lexical")

        // Non-resident long_term conversation entry with ZERO lexical overlap with "Apollo"
        val hiddenCoolant = requireNotNull(
            repo.writeActive(
                scope = chatScope,
                layer = "long_term",
                topic = "低温配比",
                content = "乙二醇占比保持在百分之四十防止结冰",
                evidence = "乙二醇占比保持在百分之四十防止结冰",
                source = "${chatScope.key}/msg:1",
                origin = MemoryWriteOrigin.USER,
                extraTriples = listOf(
                    io.github.zhh_lgtm.nexo.memory.MemoryGraphTriple("Apollo", "依赖", "低温配比", weight = 1.2),
                ),
            ),
        )

        // Confirm lexical/resident forPrompt misses it completely
        assertTrue(repo.forPrompt(listOf(chatScope), "Apollo").none { it.id == hiddenCoolant.id })

        // TaskMemoryContextLoader fetches the graph-boosted non-resident entry by ID and injects it!
        val loaded = TaskMemoryContextLoader.build(context, listOf(chatScope), "Apollo", 32_000)
        assertTrue("Expected zero-lexical-overlap graph entry in coreContent: ${loaded.coreContent}", loaded.coreContent.contains("乙二醇"))
        assertTrue(loaded.selectedTrace.any { it.id == hiddenCoolant.id })
    }

    @Test fun findCrossProjectNeighborsUsesQueryTokensToPrioritizeAndFilter() = runBlocking(Dispatchers.IO) {
        SettingsDataStore.init(context)
        AgentMemoryRepository.resetForTests(context)
        SettingsDataStore.updateSettings { it.copy(memoryEnabled = true) }
        val db = LearningDatabase.get(context)
        var now = 1_760_000_000_000L
        val repo = MemoryReviewRepository(db) { now }
        val graph = MemoryGraphRepository(db, db.memoryDao()) { now }
        val alpha = AgentMemoryScope.project("alpha")
        val beta = AgentMemoryScope.project("beta-gradle")
        val gamma = AgentMemoryScope.project("gamma-strata")

        repo.writeActive(
            scope = alpha,
            layer = "project",
            topic = "主项目组件",
            content = "Alpha -> 构建依赖 -> Gradle；Alpha -> 推理引擎 -> Strata",
            evidence = "Alpha -> 构建依赖 -> Gradle；Alpha -> 推理引擎 -> Strata",
            source = "project:alpha/msg:1",
            origin = MemoryWriteOrigin.USER,
        )
        now += 1_000L
        val gammaEntry = requireNotNull(
            repo.writeActive(
                scope = gamma,
                layer = "project",
                topic = "Strata 调优笔记",
                content = "Strata -> 开启 kv-cache 量化显著提速",
                evidence = "Strata -> 开启 kv-cache 量化显著提速",
                source = "project:gamma-strata/msg:1",
                origin = MemoryWriteOrigin.USER,
                importance = 0.60,
            ),
        )
        now += 10_000L
        // Higher importance & newer timestamp, bridged via Gradle (NOT Strata)
        repo.writeActive(
            scope = beta,
            layer = "project",
            topic = "Gradle 缓存配置",
            content = "Gradle -> 启用构建缓存与并行编译",
            evidence = "Gradle -> 启用构建缓存与并行编译",
            source = "project:beta-gradle/msg:1",
            origin = MemoryWriteOrigin.USER,
            importance = 0.98,
        )

        val strataNeighbors = graph.findCrossProjectNeighbors(
            query = "Strata 提速方案",
            primaryScopes = setOf(alpha.key),
            limit = 2,
        )
        assertEquals(1, strataNeighbors.size)
        assertEquals(gammaEntry.id, strataNeighbors.single().entry.id)
        assertTrue(strataNeighbors.single().bridgeEntities.any { it.equals("Strata", ignoreCase = true) })

        val unrelatedNeighbors = graph.findCrossProjectNeighbors(
            query = "Kubernetes 集群监控",
            primaryScopes = setOf(alpha.key),
            limit = 2,
        )
        assertTrue("Unrelated query should not surface irrelevant cross-project neighbors", unrelatedNeighbors.isEmpty())
    }
}
