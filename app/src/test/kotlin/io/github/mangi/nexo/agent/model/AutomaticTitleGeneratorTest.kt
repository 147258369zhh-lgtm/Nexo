package io.github.mangi.nexo.agent.model

import io.github.mangi.nexo.agent.runtime.AgentRunController
import io.github.mangi.nexo.data.model.ReasoningEffort
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AutomaticTitleGeneratorTest {
    private val config = ModelConfig(
        baseUrl = "https://model.invalid", apiKey = "fixture", model = "fixture", systemPrompt = "do not include",
        extraBodyJson = """{"tools":[{"type":"web_search"}]}""", hostedWebSearchEnabled = true,
        thinkingEnabled = true, reasoningEffort = ReasoningEffort.HIGH,
    )

    @Test fun isolatedRequestHasBoundedTextAndNoToolConfiguration() = runBlocking {
        val generator = generator { request, _, _ ->
            assertEquals(ProviderRequestPurpose.TITLE_GENERATION, request.purpose)
            assertFalse(request.purpose.allowsTools)
            assertEquals(0, request.effectiveTools.length())
            assertFalse(request.effectiveConfig.hostedWebSearchEnabled)
            assertFalse(request.effectiveConfig.supportsTools)
            assertFalse(request.effectiveConfig.supportsImageInput)
            assertTrue(request.effectiveConfig.extraBodyJson.isEmpty())
            assertEquals(ReasoningEffort.OFF, request.effectiveConfig.reasoningEffort)
            assertEquals(2, request.messages.length())
            assertEquals("system", request.messages.getJSONObject(0).getString("role"))
            val data = JSONObject(request.messages.getJSONObject(1).getString("content"))
            assertEquals("a".repeat(599), data.getString("user"))
            assertEquals(800, data.getString("assistant").length)
            response("Title: **发布清单**。")
        }
        assertEquals("发布清单", generator.generate(config, "a".repeat(599) + "😀 and more", "b".repeat(850)))
    }

    @Test fun commitSubjectUsesAnIsolatedToolFreeRequest() = runBlocking {
        val titles = generator { request, _, _ ->
            assertTrue(request.messages.getJSONObject(0).getString("content").contains("Git commit"))
            assertEquals(0, request.effectiveTools.length())
            assertFalse(request.effectiveConfig.supportsTools)
            response("更新项目文件")
        }
        assertEquals("更新项目文件", titles.generate(config, "项目变更", "a.kt | 2 ++", commitSubject = true))
        assertNull(titles.generate(config, "项目变更", "a.kt | 2 ++", onDeviceOnly = true, commitSubject = true))
    }

    @Test fun rejectsToolEventsAndHiddenToolPayloads() = runBlocking {
        val viaEvent = generator { _, _, onEvent ->
            onEvent(ProviderEvent.HostedToolStarted("hosted", "web_search"))
            response("Meeting subject")
        }
        val viaPayload = generator { _, _, _ ->
            response("Meeting subject").also {
                it.assistantMessage.put("tool_calls", JSONArray().put(JSONObject().put("id", "unexpected")))
            }
        }
        assertNull(viaEvent.generate(config, "request", "answer"))
        assertNull(viaPayload.generate(config, "request", "answer"))
    }

    @Test fun finalLocalityAndOriginalIntentEachKeepPrivateReplyOutOfTitleProvider() = runBlocking {
        var calls = 0
        val titles = generator { _, _, _ -> calls++; response("普通标题") }
        assertNull(titles.generate(config, "继续汇总", "工资表附件统计", onDeviceOnly = true))
        assertNull(titles.generate(config, "字".repeat(2000) + "，仅在本机处理", "工资表附件统计"))
        assertEquals(0, calls)
        assertEquals("普通标题", titles.generate(config, "总结这段文字", "普通回复"))
        assertEquals(1, calls)
    }

    @Test fun historicalUserIntentIncludesMultimodalTextAndOpaqueSummaries() {
        val privateText = "仅在本机处理工资表"
        val image = AgentToolProtocol.ModelImage(reference = "data:image/png;base64,AQ==", mimeType = "image/png", bytes = 1)
        assertTrue(AuxiliaryHistoryPrivacy.requiresDevice(listOf(AgentConversationCodec.durableUserMessage(privateText, listOf(image)))))
        val tool = ConversationMessage("tool", privateText)
        assertFalse(AuxiliaryHistoryPrivacy.requiresDevice(listOf(tool)))
        assertTrue(AuxiliaryHistoryPrivacy.requiresDevice(listOf(tool.copy(role = "system", contextSummary = true))))
    }

    @Test fun keepsFallbackForErrorsInvalidTitlesOrUnfinishedOutput() = runBlocking {
        assertNull(generator { _, _, _ -> error("network failure") }.generate(config, "request", "answer"))
        assertNull(generator { _, _, _ -> response("Truncated title", "length") }.generate(config, "request", "answer"))
        assertNull(AutomaticTitleGenerator.sanitize("First line\nUnrequested explanation"))
        assertNull(AutomaticTitleGenerator.sanitize("https://example.invalid/"))
        assertNull(AutomaticTitleGenerator.sanitize("a".repeat(41)))
        assertNull(AutomaticTitleGenerator.sanitize("Title: null"))
        assertEquals("Design review", AutomaticTitleGenerator.sanitize("Meeting title: “Design review.”"))
    }

    @Test fun stopSignalIsNotConvertedToAnOptionalTitleFailure() {
        class Stop : java.io.IOException(), io.github.zhh_lgtm.nexo.run.RunStopSignal
        val titles = generator { _, _, _ -> throw Stop() }
        org.junit.Assert.assertThrows(Stop::class.java) {
            runBlocking { titles.generate(config, "request", "reply") }
        }
    }

    @Test fun timeoutCancelsTheRegisteredProviderCall() = runBlocking {
        val unblocked = CountDownLatch(1)
        val entered = CountDownLatch(1)
        val generator = generator(timeoutMs = 1_000) { _, controller, _ ->
            val binding = controller.register { unblocked.countDown() }
            try {
                entered.countDown()
                check(unblocked.await(4, TimeUnit.SECONDS))
                response("Late response")
            } finally {
                binding.close()
            }
        }
        assertNull(generator.generate(config, "request", "answer"))
        assertEquals(0L, entered.count)
        assertEquals(0L, unblocked.count)
    }

    private fun generator(timeoutMs: Long = AutomaticTitleGenerator.TIMEOUT_MS,
        call: (ProviderRequest, AgentRunController, (ProviderEvent) -> Unit) -> ProviderResponse,
    ): AutomaticTitleGenerator = AutomaticTitleGenerator(timeoutMs = timeoutMs, providerFor = {
        object : AgentProviderClient {
            override val id = "fake"
            override val capabilities: ProviderCapabilities get() = error("unused")
            override fun complete(request: ProviderRequest, runController: AgentRunController,
                onEvent: (ProviderEvent) -> Unit,
            ) = call(request, runController, onEvent)
        }
    })

    private fun response(content: String, finish: String = "stop") =
        ProviderResponse(JSONObject().put("content", content).put("finish_reason", finish))
}
