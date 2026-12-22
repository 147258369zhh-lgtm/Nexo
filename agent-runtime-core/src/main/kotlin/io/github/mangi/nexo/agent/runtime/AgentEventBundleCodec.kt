package io.github.mangi.nexo.agent.runtime

import android.os.Bundle
import io.github.zhh_lgtm.nexo.metrics.LocalRuntimeBackend
import io.github.zhh_lgtm.nexo.metrics.LocalRuntimeMetrics
import java.io.File

/** [AgentEvent] 与跨进程 [Bundle] 的双向编解码，从 [AgentRuntimeWire] 拆分以保持单文件精简。 */
object AgentEventBundleCodec {
    private const val KEY_TYPE = "type"
    private const val MAX_DRAIN_CONTENT_CHARS = 16_000

    private fun Bundle.putWireText(key: String, value: String, payloadDirectory: File?) {
        AgentWireText.put(this, key, value, payloadDirectory)
    }

    fun eventToBundle(event: AgentEvent, payloadDirectory: File? = null): Bundle = Bundle().apply {
        when (event) {
            is AgentEvent.AccessibilityWaiting -> {
                putString(KEY_TYPE, "accessibility_wait")
                putInt("outage", event.outage)
                putString("phase", event.phase.wireValue)
            }
            is AgentEvent.GuiControlChanged -> {
                putString(KEY_TYPE, "gui_control_changed")
                putString("status", event.status.wireValue)
            }
            is AgentEvent.ApprovalChanged -> {
                putString(KEY_TYPE, "approval_changed")
                putString("approval_id", event.approvalId)
                putString("tool_name", event.toolName)
                putString("phase", event.phase.name)
            }
            is AgentEvent.RunStarted -> {
                putString(KEY_TYPE, "run_started")
                putInt("initial_images", event.initialImages)
                putInt("initial_image_bytes", event.initialImageBytes)
                putInt("tool_count", event.toolCount)
                putBoolean("terminal_tools", event.terminalTools)
            }
            is AgentEvent.RoundStarted -> {
                putString(KEY_TYPE, "round_started")
                putInt("round", event.round)
                putInt("message_count", event.messageCount)
            }
            is AgentEvent.ContextCompaction -> {
                putString(KEY_TYPE, "context_compaction")
                putString("operation_id", event.operationId)
                putString("phase", event.phase)
                event.tokensBefore?.let { putInt("tokens_before", it) }
                event.tokensAfter?.let { putInt("tokens_after", it) }
                putString("reason_code", event.reasonCode)
                putString("diagnostic_code", event.diagnosticCode)
                if (event.summary.isNotBlank()) putString("compaction_summary", event.summary)
            }
            is AgentEvent.ModelRetryScheduled -> {
                putString(KEY_TYPE, "model_retry_scheduled")
                putInt("round", event.round)
                putInt("attempt", event.attempt)
                putInt("max_attempts", event.maxAttempts)
                putInt("delay_ms", event.delayMs)
                putString("reason_code", event.reasonCode)
                event.fromProvider?.let { putString("from_provider", it) }
                event.fromModel?.let { putString("from_model", it) }
                event.toProvider?.let { putString("to_provider", it) }
                event.toModel?.let { putString("to_model", it) }
                event.switchBackAfterMs?.let { putLong("switch_back_ms", it) }
            }
            is AgentEvent.ProviderRequestStarted -> {
                putString(KEY_TYPE, "provider_request_started")
                putInt("round", event.round)
            }
            is AgentEvent.ProviderResponseStarted -> {
                putString(KEY_TYPE, "provider_response_started")
                putInt("round", event.round)
                putInt("http_code", event.httpCode)
                event.upstreamProvider?.takeIf { it.isNotBlank() }?.let { putString("upstream_provider", it.take(128)) }
                event.upstreamAccount?.takeIf { it.isNotBlank() }?.let { putString("upstream_account", it.take(128)) }
                event.upstreamModel?.takeIf { it.isNotBlank() }?.let { putString("upstream_model", it.take(128)) }
                event.routeFallback?.takeIf { it.isNotBlank() }?.let { putString("route_fallback", it.take(128)) }
            }
            is AgentEvent.AssistantBlockStart -> {
                putString(KEY_TYPE, "assistant_block_start")
                putInt("round", event.round)
                putString("kind", event.kind.name)
                putInt("index", event.index)
                putString("block_id", event.blockId)
                putString("name", event.name)
            }
            is AgentEvent.AssistantBlockDelta -> {
                putString(KEY_TYPE, "assistant_block_delta")
                putInt("round", event.round)
                putString("kind", event.kind.name)
                putInt("index", event.index)
                putInt("delta_chars", event.deltaChars)
                putWireText("delta", event.delta, payloadDirectory)
            }
            is AgentEvent.AssistantBlockEnd -> {
                putString(KEY_TYPE, "assistant_block_end")
                putInt("round", event.round)
                putString("kind", event.kind.name)
                putInt("index", event.index)
                putString("block_id", event.blockId)
                putString("name", event.name)
                putInt("content_chars", event.contentChars)
                event.replacementContent?.let { putWireText("replacement_content", it, payloadDirectory) }
            }
            is AgentEvent.SearchSuggestions -> {
                require(SearchSuggestionsPayload.isValidHtml(event.html)) { "SEARCH_SUGGESTIONS_INVALID_PAYLOAD" }
                putString(KEY_TYPE, "search_suggestions")
                putInt("round", event.round)
                putInt("index", event.index)
                putWireText("html", event.html, payloadDirectory)
            }
            is AgentEvent.AssistantReceived -> {
                putString(KEY_TYPE, "assistant_received")
                putInt("round", event.round)
                putInt("content_chars", event.contentChars)
                putWireText("reasoning_content", event.reasoningContent, payloadDirectory)
                putStringArrayList("tool_names", ArrayList(event.toolNames))
                if (event.artifacts.isNotEmpty()) putString("artifacts", AgentArtifactReferenceCodec.encode(event.artifacts).toString())
            }
            is AgentEvent.UsageReceived -> {
                putString(KEY_TYPE, "usage_received")
                putInt("round", event.round)
                putTokenUsage(event.usage)
                event.generationTokensPerSecond?.let { putDouble("generation_tps", it) }
            }
            is AgentEvent.UserSupplementReceived -> {
                putString(KEY_TYPE, "user_supplement_received")
                putInt("index", event.index)
                putWireText("text", event.text, payloadDirectory)
                putString("queue_id", event.queueId)
            }
            is AgentEvent.ToolStarted -> {
                putString(KEY_TYPE, "tool_started")
                putInt("round", event.round)
                putString("tool_call_id", event.toolCallId)
                putString("name", event.name)
                putWireText("args_preview", event.argsPreview, payloadDirectory)
                event.command?.let { putWireText("command", it, payloadDirectory) }
            }
            is AgentEvent.ToolFinished -> {
                putString(KEY_TYPE, "tool_finished")
                putInt("round", event.round)
                putString("tool_call_id", event.toolCallId)
                putString("name", event.name)
                putWireText("result_summary", event.resultSummary, payloadDirectory)
                putInt("image_count", event.imageCount)
                putInt("image_bytes", event.imageBytes)
                event.success?.let { putBoolean("success", it) }
                if (event.effectUnknown) putBoolean("effect_unknown", true)
                event.command?.let {
                    val value = if (payloadDirectory != null) it else AgentWireText.boundedText(it, MAX_DRAIN_CONTENT_CHARS)
                    putWireText("command", value, payloadDirectory)
                }
                event.artifactId?.let { putString("artifact_id", it) }
                event.artifactName?.let { putString("artifact_name", it) }
                if (event.artifacts.isNotEmpty()) putString("artifacts", AgentArtifactReferenceCodec.encode(event.artifacts).toString())
                event.workflowReference?.let { putString("workflow_reference", it) }
                event.settingsAuditId?.let { putString("settings_audit_id", it) }
            }
            is AgentEvent.SubagentProgress -> {
                putString(KEY_TYPE, "subagent_progress")
                putInt("round", event.round)
                putString("tool_call_id", event.toolCallId)
                putString("subagent_id", event.subagentId)
                putString("subagent_type", event.subagentType)
                val value = if (payloadDirectory != null) event.snapshotJson else AgentWireText.boundedText(event.snapshotJson, MAX_DRAIN_CONTENT_CHARS)
                putWireText("snapshot_json", value, payloadDirectory)
            }
            is AgentEvent.SubagentQueued -> {
                putString(KEY_TYPE, "subagent_queued")
                putInt("round", event.round)
                putString("tool_call_id", event.toolCallId)
                putString("subagent_type", event.subagentType)
                putInt("max_parallel_agents", event.maxParallelAgents)
                putInt("queue_position", event.queuePosition)
            }
            is AgentEvent.SubagentAdmitted -> {
                putString(KEY_TYPE, "subagent_admitted")
                putInt("round", event.round)
                putString("tool_call_id", event.toolCallId)
                putString("subagent_type", event.subagentType)
                putLong("waited_millis", event.waitedMillis)
            }
            is AgentEvent.HostedToolStarted -> {
                putString(KEY_TYPE, "hosted_tool_started")
                putInt("round", event.round)
                putString("tool_call_id", event.toolCallId)
                putString("name", event.name)
            }
            is AgentEvent.HostedToolFinished -> {
                putString(KEY_TYPE, "hosted_tool_finished")
                putInt("round", event.round)
                putString("tool_call_id", event.toolCallId)
                putString("name", event.name)
                putBoolean("success", event.success)
            }
            is AgentEvent.ToolImagesAttached -> {
                putString(KEY_TYPE, "tool_images_attached")
                putInt("round", event.round)
                putString("tool_name", event.toolName)
                putInt("image_count", event.imageCount)
                putInt("image_bytes", event.imageBytes)
            }
            is AgentEvent.RunFinished -> {
                putString(KEY_TYPE, "run_finished")
                putInt("round", event.round)
                putInt("content_chars", event.contentChars)
            }
            is AgentEvent.RunFailed -> {
                putString(KEY_TYPE, "run_failed")
                putWireText("reason", event.reason, payloadDirectory)
            }
        }
    }

