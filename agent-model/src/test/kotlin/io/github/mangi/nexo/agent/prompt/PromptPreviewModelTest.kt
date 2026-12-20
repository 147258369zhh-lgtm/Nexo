package io.github.mangi.nexo.agent.prompt

import io.github.mangi.nexo.data.model.Model
import io.github.mangi.nexo.data.model.OpenAiCompatibleProviderSetting
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test

class PromptPreviewModelTest {
    @Test fun previewKeepsModelAndOverrideWithoutCredentials() {
        val model = Model("id", "model", "display", contextWindowOverride = 8192)
        val provider = OpenAiCompatibleProviderSetting(
            id = "one", name = "first", baseUrl = "https://example.invalid", apiKey = "test-key",
        )
        val preview = promptPreviewModel(provider, model)
        assertEquals("", preview.baseUrl)
        assertEquals("", preview.apiKey)
        assertEquals(8192, preview.contextWindow)
        val other = previewModelForTarget(preview, PromptTarget.provider("two")) { "second" }
        assertEquals(preview.copy(providerId = "two", providerName = "second"), other)
        assertEquals("OpenAI", promptPreviewModel(null, null).model)
    }

    @Test fun missingCharacterIsShownOnceAsDisabledUntilExplicitlyUnbound() {
        val target = PromptTarget.character("gone")
        val config = PromptInjectionConfig(bindings = listOf(PromptScopeBinding("id", target)))
        val snapshot = io.github.mangi.nexo.application.prompt.PromptScopeSnapshot(config)
        val row = snapshot.targets(PromptScopeType.CHARACTER).single()
        assertEquals(false, row.enabled)
        assertEquals("gone", row.title)
        assertEquals("id", snapshot.bindingFor(row.target)?.templateId)
        assertEquals(emptyList<Any>(), snapshot.copy(config = PromptInjectionConfig()).targets(PromptScopeType.CHARACTER))
    }

    @Test fun duplicatingTemplateAssignsIndependentIdsAndAvoidsExistingNames() {
        val source = PromptTemplate(name = "name", blocks = listOf(PromptBlock(title = "block", content = "body")))
        val copy = duplicateTemplate(source, listOf(source, source.copy(name = "name (copy)")))
        assertEquals("name (copy 2)", copy.name)
        assertNotEquals(source.id, copy.id)
        assertNotEquals(source.blocks.single().id, copy.blocks.single().id)
        assertEquals("body", copy.blocks.single().content)
    }
}
