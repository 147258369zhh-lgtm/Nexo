package io.github.mangi.nexo.agent.model

import android.content.Context
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import com.google.ai.edge.litertlm.Backend
import com.google.ai.edge.litertlm.SpeculativeDecodingMode
import io.github.mangi.nexo.data.repository.LocalModelRuntimeSettings
import io.github.mangi.nexo.data.repository.LocalModelRuntimeSnapshot
import io.github.mangi.nexo.data.repository.LocalModelRuntimeState
import io.github.mangi.nexo.data.repository.LocalRuntimeBackendPolicy
import io.github.mangi.nexo.data.repository.LocalRuntimePowerPolicy
import io.github.mangi.nexo.data.repository.LocalRuntimeThermalPolicy
import io.github.mangi.nexo.agent.model.runtime.LocalModelRuntimeStateCoordinator
import io.github.mangi.nexo.agent.runtime.RunLifecycle
import io.github.mangi.nexo.agent.runtime.AgentRunCancelledException
import io.github.zhh_lgtm.nexo.metrics.LocalRuntimeBackend
import io.github.zhh_lgtm.nexo.metrics.LocalRuntimeMetrics
import java.io.Closeable
import java.util.UUID
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import org.json.JSONArray
import org.json.JSONObject

internal data class LiteRtLmTurn(
    val role: String,
    val text: String,
    val images: List<String> = emptyList(),
)

/**
 * Process-wide owner of the bundled LiteRT-LM engine. Only one large model is resident at a
 * time; conversations are short-lived snapshots of the request history, while the expensive
 * engine remains loaded until the idle timer or the user stops it.
 */
object LiteRtLmRuntimeManager : LocalTextEngine {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val inferenceDispatcher = Dispatchers.IO.limitedParallelism(1)
    private val mutex = Mutex()

    @Volatile private var appContext: Context? = null
    @Volatile private var active: ActiveRuntime? = null
    @Volatile private var busy: Boolean = false
    @Volatile private var runJournal: LiteRtRunJournal? = null

    @Synchronized
    fun initialize(context: Context) {
        synchronized(NexoLocalEngines) {
            if (runJournal != null) return
            appContext = context.applicationContext
            NexoLocalEngines.bindContext(context.applicationContext)
            NexoLocalEngines.catalog.init(context.applicationContext)
            NexoLocalEngines.crashGuard.initialize(context.applicationContext)
            QualcommNpuRuntimeManager.initialize(context.applicationContext)
            runJournal = LiteRtRunJournal(LiteRtRunFilePersistence(context.applicationContext))
        }
    }

    override fun activeRecordId(): String? = active?.takeIf { it.engine.alive }?.recordId
    override fun activeHostPid(): Int? = active?.takeIf { it.engine.alive }?.engine?.hostPid
    override fun isBusy(): Boolean = busy
    override fun idleTimeoutMs(): Long = (active?.settings?.idleUnloadMinutes ?: 10).coerceIn(1, 120) * 60_000L

    override suspend fun warmUp(
        recordId: String,
        launchKind: NativeLaunchKind,
    ): LocalModelRuntimeSnapshot = withContext(inferenceDispatcher) {
        initialize(NexoLocalEngines.requireContext())
        mutex.withLock {
            acquire(recordId, forceReload = false, launchKind = launchKind)
            LocalModelRuntimeStateHost.runtime.value
        }
    }

    override suspend fun stop(recordId: String?) {
        mutex.withLock {
            val current = active ?: return@withLock
            if (recordId != null && current.recordId != recordId) return@withLock
            active = null
            runCatching { current.close() }
            LocalModelRuntimeStateHost.publishRuntimeSnapshot(
                LocalModelRuntimeSnapshot(
                    recordId = current.recordId,
                    state = LocalModelRuntimeState.STOPPED,
                ),
            )
        }
    }

    /**
     * Runs one chat completion. The first call may take several seconds while the model is mapped
     * and initialized; callers receive pump events as soon as LiteRT-LM starts producing text.
     */
    suspend fun complete(
        recordId: String,
        systemPrompt: String,
        messages: JSONArray,
        runController: RunLifecycle,
        requestId: String,
        outputTokenCeiling: Int? = null,
        allowSpeculativeText: Boolean = false,
        onDelta: (String) -> Unit,
    ): LocalRuntimeCompletion {
        AgentModelLocalTextModelStartPolicy.requireStarted(active?.takeIf { it.engine.alive }?.recordId, recordId)
        val runId = requestId
        val digest = LiteRtRunJournal.digest(runId, recordId, systemPrompt, messages.toString(), outputTokenCeiling, allowSpeculativeText)
        val journal = checkNotNull(runJournal) { "LITERT_RUN_JOURNAL_NOT_INITIALIZED" }
        check(journal.admit(runId, recordId, digest) == LiteRtRunAdmission.NEW) { "LITERT_RUN_NO_REPLAY_OR_ID_CONFLICT" }
        return try {
            completeInternal(recordId, systemPrompt, messages, runController, requestId, digest, outputTokenCeiling, allowSpeculativeText, onDelta)
                .also { journal.finish(runId, LiteRtRunOutcome.SUCCESS) }
        } catch (failure: Throwable) {
            if (journal.record(runId)?.outcome == LiteRtRunOutcome.RUNNING) {
                val outcome = if (LiteRtWarmupCache.isUserCancellation(failure, runController.isCancelled)) {
                    LiteRtRunOutcome.CANCELED
                } else {
                    LiteRtRunOutcome.FAILED
                }
                journal.finish(runId, outcome, failure.javaClass.simpleName)
            }
            throw failure
        }
    }