    fun eventFromBundle(bundle: Bundle): AgentEvent? = try {
        decodeEventFromBundle(bundle)
    } finally {
        AgentWireText.close(bundle)
    }

    private fun decodeEventFromBundle(bundle: Bundle): AgentEvent? = when (bundle.getString(KEY_TYPE)) {
        "approval_changed" -> RunApprovalPhase.entries.firstOrNull {
            it.name == bundle.getString("phase")
        }?.let { phase ->
            AgentEvent.ApprovalChanged(
                bundle.getString("approval_id").orEmpty(),
                bundle.getString("tool_name").orEmpty(),
                phase,
            )
        }
        "accessibility_wait" -> io.github.mangi.nexo.agent.accessibility.AccessibilityWaitPhase
            .fromWireValue(bundle.getString("phase").orEmpty())
            ?.let { AgentEvent.AccessibilityWaiting(bundle.getInt("outage"), it) }
        "gui_control_changed" -> GuiControlStatus.fromWireValue(bundle.getString("status").orEmpty())
            ?.let { AgentEvent.GuiControlChanged(it) }
        "run_started" -> AgentEvent.RunStarted(
            initialImages = bundle.getInt("initial_images"),
            initialImageBytes = bundle.getInt("initial_image_bytes"),
            toolCount = bundle.getInt("tool_count"),
            terminalTools = bundle.getBoolean("terminal_tools"),
        )
        "round_started" -> AgentEvent.RoundStarted(
            round = bundle.getInt("round"),
            messageCount = bundle.getInt("message_count"),
        )
        "context_compaction" -> AgentEvent.ContextCompaction(
            operationId = bundle.getString("operation_id").orEmpty(),
            phase = bundle.getString("phase").orEmpty(),
            tokensBefore = bundle.optionalInt("tokens_before"),
            tokensAfter = bundle.optionalInt("tokens_after"),
            reasonCode = bundle.getString("reason_code").orEmpty(),
            summary = bundle.getString("compaction_summary").orEmpty(),
            diagnosticCode = bundle.getString("diagnostic_code").orEmpty(),
        )
        "model_retry_scheduled" -> AgentEvent.ModelRetryScheduled(
            round = bundle.getInt("round"),
            attempt = bundle.getInt("attempt", 1),
            maxAttempts = bundle.getInt("max_attempts", 3),
            delayMs = bundle.getInt("delay_ms", 2_000),
            reasonCode = bundle.getString("reason_code").orEmpty(),
            fromProvider = bundle.getString("from_provider"),
            fromModel = bundle.getString("from_model"),
            toProvider = bundle.getString("to_provider"),
            toModel = bundle.getString("to_model"),
            switchBackAfterMs = if (bundle.containsKey("switch_back_ms")) bundle.getLong("switch_back_ms") else null,
        )
        "provider_request_started" -> AgentEvent.ProviderRequestStarted(round = bundle.getInt("round"))
        "provider_response_started" -> AgentEvent.ProviderResponseStarted(
            round = bundle.getInt("round"),
            httpCode = bundle.getInt("http_code"),
            upstreamProvider = bundle.getString("upstream_provider")?.take(128),
            upstreamAccount = bundle.getString("upstream_account")?.take(128),
            upstreamModel = bundle.getString("upstream_model")?.take(128),
            routeFallback = bundle.getString("route_fallback")?.take(128),
        )
        "assistant_block_start" -> AgentEvent.AssistantBlockStart(
            round = bundle.getInt("round"),
            kind = AgentEvent.AssistantBlockKind.valueOf(bundle.getString("kind").orEmpty()),
            index = bundle.getInt("index"),
            blockId = bundle.getString("block_id"),
            name = bundle.getString("name"),
        )
        "assistant_block_delta" -> AgentEvent.AssistantBlockDelta(
            round = bundle.getInt("round"),
            kind = AgentEvent.AssistantBlockKind.valueOf(bundle.getString("kind").orEmpty()),
            index = bundle.getInt("index"),
            deltaChars = bundle.getInt("delta_chars"),
            delta = AgentWireText.read(bundle, "delta").orEmpty(),
        )
        "assistant_block_end" -> AgentEvent.AssistantBlockEnd(
            round = bundle.getInt("round"),
            kind = AgentEvent.AssistantBlockKind.valueOf(bundle.getString("kind").orEmpty()),
            index = bundle.getInt("index"),
            blockId = bundle.getString("block_id"),
            name = bundle.getString("name"),
            contentChars = bundle.getInt("content_chars"),
            replacementContent = AgentWireText.read(bundle, "replacement_content"),
        )
        "search_suggestions" -> AgentWireText.read(bundle, "html")
            ?.takeIf(SearchSuggestionsPayload::isValidHtml)
            ?.let { html ->
                AgentEvent.SearchSuggestions(bundle.getInt("round"), bundle.getInt("index"), html)
                    .takeIf { it.round >= 0 && it.index >= 0 }
            }
        "assistant_received" -> AgentEvent.AssistantReceived(
            round = bundle.getInt("round"),
            contentChars = bundle.getInt("content_chars"),
            reasoningContent = AgentWireText.read(bundle, "reasoning_content").orEmpty(),
            toolNames = bundle.getStringArrayList("tool_names").orEmpty(),
            artifacts = AgentArtifactReferenceCodec.decode(bundle.getString("artifacts")),
        )
        "usage_received" -> AgentEvent.UsageReceived(
            round = bundle.getInt("round"),
            usage = bundle.getTokenUsage(),
            generationTokensPerSecond = bundle.optionalDouble("generation_tps"),
        )
        "user_supplement_received" -> AgentEvent.UserSupplementReceived(
            index = bundle.getInt("index"),
            text = AgentWireText.read(bundle, "text").orEmpty(),
            queueId = bundle.getString("queue_id"),
        )
        "tool_started" -> AgentEvent.ToolStarted(
            round = bundle.getInt("round"),
            toolCallId = bundle.getString("tool_call_id").orEmpty(),
            name = bundle.getString("name").orEmpty(),
            argsPreview = AgentWireText.read(bundle, "args_preview").orEmpty(),
            command = AgentWireText.read(bundle, "command"),
        )
        "tool_finished" -> AgentEvent.ToolFinished(
            round = bundle.getInt("round"),
            toolCallId = bundle.getString("tool_call_id").orEmpty(),
            name = bundle.getString("name").orEmpty(),
            resultSummary = AgentWireText.read(bundle, "result_summary").orEmpty(),
            imageCount = bundle.getInt("image_count"),
            imageBytes = bundle.getInt("image_bytes"),
            success = if (bundle.containsKey("success")) bundle.getBoolean("success") else null,
            effectUnknown = bundle.getBoolean("effect_unknown", false),
            command = AgentWireText.read(bundle, "command"),
            artifactId = bundle.getString("artifact_id")?.takeIf { it.matches(Regex("[A-Za-z0-9][A-Za-z0-9._:-]{0,255}")) },
            artifactName = bundle.getString("artifact_name")?.take(255),
            artifacts = AgentArtifactReferenceCodec.decode(bundle.getString("artifacts")),
            workflowReference = bundle.getString("workflow_reference")?.takeIf {
                it.matches(Regex("nexo-workflow://[a-f0-9]{64}/(?:plan|goal|notepad)/[a-f0-9]{64}"))
            },
            settingsAuditId = bundle.getString("settings_audit_id")?.takeIf {
                it.length == 36 && bundle.getString("name") == "nexo_control" &&
                    bundle.getBoolean("success") && !bundle.getBoolean("effect_unknown", false)
            },
        )
        "subagent_progress" -> AgentEvent.SubagentProgress(
            round = bundle.getInt("round"),
            toolCallId = bundle.getString("tool_call_id").orEmpty(),
            subagentId = bundle.getString("subagent_id").orEmpty(),
            subagentType = bundle.getString("subagent_type").orEmpty(),
            snapshotJson = AgentWireText.read(bundle, "snapshot_json").orEmpty(),
        )
        "subagent_queued" -> AgentEvent.SubagentQueued(
            round = bundle.getInt("round"),
            toolCallId = bundle.getString("tool_call_id").orEmpty(),
            subagentType = bundle.getString("subagent_type").orEmpty(),
            maxParallelAgents = bundle.getInt("max_parallel_agents"),
            queuePosition = bundle.getInt("queue_position"),
        )
        "subagent_admitted" -> AgentEvent.SubagentAdmitted(
            round = bundle.getInt("round"),
            toolCallId = bundle.getString("tool_call_id").orEmpty(),
            subagentType = bundle.getString("subagent_type").orEmpty(),
            waitedMillis = bundle.getLong("waited_millis"),
        )
        "hosted_tool_started" -> AgentEvent.HostedToolStarted(
            round = bundle.getInt("round"),
            toolCallId = bundle.getString("tool_call_id").orEmpty(),
            name = bundle.getString("name").orEmpty(),
        )
        "hosted_tool_finished" -> AgentEvent.HostedToolFinished(
            round = bundle.getInt("round"),
            toolCallId = bundle.getString("tool_call_id").orEmpty(),
            name = bundle.getString("name").orEmpty(),
            success = bundle.getBoolean("success"),
        )
        "tool_images_attached" -> AgentEvent.ToolImagesAttached(
            round = bundle.getInt("round"),
            toolName = bundle.getString("tool_name").orEmpty(),
            imageCount = bundle.getInt("image_count"),
            imageBytes = bundle.getInt("image_bytes"),
        )
        "run_finished" -> AgentEvent.RunFinished(
            round = bundle.getInt("round"),
            contentChars = bundle.getInt("content_chars"),
        )
        "run_failed" -> AgentEvent.RunFailed(reason = AgentWireText.read(bundle, "reason").orEmpty())
        else -> null
    }

