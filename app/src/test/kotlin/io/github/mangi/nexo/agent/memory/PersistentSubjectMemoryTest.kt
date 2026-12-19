package io.github.mangi.nexo.agent.memory

import android.app.Application
import io.github.mangi.nexo.agent.model.AgentToolProtocol
import io.github.mangi.nexo.data.datastore.SettingsDataStore
import io.github.mangi.nexo.data.repository.AgentMemoryRepository
import io.github.mangi.nexo.fork.learning.LearningDatabase
import io.github.zhh_lgtm.nexo.memory.AgentMemoryScope
import io.github.zhh_lgtm.nexo.memory.SubjectMemory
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
class PersistentSubjectMemoryTest {
    @Test fun namedContentCorrectionKeepsRetentionAndExplicitLayerSelectionReplacesIt() = runBlocking(Dispatchers.IO) {
        val context = RuntimeEnvironment.getApplication()
        LearningDatabase.closeForTests()
        io.github.mangi.nexo.storage.DatabaseRegistry.deleteAllForTests(context)
        AgentMemoryRepository.resetForTests(context)
        SettingsDataStore.init(context)
        SettingsDataStore.updateSettings { it.copy(memoryEnabled = true) }
        val access = SubjectMemory.access(conversationId = "retention")
        try {
            val repo = MemoryReviewRepository.open(context)
            suspend fun capture(run: String, text: String): MemoryEntry {
                MemoryAutomationCapture.capture(context, run, "message:$run", text, access.readable)
                return repo.active(listOf(access.owner)).single()
            }
            val original = capture("save", "记住（临时）：版式 = 用深蓝色")
            assertEquals("working", original.layer)
            assertNotNull(original.expiresAt)
            val corrected = capture("correct", "更正记忆：版式 = 用靛蓝色")
            assertEquals("working", corrected.layer)
            assertEquals(original.expiresAt, corrected.expiresAt)
            val reclassified = capture("keep", "记住（核心）：版式 = 用靛蓝色")
            assertEquals("core", reclassified.layer)
            assertNull(reclassified.expiresAt)
            assertEquals(corrected.id, reclassified.supersedes)
            assertEquals(original.expiresAt, repo.entry(corrected.id)?.expiresAt)
        } finally {
            LearningDatabase.closeForTests()
        }
    }