    private suspend fun completeInternal(
        recordId: String,
        systemPrompt: String,
        messages: JSONArray,
        runController: RunLifecycle,
        requestId: String,
        requestDigest: String,
        outputTokenCeiling: Int?,
        allowSpeculativeText: Boolean,
        onDelta: (String) -> Unit,
    ): LocalRuntimeCompletion = withContext(inferenceDispatcher) {
        mutex.withLock {
            busy = true
            try {
            checkResources(recordId)
            AgentModelLocalTextModelStartPolicy.requireStarted(active?.takeIf { it.engine.alive }?.recordId, recordId)
            val runtime = acquire(
                recordId = recordId,
                forceReload = false,
                launchKind = NativeLaunchKind.USER,
            )
            val parsedTurns = parseTurns(messages, systemPrompt)
            require(parsedTurns.any { it.role == "user" }) { "本地模型请求中没有用户消息" }
            val outputBudget = runtime.settings.liteRtOutputBudget(outputTokenCeiling)
            val rawLastUserIndex = parsedTurns.indexOfLast { it.role == "user" }
            val rawHistory = parsedTurns.take(rawLastUserIndex)
            val rawPrompt = parsedTurns[rawLastUserIndex]
            val speculationMode = LiteRtLmSpeculationPolicy.conversationMode(
                engineMode = runtime.availableSpeculationMode,
                plainTextChat = allowSpeculativeText,
                thinking = runtime.settings.thinkingEnabled,
                hasImages = parsedTurns.any { it.images.isNotEmpty() },
            )
            val reusable = runtime.conversation?.takeIf { conversation ->
                conversation.alive && runtime.history.isNotEmpty() &&
                    runtime.conversationSpeculationMode == speculationMode &&
                    continuesRuntimeHistory(rawHistory, runtime.history) &&
                    rawHistory.filter { it.role == "system" } == runtime.history.filter { it.role == "system" } &&
                    runCatching {
                        val used = conversation.tokenCount()
                        val currentInput = LocalRuntimePromptBudget.estimateInputTokens(
                            listOf(rawPrompt),
                            LiteRtLmTurn::role,
                            LiteRtLmTurn::text,
                        ) + rawPrompt.images.size * VISION_INPUT_RESERVE_TOKENS
                        used > 0 && used + currentInput + outputBudget + CONTEXT_SAFETY_TOKENS <=
                            runtime.settings.contextWindow
                    }.getOrDefault(false)
            }
            val turns = if (reusable != null) {
                parsedTurns
            } else {
                LocalRuntimePromptBudget.fit(
                    turns = parsedTurns,
                    assembled = true,
                    contextWindow = runtime.settings.contextWindow,
                    maxOutputTokens = outputBudget,
                    additionalInputTokens = parsedTurns.sumOf {
                        it.images.size * VISION_INPUT_RESERVE_TOKENS
                    },
                    roleOf = LiteRtLmTurn::role,
                    textOf = LiteRtLmTurn::text,
                    engine = "LiteRT-LM",
                    recordId = recordId,
                ).turns
            }
            require(turns.any { it.role == "user" }) { "本地模型请求中没有用户消息" }
            val lastUserIndex = turns.indexOfLast { it.role == "user" }
            val prompt = turns[lastUserIndex].text.trim()
            val promptImages = turns[lastUserIndex].images
            require(prompt.isNotEmpty() || promptImages.isNotEmpty()) { "本地模型请求内容为空" }
            val record = requireNotNull(NexoLocalEngines.catalog.builtInDescriptor(recordId)).record
            if (promptImages.isNotEmpty()) {
                if (!record.supportsVision || !runtime.settings.imageInputEnabled) {
                    throw AgentModelFailure(
                        code = "LOCAL_VISION_DISABLED",
                        retryable = false,
                        message = "当前本地模型未启用图片输入，请在本地模型参数中开启视觉能力。",
                    )
                }
            }
            val systemInstruction = turns
                .asSequence()
                .filter { it.role == "system" }
                .map { it.text.trim() }
                .filter(String::isNotEmpty)
                .joinToString("\n\n")
            LocalModelRuntimeStateHost.publishRuntimeSnapshot(
                LocalModelRuntimeSnapshot(
                    recordId = recordId,
                    state = LocalModelRuntimeState.GENERATING,
                    backend = runtime.backendName,
                    message = "正在生成",
                    loadedAt = runtime.loadedAt,
                ),
            )
            val requestedHistory = turns.take(lastUserIndex)
            val turnLease = NexoLocalEngines.crashGuard.beginTurnAttempt(
                record = record,
                engine = NativeModelEngine.LITERT_LM,
                backend = runtime.backendId,
                phase = "conversation-create",
                processId = runtime.engine.hostPid,
                processName = runtime.engine.hostProcessName,
            )
            val conversation = try {
                reusable ?: run {
                    runController.throwIfStopped()
                    val initial = JSONArray().also { history ->
                        for (index in 0 until lastUserIndex) {
                            val turn = turns[index]
                            if (turn.role == "user" || turn.role == "assistant") {
                                history.put(LiteRtHostPayload.turn(turn.role, turn.text, turn.images))
                            }
                        }
                    }
                    val replacement = createConversation(runtime, systemInstruction, initial, speculationMode)
                    val actualMode = SpeculativeDecodingMode.valueOf(replacement.speculationMode)
                    if (actualMode != speculationMode) runtime.availableSpeculationMode = actualMode
                    runCatching { runtime.conversation?.close() }
                    runtime.conversation = replacement
                    runtime.conversationSpeculationMode = actualMode
                    runtime.history = emptyList()
                    replacement
                }
            } catch (failure: Throwable) {
                if (!runtime.engine.alive) throw handleHostLoss(runtime, turnLease, requestId, failure)
                NexoLocalEngines.crashGuard.failed(turnLease)
                restoreIdleRuntime(runtime)
                throw failure
            }
            val cancelBinding = runController.register {
                runCatching { conversation.cancel(requestId) }
            }
            val rendered = StringBuilder()
            val generationStartedAt = SystemClock.elapsedRealtime()
            var firstTokenAt: Long? = null
            val livePublisher = LocalRuntimeMetricsEstimator.createLivePublisher(
                recordId = recordId,
                backendName = runtime.backendName,
                loadedAt = runtime.loadedAt,
                generationStartedAt = generationStartedAt,
            )
            try {
                NexoLocalEngines.crashGuard.phase(
                    turnLease,
                    if (runtime.conversationSpeculationMode == SpeculativeDecodingMode.OFF) "generation" else "mtp-generation",
                )
                LocalRuntimePromptBudget.started(
                    engine = "LiteRT-LM",
                    recordId = recordId,
                    messages = turns.size,
                    inputChars = turns.sumOf { it.text.length },
                    contextWindow = runtime.settings.contextWindow,
                    maxOutputTokens = outputBudget,
                    thinking = runtime.settings.thinkingEnabled,
                )
                val generationConfig = Bundle().apply {
                    putInt("maxOutputTokens", outputBudget)
                    putBoolean("thinkingEnabled", runtime.settings.thinkingEnabled)
                    putInt("thinkingBudgetTokens", THINKING_BUDGET_TOKENS)
                }
                runController.throwIfStopped()
                val generation = conversation.generate(
                    requestId = requestId,
                    requestDigest = requestDigest,
                    turn = LiteRtHostPayload.turn("user", prompt, promptImages),
                    config = generationConfig,
                ) { delta ->
                    if (runController.isCancelled) return@generate false
                    if (firstTokenAt == null) {
                        firstTokenAt = SystemClock.elapsedRealtime()
                        LocalRuntimePromptBudget.firstToken("LiteRT-LM", recordId, firstTokenAt!! - generationStartedAt)
                    }
                    turnLease.firstTokenReceived()
                    rendered.append(delta)
                    livePublisher(rendered, firstTokenAt)
                    onDelta(delta)
                    true
                }
                runController.throwIfCancelled()
                val visible = LocalRuntimePromptBudget.visibleOutput(rendered.toString())
                if (visible.isEmpty()) {
                    throw AgentModelFailure(
                        code = "EMPTY_MODEL_RESPONSE",
                        retryable = false,
                        message = "本地模型只返回了空代码块或空白内容，请重试或更换模型。",
                    )
                }
                turnLease.completed()
                runtime.history = requestedHistory + listOf(
                    LiteRtLmTurn("user", prompt, promptImages),
                    LiteRtLmTurn("assistant", visible),
                )
                val benchmark = runCatching { conversation.benchmark() }.getOrNull()
                val contextTokenCount = generation.getInt("tokenCount", -1).takeIf { it > 0 }
                val nativePromptTokens = benchmark?.lastPrefillTokenCount?.takeIf { it >= 0 }
                val nativeTokenCount = benchmark?.lastDecodeTokenCount?.takeIf { it > 0 }
                val prefillRate = benchmark?.lastPrefillTokensPerSecond?.takeIf { it > 0.0 }
                val decodeRate = benchmark?.lastDecodeTokensPerSecond?.takeIf { it > 0.0 }
                val finishReason = if (nativeTokenCount != null && nativeTokenCount >= outputBudget) "length" else "stop"
                val metrics = LocalRuntimeMetricsEstimator.buildMetrics(
                    backend = runtime.metricBackend(),
                    modelFormat = "LITERTLM",
                    modelId = recordId,
                    backendDetail = runtime.backendName,
                    loadMs = runtime.loadDurationMs,
                    generationStartedAt = generationStartedAt,
                    firstTokenAt = firstTokenAt,
                    nativeFirstTokenMs = benchmark?.firstTokenMillis(),
                    nativePromptTokens = nativePromptTokens,
                    nativeGeneratedTokens = nativeTokenCount,
                    nativeDecodeRate = decodeRate,
                    nativePrefillMs = nativePromptTokens?.takeIf { it > 0 }?.let { tokens ->
                        prefillRate?.let { (tokens * 1_000.0 / it).toLong() }
                    },
                    nativeDecodeMs = nativeTokenCount?.takeIf { it > 0 }?.let { tokens ->
                        decodeRate?.let { (tokens * 1_000.0 / it).toLong() }
                    },
                    promptChars = turns.sumOf { it.text.length },
                    visibleOutput = visible,
                    promptCacheHitTokens = null,
                    promptCacheReusedTokens = null,
                    kvCacheUsedTokens = contextTokenCount,
                    contextWindow = runtime.settings.contextWindow,
                    finishReason = finishReason,
                )
                val finalTokenCount = metrics.generatedTokens
                val finalRate = metrics.tokensPerSecond
                LocalRuntimePromptBudget.finished(
                    engine = "LiteRT-LM",
                    recordId = recordId,
                    outputChars = visible.length,
                    tokens = finalTokenCount,
                    elapsedMs = metrics.totalMs ?: (SystemClock.elapsedRealtime() - generationStartedAt),
                    stop = "eos",
                )
                LocalModelRuntimeStateHost.publishRuntimeSnapshot(
                    LocalModelRuntimeSnapshot(
                        recordId = recordId,
                        state = LocalModelRuntimeState.READY,
                        backend = runtime.backendName,
                        message = finalRate?.let {
                            "已就绪 · ${it.formatRate()} tok/s"
                        } ?: "已就绪",
                        loadedAt = runtime.loadedAt,
                        lastTokenCount = finalTokenCount,
                        liveTokensPerSecond = finalRate,
                        liveFirstTokenMs = metrics.firstTokenMs,
                        liveGeneratedTokens = finalTokenCount,
                    ),
                )
                LocalRuntimeCompletion(
                    text = visible,
                    tokenCount = finalTokenCount,
                    contextTokenCount = contextTokenCount ?: metrics.kvCacheUsedTokens,
                    finishReason = finishReason,
                    metrics = metrics,
                )
            } catch (failure: Throwable) {
                val hostLost = !runtime.engine.alive
                val userCanceled = !hostLost && LiteRtWarmupCache.isUserCancellation(failure, runController.isCancelled)
                val mapped = if (hostLost) {
                    handleHostLoss(runtime, turnLease, requestId, failure)
                } else {
                    NexoLocalEngines.crashGuard.failed(turnLease)
                    if (!userCanceled && runtime.conversationSpeculationMode != SpeculativeDecodingMode.OFF) {
                        // Generation may have emitted text or mutated native state. Do not replay.
                        runtime.availableSpeculationMode = SpeculativeDecodingMode.OFF
                    }
                    if (userCanceled) AgentRunCancelledException() else LocalRuntimePromptBudget.failure("LiteRT-LM", recordId, failure)
                }
                val benchmark = if (hostLost) null else runCatching { conversation.benchmark() }.getOrNull()
                val contextTokenCount = runCatching<Int?> { conversation.tokenCount() }
                    .getOrNull()?.takeIf { it > 0 }
                if (runtime.conversation === conversation) runtime.conversation = null
                runtime.history = emptyList()
                runCatching { conversation.close() }
                if (!hostLost) {
                    restoreIdleRuntime(runtime)
                    runController.throwIfStopped()
                }
                val promptTokens = benchmark?.lastPrefillTokenCount?.takeIf { it >= 0 }
                val generatedTokens = benchmark?.lastDecodeTokenCount?.takeIf { it >= 0 }
                val prefillRate = benchmark?.lastPrefillTokensPerSecond?.takeIf { it > 0.0 }
                val decodeRate = benchmark?.lastDecodeTokensPerSecond?.takeIf { it > 0.0 }
                val failureStats = JSONObject()
                    .put("promptTokens", promptTokens ?: -1)
                    .put("generatedTokens", generatedTokens ?: -1)
                    .put("kvUsed", contextTokenCount ?: -1)
                    .put("prefillUs", promptTokens?.takeIf { it > 0 }?.let { tokens ->
                        prefillRate?.let { (tokens * 1_000_000.0 / it).toLong() }
                    } ?: -1L)
                    .put("generateUs", generatedTokens?.takeIf { it > 0 }?.let { tokens ->
                        decodeRate?.let { (tokens * 1_000_000.0 / it).toLong() }
                    } ?: -1L)
                val failureMetrics = LocalRuntimeFailureTelemetry.metrics(
                    format = "LITERTLM",
                    modelId = recordId,
                    failure = mapped,
                    backend = runtime.metricBackend(),
                    backendDetail = runtime.backendName,
                    loadMs = runtime.loadDurationMs,
                    firstTokenMs = firstTokenAt?.let { it - generationStartedAt },
                    engineFirstTokenMs = benchmark?.firstTokenMillis(),
                    stats = failureStats,
                    contextWindow = runtime.settings.contextWindow,
                    totalMs = SystemClock.elapsedRealtime() - generationStartedAt,
                )
                throw LocalRuntimeFailureTelemetry.attach(mapped, failureMetrics)
            } finally {
                cancelBinding.close()
            }
            } finally {
                busy = false
            }
        }
    }

