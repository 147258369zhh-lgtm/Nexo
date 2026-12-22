package io.github.mangi.nexo.agent.cli

import io.github.mangi.nexo.agent.capability.UnifiedCapabilityBusRegistry
import io.github.mangi.nexo.agent.model.AgentConversationCodec
import io.github.zhh_lgtm.nexo.approval.RunSessionApprovalGrants
import io.github.mangi.nexo.agent.model.ModelConfig
import io.github.zhh_lgtm.nexo.voice.pcmToWav
import io.github.zhh_lgtm.nexo.approval.AgentPermissionMode
import io.github.zhh_lgtm.nexo.kernel.api.CapabilityAuthMode
import io.github.zhh_lgtm.nexo.kernel.api.CapabilityBusKind
import io.github.zhh_lgtm.nexo.kernel.api.CliBridgeCommand
import io.github.zhh_lgtm.nexo.kernel.api.CliBridgeHandler
import io.github.zhh_lgtm.nexo.kernel.api.CliBridgeRequest
import io.github.zhh_lgtm.nexo.kernel.api.CliBridgeResponse
import io.github.zhh_lgtm.nexo.kernel.api.EffectClass
import io.github.zhh_lgtm.nexo.kernel.api.PendingApprovalItem
import io.github.zhh_lgtm.nexo.kernel.api.PolicyOrigin
import io.github.zhh_lgtm.nexo.kernel.api.UnifiedCapabilityRegistration
import io.github.zhh_lgtm.nexo.memory.MemoryGraphEdge
import io.github.zhh_lgtm.nexo.memory.MemoryGraphNode
import io.github.zhh_lgtm.nexo.memory.MemoryGraphNodeKind
import io.github.zhh_lgtm.nexo.memory.MemoryGraphSnapshot
import java.net.HttpURLConnection
import java.net.Socket
import java.net.URI
import kotlinx.coroutines.delay
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonPrimitive
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class NexoCliSuperpowersAndProxyTest {

    private data class RawHttpReply(
        val status: Int,
        val contentType: String,
        val exitHeader: Int?,
        val body: String,
    )

    private fun httpRequest(
        method: String,
        url: String,
        token: String?,
        body: String? = null,
        extraHeaders: Map<String, String> = emptyMap(),
        readTimeoutMs: Int = 5_000,
    ): RawHttpReply {
        val conn = URI(url).toURL().openConnection() as HttpURLConnection
        conn.requestMethod = method
        conn.connectTimeout = 5_000
        conn.readTimeout = readTimeoutMs
        if (token != null) conn.setRequestProperty("Authorization", "Bearer $token")
        extraHeaders.forEach { (k, v) -> conn.setRequestProperty(k, v) }
        if (body != null) {
            conn.doOutput = true
            conn.setRequestProperty("Content-Type", "application/json")
            conn.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
        }
        val status = conn.responseCode
        val contentType = conn.contentType.orEmpty()
        val exitHeader = conn.getHeaderField("X-Nexo-Exit-Code")?.toIntOrNull()
        val stream = if (status in 200..299) conn.inputStream else conn.errorStream
        val text = stream.bufferedReader(Charsets.UTF_8).use { it.readText() }
        conn.disconnect()
        return RawHttpReply(status, contentType, exitHeader, text)
    }

    private fun invokeCli(baseUrl: String, token: String, payload: JSONObject): RawHttpReply =
        httpRequest("POST", "$baseUrl/v1/invoke", token, payload.toString())

    @Test
    fun superpowersRoundTripAcrossLlmEmbedSpeechVisionBusMcpDeviceClipboardShareMemoryScheduleAndBrowser() {
        val registry = NexoCliBridgeRegistryImpl()
        var capturedLlmReq: CliLlmCompletionRequest? = null
        registry.register(
            LlmCliBridgeHandler(
                userMessage = AgentConversationCodec::userTextMessage,
                completer = { req ->
                    capturedLlmReq = req
                    CliLlmCompletionResult(
                        model = req.modelId ?: "qwen-local",
                        providerId = "nexo-local-model-runtime-gguf",
                        isLocal = req.localOnly,
                        content = "summary-ok",
                        promptTokens = 12,
                        completionTokens = 4,
                    )
                },
                modelLister = { localOnly ->
                    listOf(CliModelDescriptor("qwen3-4b", "Qwen3 4B", "local", isLocal = true)).filter { !localOnly || it.isLocal }
                },
            ),
        )
        registry.register(
            EmbedCliBridgeHandler(embedder = { text, localOnly, _ ->
                CliEmbeddingResult("local:gemma-emb", floatArrayOf(0.25f, -0.5f, text.length.toFloat()), localOnly)
            }),
        )
        registry.register(
            SpeechCliBridgeHandler(
                asrRunner = { path, mode, _ -> JSONObject().put("mode", mode).put("audio_path", path).put("text", "你好世界") },
                ttsRunner = { text, out, voice, _, _, _ -> JSONObject().put("path", out).put("text", text).put("voice", voice ?: "default") },
            ),
        )
        registry.register(
            VisionCliBridgeHandler(
                ocrRunner = { path, _, _ -> JSONObject().put("backend", "cloud:deepseek").put("image_path", path).put("text", "Invoice #42") },
                askRunner = { path, prompt, _, _ -> JSONObject().put("model", "vision-1").put("image_path", path).put("content", "ans:$prompt") },
            ),
        )
        val busRegs = listOf(
            UnifiedCapabilityRegistration(
                registrationId = "cloud_drive:115",
                kind = CapabilityBusKind.CLOUD_DRIVE,
                displayName = "115 云盘",
                namespace = "cloud_drive",
                authMode = CapabilityAuthMode.CLOUD_TOKEN,
                enabled = true,
                credentialConfigured = true,
                healthStatus = UnifiedCapabilityRegistration.HEALTH_READY,
                toolIds = listOf("drive_status", "drive_list_folder"),
                endpointSummary = "https://proapi.115.com",
            ),
        )
        registry.register(
            BusCliBridgeHandler(
                registrationsProvider = { busRegs },
                encodeList = UnifiedCapabilityBusRegistry.Companion::listToJson,
                callExecutor = { regId, tool, args, _ ->
                    JSONObject().put("ok", true).put("registration_id", regId).put("tool", tool).put("echo", args.optString("folder_id"))
                },
            ),
        )
        val baseMcp = object : CliBridgeHandler {
            override val namespace: String = "mcp"
            override fun commands(): List<CliBridgeCommand> = listOf(
                CliBridgeCommand("mcp", "list", "List MCP servers", EffectClass.READ),
            )
            override suspend fun handle(request: CliBridgeRequest): CliBridgeResponse =
                CliBridgeResponse.ok("""{"servers":["fs"]}""")
        }
        registry.register(
            McpWithCallCliBridgeHandler(baseMcp) { serverId, tool, args ->
                JSONObject().put("srv", serverId).put("tool", tool).put("path", args.optString("path"))
            },
        )
        registry.register(
            DeviceCliBridgeHandler(
                statusProvider = { JSONObject().put("model", "PHY110").put("battery_percent", 88) },
                networkProvider = { JSONObject().put("connected", true).put("transports", JSONArray(listOf("wifi"))) },
                batteryProvider = { JSONObject().put("percent", 88).put("charging", true) },
            ),
        )
        var clipValue = "secret-token-clip"
        registry.register(
            ClipboardCliBridgeHandler(
                reader = { clipValue },
                writer = { text -> clipValue = text; true },
            ),
        )
        registry.register(
            ShareCliBridgeHandler(shareExecutor = { target, label, intent, _ ->
                JSONObject().put("kind", "file").put("handle_id", "workspace_file:abc").put("label", label ?: target).put("shared_via_intent", intent)
            }),
        )
        registry.register(
            MemoryCliBridgeHandler(
                reader = { q, _ -> JSONObject().put("query", q).put("content", "hit") },
                appender = { input -> JSONObject().put("ok", true).put("topic", input.topic).put("domain", input.domain).put("tags", JSONArray(input.tags)) },
                loadGraph = {
                    MemoryGraphSnapshot(
                        listOf(
                            MemoryGraphNode("a", "typst", MemoryGraphNodeKind.ENTITY),
                            MemoryGraphNode("b", "typesetting", MemoryGraphNodeKind.ENTITY),
                            MemoryGraphNode("c", "unrelated", MemoryGraphNodeKind.ENTITY),
                        ),
                        listOf(MemoryGraphEdge("e", "a", "b", "tag")),
                    )
                },
            ),
        )
        registry.register(
            ScheduleCliBridgeHandler(lister = { _ ->
                JSONArray().put(JSONObject().put("schedule_id", "sch-1").put("title", "Morning Brief").put("paused", false))
            }),
        )
        val capturedBrowserCalls = mutableListOf<JSONObject>()
        registry.register(
            BrowserCliBridgeHandler(executor = { _, args, _ ->
                capturedBrowserCalls += args
                JSONObject().put("ok", true).put("forwarded_action", args.getString("action")).toString()
            }),
        )

        val server = NexoCliBridgeServer(
            protectedPackagesProvider = { emptySet() },
            registry = registry,
            permissionModeProvider = { AgentPermissionMode.FULL_ACCESS },
            approvalRecorder = { _, d -> "apr-${d.redLine?.wireValue ?: "std"}" },
        )
        try {
            val base = server.start()
            val tok = server.defaultToken

            // 1. llm complete with stdin + --local + --system + --max-tokens
            val llmRes = invokeCli(
                base,
                tok,
                JSONObject().put("namespace", "llm").put("action", "complete")
                    .put("args", JSONObject().put("local", "true").put("system", "Be brief").put("max-tokens", "256").put("stdin", "Doc body"))
                    .put("positional", JSONArray(listOf("Summarize"))),
            )
            assertEquals(200, llmRes.status)
            assertEquals("summary-ok", JSONObject(llmRes.body).getJSONObject("data").getString("content"))
            assertTrue(capturedLlmReq!!.localOnly)
            assertEquals(256, capturedLlmReq!!.maxTokens)
            assertEquals(2, capturedLlmReq!!.messages.length())

            // 2. embed
            val embRes = invokeCli(
                base,
                tok,
                JSONObject().put("namespace", "embed").put("action", "text")
                    .put("args", JSONObject().put("local", "true"))
                    .put("positional", JSONArray(listOf("hello world"))),
            )
            assertEquals(200, embRes.status)
            assertEquals(3, JSONObject(embRes.body).getJSONObject("data").getInt("dimensions"))

            // 3. speech asr & tts
            val asrRes = invokeCli(
                base,
                tok,
                JSONObject().put("namespace", "speech").put("action", "asr")
                    .put("args", JSONObject().put("local", "true"))
                    .put("positional", JSONArray(listOf("/workspace/a.wav"))),
            )
            assertEquals(200, asrRes.status)
            assertEquals("你好世界", JSONObject(asrRes.body).getJSONObject("data").getString("text"))

            val ttsRes = invokeCli(
                base,
                tok,
                JSONObject().put("namespace", "speech").put("action", "tts")
                    .put("args", JSONObject().put("out", "/workspace/out.wav").put("voice", "zh-female"))
                    .put("positional", JSONArray(listOf("测试语音"))),
            )
            assertEquals(200, ttsRes.status)
            assertEquals("/workspace/out.wav", JSONObject(ttsRes.body).getJSONObject("data").getString("path"))

            // 4. vision ocr & ask
            val ocrRes = invokeCli(
                base,
                tok,
                JSONObject().put("namespace", "vision").put("action", "ocr")
                    .put("positional", JSONArray(listOf("/workspace/invoice.png"))),
            )
            assertEquals(200, ocrRes.status)
            assertEquals("Invoice #42", JSONObject(ocrRes.body).getJSONObject("data").getString("text"))

            val askRes = invokeCli(
                base,
                tok,
                JSONObject().put("namespace", "vision").put("action", "ask")
                    .put("positional", JSONArray(listOf("/workspace/invoice.png", "What total?"))),
            )
            assertEquals(200, askRes.status)
            assertEquals("ans:What total?", JSONObject(askRes.body).getJSONObject("data").getString("content"))

            // 5. bus list & bus call + RL3 protection on mail_send even in FULL_ACCESS
            val busCall = invokeCli(
                base,
                tok,
                JSONObject().put("namespace", "bus").put("action", "call")
                    .put("args", JSONObject().put("args", """{"folder_id":"0"}"""))
                    .put("positional", JSONArray(listOf("cloud_drive:115", "drive_list_folder"))),
            )
            assertEquals(200, busCall.status)
            assertEquals("0", JSONObject(busCall.body).getJSONObject("data").getString("echo"))

            val mailSendBlocked = invokeCli(
                base,
                tok,
                JSONObject().put("namespace", "bus").put("action", "call")
                    .put("args", JSONObject().put("args", """{"to":"a@b.com","subject":"hi","body":"yo"}"""))
                    .put("positional", JSONArray(listOf("mail:gmail", "mail_send"))),
            )
            assertEquals(202, mailSendBlocked.status)
            assertEquals(42, mailSendBlocked.exitHeader)
            assertEquals("unsolicited_social_message", JSONObject(mailSendBlocked.body).getString("red_line"))

            // 6. mcp list + mcp call
            val mcpCall = invokeCli(
                base,
                tok,
                JSONObject().put("namespace", "mcp").put("action", "call")
                    .put("args", JSONObject().put("args", """{"path":"/workspace"}"""))
                    .put("positional", JSONArray(listOf("filesystem", "list_dir"))),
            )
            assertEquals(200, mcpCall.status)
            assertEquals("filesystem", JSONObject(mcpCall.body).getJSONObject("data").getString("server_id"))

            // 7. device status / network / battery
            assertEquals("PHY110", JSONObject(invokeCli(base, tok, JSONObject().put("namespace", "device").put("action", "status")).body).getJSONObject("data").getString("model"))
            assertTrue(JSONObject(invokeCli(base, tok, JSONObject().put("namespace", "device").put("action", "network")).body).getJSONObject("data").getBoolean("connected"))
            assertEquals(88, JSONObject(invokeCli(base, tok, JSONObject().put("namespace", "device").put("action", "battery")).body).getJSONObject("data").getInt("percent"))

            // 8. share, memory append/graph, schedule list
            val shareRes = invokeCli(
                base,
                tok,
                JSONObject().put("namespace", "share").put("action", "send")
                    .put("args", JSONObject().put("label", "report.pdf"))
                    .put("positional", JSONArray(listOf("/workspace/report.pdf"))),
            )
            assertEquals(200, shareRes.status)
            assertEquals("workspace_file:abc", JSONObject(shareRes.body).getJSONObject("data").getString("handle_id"))

            val memAppend = invokeCli(
                base,
                tok,
                JSONObject().put("namespace", "memory").put("action", "append")
                    .put("args", JSONObject().put("domain", "work").put("tags", "typst,linux"))
                    .put("positional", JSONArray(listOf("Use Typst for crisp PDFs"))),
            )
            assertEquals(200, memAppend.status)
            assertEquals("work", JSONObject(memAppend.body).getJSONObject("data").getString("domain"))

            val memGraph = invokeCli(
                base,
                tok,
                JSONObject().put("namespace", "memory").put("action", "graph").put("positional", JSONArray(listOf("typst"))),
            )
            assertEquals(200, memGraph.status)
            assertEquals(2, JSONObject(memGraph.body).getJSONObject("data").getInt("node_count"))

            val schedRes = invokeCli(base, tok, JSONObject().put("namespace", "schedule").put("action", "list"))
            assertEquals(200, schedRes.status)
            assertEquals(1, JSONObject(schedRes.body).getJSONObject("data").getInt("count"))

            // 9. expanded browser subcommands
            val browserActions = listOf(
                JSONObject().put("namespace", "browser").put("action", "click").put("positional", JSONArray(listOf("e12"))).put("args", JSONObject().put("trusted", "true")) to "click",
                JSONObject().put("namespace", "browser").put("action", "type").put("positional", JSONArray(listOf("#search", "nexo"))).put("args", JSONObject().put("submit", "true")) to "type",
                JSONObject().put("namespace", "browser").put("action", "scroll").put("positional", JSONArray(listOf("down", "600"))) to "scroll",
                JSONObject().put("namespace", "browser").put("action", "screenshot").put("args", JSONObject().put("annotate", "true").put("full_page", "true")) to "screenshot",
                JSONObject().put("namespace", "browser").put("action", "readable") to "get_readable",
                JSONObject().put("namespace", "browser").put("action", "text").put("args", JSONObject().put("selector", "main")) to "get_text",
                JSONObject().put("namespace", "browser").put("action", "console").put("args", JSONObject().put("errors_only", "true")) to "get_console",
                JSONObject().put("namespace", "browser").put("action", "network").put("args", JSONObject().put("include_bodies", "true")) to "get_network",
                JSONObject().put("namespace", "browser").put("action", "wait").put("positional", JSONArray(listOf(".loaded"))).put("args", JSONObject().put("state", "visible")) to "wait_for_selector",
                JSONObject().put("namespace", "browser").put("action", "close").put("positional", JSONArray(listOf("tab_2"))) to "tab_close",
            )
            browserActions.forEach { (reqJson, expectedAction) ->
                val reply = invokeCli(base, tok, reqJson)
                assertEquals("Failed for $expectedAction", 200, reply.status)
                assertEquals(expectedAction, JSONObject(reply.body).getJSONObject("data").getString("forwarded_action"))
            }
            assertEquals("e12", capturedBrowserCalls.first().getString("ref"))
            assertTrue(capturedBrowserCalls.first().getBoolean("trusted"))

            // 10. clipboard get taints session for Option B RL4: subsequent bus call asks user EVEN in FULL_ACCESS!
            val scoped = server.issueScopedToken(origin = PolicyOrigin.LOCAL_USER, runId = "run-rl4-test")
            val clipRead = invokeCli(base, scoped, JSONObject().put("namespace", "clipboard").put("action", "get"))
            assertEquals(200, clipRead.status)
            assertEquals("secret-token-clip", JSONObject(clipRead.body).getJSONObject("data").getString("text"))

            val egressAfterClipboard = invokeCli(
                base,
                scoped,
                JSONObject().put("namespace", "bus").put("action", "call")
                    .put("positional", JSONArray(listOf("cloud_drive:115", "drive_status"))),
            )
            assertEquals(202, egressAfterClipboard.status)
            assertEquals(42, egressAfterClipboard.exitHeader)
            assertEquals("sensitive_data_external_egress", JSONObject(egressAfterClipboard.body).getString("red_line"))

            // clipboard set works
            val clipWrite = invokeCli(
                base,
                tok,
                JSONObject().put("namespace", "clipboard").put("action", "set").put("positional", JSONArray(listOf("updated"))),
            )
            assertEquals(200, clipWrite.status)
            assertEquals("updated", clipValue)
        } finally {
            server.close()
        }
    }

    @Test
    fun scopedOpenAiProxyEnforcesBearerAuthPolicyAndServesModelsChatStreamAndEmbeddings() {
        val fakeProxy = NexoCliOpenAiProxy(
            backend = object : OpenAiProxyBackend {
                override suspend fun listModels(): List<CliModelDescriptor> = listOf(
                    CliModelDescriptor("gemma-3-4b", "Gemma 3 4B", "nexo-local-model-runtime-litert", isLocal = true),
                    CliModelDescriptor("gpt-5.5", "GPT-5.5", "builtin-openai", isLocal = false),
                )

                override suspend fun completeChat(request: CliLlmCompletionRequest): CliLlmCompletionResult =
                    CliLlmCompletionResult(
                        model = request.modelId ?: "gpt-5.5",
                        providerId = if (request.localOnly) "local" else "cloud",
                        isLocal = request.localOnly,
                        content = "proxy-reply:${request.messages.getJSONObject(0).getString("content")}",
                        promptTokens = 5,
                        completionTokens = 3,
                    )

                override suspend fun embed(text: String, modelId: String?, localOnly: Boolean): CliEmbeddingResult =
                    CliEmbeddingResult(modelId ?: "local:emb", floatArrayOf(1.0f, text.length.toFloat()), localOnly)
            },
            clockEpochSeconds = { 1_770_000_000L },
        )
        val server = NexoCliBridgeServer(
            protectedPackagesProvider = { emptySet() },
            registry = NexoCliBridgeRegistryImpl(),
            permissionModeProvider = { AgentPermissionMode.SMART_APPROVAL },
            openAiProxy = fakeProxy,
        )
        try {
            val env = server.envForShell()
            val baseUrl = env.getValue("NEXO_OPENAI_BASE_URL")
            val apiKey = env.getValue("NEXO_OPENAI_API_KEY")
            assertEquals(env.getValue("NEXO_CLI_URL") + "/v1", baseUrl)
            assertEquals(env.getValue("NEXO_CLI_TOKEN"), apiKey)

            // Unauthenticated rejected with 401
            assertEquals(401, httpRequest("GET", "$baseUrl/models", null).status)
            assertEquals(401, httpRequest("POST", "$baseUrl/chat/completions", "bad-key", """{"messages":[]}""").status)

            // GET /v1/models
            val modelsReply = httpRequest("GET", "$baseUrl/models", apiKey)
            assertEquals(200, modelsReply.status)
            val modelIds = JSONObject(modelsReply.body).getJSONArray("data").let { arr ->
                (0 until arr.length()).map { arr.getJSONObject(it).getString("id") }
            }
            assertTrue(modelIds.containsAll(listOf("nexo-default", "nexo-local", "gemma-3-4b", "gpt-5.5")))

            // POST /v1/chat/completions (non-stream)
            val chatReq = JSONObject()
                .put("model", "nexo-local")
                .put("messages", JSONArray().put(JSONObject().put("role", "user").put("content", "ping")))
                .toString()
            val chatReply = httpRequest("POST", "$baseUrl/chat/completions", apiKey, chatReq)
            assertEquals(200, chatReply.status)
            val chatJson = JSONObject(chatReply.body)
            assertEquals("chat.completion", chatJson.getString("object"))
            assertEquals("proxy-reply:ping", chatJson.getJSONArray("choices").getJSONObject(0).getJSONObject("message").getString("content"))

            // POST /v1/chat/completions (stream = true SSE)
            val streamReq = JSONObject(chatReq).put("stream", true).toString()
            val streamReply = httpRequest("POST", "$baseUrl/chat/completions", apiKey, streamReq)
            assertEquals(200, streamReply.status)
            assertTrue(streamReply.contentType.contains("text/event-stream"))
            assertTrue(streamReply.body.contains("proxy-reply:ping"))
            assertTrue(streamReply.body.contains("data: [DONE]"))

            // POST /v1/embeddings (batch array)
            val embReq = JSONObject()
                .put("model", "nexo-local")
                .put("input", JSONArray(listOf("alpha", "beta")))
                .toString()
            val embReply = httpRequest("POST", "$baseUrl/embeddings", apiKey, embReq)
            assertEquals(200, embReply.status)
            val embData = JSONObject(embReply.body).getJSONArray("data")
            assertEquals(2, embData.length())
            assertEquals(5.0, embData.getJSONObject(0).getJSONArray("embedding").getDouble(1), 0.001)

            // A2A_REMOTE without llm allowlist is denied (403)
            val a2aTok = server.issueScopedToken(
                origin = PolicyOrigin.A2A_REMOTE,
                runId = "a2a-proxy-1",
                a2aPeerId = "peer-z",
                a2aPeerAllowedTools = setOf("read_file"),
            )
            assertEquals(403, httpRequest("POST", "$baseUrl/chat/completions", a2aTok, chatReq).status)
            assertEquals(403, httpRequest("POST", "$baseUrl/embeddings", a2aTok, embReq).status)
        } finally {
            server.close()
        }
    }

    @Test
    fun perCommandConfigurableTimeoutAndScriptDeployerAndWavResamplerWork() {
        assertEquals(300_000, NexoCliBridgeServer.resolveCommandTimeoutMs("llm", "complete", null))
        assertEquals(300_000, NexoCliBridgeServer.resolveCommandTimeoutMs("speech", "asr", null))
        assertEquals(300_000, NexoCliBridgeServer.resolveCommandTimeoutMs("vision", "ocr", null))
        assertEquals(180_000, NexoCliBridgeServer.resolveCommandTimeoutMs("embed", "text", null))
        assertEquals(180_000, NexoCliBridgeServer.resolveCommandTimeoutMs("bus", "call", null))
        assertEquals(30_000, NexoCliBridgeServer.resolveCommandTimeoutMs("device", "status", null))
        assertEquals(45_000, NexoCliBridgeServer.resolveCommandTimeoutMs("llm", "complete", 45))
        assertEquals(600_000, NexoCliBridgeServer.resolveCommandTimeoutMs("llm", "complete", 9999))

        // Live timeout enforcement on slow handler
        val registry = NexoCliBridgeRegistryImpl()
        registry.register(
            object : CliBridgeHandler {
                override val namespace: String = "slow"
                override fun commands(): List<CliBridgeCommand> = listOf(
                    CliBridgeCommand("slow", "run", "Slow test handler", EffectClass.READ),
                )
                override suspend fun handle(request: CliBridgeRequest): CliBridgeResponse {
                    delay(2_500)
                    return CliBridgeResponse.ok("""{"done":true}""")
                }
            },
        )
        val server = NexoCliBridgeServer(
            protectedPackagesProvider = { emptySet() },
            registry = registry,
            permissionModeProvider = { AgentPermissionMode.SMART_APPROVAL },
        )
        try {
            val base = server.start()
            val reply = invokeCli(
                base,
                server.defaultToken,
                JSONObject().put("namespace", "slow").put("action", "run").put("timeout_sec", 1),
            )
            assertEquals(504, reply.status)
            assertEquals("COMMAND_TIMEOUT", JSONObject(reply.body).getString("error_code"))
        } finally {
            server.close()
        }

        // Script deployer documents all 29 namespaces, dev port convention, and --timeout
        val script = NexoCliScriptDeployer.renderPosixScript()
        assertTrue(script.contains("# nexo-cli-version=${NexoCliScriptDeployer.SCRIPT_VERSION}"))
        assertTrue(script.contains("-H @-"))
        assertFalse(script.contains("-H \"Authorization: Bearer"))
        assertTrue(script.contains("--timeout"))
        assertTrue(script.contains("X-Nexo-Timeout-Sec"))
        assertTrue(script.contains("nexo llm complete"))
        assertTrue(script.contains("nexo speech asr"))
        assertTrue(script.contains("nexo bus call"))
        assertTrue(script.contains("nexo app list"))
        assertTrue(script.contains("nexo intent open"))
        assertTrue(script.contains("nexo web search"))
        assertTrue(script.contains("nexo note search"))
        assertTrue(script.contains("nexo calendar list"))
        assertTrue(script.contains("nexo knowledge search"))
        assertTrue(script.contains("nexo control list"))
        assertTrue(script.contains("nexo workflow status"))
        assertTrue(script.contains("nexo automation list"))
        assertTrue(script.contains("nexo personal notifications"))
        assertTrue(script.contains("nexo mail accounts"))
        assertTrue(script.contains("nexo drive status"))
        assertTrue(script.contains("NEXO_DEV_HOST=127.0.0.1"))
        assertTrue(script.contains("NEXO_DEV_PORT_RANGE=18000-18999"))

        // WAV parser strips RIFF header & resamples 24kHz PCM16 -> 16kHz mono PCM16
        val pcm24k = ByteArray(24_000 * 2) // 1 second at 24kHz mono
        val wav = pcmToWav(pcm24k, 24_000)
        val extracted = SpeechCliBridgeHandler.extractPcm16kMono(wav)
        assertEquals(16_000 * 2, extracted.size)
    }

    @Test
    fun approvalGrantsAndLearnedPreferencesBreakExit42LoopAndChunkedAndOpenAiParamsPassThrough() {
        RunSessionApprovalGrants.clearAllForTests()
        val registry = NexoCliBridgeRegistryImpl()
        registry.register(NotifyCliBridgeHandler(notifier = { _, _ -> true }))
        val persisted = mutableListOf<PendingApprovalItem>()
        var mode = AgentPermissionMode.MANUAL_APPROVAL
        var learnedAllow = false
        var capturedProxyReq: CliLlmCompletionRequest? = null
        val toolCallsReply = JSONArray().put(
            JSONObject()
                .put("id", "call_1")
                .put("type", "function")
                .put("function", JSONObject().put("name", "get_weather").put("arguments", """{"city":"Shanghai"}""")),
        )
        val proxy = NexoCliOpenAiProxy(
            backend = object : OpenAiProxyBackend {
                override suspend fun listModels(): List<CliModelDescriptor> = emptyList()
                override suspend fun completeChat(request: CliLlmCompletionRequest): CliLlmCompletionResult {
                    capturedProxyReq = request
                    return CliLlmCompletionResult(
                        model = request.modelId ?: "gpt-5.5",
                        providerId = "cloud",
                        isLocal = false,
                        content = "",
                        finishReason = "tool_calls",
                        toolCalls = toolCallsReply,
                    )
                }
                override suspend fun embed(text: String, modelId: String?, localOnly: Boolean): CliEmbeddingResult =
                    CliEmbeddingResult("emb", floatArrayOf(1f), localOnly)
            },
        )
        val server = NexoCliBridgeServer(
            protectedPackagesProvider = { emptySet() },
            registry = registry,
            permissionModeProvider = { mode },
            pendingApprovalPersister = { persisted += it },
            openAiProxy = proxy,
            learnedPreferenceResolver = { learnedAllow },
        )
        try {
            val base = server.start()
            val tok = server.defaultToken
            val notifyBody = JSONObject()
                .put("namespace", "notify")
                .put("action", "send")
                .put("positional", JSONArray(listOf("Title", "Body")))

            // 1. MANUAL_APPROVAL -> 202 / exit 42 with stable runId & scopeKey
            val first = invokeCli(base, tok, notifyBody)
            assertEquals(202, first.status)
            assertEquals(42, first.exitHeader)
            val item = persisted.single()
            assertTrue(item.runId.startsWith("cli-session:"))
            assertNotNull(item.argumentsDigest)
            assertNotNull(item.scopeKey)

            // 2. Grant ONCE -> retry succeeds (breaks infinite 42 loop!), next call prompts again
            RunSessionApprovalGrants.grantOnce(item.runId, item.approvalId, item.toolName, item.argumentsDigest)
            assertEquals(200, invokeCli(base, tok, notifyBody).status)
            assertEquals(202, invokeCli(base, tok, notifyBody).status)

            // 3. Grant FOR_THIS_RUN -> repeated retries succeed
            RunSessionApprovalGrants.grantForRun(item.runId, item.toolName, item.scopeKey)
            assertEquals(200, invokeCli(base, tok, notifyBody).status)
            assertEquals(200, invokeCli(base, tok, notifyBody).status)
            RunSessionApprovalGrants.clearAllForTests()

            // 4. Transfer-Encoding: chunked parsed cleanly on raw socket
            val chunkedPayload = notifyBody.toString()
            mode = AgentPermissionMode.SMART_APPROVAL
            learnedAllow = true
            val mid = chunkedPayload.length / 2
            val part1 = chunkedPayload.substring(0, mid).toByteArray(Charsets.UTF_8)
            val part2 = chunkedPayload.substring(mid).toByteArray(Charsets.UTF_8)
            val rawResponse = Socket("127.0.0.1", server.port).use { sock ->
                val req = buildString {
                    append("POST /v1/invoke HTTP/1.1\r\n")
                    append("Host: 127.0.0.1\r\n")
                    append("Authorization: Bearer $tok\r\n")
                    append("Transfer-Encoding: chunked\r\n")
                    append("Content-Type: application/json\r\n\r\n")
                    append(part1.size.toString(16)).append("\r\n")
                    append(String(part1, Charsets.UTF_8)).append("\r\n")
                    append(part2.size.toString(16)).append("\r\n")
                    append(String(part2, Charsets.UTF_8)).append("\r\n")
                    append("0\r\n\r\n")
                }
                sock.getOutputStream().write(req.toByteArray(Charsets.UTF_8))
                sock.getOutputStream().flush()
                sock.getInputStream().bufferedReader(Charsets.UTF_8).readText()
            }
            assertTrue("Chunked request must return 200 OK, got: $rawResponse", rawResponse.startsWith("HTTP/1.1 200 OK"))
            assertTrue(rawResponse.contains("\"ok\":true"))

            // 5. OpenAI Proxy forwards temperature, top_p, max_tokens, tools, tool_choice and returns tool_calls
            val toolsDef = JSONArray().put(
                JSONObject()
                    .put("type", "function")
                    .put("function", JSONObject().put("name", "get_weather").put("parameters", JSONObject().put("type", "object"))),
            )
            val openAiReq = JSONObject()
                .put("model", "gpt-5.5")
                .put("temperature", 0.3)
                .put("top_p", 0.85)
                .put("max_tokens", 512)
                .put("tools", toolsDef)
                .put("tool_choice", "auto")
                .put("messages", JSONArray().put(JSONObject().put("role", "user").put("content", "Shanghai weather?")))
            val restrictedToken = server.issueScopedToken(
                PolicyOrigin.LOCAL_USER, runId = "proxy-exact-approval",
                boundary = CliRunBoundary(
                    active = { true }, allows = { true }, mode = { null }, sensitive = { true },
                    recordPrivateRead = {}, onFinish = {},
                ),
            )
            val approvedBody = openAiReq.toString()
            assertEquals(202, httpRequest("POST", "$base/v1/chat/completions", restrictedToken, approvedBody).status)
            val proxyApproval = persisted.last()
            RunSessionApprovalGrants.grantOnce(proxyApproval.runId, proxyApproval.approvalId,
                proxyApproval.toolName, proxyApproval.argumentsDigest)
            val alteredBody = JSONObject(approvedBody).put("temperature", 0.7).toString()
            assertEquals(202, httpRequest("POST", "$base/v1/chat/completions", restrictedToken, alteredBody).status)
            assertEquals(200, httpRequest("POST", "$base/v1/chat/completions", restrictedToken, approvedBody).status)
            assertEquals(202, httpRequest("POST", "$base/v1/chat/completions", restrictedToken, approvedBody).status)
            val openAiReply = httpRequest("POST", "$base/v1/chat/completions", tok, openAiReq.toString())
            assertEquals(200, openAiReply.status)
            assertNotNull(capturedProxyReq)
            assertEquals(0.3, capturedProxyReq!!.temperature!!, 0.0001)
            assertEquals(0.85, capturedProxyReq!!.topP!!, 0.0001)
            assertEquals(512, capturedProxyReq!!.maxTokens)
            assertEquals(1, capturedProxyReq!!.tools!!.length())
            assertEquals("auto", capturedProxyReq!!.toolChoice)
            val choice = JSONObject(openAiReply.body).getJSONArray("choices").getJSONObject(0)
            assertEquals("tool_calls", choice.getString("finish_reason"))
            assertEquals("get_weather", choice.getJSONObject("message").getJSONArray("tool_calls").getJSONObject(0).getJSONObject("function").getString("name"))

            // 6. CLI completion parameters populate ModelConfig.customBody cleanly
            val baseCfg = ModelConfig(baseUrl = "https://example.com", apiKey = "", model = "m1", systemPrompt = "")
            val applied = capturedProxyReq!!.applyTo(baseCfg)
            val byKey = applied.customBody.associateBy { it.key }
            assertEquals(0.3, byKey["temperature"]!!.value.jsonPrimitive.doubleOrNull!!, 0.0001)
            assertEquals(0.85, byKey["top_p"]!!.value.jsonPrimitive.doubleOrNull!!, 0.0001)
            assertEquals(512, byKey["max_tokens"]!!.value.jsonPrimitive.intOrNull)
            assertEquals("auto", byKey["tool_choice"]!!.value.jsonPrimitive.content)
        } finally {
            RunSessionApprovalGrants.clearAllForTests()
            server.close()
        }
    }
}
