package io.github.mangi.nexo.agent.runtime

import io.github.zhh_lgtm.nexo.toolpermissions.AgentToolPolicy
import io.github.zhh_lgtm.nexo.metrics.LocalRuntimeBackend
import io.github.zhh_lgtm.nexo.metrics.LocalRuntimeMetrics
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Parcel
import android.util.Base64
import io.github.mangi.nexo.BuildConfig
import io.github.mangi.nexo.agent.media.AgentImageCodec
import io.github.mangi.nexo.agent.model.ConversationMessage
import io.github.mangi.nexo.agent.model.ModelConfig
import io.github.mangi.nexo.agent.model.AgentTraceFormatter
import io.github.mangi.nexo.agent.model.AgentToolProtocol
import io.github.mangi.nexo.agent.prompt.PromptRunScope
import io.github.mangi.nexo.data.model.ModelReasoningCapabilities
import io.github.mangi.nexo.data.model.ProviderAuthModes
import io.github.mangi.nexo.data.model.ReasoningEffort
import java.io.File
import java.io.FileOutputStream
import java.io.ByteArrayOutputStream
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33, 36])
class AgentRuntimeWireTest {
    @Test fun onDeviceRestrictionSurvivesIpcAndDefaultsOffForOlderRequests() {
        val request = AgentRuntimeWire.RunRequest("user-run", "整理附件", ModelConfig(
            baseUrl = "https://example.invalid", apiKey = "", model = "fixture", systemPrompt = ""),
            images = emptyList(), onDeviceOnly = true)
        val bundle = AgentRuntimeWire.toBundle(request, emptyList())
        AgentRuntimeWire.incomingRunRequestFromBundle(bundle).use { incoming ->
            assertTrue(incoming.request.onDeviceOnly)
            assertTrue(incoming.materializeText().onDeviceOnly)
        }
        val legacy = AgentRuntimeWire.toLegacyBundle(request.copy(onDeviceOnly = false))
        assertFalse(AgentRuntimeWire.runRequestFromBundle(legacy).onDeviceOnly)
    }

    @Test
    fun compactionSelectionRoundTripsThroughLegacyWire() {
        val request = AgentRuntimeWire.RunRequest(
            runId = "compact-range", prompt = "", images = emptyList(),
            config = ModelConfig(
                baseUrl = "https://example.invalid", apiKey = "fixture", model = "fixture", systemPrompt = "",
            ),
            operation = AgentRuntimeWire.OP_COMPACT,
            compactionSelection = 2..8,
        )
        val restored = AgentRuntimeWire.runRequestFromBundle(AgentRuntimeWire.toLegacyBundle(request))
        assertEquals(AgentRuntimeWire.OP_COMPACT, restored.operation)
        assertEquals(2..8, restored.compactionSelection)
    }

    @Test
    fun scopedA2AApprovalRoundTripsWithoutOpeningLegacyRequests() {
        val grant = AgentRuntimeWire.A2ALocalApprovalGrant(
            taskId = "peer-task",
            messageId = "continuation-3",
            continuationCount = 3,
            allowedTools = setOf("write_file", "request_user_input"),
            allowedToolEffects = setOf("write_file=REVERSIBLE_WRITE", "request_user_input=READ"),
            originalGrantFingerprint = "original",
            currentGrantFingerprint = "current",
            pendingTool = "write_file",
            pendingEffect = "REVERSIBLE_WRITE",
            pendingArgumentsDigest = "c".repeat(64),
        )
        val settledDigest = "d".repeat(64)
        val request = AgentRuntimeWire.RunRequest(
            runId = "peer-task", prompt = "continue", images = emptyList(),
            config = ModelConfig(
                baseUrl = "https://example.invalid", apiKey = "fixture", model = "fixture", systemPrompt = "",
            ),
            toolPolicy = AgentToolPolicy(setOf("write_file", "request_user_input").sorted()),
            a2aLocalApproval = grant,
            a2aContinuationCount = 3,
            a2aSettledCalls = listOf("read_file|READ|$settledDigest"),
        )

        val restored = AgentRuntimeWire.runRequestFromBundle(AgentRuntimeWire.toLegacyBundle(request))
        assertEquals(grant, restored.a2aLocalApproval)
        assertEquals(3, restored.a2aContinuationCount)
        assertEquals(listOf("read_file|READ|$settledDigest"), restored.a2aSettledCalls)

        val old = AgentRuntimeWire.toLegacyBundle(
            request.copy(a2aLocalApproval = null, a2aContinuationCount = null, a2aSettledCalls = emptyList()),
        )
        assertNull(AgentRuntimeWire.runRequestFromBundle(old).a2aLocalApproval)
        assertNull(AgentRuntimeWire.runRequestFromBundle(old).a2aContinuationCount)
        assertTrue(AgentRuntimeWire.runRequestFromBundle(old).a2aSettledCalls.isEmpty())
    }

    @Test fun oldUsageBundlesKeepBillingUnknownAndNewFieldsRoundTrip() {
        val usage = AgentTokenUsage(inputTokens = 10, outputTokens = 20, cachedTokens = 30,
            billingBasis = AgentBillingTokens.ANTHROPIC, cacheWriteTokens = 40, toolUseTokens = 0)
        val bundle = AgentRuntimeWire.eventToBundle(AgentEvent.UsageReceived(1, usage))
        assertEquals(usage, (AgentRuntimeWire.eventFromBundle(bundle) as AgentEvent.UsageReceived).usage)
        listOf("usage_billing_basis", "usage_cache_write", "usage_tool_use").forEach(bundle::remove)
        val legacy = (AgentRuntimeWire.eventFromBundle(bundle) as AgentEvent.UsageReceived).usage
        assertEquals(AgentBillingTokens.UNKNOWN, legacy.billingBasis)
        assertNull(legacy.cacheWriteTokens)
        assertNull(legacy.toolUseTokens)
        assertEquals(10, legacy.inputTokens)
    }

    @Test fun localRuntimeMetricsRoundTripWithoutChangingLegacyUsage() {
        val metrics = LocalRuntimeMetrics(
            backend = LocalRuntimeBackend.GPU,
            modelFormat = "GGUF",
            modelId = "qwen-local",
            backendDetail = "GPU · OpenCL",
            loadMs = 2_400,
            firstTokenMs = 180,
            observedFirstTokenMs = 250,
            engineFirstTokenMs = 180,
            decodeRateSource = "engine",
            promptTokens = 512,
            generatedTokens = 64,
            tokensPerSecond = 18.5,
            promptCacheHitTokens = 384,
            promptCacheReusedTokens = 384,
            kvCacheUsedTokens = 576,
            kvCacheCapacityTokens = 4_096,
            contextWindow = 4_096,
            prefillMs = 90,
            decodeMs = 3_450,
            totalMs = 3_630,
            finishReason = "stop",
            startedAt = 100,
            completedAt = 3_730,
        )
        val usage = AgentTokenUsage(inputTokens = 512, outputTokens = 64, localRuntime = metrics)
        val restored = AgentRuntimeWire.eventFromBundle(
            AgentRuntimeWire.eventToBundle(AgentEvent.UsageReceived(1, usage)),
        ) as AgentEvent.UsageReceived

        assertEquals(usage, restored.usage)
        assertEquals(metrics, restored.usage.localRuntime)
    }

