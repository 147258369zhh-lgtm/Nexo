package io.github.mangi.nexo.agent.memory

import android.app.Application
import io.github.mangi.nexo.data.repository.AgentMemoryRepository
import io.github.mangi.nexo.fork.learning.LearningDatabase
import io.github.zhh_lgtm.nexo.memory.AgentMemoryScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class CoreProfileDocumentTest {
    private val context get() = RuntimeEnvironment.getApplication()
    private val global = AgentMemoryScope.GLOBAL
    private val dao get() = LearningDatabase.get(context).memoryDao()

    @Before fun setup() {
        AgentMemoryRepository.resetForTests(context)
        AgentMemoryRepository.replaceAll("")
    }

    @After fun close() = LearningDatabase.closeForTests()

    private suspend fun seed(id: String, source: String = "manual", domain: String = "user", scope: String = "global") {
        dao.insert(MemoryEntry(
            id, scope, "core", id, "内容$id", "本人确认", source, id, "active",
            createdAt = 1, updatedAt = 1, domain = domain,
        ))
    }

    @Test fun firstEditAndSubsequentCorrectionSurviveReopen() = runBlocking(Dispatchers.IO) {
        val empty = CoreProfileDocument.open(context, global)
        assertTrue(empty.content.isNotBlank())
        val draft = empty.content.replace("<!-- /nexo-profile -->", "## 表达风格\n\n我喜欢简短回答\n<!-- /nexo-profile -->")
        val first = CoreProfileDocument.save(context, global, draft, empty.revision)
        val original = dao.profile().single()
        assertEquals("我喜欢简短回答", original.content)
        val updated = CoreProfileDocument.save(context, global, first.content.replace("简短", "详细"), first.revision)
        assertEquals(original.id, dao.profile().single().supersedes)
        assertEquals("我喜欢详细回答", dao.profile().single().content)
        LearningDatabase.closeForTests()
        assertEquals(updated, CoreProfileDocument.open(context, global))
        assertTrue(runCatching { CoreProfileDocument.save(context, global, draft, empty.revision) }.isFailure)
    }

    @Test fun importsOnlyConfirmedLegacyRowsAndKeepsOriginalAcrossReopen() = runBlocking(Dispatchers.IO) {
        io.github.mangi.nexo.data.datastore.SettingsDataStore.init(context)
        AgentMemoryRepository.setEnabled(true)
        val archive = "个人偏好：我喜欢简短回答\n\n旧邮件：来自第三方的消息"
        AgentMemoryRepository.replaceAll(archive)
        seed("existing")
        CoreProfileDocument.open(context, global)
        val preview = LayeredMemoryImport.fromArchive(global)
        assertEquals(listOf("个人偏好", "旧邮件"), preview.rows.map { it.topic })
        assertEquals(listOf("existing"), dao.profile().map { it.topic })
        val receipt = LayeredMemoryImport.commit(context, global, preview, setOf(preview.rows.first().id))
        assertEquals(1, receipt.imported)
        LearningDatabase.closeForTests()
        val document = CoreProfileDocument.open(context, global)
        assertEquals(archive, CoreProfileDocument.legacyText(document.content))
        assertTrue(document.content.substringBefore("<!-- /nexo-profile -->").contains("我喜欢简短回答"))
        assertFalse(dao.profile().any { it.topic == "旧邮件" })
        assertEquals(preview, LayeredMemoryImport.fromArchive(global))
    }

    @Test fun preservesLegacyArchiveAndRejectsStaleOrUnauthenticatedEdits() = runBlocking(Dispatchers.IO) {
        AgentMemoryRepository.replaceAll("旧档案绝不导入")
        seed("my-entry")
        seed("persona", source = "persona:system")
        seed("fiction", scope = "character:42")
        seed("book", domain = "project")
        seed("website", source = "web:document")
        val first = CoreProfileDocument.open(context, global)
        assertTrue(first.content.endsWith("旧档案绝不导入"))
        assertTrue(first.content.contains("内容my-entry"))
        for (tag in listOf("persona", "fiction", "book", "website")) assertFalse(first.content.contains(tag))
        seed("newer")
        assertTrue(runCatching { CoreProfileDocument.save(context, global, first.content, first.revision) }.isFailure)
        val current = CoreProfileDocument.open(context, global)
        val tampered = AgentMemoryRepository.replaceAll(current.content.replace("内容my-entry", "外部编辑"))
        assertEquals(tampered, CoreProfileDocument.open(context, global))
        assertEquals("内容my-entry", dao.entry("my-entry")!!.content)
        assertFalse(dao.profile().any { it.content.contains("旧档案") })
    }
}