    private fun createConversation(
        runtime: ActiveRuntime,
        systemInstruction: String,
        initial: JSONArray,
        speculationMode: SpeculativeDecodingMode,
    ): LiteRtRemoteConversation {
        val config = Bundle().apply {
            putBoolean("thinkingEnabled", runtime.settings.thinkingEnabled)
            putInt("thinkingBudgetTokens", THINKING_BUDGET_TOKENS)
            putBoolean("isNpu", runtime.backendId == "npu")
            putInt("topK", runtime.settings.topK)
            putDouble("topP", runtime.settings.topP.toDouble())
            putDouble("temperature", runtime.settings.temperature.toDouble())
            putString("speculationMode", speculationMode.name)
        }
        val payload = JSONArray().put(LiteRtHostPayload.turn("system", systemInstruction))
        for (index in 0 until initial.length()) payload.put(initial.getJSONObject(index))
        return runtime.engine.createConversation("conversation:${UUID.randomUUID()}", payload, config)
    }

    private suspend fun acquire(
        recordId: String,
        forceReload: Boolean,
        launchKind: NativeLaunchKind,
    ): ActiveRuntime {
        val context = requireNotNull(appContext) { "本地模型运行时尚未初始化" }
        val descriptor = requireNotNull(NexoLocalEngines.catalog.builtInDescriptor(recordId)) {
            "本地模型记录不存在或不是 LiteRT-LM 文件"
        }
        val requestedSettings = descriptor.settings.validated()
        active?.let { current ->
            if (!forceReload && current.recordId == recordId &&
                !current.requestedSettings.requiresNativeEngineReload(requestedSettings) &&
                current.engine.alive
            ) {
                val effective = requestedSettings.withLoadedNativeConstraints(current.settings)
                if (current.settings != effective) {
                    // Sampling and prompt settings are attached to Conversation, not Engine.
                    runCatching { current.conversation?.close() }
                    current.conversation = null
                    current.history = emptyList()
                }
                current.settings = effective
                current.requestedSettings = requestedSettings
                return current
            }
            active = null
            runCatching { current.close() }
        }
        return LocalModelRuntimeStateHost.trackRuntimeStartup(
            LocalModelRuntimeSnapshot(
                recordId = recordId,
                state = LocalModelRuntimeState.STARTING,
                message = "正在加载模型",
            ),
        ) { startup ->
            require(descriptor.file.isFile) { "模型文件已丢失，请重新导入或下载" }
            val performance = NexoLocalEngines.capture(context)
            if (descriptor.settings.powerPolicy == LocalRuntimePowerPolicy.PAUSE_IN_BATTERY_SAVER &&
                performance.powerSaveMode
            ) {
                startup.fail("省电模式已启用；可在本地模型运行时中允许省电模式执行")
            }
            if (descriptor.settings.thermalPolicy == LocalRuntimeThermalPolicy.PAUSE_WHEN_SEVERE &&
                performance.thermalStatus >= android.os.PowerManager.THERMAL_STATUS_SEVERE
            ) {
                startup.fail("设备温度过高，已暂停本地推理")
            }

            val npuTarget = NpuModelTargeting.targetOf(descriptor.record.fileName)
            val npuModel = npuTarget != null
            if (requestedSettings.backend == LocalRuntimeBackendPolicy.NPU && !npuModel) {
                startup.fail("此模型文件不是当前芯片的 NPU 编译版，请使用 CPU 或 GPU")
            }
            if (npuModel && !NpuModelTargeting.matches(npuTarget, Build.SOC_MODEL)) {
                startup.fail("此 NPU 模型面向 ${npuTarget?.uppercase()}，当前设备为 ${Build.SOC_MODEL.ifBlank { "未知芯片" }}，不能加载")
            }
            val memoryPlan = NexoLocalEngines.crashGuard.memoryPlan(
                context = context,
                record = descriptor.record,
                settings = if (npuModel) {
                    requestedSettings.copy(
                        backend = LocalRuntimeBackendPolicy.NPU,
                        contextWindow = NpuModelTargeting.historyBudget(descriptor.record.fileName),
                    )
                } else {
                    requestedSettings
                },
                engine = NativeModelEngine.LITERT_LM,
            )
            val effectiveSettings = if (npuModel) {
                // AOT models embed a fixed KV allocation. Supplying a larger Java-side value would
                // look correct in the UI while failing inside QNN at the first prompt.
                memoryPlan.settings.copy(
                    backend = LocalRuntimeBackendPolicy.NPU,
                    contextWindow = minOf(
                        memoryPlan.settings.contextWindow,
                        NpuModelTargeting.historyBudget(descriptor.record.fileName),
                    ),
                )
            } else {
                memoryPlan.settings
            }
            val npuRuntimeDirectory = if (npuModel) {
                startup.publish(
                    LocalModelRuntimeSnapshot(
                        recordId = recordId,
                        state = LocalModelRuntimeState.STARTING,
                        backend = "NPU",
                        message = "正在准备 Qualcomm NPU 运行库",
                    ),
                )
                QualcommNpuRuntimeManager.ensureInstalled(context)
            } else {
                null
            }
            var requestedBackend = when (effectiveSettings.backend) {
                LocalRuntimeBackendPolicy.CPU -> listOf(Backend.CPU(effectiveSettings.threads))
                LocalRuntimeBackendPolicy.GPU -> listOf(Backend.GPU(), Backend.CPU(effectiveSettings.threads))
                LocalRuntimeBackendPolicy.NPU -> listOf(
                    Backend.NPU(requireNotNull(npuRuntimeDirectory).absolutePath),
                )
                LocalRuntimeBackendPolicy.AUTO -> {
                    val preferCpu = effectiveSettings.thermalPolicy == LocalRuntimeThermalPolicy.STABILITY_FIRST ||
                        performance.thermalStatus >= android.os.PowerManager.THERMAL_STATUS_SEVERE ||
                        performance.powerSaveMode
                    if (preferCpu) {
                        listOf(Backend.CPU(effectiveSettings.threads), Backend.GPU())
                    } else {
                        listOf(Backend.GPU(), Backend.CPU(effectiveSettings.threads))
                    }
                }
            }
            if (NexoLocalEngines.crashGuard.gpuRequiresCpuFallback(descriptor.record, NativeModelEngine.LITERT_LM)) {
                requestedBackend = requestedBackend
                    .filterNot { it is Backend.GPU }
                    .ifEmpty { listOf(Backend.CPU(effectiveSettings.threads)) }
            }
            if (launchKind == NativeLaunchKind.AUTOMATIC) {
                requestedBackend = requestedBackend.filterNot { backend ->
                    val backendId = when (backend) {
                        is Backend.NPU -> "npu"
                        is Backend.GPU -> "gpu"
                        else -> "cpu-${effectiveSettings.threads}"
                    }
                    NexoLocalEngines.crashGuard.automaticStartBlocked(
                        record = descriptor.record,
                        engine = NativeModelEngine.LITERT_LM,
                        backend = backendId,
                    )
                }
                check(requestedBackend.isNotEmpty()) {
                    "此模型的所有候选后端都发生过连续原生崩溃；已停止自动重试，请手动启动、缩短上下文或更换模型"
                }
            }
            var lastFailure: Throwable? = null
            val loadStartedAt = SystemClock.elapsedRealtime()
            for (backend in requestedBackend) {
                currentCoroutineContext().ensureActive()
                var candidateHost: LiteRtBoundHostClient? = null
                var candidateEngine: LiteRtRemoteEngine? = null
                var attempt: NativeAttemptLease? = null
                val backendKey = when (backend) {
                    is Backend.NPU -> "npu"
                    is Backend.GPU -> "gpu"
                    else -> "cpu-${effectiveSettings.threads}"
                }
                try {
                    val host = LiteRtBoundHostClient.bind(context) { onLiteRtHostDisconnected(recordId) }
                    candidateHost = host
                    val lease = NexoLocalEngines.crashGuard.beginAttempt(
                        record = descriptor.record,
                        engine = NativeModelEngine.LITERT_LM,
                        backend = backendKey,
                        phase = "engine-constructor",
                        launchKind = launchKind,
                        processId = host.hostPid,
                        processName = host.hostProcessName,
                    )
                    attempt = lease
                    val visionBackend = backend.takeIf {
                        backend !is Backend.NPU && descriptor.record.supportsVision && effectiveSettings.imageInputEnabled
                    }
                    val preferredMode = LiteRtLmSpeculationPolicy.engineMode(backend, visionBackend) {
                        NexoLocalEngines.crashGuard.phase(lease, "mtp-model-info")
                        host.bundleSupportsMtp(descriptor.file.absolutePath)
                    }
                    currentCoroutineContext().ensureActive()
                    val cacheKey = if (preferredMode == SpeculativeDecodingMode.OFF) backendKey else "$backendKey-mtp"
                    val backendCache = if (backend is Backend.NPU) null else context.filesDir.resolve(
                        "local_models/litert-cache/0.19.1/${descriptor.record.sha256.take(24)}/$cacheKey",
                    ).apply { mkdirs() }
                    val engineConfig = Bundle().apply {
                        putString("modelPath", descriptor.file.absolutePath)
                        putString("backend", when (backend) { is Backend.NPU -> "npu"; is Backend.GPU -> "gpu"; else -> "cpu" })
                        putString("visionBackend", visionBackend?.let { if (it is Backend.GPU) "gpu" else "cpu" }.orEmpty())
                        putString("npuRuntimeDirectory", npuRuntimeDirectory?.absolutePath.orEmpty())
                        putInt("threads", effectiveSettings.threads)
                        putInt("maxNumTokens", effectiveSettings.contextWindow)
                        putInt("maxNumImages", 1)
                        putString("cacheDir", backendCache?.absolutePath.orEmpty())
                        putString("fallbackCacheDir", if (backend is Backend.NPU) "" else context.filesDir.resolve(
                            "local_models/litert-cache/0.19.1/${descriptor.record.sha256.take(24)}/$backendKey",
                        ).apply { mkdirs() }.absolutePath)
                        putString("speculationMode", preferredMode.name)
                    }
                    NexoLocalEngines.crashGuard.phase(
                        lease,
                        if (preferredMode == SpeculativeDecodingMode.OFF) "engine-initialize" else "mtp-engine-initialize",
                    )
                    val engine = host.openEngine(engineConfig)
                    candidateEngine = engine
                    val actualMode = runCatching { SpeculativeDecodingMode.valueOf(engine.speculationMode) }
                        .getOrDefault(SpeculativeDecodingMode.OFF)
                    val backendName = when (backend) {
                        is Backend.NPU -> "NPU · Hexagon V${QualcommNpuRuntimeManager.arch ?: "?"} · LiteRT-LM"
                        is Backend.GPU -> "GPU"
                        else -> "CPU · ${effectiveSettings.threads} 线程"
                    }
                    val loaded = ActiveRuntime(
                        recordId = recordId,
                        sha256 = descriptor.record.sha256,
                        engine = engine,
                        availableSpeculationMode = actualMode,
                        settings = effectiveSettings,
                        requestedSettings = requestedSettings,
                        backendId = backendKey,
                        backendName = backendName,
                        loadedAt = System.currentTimeMillis(),
                        loadDurationMs = SystemClock.elapsedRealtime() - loadStartedAt,
                    )
                    NexoLocalEngines.crashGuard.phase(lease, "conversation-create")
                    val warmupCacheKey = LiteRtWarmupCache.key(
                        sha256 = descriptor.record.sha256,
                        backendKey = backendKey,
                        contextWindow = effectiveSettings.contextWindow,
                        speculationMode = actualMode,
                    )
                    val hasUnresolvedCrash = NexoLocalEngines.crashGuard.hasUnresolvedCrashOrDisconnect(
                        record = descriptor.record,
                        engine = NativeModelEngine.LITERT_LM,
                        backend = backendKey,
                    )
                    val cachedWarmup = if (hasUnresolvedCrash) null else LiteRtWarmupCache.read(context, warmupCacheKey)
                    val nativeContext = if (cachedWarmup != null) {
                        check(loaded.engine.alive) { "LiteRT 引擎在预热时退出" }
                        NexoLocalEngines.crashGuard.finishWarmupSkipped(lease)
                        cachedWarmup.nativeContext
                    } else {
                        verifyConversationWarmUp(loaded, lease, startup).also { verifiedContext ->
                            LiteRtWarmupCache.record(context, warmupCacheKey, verifiedContext)
                        }
                    }
                    loaded.settings = loaded.settings.copy(
                        contextWindow = LiteRtWarmupCache.clampContextWindow(loaded.settings.contextWindow, nativeContext),
                    )
                    active = loaded
                    candidateEngine = null
                    candidateHost = null
                    startup.publish(LocalModelRuntimeSnapshot(
                        recordId = recordId, state = LocalModelRuntimeState.READY, backend = backendName,
                        message = "已就绪", loadedAt = loaded.loadedAt,
                    ))
                    return@trackRuntimeStartup loaded
                } catch (failure: Throwable) {
                    attempt?.let { lease ->
                        if (candidateHost?.alive == false) {
                            LiteRtWarmupCache.invalidateForModel(context, descriptor.record.sha256)
                            NexoLocalEngines.crashGuard.hostDisconnected(lease)
                        } else {
                            NexoLocalEngines.crashGuard.failed(lease)
                        }
                    }
                    runCatching { candidateEngine?.close() }
                    if (candidateEngine == null) runCatching { candidateHost?.close() }
                    if (failure is CancellationException) throw failure
                    lastFailure = failure
                }
            }
            startup.fail("模型加载失败：${lastFailure?.message ?: lastFailure?.javaClass?.simpleName.orEmpty()}")
        }
    }