    @Test
    fun runtimeServiceIntentUsesInstalledApplicationId() {
        val component = requireNotNull(AgentRuntimeWire.serviceIntent(BuildConfig.APPLICATION_ID).component)

        assertEquals(BuildConfig.APPLICATION_ID, component.packageName)
        assertEquals(
            "io.github.mangi.nexo.agent.runtime.AgentRuntimeService",
            component.className,
        )
    }

    @Test
    fun searchSuggestionsCapabilityIsOptionalAndHtmlIsNeverDurable() {
        val request = AgentRuntimeWire.RunRequest(
            runId = "search", prompt = "测试", images = emptyList(),
            config = ModelConfig(
                baseUrl = "https://example.invalid", apiKey = "fixture", model = "fixture", systemPrompt = "",
                supportsSearchSuggestions = true,
            ),
        )
        val bundle = AgentRuntimeWire.toLegacyBundle(request)
        assertTrue(AgentRuntimeWire.runRequestFromBundle(bundle).config.supportsSearchSuggestions)
        bundle.remove("supports_search_suggestions")
        assertFalse(AgentRuntimeWire.runRequestFromBundle(bundle).config.supportsSearchSuggestions)

        val event = AgentEvent.SearchSuggestions(2, 4, "<div>搜索建议</div>")
        assertEquals(event, AgentRuntimeWire.eventFromBundle(AgentRuntimeWire.eventToBundle(event)))
        assertNull(event.recoveryProjection())
        assertEquals(event, event.replayProjection())
        assertThrows(IllegalArgumentException::class.java) { AgentEventJsonCodec.encode(event) }
        assertNull(AgentEventJsonCodec.decode("""{"type":"search_suggestions","round":2,"index":4,"html":"不得恢复"}"""))
        val oversized = AgentRuntimeWire.eventToBundle(event).apply {
            putString("html", "中".repeat(SearchSuggestionsPayload.MAX_HTML_BYTES))
        }
        assertNull(AgentRuntimeWire.eventFromBundle(oversized))
        assertFalse(event.toLogLine().contains("搜索建议"))
    }

    @Test
    fun modelToolCapabilitySurvivesIpcAndOldRequestsDefaultClosed() {
        val config = ModelConfig(
            baseUrl = "http://127.0.0.1:9379/v1",
            apiKey = "",
            model = "local-model",
            systemPrompt = "",
            supportsTools = false,
            supportsImageInput = false,
        )
        val bundle = AgentRuntimeWire.toLegacyBundle(
            AgentRuntimeWire.RunRequest(
                runId = "local-tools",
                prompt = "你好",
                images = emptyList(),
                config = config,
            ),
        )
        assertFalse(AgentRuntimeWire.runRequestFromBundle(bundle).config.supportsTools)
        assertFalse(AgentRuntimeWire.runRequestFromBundle(bundle).config.supportsImageInput)

        bundle.remove("supports_tools")
        bundle.remove("supports_image_input")
        assertFalse(AgentRuntimeWire.runRequestFromBundle(bundle).config.supportsTools)
        assertFalse(AgentRuntimeWire.runRequestFromBundle(bundle).config.supportsImageInput)
    }

    @Test
    fun oauthWireCarriesOnlyAuthenticationModeAndDropsLegacySecrets() {
        val request = AgentRuntimeWire.RunRequest(
            runId = "oauth-wire", prompt = "测试", images = emptyList(),
            config = ModelConfig(
                providerId = "oauth-provider", authMode = ProviderAuthModes.OPENAI_CHATGPT,
                baseUrl = "https://api.openai.com/v1", apiKey = "fixture-must-not-cross-ipc",
                model = "fixture", systemPrompt = "",
            ),
        )
        val bundle = AgentRuntimeWire.toLegacyBundle(request)
        assertEquals(ProviderAuthModes.OPENAI_CHATGPT, bundle.getString("auth_mode"))
        assertEquals("", bundle.getString("api_key"))
        bundle.putString("api_key", "fixture-untrusted-bundle-secret")
        val restored = AgentRuntimeWire.runRequestFromBundle(bundle)
        assertEquals("", restored.config.apiKey)
        assertEquals(ProviderAuthModes.OPENAI_CHATGPT, restored.config.authMode)

        bundle.remove("auth_mode")
        val legacy = AgentRuntimeWire.runRequestFromBundle(bundle)
        assertEquals(ProviderAuthModes.API_KEY, legacy.config.authMode)
        assertEquals("fixture-untrusted-bundle-secret", legacy.config.apiKey)
    }

    @Test
    fun automaticCompactionSettingSurvivesIpcAndDefaultsForOldRequests() {
        val config = ModelConfig(
            baseUrl = "https://example.invalid", apiKey = "fixture", model = "fixture", systemPrompt = "",
            contextWindow = 900_000,
            reasoningEffort = ReasoningEffort.OFF,
        )
        for (enabled in listOf(false, true)) {
            val request = AgentRuntimeWire.RunRequest(
                runId = "automatic-compaction", prompt = "继续", config = config.copy(autoCompactionEnabled = enabled),
                images = emptyList(),
            )
            val bundle = AgentRuntimeWire.toLegacyBundle(request)
            assertEquals(request, AgentRuntimeWire.runRequestFromBundle(bundle))
            bundle.remove("auto_compaction_enabled")
            assertTrue(AgentRuntimeWire.runRequestFromBundle(bundle).config.autoCompactionEnabled)
        }
    }

    @Test
    fun runtimeToolPolicySurvivesIpcAndDefaultsToUnrestricted() {
        val request = AgentRuntimeWire.RunRequest(
            runId = "meeting-policy",
            prompt = "检查项目",
            config = ModelConfig(
                baseUrl = "https://example.invalid",
                apiKey = "fixture",
                model = "fixture",
                systemPrompt = "",
            ),
            images = emptyList(),
            toolPolicy = AgentToolPolicy(
                allowedTools = listOf("read_file", "web_search"),
                disallowedTools = listOf("web_search", "write_file"),
            ),
        )

        val bundle = AgentRuntimeWire.toLegacyBundle(request)
        val restored = AgentRuntimeWire.runRequestFromBundle(bundle)
        assertEquals(request.toolPolicy, restored.toolPolicy)
        assertTrue(restored.toolPolicy.isAllowed("read_file"))
        assertFalse(restored.toolPolicy.isAllowed("web_search"))

        bundle.remove("tool_allowlist")
        bundle.remove("tool_denylist")
        assertTrue(AgentRuntimeWire.runRequestFromBundle(bundle).toolPolicy.isAllowed("write_file"))
    }