    private fun Bundle.putTokenUsage(usage: AgentTokenUsage) {
        usage.contextTokens?.let { putInt("usage_context", it) }
        usage.inputTokens?.let { putInt("usage_input", it) }
        usage.outputTokens?.let { putInt("usage_output", it) }
        usage.reasoningTokens?.let { putInt("usage_reasoning", it) }
        usage.cachedTokens?.let { putInt("usage_cache", it) }
        putInt("usage_billing_basis", usage.billingBasis)
        usage.cacheWriteTokens?.let { putInt("usage_cache_write", it) }
        usage.toolUseTokens?.let { putInt("usage_tool_use", it) }
        usage.localRuntime?.let { metrics ->
            putString("local_runtime_backend", metrics.backend.name)
            putString("local_runtime_format", metrics.modelFormat)
            putString("local_runtime_model", metrics.modelId)
            metrics.backendDetail?.let { putString("local_runtime_backend_detail", it) }
            metrics.loadMs?.let { putLong("local_runtime_load_ms", it) }
            metrics.firstTokenMs?.let { putLong("local_runtime_first_token_ms", it) }
            metrics.observedFirstTokenMs?.let { putLong("local_runtime_observed_first_token_ms", it) }
            metrics.engineFirstTokenMs?.let { putLong("local_runtime_engine_first_token_ms", it) }
            metrics.decodeRateSource?.let { putString("local_runtime_decode_rate_source", it) }
            metrics.promptTokens?.let { putInt("local_runtime_prompt_tokens", it) }
            metrics.generatedTokens?.let { putInt("local_runtime_generated_tokens", it) }
            metrics.tokensPerSecond?.let { putDouble("local_runtime_tps", it) }
            metrics.promptCacheHitTokens?.let { putInt("local_runtime_cache_hit_tokens", it) }
            metrics.promptCacheReusedTokens?.let { putInt("local_runtime_cache_reused_tokens", it) }
            metrics.kvCacheUsedTokens?.let { putInt("local_runtime_kv_used", it) }
            metrics.kvCacheCapacityTokens?.let { putInt("local_runtime_kv_capacity", it) }
            metrics.contextWindow?.let { putInt("local_runtime_context_window", it) }
            metrics.prefillMs?.let { putLong("local_runtime_prefill_ms", it) }
            metrics.decodeMs?.let { putLong("local_runtime_decode_ms", it) }
            metrics.totalMs?.let { putLong("local_runtime_total_ms", it) }
            metrics.finishReason?.let { putString("local_runtime_finish_reason", it) }
            metrics.failureCode?.let { putString("local_runtime_failure_code", it) }
            putLong("local_runtime_started_at", metrics.startedAt)
            putLong("local_runtime_completed_at", metrics.completedAt)
        }
    }

