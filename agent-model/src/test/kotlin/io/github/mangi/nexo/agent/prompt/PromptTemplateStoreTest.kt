package io.github.mangi.nexo.agent.prompt

import org.junit.Assert.assertThrows
import kotlinx.coroutines.runBlocking
import io.github.mangi.nexo.data.repository.DraftPreset
import io.github.mangi.nexo.application.prompt.PresetUnavailable
import io.github.mangi.nexo.application.prompt.PromptPresetAccess
import android.app.Application
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.json.JSONObject
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class PromptTemplateStoreTest {
    private val preferences by lazy {
        RuntimeEnvironment.getApplication().getSharedPreferences("test-prompt", 0)
    }
    private val store = object : PromptTemplateStore() {
        override fun preferences() = preferences
        override fun legacyBehavior() = ""
    }

    @Before
    fun setUp() {
        preferences.edit().clear().commit()
    }

    @Test
    fun legacyStoredSchemaIsMigratedAtomicallyWithoutLosingTemplatesOrBindings() {
        val template = PromptTemplate(
            id = "legacy-template",
            name = "Existing title",
            blocks = listOf(PromptBlock(id = "legacy-block", title = "Existing rule", content = "Preserve this text")),
        )
        val config = PromptInjectionConfig(listOf(template), listOf(PromptScopeBinding(template.id, PromptTarget.GLOBAL)))
        val legacy = config.toJson().put("schema", "eta.prompt-injection").toString()
        val prefs = preferences
        prefs.edit().putString("agent_prompt_injection_v2", legacy).commit()

        val loaded = store.load()

        assertEquals(config.templates, loaded.templates)
        assertEquals(config.bindings, loaded.bindings)
        assertEquals(PromptInjectionConfig.SCHEMA, JSONObject(prefs.getString("agent_prompt_injection_v2", null)).getString("schema"))
        assertFalse(prefs.contains(PromptTemplateStore.CORRUPT_BACKUP_KEY))
    }

    @Test
    fun applyingPresetRollsBackExactBindingAndNeverOverwritesLaterManualChanges() {
        val target = PromptTarget.conversation("current")
        val first = PromptTemplate(name = "previous", blocks = listOf(PromptBlock(content = "keep", title = "rule")))
        val selected = PromptTemplate(name = "weekly", preset = PromptPresetResources(
            requirements = "按周整理",
            references = listOf(PromptPresetReference(PromptPresetKind.FILE, "private.txt", "content://local/file")),
        ))
        assertTrue(store.saveTemplate(first))
        assertTrue(store.saveTemplate(selected))
        val stored = requireNotNull(store.template(selected.id))
        assertTrue(store.bind(first.id, target, PromptInheritance.REPLACE))
        assertTrue(store.bind(first.id, PromptTarget.NEW_CONVERSATION))
        val receipt = requireNotNull(store.bindForSubmission(stored, "current"))
        assertEquals(selected.id, store.binding(target)?.templateId)
        assertEquals(first.id, store.binding(PromptTarget.NEW_CONVERSATION)?.templateId)
        assertTrue(store.rollbackSubmission(receipt))
        assertEquals(PromptInheritance.REPLACE, store.binding(target)?.inheritance)
        assertEquals(first.id, store.binding(target)?.templateId)
        val next = requireNotNull(store.bindForSubmission(stored, "current"))
        assertTrue(store.bind(first.id, target, PromptInheritance.APPEND))
        assertTrue(store.rollbackSubmission(next))
        assertEquals(PromptInheritance.APPEND, store.binding(target)?.inheritance)
        assertNull(store.bindForSubmission(stored.copy(name = "changed"), "current"))
        val exported = store.exportConfig()
        assertFalse(exported.contains("private.txt"))
        assertFalse(exported.contains("content:"))
        assertEquals("content://local/file", store.template(selected.id)?.preset?.references?.single()?.location)
        assertTrue(store.importConfig(store.load().toJson().toString()))
        assertTrue(requireNotNull(store.template(selected.id)).preset.references.single().missing)
    }

    @Test
    fun newConversationDefaultIsCopiedOnceWithoutChangingExistingBindings() {
        val first = PromptTemplate(name = "first", blocks = listOf(PromptBlock(title = "rule", content = "one")))
        val second = PromptTemplate(name = "second", blocks = listOf(PromptBlock(title = "rule", content = "two")))
        assertTrue(store.saveTemplate(first))
        assertTrue(store.saveTemplate(second))
        assertTrue(store.bind(first.id, PromptTarget.NEW_CONVERSATION, PromptInheritance.REPLACE))
        assertTrue(store.bindNewConversationDefault("new-a"))
        assertTrue(store.bind(second.id, PromptTarget.NEW_CONVERSATION))
        assertTrue(store.bindNewConversationDefault("new-a"))
        assertTrue(store.bindNewConversationDefault("new-b"))
        assertEquals(first.id, store.binding(PromptTarget.conversation("new-a"))?.templateId)
        assertEquals(PromptInheritance.REPLACE, store.binding(PromptTarget.conversation("new-a"))?.inheritance)
        assertEquals(second.id, store.binding(PromptTarget.conversation("new-b"))?.templateId)
        assertNull(store.binding(PromptTarget.conversation("old")))
    }

    @Test
    fun removingConversationBindingKeepsDefaultOtherConversationsAndTemplate() {
        val template = PromptTemplate(name = "default", blocks = listOf(PromptBlock(title = "rule", content = "one")))
        assertTrue(store.saveTemplate(template))
        assertTrue(store.bind(template.id, PromptTarget.NEW_CONVERSATION))
        assertTrue(store.bindNewConversationDefault("deleted"))
        assertTrue(store.bindNewConversationDefault("kept"))

        assertTrue(store.unbind(PromptTarget.conversation("deleted")))

        assertNull(store.binding(PromptTarget.conversation("deleted")))
        assertEquals(template.id, store.binding(PromptTarget.conversation("kept"))?.templateId)
        assertEquals(template.id, store.binding(PromptTarget.NEW_CONVERSATION)?.templateId)
        assertEquals(template.id, store.template(template.id)?.id)
    }

    @Test
    fun oneTemplateCanTargetSeveralIndependentScopesButOneScopeHasOneOwner() {
        val first = PromptTemplate(name = "first", blocks = listOf(PromptBlock(title = "rule", content = "one")))
        val second = PromptTemplate(name = "second", blocks = listOf(PromptBlock(title = "rule", content = "two")))
        assertTrue(store.saveTemplate(first))
        assertTrue(store.saveTemplate(second))

        val conversation = PromptTarget.conversation("conversation-a")
        val model = PromptTarget.model("provider-a", "deepseek-flash")
        assertTrue(store.bind(first.id, model))
        assertTrue(store.bind(first.id, conversation))
        assertTrue(store.bind(second.id, conversation))

        assertEquals(first.id, store.binding(model)?.templateId)
        assertEquals(second.id, store.binding(conversation)?.templateId)
        assertEquals(1, store.bindingsFor(first.id).size)
    }

    @Test
    fun deletingTemplateAlsoRemovesItsBindings() {
        val template = PromptTemplate(name = "temporary", blocks = listOf(PromptBlock(title = "rule", content = "content")))
        assertTrue(store.saveTemplate(template))
        assertTrue(store.bind(template.id, PromptTarget.GLOBAL))
        assertTrue(store.deleteTemplate(template.id))

        assertNull(store.binding(PromptTarget.GLOBAL))
        assertTrue(store.templates().isEmpty())
    }

    @Test
    fun nativeConfigurationRoundTripsBlocksAndBindings() {
        val template = PromptTemplate(
            name = "研究助手",
            description = "保持中文和引用",
            blocks = listOf(
                PromptBlock(id = "prefix", title = "工作规则", content = "先取证再回答", order = 10),
                PromptBlock(id = "post", title = "后置提醒", content = "标明不确定性", position = PromptBlockPosition.POST_HISTORY, order = 20),
            ),
            source = "imported",
        )
        val config = PromptInjectionConfig(
            templates = listOf(template),
            bindings = listOf(PromptScopeBinding(template.id, PromptTarget.model("provider-a", "deepseek-flash"))),
        )

        assertTrue(store.replace(config))
        val exported = store.exportConfig()
        preferences.edit().remove("agent_prompt_injection_v2").commit()
        assertTrue(store.importConfig(exported))

        val restored = store.load()
        assertEquals(template.id, restored.templates.single().id)
        assertEquals(2, restored.templates.single().blocks.size)
        assertEquals(PromptBlockPosition.POST_HISTORY, restored.templates.single().blocks[1].position)
        assertEquals(PromptTarget.model("provider-a", "deepseek-flash"), restored.bindings.single().target)
    }

    @Test
    fun corruptConfigurationFailsClosedWithoutClearingRawData() {
        preferences.edit().putString("agent_prompt_injection_v2", "{broken").commit()

        assertTrue(store.load().templates.isEmpty())
        assertEquals("{broken", preferences.getString("agent_prompt_injection_v2", null))
        assertFalse(store.importConfig("not json"))
        assertTrue(store.saveTemplate(PromptTemplate(
            name = "recovered",
            blocks = listOf(PromptBlock(title = "rule", content = "safe")),
        )))
        assertEquals(
            "{broken",
            preferences.getString(PromptTemplateStore.CORRUPT_BACKUP_KEY, null),
        )
    }

    @Test
    fun duplicateTemplateIdsResolveDeterministicallyToTheFirstTemplate() {
        val first = PromptTemplate(
            id = "duplicate",
            name = "first",
            blocks = listOf(PromptBlock(title = "rule", content = "first-rule")),
        )
        val second = PromptTemplate(
            id = "duplicate",
            name = "second",
            blocks = listOf(PromptBlock(title = "rule", content = "second-rule")),
        )
        val config = PromptInjectionConfig(
            templates = listOf(first, second),
            bindings = listOf(PromptScopeBinding(first.id, PromptTarget.GLOBAL)),
        )

        assertTrue(store.replace(config))
        val restored = store.load()
        assertEquals(1, restored.templates.size)
        assertEquals("first-rule", restored.templates.single().blocks.single().content)
    }

    @Test fun staleOrDisabledPresetFailsBeforeDocumentAccess() {
        val access = PromptPresetAccess(store) { error("No gateway for stale or disabled templates") }
        val context = RuntimeEnvironment.getApplication()
        val template = PromptTemplate(name = "test", blocks = listOf(PromptBlock(title = "t", content = "rule")))
        assertTrue(store.saveTemplate(template))
        val stale = DraftPreset(template.id, template.name, -1L)
        assertThrows(PresetUnavailable::class.java) {
            runBlocking { access.prepare(context, stale, "") }
        }
        assertTrue(store.saveTemplate(template.copy(enabled = false)))
        val disabled = stale.copy(updatedAt = requireNotNull(store.template(template.id)).updatedAt)
        assertThrows(PresetUnavailable::class.java) {
            runBlocking { access.prepare(context, disabled, "") }
        }
    }
}
