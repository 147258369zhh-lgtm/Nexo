package io.github.mangi.nexo.agent.tool

import android.app.Application
import io.github.mangi.nexo.agent.memory.MemoryReviewRepository
import io.github.mangi.nexo.agent.memory.TaskMemoryContextLoader
import io.github.mangi.nexo.agent.model.AgentToolProtocol
import io.github.mangi.nexo.core.AgentLogger
import io.github.mangi.nexo.data.datastore.SettingsDataStore
import io.github.mangi.nexo.data.repository.AgentMemoryRepository
import io.github.mangi.nexo.fork.learning.LearningDatabase
import io.github.zhh_lgtm.nexo.memory.AgentMemoryScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class AgentLocalMemoryScopeTest {
    private val context = RuntimeEnvironment.getApplication()
    private val project = AgentMemoryScope.project("scope_repair_project")
    private val current = AgentMemoryScope.conversation("scope_repair_conversation")
    private val original = "# 核心记忆\n保留的原始记忆"
    private val content = "项目验收时使用离线的小样例完成验证。"

    private fun test(block: suspend () -> Unit) = runBlocking(Dispatchers.IO) {
        AgentMemoryRepository.resetForTests(context)
        SettingsDataStore.init(context)
        LearningDatabase.closeForTests()
        io.github.mangi.nexo.storage.DatabaseRegistry.deleteAllForTests(context)
        try {
            AgentMemoryRepository.setEnabled(true)
            for (scope in listOf(AgentMemoryScope.GLOBAL, current, project)) AgentMemoryRepository.replaceAll(scope, original)
            block()
        } finally {
            LearningDatabase.closeForTests()
            io.github.mangi.nexo.storage.DatabaseRegistry.deleteAllForTests(context)
            for (scope in listOf(AgentMemoryScope.GLOBAL, current, project)) AgentMemoryRepository.replaceAll(scope, "")
            AgentMemoryRepository.resetForTests(context)
        }
    }

    @Test fun writeIsScopedActiveAndDoesNotWriteLegacyDocument() = test {
        tools().use { executor ->
            val write = request(executor, "memory_write", JSONObject().put("scope", "project"))
            assertTrue(write.toString(), write.getBoolean("ok"))
            assertTrue(write.getBoolean("active"))
            assertEquals(project.key, write.getString("scope"))
            val repo = MemoryReviewRepository.open(context)
            val row = requireNotNull(repo.entry(write.getString("id")))
            assertEquals("project", row.layer)
            assertEquals(row.id, request(executor, "memory_get", JSONObject().put("scope", "project")).getJSONArray("entries").getJSONObject(0).getString("id"))
            assertEquals(0, request(executor, "memory_get", JSONObject()).getJSONArray("entries").length())
            assertTrue(TaskMemoryContextLoader.build(context, listOf(project), "验收", 32000).coreContent.contains(content))
            assertFalse(TaskMemoryContextLoader.build(context, listOf(current), "原始记忆", 32000).coreContent.contains(original.substringAfter('\n')))
            for (scope in listOf(AgentMemoryScope.GLOBAL, current, project)) assertEquals(original, AgentMemoryRepository.snapshot(scope).content)
        }
    }

    @Test fun rejectsMissingProjectGlobalAccessAndLegacyMutation() = test {
        tools(projectScope = null, global = false).use { executor ->
            assertFalse(request(executor, "memory_write", JSONObject().put("layer", "project")).getBoolean("ok"))
            assertFalse(request(executor, "memory_get", JSONObject().put("scope", "global")).getBoolean("ok"))
            for (mode in listOf("clear", "replace_range")) assertEquals("MEMORY_ENTRY_ONLY",
                request(executor, "memory_write", JSONObject().put("mode", mode)).getString("code"))
            assertEquals(original, AgentMemoryRepository.snapshot(current).content)
        }
    }

    @Test fun disabledAndReadOnlyWritesHaveNoEffect() = test {
        tools(enabled = false).use { assertEquals("MEMORY_DISABLED", request(it, "memory_write", JSONObject()).getString("code")) }
        tools(writable = false).use { assertEquals("REAL_MEMORY_READ_ONLY", request(it, "memory_write", JSONObject()).getString("code")) }
        assertTrue(MemoryReviewRepository.open(context).active(listOf(current)).isEmpty())
    }

    private suspend fun request(executor: AgentLocalTools, name: String, args: JSONObject): JSONObject {
        if (name == "memory_write") args.put("topic", "项目验收约定").put("content", content)
            .put("evidence", "请将项目验收约定记录为离线使用小样例完成验证。").put("kind", "stated")
        return JSONObject(executor.execute(AgentToolProtocol.ToolCall(name, name, args.toString())).content)
    }

    private fun tools(projectScope: AgentMemoryScope? = project, global: Boolean = true, enabled: Boolean = true, writable: Boolean = true) = AgentLocalTools(
        context = context, logger = NoOpLogger, browserRunId = "scope-repair-test",
        memoryToolsEnabled = { enabled }, memoryWritable = writable, allowGlobalMemoryScope = global,
        memoryWriteSource = "conversation:scope_repair_conversation/run:test", memoryWriteEvidence = "请将项目验收约定记录为离线使用小样例完成验证。",
        projectMemoryScope = projectScope, runMemoryScope = current, rootAvailable = { false },
    )

    private object NoOpLogger : AgentLogger {
        override fun debug(message: () -> String) = Unit
        override fun info(message: String) = Unit
        override fun warn(message: String) = Unit
        override fun error(message: String, throwable: Throwable?) = Unit
    }
}