    /**
     * Engine initialisation alone does not exercise LiteRT-LM's JNI conversation contract. A
     * one-token disposable conversation catches the `createConversation` / sampler failures during
     * the explicit Start action instead of allowing the app to crash on the first user message.
     */
    private suspend fun verifyConversationWarmUp(runtime: ActiveRuntime, attempt: NativeAttemptLease, startup: LocalModelRuntimeStateCoordinator.RuntimeStartup): Int {
        startup.publish(
            LocalModelRuntimeSnapshot(
                recordId = runtime.recordId,
                state = LocalModelRuntimeState.STARTING,
                backend = runtime.backendName,
                message = "正在验证本地对话 · ${runtime.backendName}",
                loadedAt = runtime.loadedAt,
            ),
        )
        val config = Bundle().apply {
            putBoolean("isNpu", runtime.backendId == "npu")
            putInt("topK", 1)
            putDouble("topP", 1.0)
            putDouble("temperature", 0.0)
            putString("speculationMode", SpeculativeDecodingMode.OFF.name)
        }
        val requestId = "warmup:${UUID.randomUUID()}"
        val digest = LiteRtRunJournal.digest(requestId, runtime.recordId, "Reply OK.", "OK", WARM_UP_OUTPUT_TOKENS, false)
        val initial = JSONArray().put(LiteRtHostPayload.turn("system", "Reply OK."))
        return runtime.engine.createConversation(requestId, initial, config).use { conversation ->
            try {
                NexoLocalEngines.crashGuard.phase(attempt, "warmup-generate")
                val generation = Bundle().apply {
                    putInt("maxOutputTokens", WARM_UP_OUTPUT_TOKENS)
                    putLong("timeoutMs", WARM_UP_TIMEOUT_MS)
                }
                conversation.generate(requestId, digest, LiteRtHostPayload.turn("user", "OK"), generation) { delta ->
                    if (delta.isNotBlank()) attempt.firstTokenReceived()
                    true
                }
                // A terminal response without text still proves the conversation contract.
                attempt.firstTokenReceived()
                val contextSize = runCatching { conversation.benchmark()?.maxNumTokens }.getOrNull() ?: 0
                attempt.completed()
                contextSize
            } catch (failure: Throwable) {
                if (failure is CancellationException) throw failure
                throw IllegalStateException(
                    "本地对话预热失败：${failure.message ?: failure.javaClass.simpleName}",
                    failure,
                )
            }
        }
    }

