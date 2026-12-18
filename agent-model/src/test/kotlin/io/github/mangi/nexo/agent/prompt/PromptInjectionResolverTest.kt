package io.github.mangi.nexo.agent.prompt

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PromptInjectionResolverTest {
    @Test
    fun globalModelAndConversationTemplatesComposeInStableOrder() {
        val global = template("global", "global-rule")
        val model = template("model", "model-rule")
        val conversation = template("conversation", "conversation-rule")
        val config = PromptInjectionConfig(
            templates = listOf(global, model, conversation),
            bindings = listOf(
                PromptScopeBinding(conversation.id, PromptTarget.conversation("conversation-a")),
                PromptScopeBinding(global.id, PromptTarget.GLOBAL),
                PromptScopeBinding(model.id, PromptTarget.model("provider-a", "deepseek-flash")),
            ),
        )

        val result = PromptInjectionResolver.resolve(config, modelConfig(), PromptRunScope(conversationId = "conversation-a"))

        assertTrue(result.prefixText.indexOf("global-rule") < result.prefixText.indexOf("model-rule"))
        assertTrue(result.prefixText.indexOf("model-rule") < result.prefixText.indexOf("conversation-rule"))
        assertEquals(listOf("global", "model", "conversation"), result.templateNames)
    }

    @Test
    fun modelAndConversationBindingsDoNotLeakToOtherRuns() {
        val model = template("model", "only-model")
        val conversation = template("conversation", "only-conversation")
        val config = PromptInjectionConfig(
            templates = listOf(model, conversation),
            bindings = listOf(
                PromptScopeBinding(model.id, PromptTarget.model("provider-a", "deepseek-flash")),
                PromptScopeBinding(conversation.id, PromptTarget.conversation("conversation-a")),
            ),
        )

        val modelOnly = PromptInjectionResolver.resolve(config, modelConfig(), PromptRunScope(conversationId = "conversation-b"))
        assertTrue(modelOnly.prefixText.contains("only-model"))
        assertFalse(modelOnly.prefixText.contains("only-conversation"))

        val differentModel = PromptInjectionResolver.resolve(
            config,
            modelConfig(model = "another-model"),
            PromptRunScope(conversationId = "conversation-b"),
        )
        assertTrue(differentModel.isEmpty)
    }

    @Test
    fun meetingParticipantIsMoreSpecificThanRoomAndModel() {
        val model = template("model", "model")
        val room = template("room", "room")
        val participant = template("participant", "participant")
        val config = PromptInjectionConfig(
            templates = listOf(model, room, participant),
            bindings = listOf(
                PromptScopeBinding(model.id, PromptTarget.model("provider-a", "deepseek-flash")),
                PromptScopeBinding(room.id, PromptTarget.meeting("room-a")),
                PromptScopeBinding(participant.id, PromptTarget.meetingParticipant("room-a", "coder")),
            ),
        )

        val result = PromptInjectionResolver.resolve(
            config,
            modelConfig(),
            PromptRunScope(meetingRoomId = "room-a", meetingParticipant = "coder"),
        )

        assertTrue(result.prefixText.indexOf("greater model") < 0)
        assertTrue(result.prefixText.indexOf("\nmodel\n") < result.prefixText.indexOf("\nroom\n"))
        assertTrue(result.prefixText.indexOf("\nroom\n") < result.prefixText.indexOf("\nparticipant\n"))
    }

    @Test
    fun sameTemplateBoundToMultipleScopesIsInjectedOnce() {
        val shared = template("shared", "shared-rule")
        val config = PromptInjectionConfig(
            templates = listOf(shared),
            bindings = listOf(
                PromptScopeBinding(shared.id, PromptTarget.GLOBAL),
                PromptScopeBinding(shared.id, PromptTarget.model("provider-a", "deepseek-flash")),
                PromptScopeBinding(shared.id, PromptTarget.conversation("conversation-a")),
            ),
        )

        val result = PromptInjectionResolver.resolve(config, modelConfig(), PromptRunScope(conversationId = "conversation-a"))

        assertEquals(1, Regex("shared-rule").findAll(result.prefixText).count())
    }

    @Test
    fun postHistoryBlocksStayOutOfTheSystemPrefix() {
        val post = template("post", "after-history", PromptBlockPosition.POST_HISTORY)
        val config = PromptInjectionConfig(
            templates = listOf(post),
            bindings = listOf(PromptScopeBinding(post.id, PromptTarget.GLOBAL)),
        )

        val result = PromptInjectionResolver.resolve(config, modelConfig(), PromptRunScope())

        assertFalse(result.prefixText.contains("after-history"))
        assertTrue(result.postHistoryText.contains("after-history"))
        assertTrue(result.postHistoryText.contains("position=\"post_history\""))
    }

    @Test
    fun allScopesStackFromGlobalToParticipant() {
        val global = template("global", "rule-global")
        val model = template("model", "rule-model")
        val room = template("room", "rule-room")
        val subagent = template("subagent", "rule-subagent")
        val conversation = template("conversation", "rule-conversation")
        val participant = template("participant", "rule-participant")
        val config = PromptInjectionConfig(
            templates = listOf(participant, conversation, subagent, room, model, global),
            bindings = listOf(
                PromptScopeBinding(participant.id, PromptTarget.meetingParticipant("room-a", "coder")),
                PromptScopeBinding(conversation.id, PromptTarget.conversation("conversation-a")),
                PromptScopeBinding(subagent.id, PromptTarget.subagent("coder")),
                PromptScopeBinding(room.id, PromptTarget.meeting("room-a")),
                PromptScopeBinding(model.id, PromptTarget.model("provider-a", "deepseek-flash")),
                PromptScopeBinding(global.id, PromptTarget.GLOBAL),
            ),
        )

        val result = PromptInjectionResolver.resolve(
            config,
            modelConfig(),
            PromptRunScope(
                conversationId = "conversation-a",
                meetingRoomId = "room-a",
                meetingParticipant = "coder",
                subagentName = "coder",
            ),
        )

        assertEquals(
            listOf("global", "model", "room", "subagent", "conversation", "participant"),
            result.templateNames,
        )
        val positions = result.templateNames.map { name -> result.prefixText.indexOf("rule-$name") }
        assertEquals(positions.sorted(), positions)
    }

    @Test
    fun modelScopeRequiresBothProviderAndModelToMatch() {
        val model = template("model", "provider-a-rule")
        val config = PromptInjectionConfig(
            templates = listOf(model),
            bindings = listOf(PromptScopeBinding(model.id, PromptTarget.model("provider-a", "deepseek-flash"))),
        )

        assertTrue(PromptInjectionResolver.resolve(config, modelConfig(), PromptRunScope()).prefixText.contains("provider-a-rule"))
        assertTrue(
            PromptInjectionResolver.resolve(
                config,
                modelConfig(providerId = "provider-b"),
                PromptRunScope(),
            ).isEmpty,
        )
        assertTrue(
            PromptInjectionResolver.resolve(
                config,
                modelConfig(model = "deepseek-pro"),
                PromptRunScope(),
            ).isEmpty,
        )
        assertTrue(
            PromptInjectionResolver.resolve(
                config,
                modelConfig(model = "deepseek-flash-preview"),
                PromptRunScope(),
            ).isEmpty,
        )
    }

    @Test
    fun invalidParticipantScopeDoesNotDisableValidGlobalInjection() {
        val global = template("global", "global-must-survive")
        val participant = template("participant", "participant-rule")
        val participantTarget = PromptTarget.meetingParticipant("room-a", "coder")
        val config = PromptInjectionConfig(
            templates = listOf(global, participant),
            bindings = listOf(
                PromptScopeBinding(global.id, PromptTarget.GLOBAL),
                PromptScopeBinding(participant.id, participantTarget),
            ),
        )

        val result = PromptInjectionResolver.resolve(
            config,
            modelConfig(),
            PromptRunScope(meetingParticipant = "coder"),
        )

        assertTrue(result.prefixText.contains("global-must-survive"))
        assertFalse(result.prefixText.contains("participant-rule"))
    }

    @Test
    fun oversizedInjectionNeverEndsWithAnUnclosedTemplateTag() {
        val large = template("large", "x".repeat(70_000))
        val small = template("small", "small-after-large")
        val config = PromptInjectionConfig(
            templates = listOf(large, small),
            bindings = listOf(
                PromptScopeBinding(large.id, PromptTarget.GLOBAL),
                PromptScopeBinding(small.id, PromptTarget.conversation("conversation-a")),
            ),
        )

        val text = PromptInjectionResolver.resolve(
            config,
            modelConfig(),
            PromptRunScope(conversationId = "conversation-a"),
        ).prefixText

        assertTrue(text.lastIndexOf("<nexo_prompt_template") < text.lastIndexOf("</nexo_prompt_template>"))
        assertTrue(text.contains("x".repeat(70_000)))
        assertTrue(text.contains("small-after-large"))
        assertEquals(2, Regex("</nexo_prompt_template>").findAll(text).count())
    }

    @Test
    fun providerScopeSitsBetweenGlobalAndModelAndBlankModelStillResolvesGlobal() {
        val global = template("global", "rule-global")
        val provider = template("provider", "rule-provider")
        val model = template("model", "rule-model")
        val config = PromptInjectionConfig(
            templates = listOf(global, provider, model),
            bindings = listOf(
                PromptScopeBinding(global.id, PromptTarget.GLOBAL),
                PromptScopeBinding(provider.id, PromptTarget.provider("provider-a")),
                PromptScopeBinding(model.id, PromptTarget.model("provider-a", "deepseek-flash")),
            ),
        )

        val full = PromptInjectionResolver.resolve(config, modelConfig(), PromptRunScope())
        assertEquals(listOf("global", "provider", "model"), full.templateNames)
        assertTrue(full.prefixText.indexOf("rule-global") < full.prefixText.indexOf("rule-provider"))
        assertTrue(full.prefixText.indexOf("rule-provider") < full.prefixText.indexOf("rule-model"))

        val blankModel = PromptInjectionResolver.resolve(
            config,
            modelConfig(providerId = "", model = ""),
            PromptRunScope(),
        )
        assertTrue(blankModel.prefixText.contains("rule-global"))
        assertFalse(blankModel.prefixText.contains("rule-provider"))
    }

    @Test
    fun literalDoubleBracesArePreservedTimeAndDeviceExpandAndPrefillIsNeverWrapped() {
        val tpl = PromptTemplate(
            name = "slots",
            rawMode = false,
            blocks = listOf(
                PromptBlock(
                    title = "literal",
                    content = "Keep {{custom_var}} at {{time}} on {{device}}",
                    position = PromptBlockPosition.DEVELOPER,
                    order = 10,
                ),
                PromptBlock(
                    title = "depth",
                    content = "depth-note",
                    position = PromptBlockPosition.HISTORY_DEPTH,
                    order = 20,
                    depth = 3,
                ),
                PromptBlock(
                    title = "userPrefix",
                    content = "prefix-note",
                    position = PromptBlockPosition.USER_PREFIX,
                    order = 30,
                ),
                PromptBlock(
                    title = "prefill",
                    content = "好的，结论如下：",
                    position = PromptBlockPosition.ASSISTANT_PREFILL,
                    order = 40,
                ),
            ),
        )
        val config = PromptInjectionConfig(
            templates = listOf(tpl),
            bindings = listOf(PromptScopeBinding(tpl.id, PromptTarget.GLOBAL)),
        )

        val resolved = PromptInjectionResolver.resolve(config, modelConfig(), PromptRunScope())

        assertTrue(resolved.developerText.contains("Keep {{custom_var}}"))
        assertFalse(resolved.developerText.contains("{{time}}"))
        assertFalse(resolved.developerText.contains("{{device}}"))
        assertEquals(1, resolved.depthInjections.size)
        assertEquals(3, resolved.depthInjections.single().depth)
        assertTrue(resolved.depthInjections.single().content.contains("depth-note"))
        assertTrue(resolved.userPrefixText.contains("prefix-note"))
        assertEquals("好的，结论如下：", resolved.assistantPrefillText)
        assertFalse(resolved.assistantPrefillText.contains("<nexo_prompt_template"))
    }

    private fun template(
        name: String,
        content: String,
        position: PromptBlockPosition = PromptBlockPosition.SYSTEM_PREFIX,
    ) = PromptTemplate(
        name = name,
        blocks = listOf(PromptBlock(title = name, content = content, position = position)),
    )

    private fun modelConfig(
        model: String = "deepseek-flash",
        providerId: String = "provider-a",
    ) = TestPromptModel(
        providerId = providerId,
        model = model,
        systemPrompt = "base",
    )
}