    @Test
    fun promptScopeSurvivesIpcAndDefaultsToEmptyForOldSenders() {
        val scope = PromptRunScope(
            conversationId = "conversation-a",
            subagentName = "coder",
            meetingRoomId = "room-a",
            meetingParticipant = "coder",
            characterId = "character-a",
            automationId = "task-a",
        )
        val request = AgentRuntimeWire.RunRequest(
            runId = "prompt-scope",
            prompt = "继续",
            config = ModelConfig(
                baseUrl = "https://example.invalid",
                apiKey = "fixture",
                model = "fixture",
                systemPrompt = "",
                reasoningEffort = ReasoningEffort.OFF,
            ),
            images = emptyList(),
            promptScope = scope,
        )

        val bundle = AgentRuntimeWire.toLegacyBundle(request)
        val restored = AgentRuntimeWire.runRequestFromBundle(bundle)
        assertEquals(request, restored)
        assertEquals(scope, restored.promptScope)
        assertEquals(scope, PromptRunScope.fromJson(scope.toJson().toString()))

        bundle.remove("prompt_scope_json")
        assertEquals(PromptRunScope(), AgentRuntimeWire.runRequestFromBundle(bundle).promptScope)

        bundle.putString("prompt_scope_json", "not-a-json-object")
        assertEquals(PromptRunScope(), AgentRuntimeWire.runRequestFromBundle(bundle).promptScope)
    }

    @Test
    fun compactionUsageIsOptionalAndOldMeasuredFieldsRemainReadable() {
        for (event in listOf(
            AgentEvent.ContextCompaction("manual", "started"),
            AgentEvent.ContextCompaction("automatic", "completed", tokensBefore = 765_000),
            AgentEvent.ContextCompaction("summary", "completed", tokensBefore = 50_000, summary = "第一段\n第二段"),
            AgentEvent.ContextCompaction("legacy", "completed", tokensBefore = 9_000, tokensAfter = 2_000),
        )) {
            val bundle = AgentRuntimeWire.eventToBundle(event)
            assertEquals(event.tokensBefore != null, bundle.containsKey("tokens_before"))
            assertEquals(event.tokensAfter != null, bundle.containsKey("tokens_after"))
            assertEquals(event, AgentRuntimeWire.eventFromBundle(bundle))
            assertEquals(event, AgentEventJsonCodec.decode(AgentEventJsonCodec.encode(event)))
        }
    }

    @Test
    fun screenshotsKeepExactBytesAndFormatAcrossDescriptorAndInlineTransport() {
        val bitmap = Bitmap.createBitmap(32, 24, Bitmap.Config.ARGB_8888).apply {
            eraseColor(android.graphics.Color.argb(128, 96, 128, 192))
        }
        try {
            for ((format, mime) in listOf(
                Bitmap.CompressFormat.PNG to "image/png",
                Bitmap.CompressFormat.JPEG to "image/jpeg",
                Bitmap.CompressFormat.WEBP_LOSSLESS to "image/webp",
            )) {
                val original = ByteArrayOutputStream().use { output ->
                    assertTrue(bitmap.compress(format, 83, output))
                    output.toByteArray()
                }
                val image = AgentImageCodec.fromScreenBytes(original, "custom_capture_label", mime)
                val request = AgentRuntimeWire.RunRequest(
                    runId = "raw-screen", prompt = "解释当前屏幕", images = listOf(image),
                    config = ModelConfig(
                        baseUrl = "https://example.invalid", apiKey = "fixture", model = "fixture", systemPrompt = "",
                        reasoningEffort = ReasoningEffort.OFF,
                    ),
                )
                AgentRuntimeImageTransfer.prepare(RuntimeEnvironment.getApplication(), request.images).use { prepared ->
                    assertTrue(prepared.images.single().preserveOriginal)
                    val result = AgentRuntimeImageTransfer.materialize(AgentRuntimeWire.incomingRunRequestFromBundle(
                        AgentRuntimeWire.toBundle(request, prepared.images),
                    )).images.single()
                    assertEquals(mime, result.mimeType)
                    assertTrue(result.preserveOriginal)
                    assertEquals(32, result.width)
                    assertEquals(24, result.height)
                    assertArrayEquals(original, Base64.decode(result.reference.substringAfter("base64,"), Base64.DEFAULT))
                }
                val inline = AgentRuntimeWire.toLegacyBundle(request)
                assertEquals(request, AgentRuntimeWire.runRequestFromBundle(inline))
                val restored = AgentRuntimeImageTransfer.materialize(
                    AgentRuntimeWire.incomingRunRequestFromBundle(inline),
                ).images.single()
                assertEquals(mime, restored.mimeType)
                assertTrue(restored.preserveOriginal)
                assertArrayEquals(original, Base64.decode(restored.reference.substringAfter("base64,"), Base64.DEFAULT))
                inline.getParcelableArrayList("images", android.os.Bundle::class.java)!!.single().remove("preserve_original")
                assertFalse(AgentRuntimeWire.runRequestFromBundle(inline).images.single().preserveOriginal)
            }
        } finally { bitmap.recycle() }
    }

    @Test
    fun assistantScreenContextRoundTripsSeparatelyFromPromptAndDefaultsForOldSenders() {
        val request = AgentRuntimeWire.RunRequest(
            runId = "assistant-context", prompt = "这是什么？", images = emptyList(),
            config = ModelConfig(baseUrl = "https://example.invalid", apiKey = "test", model = "test", systemPrompt = "", reasoningEffort = ReasoningEffort.OFF),
            assistantScreenContext = "当前应用与画面内容",
        )
        val bundle = AgentRuntimeWire.toLegacyBundle(request)
        assertEquals(request, AgentRuntimeWire.runRequestFromBundle(bundle))
        bundle.remove("assistant_screen_context")
        val legacy = AgentRuntimeWire.runRequestFromBundle(bundle)
        assertEquals("", legacy.assistantScreenContext)
        assertEquals(request.prompt, legacy.prompt)
        assertThrows(IllegalArgumentException::class.java) {
            AgentRuntimeWire.toLegacyBundle(request.copy(assistantScreenContext = "x".repeat(24_001)))
        }
        bundle.putString("assistant_screen_context", "x".repeat(24_001))
        assertThrows(IllegalArgumentException::class.java) { AgentRuntimeWire.runRequestFromBundle(bundle) }
    }

    @Test
    fun replyRewriteTargetSurvivesRequestResultAndDrain() {
        val request = AgentRuntimeWire.RunRequest(
            runId = "rewrite-1", prompt = "原回复", images = emptyList(),
            config = ModelConfig(baseUrl = "https://example.invalid", apiKey = "test", model = "test", systemPrompt = "",
                reasoningEffort = ReasoningEffort.OFF),
            operation = AgentRuntimeWire.OP_REWRITE_REPLY, rewriteTargetMessageId = "assistant-1",
        )
        assertEquals(request, AgentRuntimeWire.runRequestFromBundle(AgentRuntimeWire.toLegacyBundle(request)))
        val result = AgentRuntimeWire.RunResult("rewrite-1", true, "新回复", operation = AgentRuntimeWire.OP_REWRITE_REPLY,
            rewriteTargetMessageId = "assistant-1")
        assertEquals(result, AgentRuntimeWire.runResultFromBundle(AgentRuntimeWire.toBundle(result)))
        val completed = AgentRuntimeWire.CompletedRun(
            AgentRuntimeWire.EntryHandoff("rewrite-1", AgentRuntimeWire.AGENT_UI_HANDOFF_SOURCE, "conversation"), result, 1,
        )
        val drained = AgentRuntimeWire.completedRunsFromBundle(AgentRuntimeWire.completedRunsToBundle(listOf(completed))).single()
        assertEquals("assistant-1", drained.result.rewriteTargetMessageId)
        assertEquals(AgentRuntimeWire.OP_REWRITE_REPLY, drained.result.operation)
    }