    private fun handleHostLoss(
        runtime: ActiveRuntime,
        lease: NativeAttemptLease,
        requestId: String,
        failure: Throwable,
    ): AgentModelFailure {
        NexoLocalEngines.crashGuard.hostDisconnected(lease)
        runJournal?.markUnknown(requestId, "BINDER_DIED")
        releaseDisconnectedRuntime(runtime)
        return AgentModelFailure(
            "LITERT_OUTCOME_UNKNOWN", false,
            "LiteRT 引擎进程已退出；本次生成结果未知，已停止自动重放。", failure,
        )
    }

    private fun onLiteRtHostDisconnected(recordId: String) {
        scope.launch {
            mutex.withLock {
                active?.takeIf { it.recordId == recordId && !it.engine.alive }?.let(::releaseDisconnectedRuntime)
            }
        }
    }

    // All callers hold the runtime mutex. Ignore death notifications from an obsolete connection.
    private fun releaseDisconnectedRuntime(runtime: ActiveRuntime) {
        if (active !== runtime) return
        active = null
        appContext?.let { LiteRtWarmupCache.invalidateForModel(it, runtime.sha256) }
        runCatching { runtime.close() }
        LocalModelRuntimeStateHost.publishRuntimeSnapshot(LocalModelRuntimeSnapshot(
            recordId = runtime.recordId,
            state = LocalModelRuntimeState.FAILED,
            backend = runtime.backendName,
            message = "LiteRT 引擎进程已退出",
        ))
    }