    private fun Bundle.getTokenUsage(): AgentTokenUsage = AgentTokenUsage(
        contextTokens = optionalInt("usage_context"),
        inputTokens = optionalInt("usage_input"),
        outputTokens = optionalInt("usage_output"),
        reasoningTokens = optionalInt("usage_reasoning"),
        cachedTokens = optionalInt("usage_cache"),
        billingBasis = getInt("usage_billing_basis", AgentBillingTokens.UNKNOWN),
        cacheWriteTokens = optionalInt("usage_cache_write"),
        toolUseTokens = optionalInt("usage_tool_use"),
        localRuntime = getLocalRuntimeMetrics(),
    )

    private fun Bundle.getLocalRuntimeMetrics(): LocalRuntimeMetrics? {
        val backend = getString("local_runtime_backend")
            ?.let { runCatching { LocalRuntimeBackend.valueOf(it) }.getOrNull() } ?: return null
        val format = getString("local_runtime_format")?.takeIf { it.isNotBlank() } ?: return null
        val model = getString("local_runtime_model")?.takeIf { it.isNotBlank() } ?: return null
        return LocalRuntimeMetrics(
            backend = backend, modelFormat = format, modelId = model,
            backendDetail = getString("local_runtime_backend_detail"),
            loadMs = optionalLong("local_runtime_load_ms"),
            firstTokenMs = optionalLong("local_runtime_first_token_ms"),
            observedFirstTokenMs = optionalLong("local_runtime_observed_first_token_ms"),
            engineFirstTokenMs = optionalLong("local_runtime_engine_first_token_ms"),
            decodeRateSource = getString("local_runtime_decode_rate_source"),
            promptTokens = optionalInt("local_runtime_prompt_tokens"),
            generatedTokens = optionalInt("local_runtime_generated_tokens"),
            tokensPerSecond = optionalDouble("local_runtime_tps"),
            promptCacheHitTokens = optionalInt("local_runtime_cache_hit_tokens"),
            promptCacheReusedTokens = optionalInt("local_runtime_cache_reused_tokens"),
            kvCacheUsedTokens = optionalInt("local_runtime_kv_used"),
            kvCacheCapacityTokens = optionalInt("local_runtime_kv_capacity"),
            contextWindow = optionalInt("local_runtime_context_window"),
            prefillMs = optionalLong("local_runtime_prefill_ms"),
            decodeMs = optionalLong("local_runtime_decode_ms"),
            totalMs = optionalLong("local_runtime_total_ms"),
            finishReason = getString("local_runtime_finish_reason"),
            failureCode = getString("local_runtime_failure_code"),
            startedAt = optionalLong("local_runtime_started_at") ?: 0L,
            completedAt = optionalLong("local_runtime_completed_at") ?: 0L,
        )
    }

    private fun Bundle.optionalInt(key: String): Int? = if (containsKey(key)) getInt(key) else null
    private fun Bundle.optionalLong(key: String): Long? = if (containsKey(key)) getLong(key) else null
    @Suppress("DEPRECATION")
    private fun Bundle.optionalDouble(key: String): Double? {
        if (!containsKey(key)) return null
        return when (val raw = get(key)) {
            is Number -> raw.toDouble()
            else -> getDouble(key)
        }
    }
}