    @Test
    fun replyRewriteDoesNotAcceptSteering() {
        val session = AgentRuntimeSession("rewrite-1", AgentRunController(), operation = AgentRuntimeWire.OP_REWRITE_REPLY)
        assertFalse(session.steer("额外请求"))
        assertNull(session.steer("额外请求") { AgentEvent.UserSupplementReceived(1, "额外请求") })
    }

    @Test
    fun contextSnapshotRoundTripsDirectlyAndDrainOnlyCarriesReference() {
        val snapshot = io.github.mangi.nexo.agent.model.AgentContextSnapshot(
            operationId = "compact-1", consumedUserTurns = 4, coveredUserTurns = 3,
            messages = listOf(ConversationMessage("assistant", "摘要内容", contextSummary = true, compactedUserTurns = 3)),
        )
        val result = AgentRuntimeWire.RunResult("compact-1", true, "", contextSnapshot = snapshot,
            operation = AgentRuntimeWire.OP_COMPACT)
        assertEquals(result, AgentRuntimeWire.runResultFromBundle(AgentRuntimeWire.toBundle(result)))
        val completed = AgentRuntimeWire.CompletedRun(
            AgentRuntimeWire.EntryHandoff("compact-1", AgentRuntimeWire.AGENT_UI_HANDOFF_SOURCE, "conversation"), result, 1,
        )
        val drained = AgentRuntimeWire.completedRunsFromBundle(AgentRuntimeWire.completedRunsToBundle(listOf(completed))).single()
        assertNull(drained.result.contextSnapshot)
        assertEquals("compact-1", drained.result.contextSnapshotRef)
        val event = AgentEvent.ContextCompaction("operation", "completed", 9000, 2000)
        assertEquals(event, AgentEventJsonCodec.decode(AgentEventJsonCodec.encode(event)))
        val legacy = AgentRuntimeWire.toBundle(result).apply {
            remove("complete_result_json")
            remove("context_snapshot")
            remove("operation")
        }
        assertNull(AgentRuntimeWire.runResultFromBundle(legacy).contextSnapshot)
        assertEquals(AgentRuntimeWire.OP_CHAT, AgentRuntimeWire.runResultFromBundle(legacy).operation)
    }

    @Test
    fun compactDrainCarriesPauseDetailsInsteadOfOnlyAFailureCode() {
        val auth = AgentRuntimeWire.RunPause(
            kind = AgentRuntimeWire.RunPause.KIND_AUTH_REQUIRED,
            reason = "The operation needs approval from the device owner before it can run.",
            pendingCallId = "call-1",
            pendingTool = "write_file",
            pendingEffect = "REVERSIBLE_WRITE",
            pendingArgumentsDigest = "a".repeat(64),
            settledCalls = listOf("read_file|READ|" + "b".repeat(64)),
        )
        val input = AgentRuntimeWire.RunPause(
            kind = AgentRuntimeWire.RunPause.KIND_INPUT_REQUIRED,
            question = "Which report should I open?",
            options = listOf("weekly", "monthly"),
        )
        listOf(auth, input).forEachIndexed { index, pause ->
            val runId = "pause-drain-$index"
            val completed = AgentRuntimeWire.CompletedRun(
                AgentRuntimeWire.EntryHandoff(runId, "a2a", "context-1"),
                AgentRuntimeWire.RunResult(
                    runId = runId,
                    ok = false,
                    content = "",
                    error = "需要继续前先完成本机决定",
                    failureCode = "A2A_${pause.kind}",
                    pause = pause,
                ),
                1L,
            )
            val drained = AgentRuntimeWire.completedRunsFromBundle(
                AgentRuntimeWire.completedRunsToBundle(listOf(completed)),
            ).single()
            assertEquals(pause, drained.result.pause)
            assertEquals("A2A_${pause.kind}", drained.result.failureCode)
        }
    }

    @Test
    fun modelSessionSurvivesIpcAndLegacyRequestsUseConversationIdentity() {
        val request = AgentRuntimeWire.RunRequest(
            runId = "run-session", prompt = "测试",
            config = ModelConfig(
                baseUrl = "https://example.invalid/v1", apiKey = "test-key",
                model = "test-model", systemPrompt = "", reasoningEffort = ReasoningEffort.OFF,
            ),
            images = emptyList(),
            modelSessionId = "stable-session",
            handoff = AgentRuntimeWire.EntryHandoff(
                id = "handoff", source = AgentRuntimeWire.AGENT_UI_HANDOFF_SOURCE,
                payload = AgentUiHandoffPayload("conversation-1").toJson(),
            ),
        )
        val bundle = AgentRuntimeWire.toLegacyBundle(request)
        assertEquals(request, AgentRuntimeWire.runRequestFromBundle(bundle))
        bundle.remove("model_session_id")
        assertEquals("conversation-1", AgentRuntimeWire.runRequestFromBundle(bundle).effectiveModelSessionId)
        bundle.remove("handoff")
        assertEquals("run-session", AgentRuntimeWire.runRequestFromBundle(bundle).effectiveModelSessionId)
    }

    @Test
    fun scheduledSkillUsageIdentitySurvivesIpcAndDefaultsAbsent() {
        val request = AgentRuntimeWire.RunRequest(
            runId = "step", prompt = "synthetic workflow",
            config = ModelConfig(baseUrl = "https://example.invalid/v1", apiKey = "test-key",
                model = "test-model", systemPrompt = "", reasoningEffort = ReasoningEffort.OFF),
            images = emptyList(),
            handoff = AgentRuntimeWire.EntryHandoff("step", AgentRuntimeWire.SCHEDULED_TASK_HANDOFF_SOURCE, "task"),
            preloadedWorkflowSkill = AgentRuntimeWire.PreloadedWorkflowSkill("sample-skill", listOf("read_file")),
        )
        val bundle = AgentRuntimeWire.toLegacyBundle(request)
        assertEquals(request, AgentRuntimeWire.runRequestFromBundle(bundle))
        bundle.remove("preloaded_workflow_skill")
        assertNull(AgentRuntimeWire.runRequestFromBundle(bundle).preloadedWorkflowSkill)
    }

    @Test
    fun retryEventSurvivesIpcAndArchiveJson() {
        val event = AgentEvent.ModelRetryScheduled(7, 2, 3, 4_000, "MODEL_TIMEOUT")
        assertEquals(event, AgentRuntimeWire.eventFromBundle(AgentRuntimeWire.eventToBundle(event)))
        assertEquals(event, AgentEventJsonCodec.decode(AgentEventJsonCodec.encode(event)))
    }

    @Test
    fun attachResponsePreservesRunIdentityAndDecision() {
        val accepted = AgentRuntimeWire.attachRunResponseBundle("run-1", attached = true)
        val rejected = AgentRuntimeWire.attachRunResponseBundle("run-2", attached = false)

        assertEquals("run-1", AgentRuntimeWire.runIdFromBundle(accepted))
        assertTrue(AgentRuntimeWire.attachRunSucceeded(accepted))
        assertEquals("run-2", AgentRuntimeWire.runIdFromBundle(rejected))
        assertFalse(AgentRuntimeWire.attachRunSucceeded(rejected))
    }