    private fun restoreIdleRuntime(runtime: ActiveRuntime) {
        if (active !== runtime || !runtime.engine.alive) return
        LocalModelRuntimeStateHost.publishRuntimeSnapshot(LocalModelRuntimeSnapshot(
            recordId = runtime.recordId,
            state = LocalModelRuntimeState.READY,
            backend = runtime.backendName,
            loadedAt = runtime.loadedAt,
        ))
    }

    /** Releases an idle model under memory pressure; a running generation finishes first. */
    internal fun requestMemoryRelief(critical: Boolean) {
        val recordId = active?.recordId ?: return
        if (!critical && isBusy()) return
        scope.launch {
            mutex.withLock {
                val current = active ?: return@withLock
                if (current.recordId != recordId) return@withLock
                if (!critical && isBusy()) return@withLock
                active = null
                runCatching { current.close() }
                LocalModelRuntimeStateHost.publishRuntimeSnapshot(
                    LocalModelRuntimeSnapshot(
                        recordId = current.recordId,
                        state = LocalModelRuntimeState.STOPPED,
                        message = "系统内存不足，已释放本地模型",
                    ),
                )
            }
        }
    }

    private fun checkResources(recordId: String) {
        val context = requireNotNull(appContext)
        val performance = NexoLocalEngines.capture(context)
        val descriptor = NexoLocalEngines.catalog.builtInDescriptor(recordId) ?: return
        if (descriptor.settings.thermalPolicy == LocalRuntimeThermalPolicy.PAUSE_WHEN_SEVERE &&
            performance.thermalStatus >= android.os.PowerManager.THERMAL_STATUS_SEVERE
        ) {
            fail(recordId, "设备温度过高，已暂停本地推理")
        }
        if (descriptor.settings.powerPolicy == LocalRuntimePowerPolicy.PAUSE_IN_BATTERY_SAVER &&
            performance.powerSaveMode
        ) {
            fail(recordId, "省电模式下已暂停本地推理")
        }
    }

