package io.github.mangi.nexo.agent.model

import com.sun.net.httpserver.HttpServer
import io.github.mangi.nexo.agent.runtime.AgentRunController
import java.io.OutputStream
import java.net.InetSocketAddress
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.atomic.AtomicInteger
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class OpenAiChatCompletionsProviderTest {
    @Test fun factoryFallsBackAcrossRealHttpEndpointsAndMetersBothCalls() {
        val failed = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val hits = AtomicInteger()
        failed.createContext("/chat/completions") { exchange ->
            hits.incrementAndGet()
            exchange.requestBody.use { it.readBytes() }
            exchange.sendResponseHeaders(503, -1)
            exchange.close()
        }
        failed.start()
        try {
            val primary = providerRequest("http://127.0.0.1:" + failed.address.port)
            val body = sseChunk(JSONObject().put("content", "ok"), "stop") + "data: [DONE]\n\n"
            withSseServer(body) { base ->
                val controller = AgentRunController().apply {
                    modelPool = io.github.mangi.nexo.data.model.ModelPool.CHAT
                    preferredAlternates = listOf(providerRequest(base).config.copy(model = "backup"))
                }
                val switches = mutableListOf<ModelSwitch>()
                val events = mutableListOf<ProviderEvent>()
                val response = ProviderClientFactory.getClient(primary.config).complete(
                    primary.copy(onModelSwitch = { switches.add(it) }), controller,
                ) { events.add(it) }
                assertEquals("ok", response.assistantMessage.getString("content"))
                assertEquals(1, hits.get())
                assertEquals("HTTP_503", switches.single().reason)
                assertEquals(2, events.count { it == ProviderEvent.RequestStarted })
                assertEquals(2, events.count { it is ProviderEvent.Usage })
            }
        } finally {
            failed.stop(0)
        }
    }

    @Test
    fun jsonModeIsScopedToSkillReviewForModelsThatAdvertiseIt() {
        val requests = Collections.synchronizedList(mutableListOf<JSONObject>())
        val body = sseChunk(JSONObject().put("content", """{"reusable":false}"""), finishReason = "stop") +
            "data: [DONE]\n\n"
        withSseServer(body, onRequest = { requests.add(JSONObject(it)) }) { baseUrl ->
            val supported = providerRequest(baseUrl) { it.copy(supportsStructuredOutput = true) }
            val review = supported.copy(purpose = ProviderRequestPurpose.SKILL_REVIEW)
            for (request in listOf(review, supported, review.copy(config = review.config.copy(supportsStructuredOutput = false)))) {
                val response = OpenAiChatCompletionsProvider.complete(request, AgentRunController())
                assertEquals("""{"reusable":false}""", response.assistantMessage.getString("content"))
            }
        }
        assertEquals(3, requests.size)
        assertEquals("json_object", requests[0].getJSONObject("response_format").getString("type"))
        assertTrue(requests.drop(1).none { it.has("response_format") })
    }

    @Test
    fun explicitJsonModeRejectionRetriesWithoutEnablingToolsOrChangingInput() {
        val requests = Collections.synchronizedList(mutableListOf<JSONObject>())
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/chat/completions") { exchange ->
            val request = JSONObject(exchange.requestBody.bufferedReader(Charsets.UTF_8).use { it.readText() })
            requests.add(request)
            val rejected = request.has("response_format")
            val body = if (rejected) {
                """{"error":{"param":"response_format.type","code":"unsupported_value","message":"This model supports text only"}}"""
            } else {
                """{"choices":[{"finish_reason":"stop","message":{"role":"assistant","content":"{\"reusable\":false}"}}]}"""
            }.toByteArray(Charsets.UTF_8)
            exchange.responseHeaders.add("Content-Type", "application/json")
            exchange.sendResponseHeaders(if (rejected) 400 else 200, body.size.toLong())
            exchange.responseBody.use { it.write(body) }
        }
        server.start()
        try {
            val request = providerRequest("http://127.0.0.1:${server.address.port}") {
                it.copy(supportsStructuredOutput = true)
            }.copy(purpose = ProviderRequestPurpose.SKILL_REVIEW)
            val response = OpenAiChatCompletionsProvider.complete(request, AgentRunController())
            assertEquals("""{"reusable":false}""", response.assistantMessage.getString("content"))
            assertEquals(2, requests.size)
            assertEquals("json_object", requests[0].getJSONObject("response_format").getString("type"))
            assertTrue(requests.none { it.has("tools") || it.has("tool_choice") })
            val original = requests[0]
            val fallback = requests[1]
            assertEquals(original.keys().asSequence().toSet() - "response_format", fallback.keys().asSequence().toSet())
            for (key in fallback.keys()) {
                assertEquals(key, original.get(key).toString(), fallback.get(key).toString())
            }
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun emptyStreamRetriesOnceAsNonStreamingJson() {
        val requests = mutableListOf<JSONObject>()
        val attempts = AtomicInteger()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.executor = Executors.newSingleThreadExecutor()
        server.createContext("/chat/completions") { exchange ->
            val request = JSONObject(exchange.requestBody.use { it.readBytes().toString(Charsets.UTF_8) })
            synchronized(requests) { requests += request }
            if (attempts.getAndIncrement() == 0) {
                exchange.responseHeaders.add("Content-Type", "text/event-stream")
                exchange.sendResponseHeaders(200, 0)
                exchange.responseBody.close()
            } else {
                val body = JSONObject()
                    .put(
                        "choices",
                        JSONArray().put(
                            JSONObject()
                                .put("finish_reason", "stop")
                                .put(
                                    "message",
                                    JSONObject()
                                        .put("role", "assistant")
                                        .put("content", "非流式兼容回复")
                                        .put("reasoning_content", "兼容分析"),
                                ),
                        ),
                    )
                    .put(
                        "usage",
                        JSONObject().put("prompt_tokens", 8).put("completion_tokens", 4).put("total_tokens", 12),
                    )
                    .toString()
                    .toByteArray(Charsets.UTF_8)
                exchange.responseHeaders.add("Content-Type", "application/json")
                exchange.sendResponseHeaders(200, body.size.toLong())
                exchange.responseBody.use { it.write(body) }
            }
        }
        server.start()
        try {
            val events = mutableListOf<ProviderEvent>()
            val response = OpenAiChatCompletionsProvider.complete(
                providerRequest("http://127.0.0.1:${server.address.port}"),
                AgentRunController(),
                events::add,
            )

            assertEquals("非流式兼容回复", response.assistantMessage.getString("content"))
            assertEquals("兼容分析", response.assistantMessage.getString("reasoning_content"))
            assertEquals(2, requests.size)
            assertEquals(true, requests[0].getBoolean("stream"))
            assertEquals(false, requests[1].getBoolean("stream"))
            assertEquals(12, events.filterIsInstance<ProviderEvent.Usage>().single().usage.contextTokens)
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun compatibilityRetryKeepsToolsWhenOnlyToolChoiceIsRejected() {
        val requests = mutableListOf<JSONObject>()
        val attempts = AtomicInteger()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.executor = Executors.newSingleThreadExecutor()
        server.createContext("/chat/completions") { exchange ->
            val request = JSONObject(exchange.requestBody.use { it.readBytes().toString(Charsets.UTF_8) })
            synchronized(requests) { requests += request }
            if (attempts.getAndIncrement() == 0) {
                val error = "{\"error\":{\"message\":\"tool_choice is not supported\"}}"
                exchange.sendResponseHeaders(400, error.toByteArray().size.toLong())
                exchange.responseBody.use { it.write(error.toByteArray()) }
            } else {
                val body = sseChunk(JSONObject().put("content", "ok"), finishReason = "stop") +
                    "data: [DONE]\n\n"
                exchange.responseHeaders.add("Content-Type", "text/event-stream")
                exchange.sendResponseHeaders(200, body.toByteArray().size.toLong())
                exchange.responseBody.use { it.write(body.toByteArray()) }
            }
        }
        server.start()
        try {
            val tool = JSONObject()
                .put("type", "function")
                .put(
                    "function",
                    JSONObject()
                        .put("name", "get_current_context")
                        .put("parameters", JSONObject().put("type", "object").put("properties", JSONObject())),
                )
            OpenAiChatCompletionsProvider.complete(
                request = providerRequest("http://127.0.0.1:${server.address.port}").copy(
                    tools = JSONArray().put(tool),
                ),
                runController = AgentRunController(),
            )
            assertEquals(2, requests.size)
            assertEquals(1, requests[1].getJSONArray("tools").length())
            assertTrue(!requests[1].has("tool_choice"))
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun emptyToolCatalogOmitsToolsAndToolChoice() {
        val requestBody = AtomicReference<String>()
        val body = buildString {
            append(sseChunk(JSONObject().put("content", "ok"), finishReason = "stop"))
            append("data: [DONE]\n\n")
        }

        withSseServer(body, onRequest = requestBody::set) { baseUrl ->
            OpenAiChatCompletionsProvider.complete(
                providerRequest(baseUrl).copy(tools = JSONArray()),
                AgentRunController(),
            )
        }

        val request = JSONObject(requestBody.get())
        assertTrue(!request.has("tools"))
        assertTrue(!request.has("tool_choice"))
    }

    @Test
    fun rejectedToolCatalogRetriesOnceInPlainTextMode() {
        val requests = mutableListOf<JSONObject>()
        val attempts = AtomicInteger()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.executor = Executors.newSingleThreadExecutor()
        server.createContext("/chat/completions") { exchange ->
            val request = JSONObject(exchange.requestBody.use { it.readBytes().toString(Charsets.UTF_8) })
            synchronized(requests) { requests += request }
            if (attempts.getAndIncrement() < 2) {
                val error = "{\"error\":{\"type\":\"invalid_request_error\",\"message\":\"tools are not supported\"}}"
                exchange.responseHeaders.add("Content-Type", "application/json")
                exchange.sendResponseHeaders(400, error.toByteArray().size.toLong())
                exchange.responseBody.use { it.write(error.toByteArray()) }
            } else {
                val body = sseChunk(JSONObject().put("content", "ok"), finishReason = "stop") +
                    "data: [DONE]\n\n"
                exchange.responseHeaders.add("Content-Type", "text/event-stream")
                exchange.sendResponseHeaders(200, body.toByteArray().size.toLong())
                exchange.responseBody.use { it.write(body.toByteArray()) }
            }
        }
        server.start()
        try {
            val tool = JSONObject()
                .put("type", "function")
                .put(
                    "function",
                    JSONObject()
                        .put("name", "get_current_context")
                        .put("parameters", JSONObject().put("type", "object").put("properties", JSONObject())),
                )
            val response = OpenAiChatCompletionsProvider.complete(
                providerRequest("http://127.0.0.1:${server.address.port}").copy(
                    tools = JSONArray().put(tool),
                ),
                AgentRunController(),
            )

            assertEquals("ok", response.assistantMessage.getString("content"))
            assertEquals(3, requests.size)
            assertTrue(requests[1].has("tools"))
            assertTrue(!requests[2].has("tools"))
            assertTrue(!requests[2].has("tool_choice"))
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun nonToolHttp400NeverSilentlyDropsToolsOrMasksTheConfigurationError() {
        val requests = mutableListOf<JSONObject>()
        val attempts = AtomicInteger()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.executor = Executors.newSingleThreadExecutor()
        server.createContext("/chat/completions") { exchange ->
            val request = JSONObject(exchange.requestBody.use { it.readBytes().toString(Charsets.UTF_8) })
            synchronized(requests) { requests += request }
            val message = if (attempts.getAndIncrement() == 0) {
                "reasoning_effort is not supported"
            } else {
                "image detail is invalid"
            }
            val body = "{\"error\":{\"message\":\"$message\"}}"
            exchange.responseHeaders.add("Content-Type", "application/json")
            exchange.sendResponseHeaders(400, body.toByteArray().size.toLong())
            exchange.responseBody.use { it.write(body.toByteArray()) }
        }
        server.start()
        try {
            val tool = JSONObject().put("type", "function").put(
                "function",
                JSONObject().put("name", "device_info").put("parameters", JSONObject().put("type", "object")),
            )
            val failure = runCatching {
                OpenAiChatCompletionsProvider.complete(
                    providerRequest("http://127.0.0.1:${server.address.port}").copy(
                        tools = JSONArray().put(tool),
                    ),
                    AgentRunController(),
                )
            }.exceptionOrNull()

            assertNotNull(failure)
            assertEquals(2, requests.size)
            assertTrue(requests.all { it.getJSONArray("tools").length() == 1 })
            assertTrue(failure?.message.orEmpty().contains("图片输入格式不受支持"))
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun thinkingStreamsBeforeDoneAndClosesBeforeTheUsageTail() {
        val firstDelta = CountDownLatch(1)
        val textEnded = CountDownLatch(1)
        val endedBeforeTail = AtomicBoolean(false)
        withSseServer(
            body = "",
            writeBody = { output ->
                output.write(sseChunk(JSONObject().put("reasoning_content", "先分析，")).toByteArray())
                output.flush()
                check(firstDelta.await(5, TimeUnit.SECONDS))
                output.write(sseChunk(
                    JSONObject().put("reasoning_content", "再回答。").put("content", "最终答案"),
                    finishReason = "stop",
                ).toByteArray())
                output.flush()
                endedBeforeTail.set(textEnded.await(5, TimeUnit.SECONDS))
                check(endedBeforeTail.get())
                output.write((usageChunk(JSONObject().put("total_tokens", 18)) + "data: [DONE]\n\n").toByteArray())
            },
        ) { baseUrl ->
            val events = mutableListOf<ProviderEvent>()
            val response = OpenAiChatCompletionsProvider.complete(providerRequest(baseUrl), AgentRunController()) { event ->
                events += event
                if (event is ProviderEvent.BlockDelta && event.kind == AssistantBlockKind.THINKING) {
                    firstDelta.countDown()
                }
                if (event is ProviderEvent.BlockEnd && event.kind == AssistantBlockKind.TEXT) {
                    textEnded.countDown()
                }
            }

            assertEquals("先分析，再回答。", response.assistantMessage.getString("reasoning_content"))
            assertTrue(endedBeforeTail.get())
            assertEquals("最终答案", response.assistantMessage.getString("content"))
            assertEquals(listOf("先分析，", "再回答。"), events.filterIsInstance<ProviderEvent.BlockDelta>()
                .filter { it.kind == AssistantBlockKind.THINKING }.map { it.delta })
            assertEquals(listOf(AssistantBlockKind.THINKING, AssistantBlockKind.TEXT),
                events.filterIsInstance<ProviderEvent.BlockEnd>().map { it.kind })
            assertEquals(18, events.filterIsInstance<ProviderEvent.Usage>().single().usage.contextTokens)
        }
    }

    @Test
    fun reasoningAliasesAndStructuredDetailsDisplayOnceWithoutOpaqueFields() {
        val body = buildString {
            append(sseChunk(JSONObject().put("reasoning_content", "第一段")
                .put("reasoning", "第一段").put("reasoning_details", JSONArray().put(
                    JSONObject().put("type", "reasoning.text").put("text", "第一段"),
                ))))
            append(sseChunk(JSONObject().put("reasoning_content", JSONObject.NULL).put("reasoning", "第二段")))
            append(sseChunk(JSONObject().put("reasoning_content", "").put("reasoning", JSONObject.NULL)
                .put("reasoning_details", JSONArray()
                    .put(JSONObject().put("type", "reasoning.text").put("text", "第三段").put("signature", "opaque-signature"))
                    .put(JSONObject().put("type", "reasoning.encrypted").put("data", "opaque-data"))
                    .put(JSONObject().put("type", "reasoning.summary").put("summary", "摘要")))))
            append(sseChunk(JSONObject().put("content", "答案"), finishReason = "stop"))
            append("data: [DONE]\n\n")
        }
        withSseServer(body) { baseUrl ->
            val events = mutableListOf<ProviderEvent>()
            val response = OpenAiChatCompletionsProvider.complete(providerRequest(baseUrl), AgentRunController(), events::add)

            assertEquals("第一段第二段第三段摘要", response.assistantMessage.getString("reasoning_content"))
            assertEquals(listOf("第一段", "第二段", "第三段摘要"), events.filterIsInstance<ProviderEvent.BlockDelta>()
                .filter { it.kind == AssistantBlockKind.THINKING }.map { it.delta })
            assertEquals("第一段第二段第三段摘要", events.filterIsInstance<ProviderEvent.BlockEnd>()
                .single { it.kind == AssistantBlockKind.THINKING }.content)
        }
    }

    @Test
    fun multilineDataFramesPreserveThinkingAndText() {
        val payload = JSONObject().put("choices", JSONArray().put(JSONObject().put("delta", JSONObject()
            .put("reasoning_content", "分析\n继续").put("content", "答案")))).toString(2)
        val body = ": keepalive\r\n\r\n" +
            payload.lines().joinToString("\r\n") { "data: $it" } + "\r\n\r\ndata: [DONE]\r\n\r\n"
        withSseServer(body) { baseUrl ->
            val response = OpenAiChatCompletionsProvider.complete(providerRequest(baseUrl), AgentRunController())
            assertEquals("分析\n继续", response.assistantMessage.getString("reasoning_content"))
            assertEquals("答案", response.assistantMessage.getString("content"))
        }
    }

    @Test
    fun completeParsesTextDeltasWithDoneSentinel() {
        val body = buildString {
            append(sseChunk(JSONObject().put("content", "Hel")))
            append(sseChunk(JSONObject().put("content", "lo"), finishReason = "stop"))
            append("data: [DONE]\n\n")
        }

        withSseServer(body) { baseUrl ->
            val events = mutableListOf<ProviderEvent>()
            val response = OpenAiChatCompletionsProvider.complete(
                request = providerRequest(baseUrl),
                runController = AgentRunController(),
                onEvent = events::add
            )

            assertEquals("Hello", response.assistantMessage.getString("content"))
            assertEquals(
                "Hello",
                events.filterIsInstance<ProviderEvent.BlockDelta>()
                    .filter { it.kind == AssistantBlockKind.TEXT }
                    .joinToString("") { it.delta }
            )
        }
    }

    @Test
    fun completeSplitsVisibleBlocksWhenDeltaTypeChanges() {
        val body = buildString {
            append(sseChunk(JSONObject().put("reasoning_content", "先分析")))
            append(sseChunk(JSONObject().put("content", "先说明")))
            append(sseChunk(JSONObject().put("reasoning_content", "再确认")))
            append(sseChunk(JSONObject().put("content", "最终回答"), finishReason = "stop"))
            append("data: [DONE]\n\n")
        }

        withSseServer(body) { baseUrl ->
            val events = mutableListOf<ProviderEvent>()
            OpenAiChatCompletionsProvider.complete(
                request = providerRequest(baseUrl),
                runController = AgentRunController(),
                onEvent = events::add,
            )

            assertEquals(
                listOf(
                    "start:THINKING:0",
                    "delta:THINKING:0:先分析",
                    "end:THINKING:0",
                    "start:TEXT:1",
                    "delta:TEXT:1:先说明",
                    "end:TEXT:1",
                    "start:THINKING:2",
                    "delta:THINKING:2:再确认",
                    "end:THINKING:2",
                    "start:TEXT:3",
                    "delta:TEXT:3:最终回答",
                    "end:TEXT:3",
                ),
                events.mapNotNull { event ->
                    when (event) {
                        is ProviderEvent.BlockStart -> "start:${event.kind}:${event.index}"
                        is ProviderEvent.BlockDelta -> "delta:${event.kind}:${event.index}:${event.delta}"
                        is ProviderEvent.BlockEnd -> "end:${event.kind}:${event.index}"
                        else -> null
                    }
                },
            )
        }
    }

    @Test
    fun completeAcceptsFinishReasonWhenServerClosesWithoutDone() {
        val usage = JSONObject()
            .put("prompt_tokens", 10)
            .put("completion_tokens", 2)
            .put("total_tokens", 12)
        val body = buildString {
            append(sseChunk(JSONObject().put("content", "完成")))
            append(sseChunk(null, finishReason = "stop"))
            append(usageChunk(usage))
        }

        withSseServer(body) { baseUrl ->
            val events = mutableListOf<ProviderEvent>()
            val response = OpenAiChatCompletionsProvider.complete(
                request = providerRequest(baseUrl),
                runController = AgentRunController(),
                onEvent = events::add
            )

            assertEquals("完成", response.assistantMessage.getString("content"))
            assertEquals(
                12,
                events.filterIsInstance<ProviderEvent.Usage>().single().usage.contextTokens
            )
        }
    }

    @Test
    fun completeRejectsOpenRouterMidStreamError() {
        val body = buildString {
            append(sseChunk(JSONObject().put("content", "部分内容")))
            append(
                sseErrorChunk(
                    code = 502,
                    message = "Provider disconnected unexpectedly",
                    errorType = "provider_unavailable",
                )
            )
        }

        withSseServer(body) { baseUrl ->
            val thrown = runCatching {
                OpenAiChatCompletionsProvider.complete(
                    request = providerRequest(baseUrl) {
                        it.copy(providerSourceType = "openrouter")
                    },
                    runController = AgentRunController()
                )
            }.exceptionOrNull()

            assertNotNull(thrown)
            assertTrue(thrown is IllegalStateException)
            assertTrue(thrown?.message.orEmpty().contains("Provider disconnected unexpectedly"))
            assertTrue(thrown?.message.orEmpty().contains("provider_unavailable"))
        }
    }

    @Test
    fun completeDoesNotRequestDeprecatedOpenRouterUsageOption() {
        val requestBody = AtomicReference<String>()
        val body = buildString {
            append(": OPENROUTER PROCESSING\n\n")
            append(sseChunk(JSONObject().put("content", "ok"), finishReason = "stop"))
            append("data: [DONE]\n\n")
        }

        withSseServer(body, onRequest = { requestBody.set(it) }) { baseUrl ->
            OpenAiChatCompletionsProvider.complete(
                request = providerRequest(baseUrl) {
                    it.copy(providerSourceType = "openrouter")
                },
                runController = AgentRunController(),
            )

            assertTrue(!JSONObject(requestBody.get()).has("stream_options"))
        }
    }

    @Test
    fun requestMergesSystemMessagesAtTheBeginningForStrictChatTemplates() {
        val requestBody = AtomicReference<String>()
        val body = buildString {
            append(sseChunk(JSONObject().put("content", "ok"), finishReason = "stop"))
            append("data: [DONE]\n\n")
        }

        withSseServer(body, onRequest = requestBody::set) { baseUrl ->
            val request = providerRequest(baseUrl).copy(
                messages = JSONArray()
                    .put(JSONObject().put("role", "system").put("content", "基础约束"))
                    .put(JSONObject().put("role", "user").put("content", "旧问题"))
                    .put(JSONObject().put("role", "system").put("content", "动态上下文"))
                    .put(JSONObject().put("role", "assistant").put("content", "旧回答"))
                    .put(JSONObject().put("role", "user").put("content", "当前问题").put("_nexo_gemini_steps", "private").put("_nexo_assistant_screen_context", "private")),
            )

            OpenAiChatCompletionsProvider.complete(request, AgentRunController())
        }

        val sent = JSONObject(requestBody.get()).getJSONArray("messages")
        assertEquals(listOf("system", "user", "assistant", "user"), sent.roles())
        assertEquals("基础约束\n\n动态上下文", sent.getJSONObject(0).getString("content"))
        assertEquals(setOf("role", "content"), sent.getJSONObject(3).keys().asSequence().toSet())
    }

    @Test
    fun completeAccumulatesChunkedToolCalls() {
        val body = buildString {
            append(sseChunk(JSONObject().put("reasoning_content", "需要调用工具。")))
            append(
                sseChunk(
                    JSONObject().put(
                        "tool_calls",
                        JSONArray().put(
                            JSONObject()
                                .put("index", 0)
                                .put("id", "call_1")
                                .put("type", "function")
                                .put(
                                    "function",
                                    JSONObject()
                                        .put("name", "term")
                                        .put("arguments", "{\"a\"")
                                )
                        )
                    )
                )
            )
            append(
                sseChunk(
                    JSONObject().put(
                        "tool_calls",
                        JSONArray().put(
                            JSONObject()
                                .put("index", 0)
                                .put(
                                    "function",
                                    JSONObject()
                                        .put("name", "inal")
                                        .put("arguments", ":1}")
                                )
                        )
                    ),
                    finishReason = "tool_calls"
                )
            )
            append("data: [DONE]\n\n")
        }

        withSseServer(body) { baseUrl ->
            val events = mutableListOf<ProviderEvent>()
            val response = OpenAiChatCompletionsProvider.complete(
                request = providerRequest(baseUrl),
                runController = AgentRunController(),
                onEvent = events::add
            )

            val toolCall = response.assistantMessage
                .getJSONArray("tool_calls")
                .getJSONObject(0)
            assertEquals("call_1", toolCall.getString("id"))
            assertEquals("terminal", toolCall.getJSONObject("function").getString("name"))
            assertEquals("{\"a\":1}", toolCall.getJSONObject("function").getString("arguments"))
            assertEquals("需要调用工具。", response.assistantMessage.getString("reasoning_content"))
            assertEquals(
                "需要调用工具。",
                events.filterIsInstance<ProviderEvent.BlockDelta>()
                    .filter { it.kind == AssistantBlockKind.THINKING }
                    .joinToString("") { it.delta }
            )
            assertEquals(2, events.filterIsInstance<ProviderEvent.BlockDelta>().count { it.kind == AssistantBlockKind.TOOL_CALL })
        }
    }

    @Test
    fun completeParsesReasoningUsageAndMergesExtraBody() {
        val usage = JSONObject()
            .put("prompt_tokens", 10)
            .put("completion_tokens", 8)
            .put("total_tokens", 18)
            .put(
                "completion_tokens_details",
                JSONObject().put("reasoning_tokens", 5)
            )
            .put(
                "prompt_tokens_details",
                JSONObject().put("cached_tokens", 3)
            )
        val body = buildString {
            append(sseChunk(JSONObject().put("reasoning_content", "先分析")))
            append(sseChunk(JSONObject().put("content", "结果"), finishReason = "stop"))
            append(usageChunk(usage))
            append("data: [DONE]\n\n")
        }

        val requestBody = AtomicReference<String>()
        withSseServer(body, onRequest = { requestBody.set(it) }) { baseUrl ->
            val events = mutableListOf<ProviderEvent>()
            val response = OpenAiChatCompletionsProvider.complete(
                request = providerRequest(
                    baseUrl = baseUrl,
                    configTransform = {
                        it.copy(
                            thinkingEnabled = true,
                            extraBodyJson = """{"enable_thinking":false,"thinking_budget":50}"""
                        )
                    }
                ),
                runController = AgentRunController(),
                onEvent = events::add
            )

            assertEquals("结果", response.assistantMessage.getString("content"))
            assertEquals("先分析", response.assistantMessage.getString("reasoning_content"))
            val parsedUsage = events.filterIsInstance<ProviderEvent.Usage>().single().usage
            assertEquals(18, parsedUsage.contextTokens)
            assertEquals(10, parsedUsage.inputTokens)
            assertEquals(8, parsedUsage.outputTokens)
            assertEquals(5, parsedUsage.reasoningTokens)
            assertEquals(3, parsedUsage.cachedTokens)

            val request = JSONObject(requestBody.get())
            assertEquals(false, request.getBoolean("enable_thinking"))
            assertEquals(50, request.getInt("thinking_budget"))
            assertTrue(
                request.getJSONObject("stream_options").getBoolean("include_usage")
            )
        }
    }

    @Test
    fun completeRejectsStreamThatEndsBeforeDone() {
        val body = sseChunk(JSONObject().put("content", "partial"))

        withSseServer(body) { baseUrl ->
            val thrown = runCatching {
                OpenAiChatCompletionsProvider.complete(
                    request = providerRequest(baseUrl),
                    runController = AgentRunController()
                )
            }.exceptionOrNull()

            assertNotNull(thrown)
            assertTrue(thrown is IllegalStateException)
            assertTrue(thrown?.message.orEmpty().contains("未正常结束"))
        }
    }

    @Test
    fun completeBuildsDeepSeekThinkingRequest() {
        val requestBody = AtomicReference<String>()
        val body = buildString {
            append(sseChunk(JSONObject().put("content", "ok"), finishReason = "stop"))
            append("data: [DONE]\n\n")
        }

        withSseServer(body, onRequest = { requestBody.set(it) }) { baseUrl ->
            OpenAiChatCompletionsProvider.complete(
                request = providerRequest(baseUrl) {
                    it.copy(
                        providerSourceType = "deepseek",
                        model = "deepseek-v4-pro",
                        thinkingEnabled = true,
                        reasoningEffort = io.github.mangi.nexo.data.model.ReasoningEffort.HIGH,
                    )
                },
                runController = AgentRunController(),
            )

            val request = JSONObject(requestBody.get())
            assertEquals("enabled", request.getJSONObject("thinking").getString("type"))
            assertEquals("high", request.getString("reasoning_effort"))
        }
    }

    @Test
    fun officialDeepSeekRequestsPreserveTheSelectedModelId() {
        val request = OpenAiChatCompletionsProvider.buildRequestJson(
            ModelConfig(
                providerId = "builtin-deepseek",
                providerSourceType = "deepseek",
                baseUrl = "https://api.deepseek.com",
                apiKey = "test-key",
                model = "deepseek-flash",
                systemPrompt = "",
            ),
            JSONArray().put(JSONObject().put("role", "user").put("content", "hi")),
            JSONArray().put(
                JSONObject()
                    .put("type", "function")
                    .put(
                        "function",
                        JSONObject()
                            .put("name", "get_current_context")
                            .put("description", "fixture")
                            .put("parameters", JSONObject().put("type", "object").put("properties", JSONObject())),
                    ),
            ),
        )
        assertEquals("deepseek-flash", request.getString("model"))
        assertEquals("get_current_context", request.getJSONArray("tools")
            .getJSONObject(0).getJSONObject("function").getString("name"))
    }

    @Test
    fun deepSeekUnknownModelReportsTheFailureWithoutSwitchingModels() {
        val requests = mutableListOf<JSONObject>()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { exchange ->
            requests += JSONObject(exchange.requestBody.use { it.readBytes().toString(Charsets.UTF_8) })
            val body = """{"error":{"code":"model_not_found","message":"unknown model"}}""".toByteArray()
            exchange.sendResponseHeaders(400, body.size.toLong())
            exchange.responseBody.use { it.write(body) }
        }
        server.start()
        try {
            // The URL contains the official hostname to exercise the previous special case,
            // while the server remains local and cannot send a real model request.
            val baseUrl = "http://127.0.0.1:${server.address.port}/api.deepseek.com"
            val failure = runCatching {
                OpenAiChatCompletionsProvider.complete(
                    providerRequest(baseUrl) { it.copy(providerSourceType = "deepseek", model = "missing-model") },
                    AgentRunController(),
                )
            }.exceptionOrNull()
            assertTrue(failure is AgentModelFailure)
            assertTrue(failure?.message.orEmpty().contains("模型名称或权限无效"))
            assertEquals(1, requests.size)
            assertEquals("missing-model", requests.single().getString("model"))
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun completeBuildsKimiPreservedThinkingRequest() {
        val requestBody = AtomicReference<String>()
        val body = buildString {
            append(sseChunk(JSONObject().put("content", "ok"), finishReason = "stop"))
            append("data: [DONE]\n\n")
        }

        withSseServer(body, onRequest = { requestBody.set(it) }) { baseUrl ->
            OpenAiChatCompletionsProvider.complete(
                request = providerRequest(baseUrl) {
                    it.copy(
                        providerSourceType = "moonshot",
                        model = "kimi-k2.6",
                        thinkingEnabled = true,
                    )
                },
                runController = AgentRunController(),
            )

            val thinking = JSONObject(requestBody.get()).getJSONObject("thinking")
            assertEquals("enabled", thinking.getString("type"))
            assertEquals("all", thinking.getString("keep"))
        }
    }

    private fun providerRequest(
        baseUrl: String,
        configTransform: (ModelConfig) -> ModelConfig = { it }
    ): ProviderRequest =
        ProviderRequest(
            config = configTransform(
                ModelConfig(
                    providerSourceType = "custom",
                    baseUrl = baseUrl,
                    apiKey = "test-key",
                    model = "test-model",
                    systemPrompt = "",
                    terminalTools = true
                )
            ),
            messages = JSONArray().put(JSONObject().put("role", "user").put("content", "hi")),
            tools = JSONArray()
        )

    private fun sseChunk(delta: JSONObject?, finishReason: String? = null): String {
        val choice = JSONObject()
            .put("delta", delta ?: JSONObject.NULL)
            .put("finish_reason", finishReason ?: JSONObject.NULL)
        return "data: ${JSONObject().put("choices", JSONArray().put(choice))}\n\n"
    }

    private fun usageChunk(usage: JSONObject): String =
        "data: ${JSONObject().put("choices", JSONArray()).put("usage", usage)}\n\n"

    private fun sseErrorChunk(
        code: Int,
        message: String,
        errorType: String,
    ): String =
        "data: ${JSONObject()
            .put("error", JSONObject()
                .put("code", code)
                .put("message", message)
                .put("metadata", JSONObject().put("error_type", errorType)))
            .put("choices", JSONArray().put(
                JSONObject()
                    .put("delta", JSONObject().put("content", ""))
                    .put("finish_reason", "error")
            ))}\n\n"

    private fun withSseServer(
        body: String,
        onRequest: (String) -> Unit = {},
        writeBody: ((OutputStream) -> Unit)? = null,
        block: (String) -> Unit
    ) {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val executor = Executors.newSingleThreadExecutor()
        server.executor = executor
        server.createContext("/chat/completions") { exchange ->
            onRequest(exchange.requestBody.use { input ->
                input.readBytes().toString(Charsets.UTF_8)
            })
            val bytes = body.toByteArray(Charsets.UTF_8)
            exchange.responseHeaders.add("Content-Type", "text/event-stream")
            exchange.sendResponseHeaders(200, if (writeBody == null) bytes.size.toLong() else 0)
            exchange.responseBody.use { output ->
                if (writeBody == null) output.write(bytes) else writeBody(output)
            }
        }
        server.start()
        try {
            block("http://127.0.0.1:${server.address.port}")
        } finally {
            server.stop(0)
            executor.shutdownNow()
        }
    }

    private fun JSONArray.roles(): List<String> =
        (0 until length()).map { index -> getJSONObject(index).getString("role") }
}
