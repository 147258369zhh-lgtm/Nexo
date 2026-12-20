package io.github.mangi.nexo.agent.prompt

import io.github.mangi.nexo.agent.roleplay.promptMacros
import io.github.mangi.nexo.agent.roleplay.CharacterCardCodec
import org.junit.Assert.*
import org.junit.Test

class PromptImportAssemblyTest {
    private val model = io.github.mangi.nexo.agent.model.ModelConfig(baseUrl = "", apiKey = "", providerId = "p", model = "m", systemPrompt = "provider-rule")
    private fun template(name: String, vararg blocks: PromptBlock) = PromptTemplate(name = name, blocks = blocks.toList())
    private fun block(text: String, stages: Set<PromptStage> = emptySet()) = PromptBlock(title = "rule", content = text, stages = stages)

    @Test fun previewUsesConversationRoleAndDoesNotReadAnUnrelatedCharacter() = kotlinx.coroutines.runBlocking {
        val card = CharacterCardCodec.decodeJson("""{"name":"阿澄","description":"研究员"}""")
        val preview = resolvePromptPreviewScope(
            PromptTarget.conversation("story"), 4096,
            resolveRole = { id, window ->
                io.github.mangi.nexo.agent.roleplay.RoleplayRunContext("character-$id", card, "小林", "", window)
            },
            readCharacter = { error("Conversation resolves its own role") },
        )
        assertEquals("story", preview.scope.conversationId)
        assertEquals("character-story", preview.scope.characterId)
        assertEquals("小林", preview.macros.userName)
    }

    @Test fun characterMacrosUseFrozenCardAndMissingContextDoesNotSendRawMacros() {
        val card = CharacterCardCodec.decodeJson("""{"name":"阿澄","description":"研究员"}""")
        val template = template("persona", block("{{char}} 对 {{user}}：{{description}} / {{model}}"))
        val config = PromptInjectionConfig(listOf(template), listOf(PromptScopeBinding(template.id, PromptTarget.GLOBAL)))
        val resolved = PromptInjectionResolver.resolve(config, model, PromptRunScope(characterId = "character"), card.promptMacros("小林"))
        assertTrue(resolved.prefixText.contains("阿澄 对 小林：研究员 / m"))
        assertFalse(resolved.prefixText.contains("{{"))
        val absent = PromptInjectionResolver.resolve(config, model, PromptRunScope())
        assertTrue(absent.isEmpty)
        assertTrue(absent.fragments.single().status.contains("缺少宏上下文"))
    }

    @Test fun nativeRoundTripPreservesRestrictions() {
        val template = template("phase", block("summary-only", setOf(PromptStage.MEETING_SUMMARY)))
        val config = PromptInjectionConfig(listOf(template), listOf(PromptScopeBinding(template.id, PromptTarget.project("p"), inheritance = PromptInheritance.REPLACE)))
        val exported = PromptImportCodec.exportNative(config)
        val decoded = PromptInjectionConfig.fromJson(exported)!!
        assertEquals(config, decoded)
        val inspected = PromptImportCodec.inspect(exported.toByteArray(), "behavior.json") as PromptImportResult.Success
        assertEquals(config.bindings, inspected.preview.bindings)
        assertEquals(template.blocks.single().stages, inspected.preview.templates.single().blocks.single().stages)
        listOf(PromptImportCodec.exportMarkdownTemplate(template) to "behavior.md", PromptImportCodec.exportPlainTextTemplate(template) to "behavior.txt").forEach { (text, name) ->
            val imported = PromptImportCodec.inspect(text.toByteArray(), name) as PromptImportResult.Success
            assertEquals(template.blocks.single().stages, imported.preview.templates.single().blocks.single().stages)
        }
    }

    @Test fun appendReservesNamesWithinTheBatchAndReissuesIds() {
        val original = template("draft", block("keep"))
        val preview = PromptImportPreview(
            format = PromptImportFormat.PLAIN_TEXT, name = "", description = "",
            templates = listOf(original, original.copy(name = "")), notices = emptyList(),
            sourceSha256 = "", sourceBytes = 0,
        )
        val additions = requireNotNull(prepareImportedTemplates(listOf(original), preview, "draft"))
        assertEquals(listOf("draft (2)", "draft (3)"), additions.map { it.name })
        assertEquals(3, (additions + original).map { it.id }.distinct().size)
        assertTrue(additions.all { it.blocks == original.blocks })
        assertNull(prepareImportedTemplates(List(PromptTemplateStore.MAX_TEMPLATES) { original }, preview, "draft"))
    }

    @Test fun textImportUsesTheSameSingleTemplateParser() {
        val template = template("sample", block("body"))
        val text = PromptImportCodec.exportPlainTextTemplate(template)
        assertEquals("body", PromptImportGateway.importText(text, "sample")?.blocks?.single()?.content)
        val markdown = PromptImportCodec.exportMarkdownTemplate(template)
        assertEquals("body", PromptImportGateway.importMarkdown(markdown, "sample")?.blocks?.single()?.content)
    }
}