    private fun fail(recordId: String, message: String): Nothing {
        LocalModelRuntimeStateHost.publishRuntimeSnapshot(
            LocalModelRuntimeSnapshot(
                recordId = recordId,
                state = LocalModelRuntimeState.FAILED,
                message = message,
            ),
        )
        throw IllegalStateException(message)
    }

    private fun parseTurns(messages: JSONArray, fallbackSystem: String): List<LiteRtLmTurn> {
        val explicit = buildList {
            for (index in 0 until messages.length()) {
                val row = messages.optJSONObject(index) ?: continue
                val role = row.optString("role").lowercase().ifBlank { "user" }
                val text = contentText(row.opt("content")).trim()
                val images = contentImages(row.opt("content"))
                if (text.isNotEmpty() || images.isNotEmpty()) add(LiteRtLmTurn(role, text, images))
            }
        }
        if (explicit.any { it.role == "system" } || fallbackSystem.isBlank()) return explicit
        return listOf(LiteRtLmTurn("system", fallbackSystem)) + explicit
    }

    private fun contentText(raw: Any?): String = when (raw) {
        is String -> raw
        is JSONArray -> buildString {
            for (index in 0 until raw.length()) {
                val part = raw.optJSONObject(index) ?: continue
                if (part.optString("type") in setOf("text", "input_text", "output_text")) {
                    append(part.optString("text"))
                }
            }
        }
        is JSONObject -> raw.optString("text")
        else -> ""
    }