    @Test fun humanCommandsSurviveReopenWithOwnerAndRevisionHistoryIntact() = runBlocking(Dispatchers.IO) {
        val context = RuntimeEnvironment.getApplication()
        val chat = SubjectMemory.access(conversationId = "same")
        val room = SubjectMemory.access(conversationId = "same", meetingId = "same")
        val others = listOf(SubjectMemory.access(conversationId = "other"), SubjectMemory.access(meetingId = "other"))
        val topic = "delivery-format"
        val old = "表格"
        val latest = "编号列表"
        val chatOnly = "outline with appendices"
        val roomOnly = "use annotated diagrams"
        val archives = mapOf(chat.owner to "private chat attachment", room.owner to "private room attachment")
        val global = AgentMemoryScope.GLOBAL
        fun source(owner: SubjectMemory.Access, id: String) = "${owner.owner.key}/message:$id"
        suspend fun send(owner: SubjectMemory.Access, id: String, message: String) = MemoryAutomationCapture.capture(
            context, id, source(owner, id), message, owner.readable)
        fun reopen() {
            LearningDatabase.closeForTests()
            AgentMemoryRepository.resetForTests(context)
        }
        suspend fun prompt(owner: SubjectMemory.Access) = TaskMemoryContextLoader.build(context, owner.readable, "unrelated", 32000).coreContent
        suspend fun find(owner: SubjectMemory.Access): List<JSONObject> {
            val call = AgentToolProtocol.ToolCall("search", "memory_search", JSONObject().put("query", topic).toString())
            val result = JSONObject(createMemorySearchTool(context, owner.readable).execute(call).content)
            assertTrue(result.toString(), result.getBoolean("ok"))
            assertFalse(result.getBoolean("partial"))
            assertEquals(0, result.getJSONArray("documents").length())
            val entries = result.getJSONArray("entries")
            return (0 until entries.length()).map(entries::getJSONObject)
        }
        reopen()
        io.github.mangi.nexo.storage.DatabaseRegistry.deleteAllForTests(context)
        context.getSharedPreferences("nexo_memory_automation", 0).edit().putBoolean("extract", false).commit()
        SettingsDataStore.init(context)
        SettingsDataStore.updateSettings { it.copy(memoryEnabled = true) }
        try {
            // Even matching Markdown remains a separate archive, not prompt or tool memory.
            val archiveSnapshots = archives.mapValues { (scope, text) ->
                AgentMemoryRepository.replaceAll(scope, "# 核心记忆\n$topic: $text")
            }
            send(chat, "shared", "全局记住（长期）：$topic = $old")
            send(chat, "local-chat", "记住：$topic = $chatOnly")
            send(room, "local-room", "记住：$topic = $roomOnly")
            reopen()
            val original = find(others.first()).single()
            assertEquals(global.key, original.getString("scope"))
            assertEquals("long_term", original.getString("layer"))
            val originalRow = requireNotNull(MemoryReviewRepository.open(context).entry(original.getString("id")))
            assertEquals("active", originalRow.status)
            assertEquals(old, original.getString("content"))
            assertTrue(original.isNull("expires_at"))
            assertTrue(old in prompt(others.last()))
            val malformedRoom = SubjectMemory.access(conversationId = "same", meetingId = "../invalid")
            assertEquals(setOf(old), find(malformedRoom).map { it.getString("content") }.toSet())
            assertTrue(old in prompt(malformedRoom))
            assertFalse(chatOnly in prompt(malformedRoom))
            assertFalse(roomOnly in prompt(malformedRoom))

            val command = "全局更正记忆：$topic = $latest"
            send(room, "revision", command)
            val correctionRow = MemoryReviewRepository.open(context).active(listOf(global)).single { it.topic == topic }
            // A distinct human message revising to the same value has its own provenance.
            send(chat, "restated", command)
            send(chat, "shared", "全局记住（长期）：$topic = $old") // replay of old run cannot revive it
            reopen()
            val current = find(others.last()).single()
            assertEquals(latest, current.getString("content"))
            assertEquals(global.key, current.getString("scope"))
            assertTrue(current.isNull("expires_at"))
            assertEquals("long_term", current.getString("layer"))
            assertEquals(source(chat, "restated"), current.getString("source"))
            assertEquals(command, current.getString("evidence"))
            val repo = MemoryReviewRepository.open(context)
            val head = requireNotNull(repo.entry(current.getString("id")))
            assertEquals("active", head.status)
            assertEquals(1, current.getJSONArray("supersedes").length())
            assertEquals(correctionRow.id, head.supersedes)
            assertEquals(head.supersedes, current.getJSONArray("supersedes").getString(0))
            val correction = requireNotNull(repo.entry(head.supersedes))
            assertEquals(source(room, "revision"), correction.source)
            assertEquals("superseded", correction.status)
            assertEquals(correction.updatedAt, correction.validTo)
            assertEquals(correctionRow, correction.copy(status = correctionRow.status, updatedAt = correctionRow.updatedAt, validTo = correctionRow.validTo))
            assertEquals(original.getString("id"), correction.supersedes)
            val first = requireNotNull(repo.entry(correction.supersedes))
            assertEquals("superseded", first.status)
            assertEquals(source(chat, "shared"), first.source)
            assertEquals(old, first.content)
            assertEquals(first.updatedAt, first.validTo)
            assertTrue(first.accessCount >= originalRow.accessCount)
            assertEquals(originalRow, first.copy(status = originalRow.status, updatedAt = originalRow.updatedAt, validTo = originalRow.validTo, accessCount = originalRow.accessCount, lastAccessedAt = originalRow.lastAccessedAt))
            val versions = repo.versions(head.id)
            assertEquals(2, versions.size)
            assertEquals(setOf(correction, first), versions.toSet())
            for (owner in listOf(chat, room) + others) {
                val text = prompt(owner)
                assertTrue(latest in text)
                assertFalse(old in text)
                assertEquals(owner == chat, chatOnly in text)
                assertEquals(owner == room, roomOnly in text)
                archives.values.forEach { doc -> assertFalse("Archive leaked into ${owner.owner.key}", doc in text) }
                val expected = buildMap {
                    put(global.key, latest)
                    if (owner == chat) put(chat.owner.key, chatOnly)
                    if (owner == room) put(room.owner.key, roomOnly)
                }
                val entries = find(owner)
                assertEquals(expected.size, entries.size)
                assertEquals(expected, entries.associate { it.getString("scope") to it.getString("content") })
            }
            archiveSnapshots.forEach { (scope, before) -> assertEquals(before, AgentMemoryRepository.snapshot(scope)) }
        } finally {
            LearningDatabase.closeForTests()
        }
    }
}