    @Test
    fun oversizedLegacyInlineImageRequestIsRejectedBeforeMessengerSend() {
        val request = AgentRuntimeWire.RunRequest(
            runId = "run-large-image",
            prompt = "分析图片",
            config = ModelConfig(
                baseUrl = "https://example.invalid/v1",
                apiKey = "test-key",
                model = "test-model",
                systemPrompt = "",
                reasoningEffort = ReasoningEffort.OFF,
            ),
            images = listOf(
                AgentToolProtocol.ModelImage(
                    reference = "data:image/png;base64,${"A".repeat(500_000)}",
                    mimeType = "image/png",
                    bytes = 375_000,
                )
            ),
        )

        assertThrows(AgentRuntimeWire.PayloadTooLargeException::class.java) {
            AgentRuntimeWire.toLegacyBundle(request)
        }
    }

    @Test
    fun largeImageBodyUsesFileDescriptorAndStaysOutOfBinderBundle() {
        val random = kotlin.random.Random(7)
        val bitmap = Bitmap.createBitmap(
            IntArray(640 * 640) { random.nextInt() or 0xff000000.toInt() },
            640, 640, Bitmap.Config.ARGB_8888,
        )
        val imageBytes = try {
            ByteArrayOutputStream().use { output ->
                assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG, 100, output))
                output.toByteArray()
            }
        } finally { bitmap.recycle() }
        assertTrue(imageBytes.size > 600_000)
        val dataUrl = "data:image/png;base64,${Base64.encodeToString(imageBytes, Base64.NO_WRAP)}"
        val request = AgentRuntimeWire.RunRequest(
            runId = "run-large-image",
            prompt = "分析图片",
            config = ModelConfig(
                baseUrl = "https://example.invalid/v1",
                apiKey = "test-key",
                model = "test-model",
                systemPrompt = "",
                reasoningEffort = ReasoningEffort.OFF,
            ),
            images = listOf(
                AgentToolProtocol.ModelImage(
                    reference = dataUrl,
                    mimeType = "image/png",
                    bytes = imageBytes.size,
                    source = "test",
                )
            ),
        )

        AgentRuntimeImageTransfer.prepare(
            RuntimeEnvironment.getApplication(),
            request.images,
        ).use { prepared ->
            val bundle = AgentRuntimeWire.toBundle(request, prepared.images)
            val parcel = Parcel.obtain()
            try {
                parcel.writeBundle(bundle)
                assertTrue(parcel.dataSize() < 64_000)
            } finally {
                parcel.recycle()
            }

            val materialized = AgentRuntimeImageTransfer.materialize(
                AgentRuntimeWire.incomingRunRequestFromBundle(bundle)
            )
            assertEquals(request.copy(images = emptyList()), materialized.copy(images = emptyList()))
            assertEquals(imageBytes.size, prepared.images.single().bytes)
            val receivedImage = materialized.images.single()
            assertEquals("image/jpeg", receivedImage.mimeType)
            val decodedBytes = Base64.decode(receivedImage.reference.substringAfter("base64,"), Base64.DEFAULT)
            assertEquals(decodedBytes.size, receivedImage.bytes)
            val decodedBitmap = BitmapFactory.decodeByteArray(decodedBytes, 0, decodedBytes.size)
                ?: error("传输后的图片无法解码")
            try {
                assertEquals(640, decodedBitmap.width)
                assertEquals(640, decodedBitmap.height)
                assertEquals(decodedBitmap.width, receivedImage.width)
                assertEquals(decodedBitmap.height, receivedImage.height)
            } finally { decodedBitmap.recycle() }
            assertEquals(request.images.single().source, materialized.images.single().source)
        }
    }

    @Test
    fun localImageReferenceIsNotBase64EncodedUntilRuntimeIngestsIt() {
        val context = RuntimeEnvironment.getApplication()
        val sourceFile = File(context.cacheDir, "runtime-wire-source-${System.nanoTime()}.png")
        FileOutputStream(sourceFile).use { output ->
            Bitmap.createBitmap(8, 8, Bitmap.Config.ARGB_8888).compress(
                Bitmap.CompressFormat.PNG,
                100,
                output,
            )
        }
        try {
            val image = AgentImageCodec.fromTransferReference(
                context = context,
                value = sourceFile.absolutePath,
                source = "test_local",
            ) ?: error("测试图片解析失败")
            assertEquals(sourceFile.absolutePath, image.reference)
            val request = AgentRuntimeWire.RunRequest(
                runId = "run-local-image",
                prompt = "分析本地图片",
                config = ModelConfig(
                    baseUrl = "https://example.invalid/v1",
                    apiKey = "test-key",
                    model = "test-model",
                    systemPrompt = "",
                ),
                images = listOf(image),
            )

            AgentRuntimeImageTransfer.prepare(context, request.images).use { prepared ->
                assertNull(prepared.images.single().remoteUrl)
                assertTrue(prepared.images.single().fileDescriptor != null)
                val materialized = AgentRuntimeImageTransfer.materialize(
                    AgentRuntimeWire.incomingRunRequestFromBundle(
                        AgentRuntimeWire.toBundle(request, prepared.images)
                    )
                )
                assertTrue(materialized.images.single().reference.startsWith("data:image/"))
                assertTrue(materialized.images.single().reference.contains(";base64,"))
                val receivedImage = materialized.images.single()
                assertEquals("image/jpeg", receivedImage.mimeType)
                assertEquals(8, receivedImage.width)
                assertEquals(8, receivedImage.height)
                assertEquals(
                    Base64.decode(receivedImage.reference.substringAfter("base64,"), Base64.DEFAULT).size,
                    receivedImage.bytes,
                )
            }
        } finally {
            sourceFile.delete()
        }
    }

    @Test
    fun completedRunDrainStaysUnderBinderTransactionBudget() {
        val runs = List(8) { index ->
            AgentRuntimeWire.CompletedRun(
                handoff = AgentRuntimeWire.EntryHandoff(
                    id = "run-$index",
                    source = "agent_ui",
                    payload = "conversation-$index",
                ),
                result = AgentRuntimeWire.RunResult(
                    runId = "run-$index",
                    ok = true,
                    content = "c".repeat(80_000),
                    reasoningContent = "r".repeat(40_000),
                    transcript = listOf(
                        ConversationMessage(
                            role = "assistant",
                            content = "t".repeat(80_000),
                        )
                    ),
                ),
                createdAt = index.toLong(),
            )
        }
        val parcel = Parcel.obtain()
        try {
            parcel.writeBundle(AgentRuntimeWire.completedRunsToBundle(runs))
            assertTrue(parcel.dataSize() < 900_000)
        } finally {
            parcel.recycle()
        }
    }

    @Test
    fun legacyModelConfigJsonDefaultsBrowserToolsToEnabled() {
        val config = Json.decodeFromString<ModelConfig>(
            """{"baseUrl":"https://api.openai.com/v1","apiKey":"test-key","model":"gpt-test","systemPrompt":"你是手机 Agent"}"""
        )

        assertEquals(true, config.browserTools)
        assertEquals(true, config.deviceDirectTools)
        assertEquals(false, config.deviceSensitiveReadTools)
        assertEquals(false, config.deviceSensitiveActionTools)
    }

    @Test
    fun unknownReasoningEffortJsonFallsBackToDefault() {
        val config = Json.decodeFromString<ModelConfig>(
            """
            {
              "baseUrl":"https://api.openai.com/v1",
              "apiKey":"test-key",
              "model":"gpt-test",
              "systemPrompt":"system",
              "reasoningEffort":"future"
            }
            """.trimIndent()
        )

        assertEquals(ReasoningEffort.DEFAULT, config.reasoningEffort)
    }

    @Test
    fun runRequestBundleRoundTripPreservesConfigHistoryAndImages() {
        val request = AgentRuntimeWire.RunRequest(
            runId = "run-1",
            prompt = "继续分析",
            config = ModelConfig(
                providerSourceType = "bailian",
                baseUrl = "https://dashscope.aliyuncs.com/compatible-mode/v1",
                apiKey = "test-key",
                model = "qwen3-max",
                contextWindow = 262_144,
                systemPrompt = "你是手机 Agent",
                terminalTools = true,
                browserTools = true,
                deviceDirectTools = true,
                deviceSensitiveReadTools = true,
                deviceSensitiveActionTools = true,
                thinkingEnabled = true,
                reasoningEffort = ReasoningEffort.HIGH,
                reasoningCapabilities = ModelReasoningCapabilities(
                    supportedEfforts = listOf(ReasoningEffort.HIGH),
                    canDisable = true,
                ),
                extraBodyJson = """{"thinking_budget":256}""",
            ),
            images = listOf(
                AgentToolProtocol.ModelImage(
                    reference = "data:image/png;base64,abc",
                    mimeType = "image/png",
                    bytes = 123,
                    width = 1080,
                    height = 2400,
                    source = "screenshot",
                )
            ),
            history = listOf(
                ConversationMessage(
                    role = "user",
                    content = "上一轮问题",
                ),
                ConversationMessage(
                    role = "assistant",
                    content = "上一轮回答",
                ),
            ),
            handoff = AgentRuntimeWire.EntryHandoff(
                id = "handoff-1",
                source = "overlay",
                payload = """{"package":"com.tencent.mm"}""",
            ),
        )

        val bundle = AgentRuntimeWire.toLegacyBundle(request)
        assertEquals(true, bundle.containsKey("browser_tools"))
        assertEquals(true, bundle.getBoolean("browser_tools"))
        val roundTripped = AgentRuntimeWire.runRequestFromBundle(bundle)

        assertEquals(request, roundTripped)
        assertEquals(262_144, roundTripped.config.contextWindow)
        assertEquals(ReasoningEffort.HIGH, roundTripped.config.reasoningEffort)
    }

    @Test
    fun structuredOutputCapabilitySurvivesLegacyHandoffAndDefaultsOff() {
        val request = RuntimeModelTasks.request(
            RuntimeModelTaskKind.SKILL,
            ModelConfig(
                baseUrl = "https://api.example.com/v1",
                apiKey = "test-key",
                model = "fixture",
                systemPrompt = "",
                supportsStructuredOutput = true,
            ),
            instruction = "Return a JSON object.",
            input = "Synthetic workflow.",
            ownerId = "run-skill",
        )
        val bundle = AgentRuntimeWire.toLegacyBundle(request)
        assertEquals(true, AgentRuntimeWire.runRequestFromBundle(bundle).config.supportsStructuredOutput)
        bundle.remove("supports_structured_output")
        assertEquals(false, AgentRuntimeWire.runRequestFromBundle(bundle).config.supportsStructuredOutput)
    }

    @Test
    fun legacyRunRequestBundleDefaultsBrowserToolsToEnabled() {
        val request = AgentRuntimeWire.RunRequest(
            runId = "run-legacy",
            prompt = "读取网页",
            config = ModelConfig(
                baseUrl = "https://api.openai.com/v1",
                apiKey = "test-key",
                model = "gpt-test",
                systemPrompt = "你是手机 Agent",
                browserTools = false,
            ),
            images = emptyList(),
        )
        val legacyBundle = AgentRuntimeWire.toLegacyBundle(request).apply {
            remove("browser_tools")
            remove("context_window")
            remove("reasoning_effort")
            putBoolean("thinking_enabled", true)
        }

        val roundTripped = AgentRuntimeWire.runRequestFromBundle(legacyBundle)

        assertEquals(true, roundTripped.config.browserTools)
        assertNull(roundTripped.config.contextWindow)
        assertEquals(ReasoningEffort.DEFAULT, roundTripped.config.reasoningEffort)
    }

    @Test
    fun legacyRunRequestUsesSafeDeviceToolDefaults() {
        val request = AgentRuntimeWire.RunRequest(
            runId = "run-legacy-device-tools",
            prompt = "查看设备状态",
            config = ModelConfig(
                baseUrl = "https://api.openai.com/v1",
                apiKey = "test-key",
                model = "gpt-test",
                systemPrompt = "你是手机 Agent",
                deviceDirectTools = false,
                deviceSensitiveReadTools = true,
                deviceSensitiveActionTools = true,
            ),
            images = emptyList(),
        )
        val legacyBundle = AgentRuntimeWire.toLegacyBundle(request).apply {
            remove("device_direct_tools")
            remove("device_sensitive_read_tools")
            remove("device_sensitive_action_tools")
        }

        val config = AgentRuntimeWire.runRequestFromBundle(legacyBundle).config

        assertEquals(true, config.deviceDirectTools)
        assertEquals(false, config.deviceSensitiveReadTools)
        assertEquals(false, config.deviceSensitiveActionTools)
    }

    @Test
    fun browserToolArgumentsSummaryOmitsSensitiveInputAndUrlParts() {
        val summary = AgentTraceFormatter().summarizeBrowserArguments(
            """{"action":"type","url":"https://user:password@example.com/private?q=token#fragment","text":"secret input"}"""
        )

        assertEquals("输入内容 · example.com", summary)
    }

    @Test
    fun browserToolResultSummaryKeepsSafeMetadataAndFailureState() {
        val content = """{"ok":%s,"action":"get_readable","url":"https://user:password@example.com/private?q=token#fragment","title":"Example","text":"secret body","elements":[{},{}],"truncated":true}"""

        val failure = AgentTraceFormatter().summarizeResult(
            toolName = "browser_use",
            result = AgentToolProtocol.ToolResult(content = content.format("false")),
        )
        assertEquals("失败", failure)

        val success = AgentTraceFormatter().summarizeResult(
            toolName = "browser_use",
            result = AgentToolProtocol.ToolResult(content = content.format("true")),
        )
        assertEquals("已提取正文 · example.com · 《Example》 · 约 11 字 · 2 个元素 · 已截断", success)

        listOf("user:password", "secret body", "private", "token", "ok=").forEach { leaked ->
            assertTrue("$leaked leaked: $success", !success.contains(leaked))
            assertTrue("$leaked leaked: $failure", !failure.contains(leaked))
        }
    }

    @Test
    fun openUriArgumentsSummaryOmitsPathCredentialsAndQuery() {
        val summary = AgentTraceFormatter().summarizeOpenUriArguments(
            """{"uri":"https://user:password@example.com/private/access_token/value?q=secret#fragment"}"""
        )

        assertEquals("交给外部应用 · https · example.com", summary)
    }

    @Test
    fun supplementCorrelationSurvivesRuntimeAdmissionAndWireProjection() {
        val received = mutableListOf<AgentEvent>()
        val session = AgentRuntimeSession("chat-supplement", AgentRunController(), eventSink = received::add)
        val event = AgentEvent.UserSupplementReceived(1, "补充细节", "queue-chat")
        assertEquals(event, session.steer(event.text) { event })
        assertEquals(event.text, session.controller.pollSteeringMessage()?.text)
        assertEquals(event, AgentRuntimeWire.eventFromBundle(AgentRuntimeWire.eventToBundle(received.single())))
        val legacy = event.copy(queueId = null)
        assertEquals(legacy, AgentRuntimeWire.eventFromBundle(AgentRuntimeWire.eventToBundle(legacy)))
    }

    @Test
    fun eventBundleRoundTripPreservesReasoningAndUsage() {
        val events = listOf(
            AgentEvent.AssistantBlockStart(
                round = 2,
                kind = AgentEvent.AssistantBlockKind.THINKING,
                index = 0,
            ),
            AgentEvent.AssistantBlockDelta(
                round = 2,
                kind = AgentEvent.AssistantBlockKind.THINKING,
                index = 0,
                deltaChars = 4,
                delta = "思考",
            ),
            AgentEvent.AssistantBlockEnd(
                round = 2,
                kind = AgentEvent.AssistantBlockKind.THINKING,
                index = 0,
                contentChars = 4,
                replacementContent = "思考",
            ),
            AgentEvent.AssistantReceived(
                round = 2,
                contentChars = 12,
                reasoningContent = "完整思考内容",
                toolNames = listOf("observe_screen", "input_text"),
            ),
            AgentEvent.UsageReceived(
                round = 2,
                usage = AgentTokenUsage(
                    contextTokens = 4096,
                    inputTokens = 1200,
                    outputTokens = 320,
                    reasoningTokens = 80,
                    cachedTokens = 900,
                    billingBasis = AgentBillingTokens.ANTHROPIC,
                    cacheWriteTokens = 12,
                    toolUseTokens = 0,
                ),
            ),
            AgentEvent.ToolStarted(
                round = 2,
                toolCallId = "call_abc",
                name = "run_command",
                argsPreview = "执行命令 · Android · root",
                command = "pm list packages | head",
            ),
            AgentEvent.ToolFinished(
                round = 2,
                toolCallId = "call_abc",
                name = "observe_screen",
                resultSummary = "ok=true, chars=120",
                imageCount = 1,
                imageBytes = 2048,
                success = true,
            ),
            // 旧版本 Runtime 不发送 success 字段，缺省事件也必须完整往返
            AgentEvent.ToolFinished(
                round = 2,
                toolCallId = "call_legacy",
                name = "tap",
                resultSummary = "ok=false, chars=24",
                imageCount = 0,
                imageBytes = 0,
            ),
        )

        events.forEach { event ->
            assertEquals(event, AgentRuntimeWire.eventFromBundle(AgentRuntimeWire.eventToBundle(event)))
        }
    }

    @Test
    fun runResultBundleRoundTripPreservesReasoningContent() {
        val result = AgentRuntimeWire.RunResult(
            runId = "run-1",
            ok = true,
            content = "最终回答",
            reasoningContent = "先分析问题，再调用工具，最后总结。",
            transcript = listOf(
                ConversationMessage(
                    role = "assistant",
                    content = "最终回答",
                    reasoningContent = "先分析问题，再调用工具，最后总结。",
                )
            ),
        )

        val roundTripped = AgentRuntimeWire.runResultFromBundle(AgentRuntimeWire.toBundle(result))

        assertEquals(result, roundTripped)
    }

    @Test
    fun entryHandoffBundleRoundTripPreservesEntrySurfacePolicy() {
        val handoff = AgentRuntimeWire.EntryHandoff(
            id = "handoff-1",
            source = "breeno",
            payload = """{"userText":"打开微信"}""",
            dismissEntrySurfaceOnForegroundOperation = true,
        )

        val roundTripped = AgentRuntimeWire.entryHandoffFromBundle(AgentRuntimeWire.toBundle(handoff))

        assertEquals(handoff, roundTripped)
    }

    @Test
    fun entryHandoffDefaultsToKeepingEntrySurfaceVisible() {
        val handoff = AgentRuntimeWire.entryHandoffFromBundle(
            AgentRuntimeWire.toBundle(
                AgentRuntimeWire.EntryHandoff(
                    id = "handoff-1",
                    source = "app",
                    payload = "{}",
                )
            )
        )

        assertEquals(false, handoff.dismissEntrySurfaceOnForegroundOperation)
    }

    @Test
    fun legacyBreenoHandoffDefaultsToDismissingEntrySurface() {
        val bundle = AgentRuntimeWire.toBundle(
            AgentRuntimeWire.EntryHandoff(
                id = "handoff-1",
                source = "breeno",
                payload = "{}",
            )
        ).apply {
            remove("handoff_dismiss_entry_surface_on_foreground_operation")
        }

        val handoff = AgentRuntimeWire.entryHandoffFromBundle(bundle)

        assertEquals(true, handoff.dismissEntrySurfaceOnForegroundOperation)
    }

    @Test
    fun legacyNonBreenoHandoffDefaultsToKeepingEntrySurfaceVisible() {
        val bundle = AgentRuntimeWire.toBundle(
            AgentRuntimeWire.EntryHandoff(
                id = "handoff-1",
                source = "app",
                payload = "{}",
            )
        ).apply {
            remove("handoff_dismiss_entry_surface_on_foreground_operation")
        }

        val handoff = AgentRuntimeWire.entryHandoffFromBundle(bundle)

        assertEquals(false, handoff.dismissEntrySurfaceOnForegroundOperation)
    }

    @Test
    fun largeAgentEventsOffloadViaFdToStayBelowBinderLimit() {
        val cacheDir = RuntimeEnvironment.getApplication().cacheDir
        val hugeDelta = "X".repeat(200_000)
        val hugeSummary = "S".repeat(120_000)
        val deltaEvent = AgentEvent.AssistantBlockDelta(1, AgentEvent.AssistantBlockKind.TEXT, 0, hugeDelta.length, hugeDelta)
        val toolEvent = AgentEvent.ToolFinished(
            round = 1,
            toolCallId = "call-big",
            name = "terminal",
            resultSummary = hugeSummary,
            imageCount = 0,
            imageBytes = 0,
            success = true,
        )

        for (event in listOf(deltaEvent, toolEvent)) {
            val bundle = AgentRuntimeWire.eventToBundle(event, payloadDirectory = cacheDir)
            val parcel = Parcel.obtain()
            val parcelBytes = try {
                bundle.writeToParcel(parcel, 0)
                parcel.dataSize()
            } finally {
                parcel.recycle()
            }
            assertTrue("Event bundle parcel must stay compact (< 64 KB), actual=$parcelBytes", parcelBytes < 64 * 1024)
            assertEquals(event, AgentRuntimeWire.eventFromBundle(bundle))
        }
    }

    @Test
    fun startRequestDoesNotDuplicateLargeHistoryInlineAndCapsBelowOnewayLimit() {
        val cacheDir = RuntimeEnvironment.getApplication().cacheDir
        val largeHistory = (1..25).map { idx ->
            ConversationMessage("user", "turn-$idx-" + "H".repeat(2_000))
        }
        val request = AgentRuntimeWire.RunRequest(
            runId = "run-big-history",
            prompt = "继续",
            config = ModelConfig(
                baseUrl = "https://example.invalid/v1",
                apiKey = "test-key",
                model = "test-model",
                systemPrompt = "",
                reasoningEffort = ReasoningEffort.OFF,
            ),
            images = emptyList(),
            history = largeHistory,
            resumeFromApproval = true,
            resumedFromRunId = "run-origin-1",
        )
        val bundle = AgentRuntimeWire.toBundle(request, emptyList(), payloadDirectory = cacheDir)
        assertFalse("Must not duplicate KEY_HISTORY when history_json FD is attached", bundle.containsKey("history"))
        val parcel = Parcel.obtain()
        val parcelBytes = try {
            bundle.writeToParcel(parcel, 0)
            parcel.dataSize()
        } finally {
            parcel.recycle()
        }
        assertTrue("Start request parcel must stay well below 384 KB, actual=$parcelBytes", parcelBytes < 384 * 1024)
        val decoded = AgentRuntimeWire.runRequestFromBundle(bundle)
        assertEquals(largeHistory, decoded.history)
        assertTrue(decoded.resumeFromApproval)
        assertEquals("run-origin-1", decoded.resumedFromRunId)
    }

    @Test
    fun largeRunResultOffloadsWithoutDuplicatingInlineContentAndBatchBundlesStayBelow256Kb() {
        val cacheDir = RuntimeEnvironment.getApplication().cacheDir
        val hugeContent = "R".repeat(220_000)
        val hugeReasoning = "T".repeat(120_000)
        val result = AgentRuntimeWire.RunResult(
            runId = "run-big-result",
            ok = true,
            content = hugeContent,
            reasoningContent = hugeReasoning,
            transcript = listOf(ConversationMessage("assistant", hugeContent)),
        )
        val resultBundle = AgentRuntimeWire.toBundle(result, payloadDirectory = cacheDir)
        assertTrue("Inline content must not duplicate FD payload", resultBundle.getString("content").orEmpty().isEmpty())
        assertTrue("Inline reasoning must not duplicate FD payload", resultBundle.getString("reasoning_content").orEmpty().isEmpty())
        assertTrue("Inline transcript must not duplicate FD payload", resultBundle.getString("transcript_json").orEmpty().isEmpty())
        val parcel = Parcel.obtain()
        val resultParcelBytes = try {
            resultBundle.writeToParcel(parcel, 0)
            parcel.dataSize()
        } finally {
            parcel.recycle()
        }
        assertTrue("Result bundle parcel must stay compact (< 64 KB), actual=$resultParcelBytes", resultParcelBytes < 64 * 1024)
        assertEquals(result, AgentRuntimeWire.runResultFromBundle(resultBundle))

        val manyCompleted = (1..200).map { i ->
            AgentRuntimeWire.CompletedRun(
                AgentRuntimeWire.EntryHandoff("h-$i", AgentRuntimeWire.AGENT_UI_HANDOFF_SOURCE, "p".repeat(3_000)),
                AgentRuntimeWire.RunResult("r-$i", true, "c".repeat(3_000)),
                i.toLong(),
            )
        }
        val completedBundle = AgentRuntimeWire.completedRunsToBundle(manyCompleted)
        val p2 = Parcel.obtain()
        val completedBytes = try {
            completedBundle.writeToParcel(p2, 0)
            p2.dataSize()
        } finally {
            p2.recycle()
        }
        assertTrue("completedRunsToBundle must stay < 256 KB, actual=$completedBytes", completedBytes < 256 * 1024)
        assertTrue(AgentRuntimeWire.completedRunsFromBundle(completedBundle).isNotEmpty())

        val manyActive = (1..200).map { i ->
            AgentRuntimeWire.ActiveRunSnapshot(
                runId = "active-$i",
                conversationId = "conv-$i",
                phase = AgentRuntimeWire.RunPhase.Running,
                handoffSource = AgentRuntimeWire.AGENT_UI_HANDOFF_SOURCE,
                hostStatesJson = """[{"s":"${"a".repeat(3_000)}"}]""",
            )
        }
        val activeBundle = AgentRuntimeWire.activeRunsToBundle(manyActive)
        val p3 = Parcel.obtain()
        val activeBytes = try {
            activeBundle.writeToParcel(p3, 0)
            p3.dataSize()
        } finally {
            p3.recycle()
        }
        assertTrue("activeRunsToBundle must stay < 256 KB, actual=$activeBytes", activeBytes < 256 * 1024)
        assertTrue(AgentRuntimeWire.activeRunsFromBundle(activeBundle).isNotEmpty())
    }

    @Test
    fun agentEventJsonCodecPreservesDoubleTpsAndRuntimeRunDaoChunksLargeInFlightEvent() = kotlinx.coroutines.runBlocking {
        val metricsEvent = AgentEvent.UsageReceived(
            round = 1,
            generationTokensPerSecond = 45.0,
            usage = AgentTokenUsage(
                localRuntime = LocalRuntimeMetrics(
                    backend = LocalRuntimeBackend.CPU,
                    modelFormat = "gguf",
                    modelId = "qwen3-local",
                    firstTokenMs = 420L,
                    tokensPerSecond = 24.75,
                ),
            ),
        )
        val decodedEvent = AgentEventJsonCodec.decode(AgentEventJsonCodec.encode(metricsEvent)) as AgentEvent.UsageReceived
        assertEquals(24.75, decodedEvent.usage.localRuntime?.tokensPerSecond ?: 0.0, 0.0001)
        assertEquals(45.0, decodedEvent.generationTokensPerSecond!!, 0.0001)

        val ctx = RuntimeEnvironment.getApplication()
        io.github.mangi.nexo.storage.DatabaseRegistry.deleteAllForTests(ctx)
        try {
            val dao = io.github.mangi.nexo.storage.NexoRunDatabase.get(ctx).runtimeRunDao()
            val runId = "inflight-chunk-test"
            val now = System.currentTimeMillis()
            dao.upsertInFlightRun(
                io.github.mangi.nexo.data.db.RuntimeInFlightRunEntity(
                    runId = runId,
                    ownerInstanceId = "owner-test",
                    handoffId = "h-chunk",
                    handoffSource = AgentRuntimeWire.AGENT_UI_HANDOFF_SOURCE,
                    handoffPayload = "{}",
                    dismissEntrySurface = false,
                    createdAt = now,
                    updatedAt = now,
                ),
            )
            val hugeEventJson = """{"type":"assistant_delta","delta":"${"Z".repeat(300_000)}"}"""
            dao.insertInFlightEvent(
                io.github.mangi.nexo.data.db.RuntimeInFlightEventEntity(
                    runId = runId,
                    sortIndex = 0,
                    eventJson = hugeEventJson,
                ),
            )
            val rawRow = dao.inFlightRunRows().single { it.run.runId == runId }.events.single()
            assertTrue("Large eventJson should be stored as a chunk ref", rawRow.eventJson.length < 256)
            val restored = dao.inFlightRuns().single { it.run.runId == runId }.events.single()
            assertEquals(hugeEventJson, restored.eventJson)
            dao.deleteInFlightRun(runId)
        } finally {
            io.github.mangi.nexo.storage.DatabaseRegistry.deleteAllForTests(ctx)
        }
    }
}