    private fun contentImages(raw: Any?): List<String> {
        val content = raw as? JSONArray ?: return emptyList()
        return buildList {
            for (index in 0 until content.length()) {
                val part = content.optJSONObject(index) ?: continue
                when (part.optString("type")) {
                    "image_url" -> part.optJSONObject("image_url")?.optString("url")
                        ?.takeIf(String::isNotBlank)?.let(::add)
                    "input_image" -> part.optString("image_url")
                        .takeIf(String::isNotBlank)?.let(::add)
                    "image" -> part.optString("url")
                        .takeIf(String::isNotBlank)?.let(::add)
                }
            }
        }
    }

    private data class ActiveRuntime(
        val recordId: String,
        val sha256: String,
        val engine: LiteRtRemoteEngine,
        var availableSpeculationMode: SpeculativeDecodingMode,
        var settings: LocalModelRuntimeSettings,
        var requestedSettings: LocalModelRuntimeSettings,
        val backendId: String,
        val backendName: String,
        val loadedAt: Long,
        val loadDurationMs: Long,
    ) : Closeable {
        var conversation: LiteRtRemoteConversation? = null
        var conversationSpeculationMode = SpeculativeDecodingMode.OFF
        var history: List<LiteRtLmTurn> = emptyList()

        override fun close() {
            runCatching { conversation?.close() }
            conversation = null
            history = emptyList()
            engine.close()
        }

        fun metricBackend(): LocalRuntimeBackend = when (backendId) {
            "npu" -> LocalRuntimeBackend.NPU
            "gpu" -> LocalRuntimeBackend.GPU
            else -> LocalRuntimeBackend.CPU
        }
    }

    private const val WARM_UP_TIMEOUT_MS = 60_000L
    private const val WARM_UP_OUTPUT_TOKENS = 1
    private const val THINKING_BUDGET_TOKENS = 512
    private const val VISION_INPUT_RESERVE_TOKENS = 768
    private const val CONTEXT_SAFETY_TOKENS = 128
}

private fun Double.formatRate(): String = String.format(java.util.Locale.US, "%.1f", this)

internal fun <T> continuesRuntimeHistory(requested: List<T>, represented: List<T>): Boolean {
    if (requested.size < represented.size) return false
    val offset = requested.size - represented.size
    return represented.indices.all { requested[offset + it] == represented[it] }
}

private fun LiteRtRemoteBenchmark.firstTokenMillis(): Long? = timeToFirstTokenInSecond
    .takeIf { it.isFinite() && it > 0.0 }?.times(1_000.0)?.toLong()?.takeIf { it > 0L }
