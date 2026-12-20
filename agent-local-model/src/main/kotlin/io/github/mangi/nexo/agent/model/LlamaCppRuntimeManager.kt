package io.github.mangi.nexo.agent.model

import android.content.Context
import android.os.PowerManager
import android.os.SystemClock
import android.os.DeadObjectException
import io.github.mangi.nexo.agent.runtime.RunLifecycle
import io.github.mangi.nexo.agent.runtime.AgentRunCancelledException
import io.github.zhh_lgtm.nexo.metrics.LocalRuntimeBackend
import io.github.zhh_lgtm.nexo.metrics.LocalRuntimeMetrics
import io.github.mangi.nexo.core.AndroidAgentLogger
import io.github.mangi.nexo.data.repository.LocalModelRuntimeSettings
import io.github.mangi.nexo.data.repository.LocalModelRuntimeSnapshot
import io.github.mangi.nexo.data.repository.LocalModelRuntimeState
import io.github.mangi.nexo.data.repository.LocalRuntimeBackendPolicy
import io.github.mangi.nexo.data.repository.LocalRuntimePowerPolicy
import io.github.mangi.nexo.data.repository.LocalRuntimeThermalPolicy
import java.util.Locale
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import org.json.JSONArray
import org.json.JSONObject

/**
 * Process-wide owner of the bundled llama.cpp runtime for GGUF files.
 *
 * The native runtime retains the common token prefix between replies. Nexo therefore keeps the
 * loaded handle alive until an explicit stop, an idle timeout, or a load-affecting setting change.
 */
object LlamaCppRuntimeManager : LocalTextEngine {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val inferenceDispatcher = Dispatchers.IO.limitedParallelism(1)
    private val mutex = Mutex()

    @Volatile private var appContext: Context? = null
    @Volatile private var active: ActiveRuntime? = null
    @Volatile private var busy: Boolean = false
    @Volatile private var requestJournal: GgufRequestJournal? = null

    @Synchronized
    fun initialize(context: Context) {
        synchronized(NexoLocalEngines) {
            if (requestJournal != null) return
            appContext = context.applicationContext
            NexoLocalEngines.bindContext(context.applicationContext)
            NexoLocalEngines.catalog.init(context.applicationContext)
            NexoLocalEngines.crashGuard.initialize(context.applicationContext)
            requestJournal = GgufRequestJournal(GgufFileRequestJournalPersistence(context.applicationContext))
        }
    }

    override fun activeRecordId(): String? = active?.takeIf { it.session.alive }?.recordId
    override fun activeHostPid(): Int? = active?.takeIf { it.session.alive }?.session?.pid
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
            closeRuntime(current)
            LocalModelRuntimeStateHost.publishRuntimeSnapshot(
                LocalModelRuntimeSnapshot(
                    recordId = current.recordId,
                    state = LocalModelRuntimeState.STOPPED,
                ),
            )
        }
    }

    suspend fun complete(
        recordId: String,
        systemPrompt: String,
        messages: JSONArray,
        runController: RunLifecycle,
        runId: String = "gguf:${UUID.randomUUID()}",
        outputTokenCeiling: Int? = null,
        onDelta: (String) -> Unit,
    ): LocalRuntimeCompletion {
        AgentModelLocalTextModelStartPolicy.requireStarted(active?.takeIf { it.session.alive }?.recordId, recordId)
        val digest = GgufRequestJournal.digest(runId, recordId, systemPrompt, messages.toString(), outputTokenCeiling)
        val journal = requestJournal
        if (journal != null) {
            check(journal.admit(runId, recordId, digest) == GgufRequestAdmission.NEW) {
                "GGUF_RUN_NO_REPLAY_OR_ID_CONFLICT"
            }
        }
        return try {
            completeInternal(recordId, systemPrompt, messages, runController, runId, outputTokenCeiling, onDelta)
                .also { journal?.finish(runId, GgufRequestOutcome.SUCCESS) }
        } catch (failure: Throwable) {
            if (journal != null && journal.record(runId)?.outcome == GgufRequestOutcome.RUNNING) {
                val outcome = if (
                    failure is AgentRunCancelledException || runController.isCancelled || failure is CancellationException
                ) {
                    GgufRequestOutcome.CANCELED
                } else {
                    GgufRequestOutcome.FAILED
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
        runId: String,
        outputTokenCeiling: Int?,
        onDelta: (String) -> Unit,
    ): LocalRuntimeCompletion = withContext(inferenceDispatcher) {
        withGenerationRuntime(recordId, runController) { runtime ->
            val parsedTurns = parseTurns(messages, systemPrompt)
            require(parsedTurns.any { it.role == "user" }) { "本地模型请求中没有用户消息" }
            val outputBudget = runtime.settings.generationOutputBudget(outputTokenCeiling)
            val fitted = LocalRuntimePromptBudget.fit(
                turns = parsedTurns,
                assembled = true,
                contextWindow = runtime.settings.contextWindow,
                maxOutputTokens = outputBudget,
                roleOf = LlamaTurn::role,
                textOf = LlamaTurn::text,
                engine = "llama.cpp",
                recordId = recordId,
            )
            val turns = fitted.turns
            val roles = turns.map { it.role.toByteArray(Charsets.UTF_8) }.toTypedArray()
            val contents = turns.map { it.text.toByteArray(Charsets.UTF_8) }.toTypedArray()
            val settings = runtime.settings
            // Every user-visible sampling/output/thinking setting is resolved from the current
            // record for each request. Seed -1, KV shift and retained prefix are fixed correctness
            // safeguards rather than decorative UI options.
            val generationArguments = settings.llamaCppGenerationArguments(outputTokenCeiling)
            val floats = generationArguments.floats
            val ints = generationArguments.ints
            LocalModelRuntimeStateHost.publishRuntimeSnapshot(
                LocalModelRuntimeSnapshot(
                    recordId = recordId,
                    state = LocalModelRuntimeState.GENERATING,
                    backend = runtime.backendName,
                    message = "正在生成",
                    loadedAt = runtime.loadedAt,
                ),
            )
            val binding = runController.register {
                nativeCancel(active ?: runtime)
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
                LocalRuntimePromptBudget.started(
                    engine = "llama.cpp",
                    recordId = recordId,
                    messages = turns.size,
                    inputChars = turns.sumOf { it.text.length },
                    contextWindow = settings.contextWindow,
                    maxOutputTokens = outputBudget,
                    thinking = settings.thinkingEnabled,
                )
                var firstFailure: Throwable? = null
                val result = try {
                    generate(runtime, runId, roles, contents, floats, ints, runController) { delta ->
                        if (firstTokenAt == null) {
                            firstTokenAt = SystemClock.elapsedRealtime()
                            LocalRuntimePromptBudget.firstToken(
                                "llama.cpp", recordId, firstTokenAt!! - generationStartedAt,
                            )
                        }
                        rendered.append(delta)
                        livePublisher(rendered, firstTokenAt)
                        onDelta(delta)
                    }
                } catch (failure: Throwable) {
                    val cause = (failure as? LlamaNativeGenerationFailure)?.cause ?: failure
                    if ((cause as? AgentModelFailure)?.code == "GGUF_OUTCOME_UNKNOWN") throw failure
                    runController.throwIfCancelled()
                    if (failure is CancellationException || failure is AgentRunCancelledException) throw failure
                    firstFailure = failure
                    null
                }
                val finalResult = if (result == null && rendered.isEmpty() && firstFailure != null &&
                    runtime.session.alive &&
                    runtime.requestedSettings.backend == LocalRuntimeBackendPolicy.AUTO &&
                    runtime.backendPolicy == LocalRuntimeBackendPolicy.GPU
                ) {
                    // A driver can accept engine initialization and then fail on the first GPU graph.
                    // Retry once on CPU only when the host is still alive and no token has been emitted.
                    active = null
                    closeRuntime(runtime)
                    val cpuSettings = runtime.requestedSettings.copy(backend = LocalRuntimeBackendPolicy.CPU)
                    val cpuRuntime = acquireWithSettings(
                        recordId = recordId,
                        overrideSettings = cpuSettings,
                        forceReload = true,
                        launchKind = NativeLaunchKind.USER,
                        runController = runController,
                    )
                    cpuRuntime.requestedSettings = runtime.requestedSettings
                    val cpuPublisher = LocalRuntimeMetricsEstimator.createLivePublisher(
                        recordId, cpuRuntime.backendName, cpuRuntime.loadedAt, generationStartedAt,
                    )
                    generate(cpuRuntime, runId, roles, contents, floats, ints, runController) { delta ->
                        if (firstTokenAt == null) {
                            firstTokenAt = SystemClock.elapsedRealtime()
                            LocalRuntimePromptBudget.firstToken(
                                "llama.cpp", recordId, firstTokenAt!! - generationStartedAt,
                            )
                        }
                        rendered.append(delta)
                        cpuPublisher(rendered, firstTokenAt)
                        onDelta(delta)
                    }
                } else {
                    result ?: throw (firstFailure ?: IllegalStateException("GGUF 推理失败"))
                }
                runController.throwIfCancelled()
                val visible = LocalRuntimePromptBudget.visibleOutput(rendered.toString())
                if (visible.isEmpty()) {
                    throw AgentModelFailure(
                        code = "EMPTY_MODEL_RESPONSE",
                        retryable = false,
                        message = "GGUF 模型只返回了空代码块或空白内容，请重试或更换模型。",
                    )
                }
                val nativeOutputTokens = finalResult.optInt("generatedTokens", 0).takeIf { it > 0 }
                val generateUs = finalResult.optLong("generateUs", 0L)
                val nativeRate = nativeOutputTokens?.takeIf { generateUs > 0 }?.let {
                    it.toDouble() * 1_000_000.0 / generateUs
                }
                val activeRuntime = active ?: runtime
                val nativePromptTokens = finalResult.optInt("promptTokens", -1).takeIf { it >= 0 }
                val reusedTokens = finalResult.optInt("reusedTokens", -1).takeIf { it >= 0 }
                val kvUsed = finalResult.optInt("kvUsed", -1).takeIf { it >= 0 }
                val prefillUs = finalResult.optLong("prefillUs", -1L).takeIf { it >= 0L }
                val finishReason = if (
                    nativeOutputTokens != null && nativeOutputTokens >= outputBudget
                ) "length" else "stop"
                val metrics = LocalRuntimeMetricsEstimator.buildMetrics(
                    backend = if (activeRuntime.backendPolicy == LocalRuntimeBackendPolicy.GPU) {
                        LocalRuntimeBackend.GPU
                    } else {
                        LocalRuntimeBackend.CPU
                    },
                    modelFormat = "GGUF",
                    modelId = recordId,
                    backendDetail = activeRuntime.backendName,
                    loadMs = activeRuntime.loadDurationMs,
                    generationStartedAt = generationStartedAt,
                    firstTokenAt = firstTokenAt,
                    nativeFirstTokenMs = null,
                    nativePromptTokens = nativePromptTokens,
                    nativeGeneratedTokens = nativeOutputTokens,
                    nativeDecodeRate = nativeRate,
                    nativePrefillMs = prefillUs?.div(1_000L),
                    nativeDecodeMs = generateUs.takeIf { it > 0 }?.div(1_000L),
                    promptChars = turns.sumOf { it.text.length },
                    visibleOutput = visible,
                    promptCacheHitTokens = reusedTokens,
                    promptCacheReusedTokens = reusedTokens,
                    kvCacheUsedTokens = kvUsed,
                    contextWindow = activeRuntime.settings.contextWindow,
                    finishReason = finishReason,
                )
                val outputTokens = metrics.generatedTokens
                val rate = metrics.tokensPerSecond
                LocalRuntimePromptBudget.finished(
                    engine = "llama.cpp",
                    recordId = recordId,
                    outputChars = visible.length,
                    tokens = outputTokens,
                    elapsedMs = metrics.totalMs ?: (SystemClock.elapsedRealtime() - generationStartedAt),
                    stop = finalResult.optInt("stop", 1).toString(),
                )
                LocalModelRuntimeStateHost.publishRuntimeSnapshot(
                    LocalModelRuntimeSnapshot(
                        recordId = recordId,
                        state = LocalModelRuntimeState.READY,
                        backend = activeRuntime.backendName,
                        message = rate?.let { "已就绪 · ${it.formatRate()} tok/s" } ?: "已就绪",
                        loadedAt = activeRuntime.loadedAt,
                        lastTokenCount = outputTokens,
                        liveTokensPerSecond = rate,
                        liveFirstTokenMs = metrics.firstTokenMs,
                        liveGeneratedTokens = outputTokens,
                    ),
                )
                LocalRuntimeCompletion(
                    visible,
                    outputTokens,
                    contextTokenCount = metrics.kvCacheUsedTokens,
                    finishReason = finishReason,
                    metrics = metrics,
                )
            } catch (failure: Throwable) {
                val nativeFailure = failure as? LlamaNativeGenerationFailure
                val cause = nativeFailure?.cause ?: failure
                val activeRuntime = active ?: runtime
                val failureMetrics = LocalRuntimeFailureTelemetry.metrics(
                    format = "GGUF",
                    modelId = recordId,
                    failure = cause,
                    backend = if (activeRuntime.backendPolicy == LocalRuntimeBackendPolicy.GPU) {
                        LocalRuntimeBackend.GPU
                    } else {
                        LocalRuntimeBackend.CPU
                    },
                    backendDetail = activeRuntime.backendName,
                    loadMs = activeRuntime.loadDurationMs,
                    firstTokenMs = firstTokenAt?.let { it - generationStartedAt },
                    stats = nativeFailure?.stats,
                    contextWindow = activeRuntime.settings.contextWindow,
                    totalMs = SystemClock.elapsedRealtime() - generationStartedAt,
                )
                throw LocalRuntimeFailureTelemetry.attach(cause, failureMetrics)
            } finally {
                binding.close()
            }
        }
    }

    private suspend fun <T> withGenerationRuntime(
        recordId: String, controller: RunLifecycle, block: suspend (ActiveRuntime) -> T,
    ): T = mutex.withLock {
        busy = true
        try {
            checkResources(recordId)
            AgentModelLocalTextModelStartPolicy.requireStarted(active?.takeIf { it.session.alive }?.recordId, recordId)
            val runtime = acquire(recordId, false, NativeLaunchKind.USER, controller)
            try {
                block(runtime)
            } finally {
                active?.takeIf { it.session.alive }?.let { current ->
                    LocalModelRuntimeStateHost.finishRuntimeGeneration(current.recordId, current.backendName, current.loadedAt)
                }
            }
        } finally {
            busy = false
        }
    }

    private suspend fun acquire(
        recordId: String,
        forceReload: Boolean,
        launchKind: NativeLaunchKind,
        runController: RunLifecycle? = null,
    ): ActiveRuntime =
        acquireWithSettings(
            recordId = recordId,
            overrideSettings = null,
            forceReload = forceReload,
            launchKind = launchKind,
            runController = runController,
        )

    private suspend fun acquireWithSettings(
        recordId: String,
        overrideSettings: LocalModelRuntimeSettings?,
        forceReload: Boolean,
        launchKind: NativeLaunchKind,
        runController: RunLifecycle?,
    ): ActiveRuntime {
        val context = requireNotNull(appContext) { "本地模型运行时尚未初始化" }
        val descriptor = requireNotNull(NexoLocalEngines.catalog.ggufDescriptor(recordId)) {
            "本地模型记录不存在或不是 GGUF 文件"
        }
        val requestedSettings = (overrideSettings ?: descriptor.settings).validated()
        active?.let { current ->
            if (!forceReload && current.recordId == recordId &&
                !current.requestedSettings.requiresNativeEngineReload(requestedSettings) && current.session.alive
            ) {
                current.requestedSettings = requestedSettings
                current.settings = requestedSettings.withLoadedNativeConstraints(current.settings)
                return current
            }
            active = null
            closeRuntime(current)
        }
        return LocalModelRuntimeStateHost.trackRuntimeStartup(
            LocalModelRuntimeSnapshot(
                recordId = recordId,
                state = LocalModelRuntimeState.STARTING,
                message = "正在加载 GGUF 模型",
            ),
        ) { startup ->
            require(descriptor.file.isFile) { "模型文件已丢失，请重新导入或下载" }
            // Revalidate legacy imports as well. A file extension cannot identify a tokenizer,
            // chat template, split shard or multimodal projection.
            val modelMetadata = AgentModelGgufModelMetadata.inspect(descriptor.file).also { it.validateTextRuntime() }
            val performance = NexoLocalEngines.capture(context)
            enforcePolicies(recordId, requestedSettings, performance.powerSaveMode, performance.thermalStatus) { startup.fail(it) }
            val effectiveSettings = NexoLocalEngines.crashGuard.memoryPlan(
                context = context,
                record = descriptor.record,
                settings = requestedSettings,
                engine = NativeModelEngine.LLAMA_CPP,
            ).settings

            var candidates = when (effectiveSettings.backend) {
                LocalRuntimeBackendPolicy.NPU -> startup.fail("GGUF 运行时不支持 Qualcomm NPU；请选择 CPU 或 GPU，或改用芯片专用的 LiteRT-LM NPU 模型")
                LocalRuntimeBackendPolicy.CPU -> listOf(LocalRuntimeBackendPolicy.CPU)
                LocalRuntimeBackendPolicy.GPU -> listOf(LocalRuntimeBackendPolicy.GPU, LocalRuntimeBackendPolicy.CPU)
                LocalRuntimeBackendPolicy.AUTO -> {
                    val preferCpu = requestedSettings.thermalPolicy == LocalRuntimeThermalPolicy.STABILITY_FIRST ||
                        performance.thermalStatus >= PowerManager.THERMAL_STATUS_SEVERE ||
                        performance.powerSaveMode
                    if (preferCpu) {
                        listOf(LocalRuntimeBackendPolicy.CPU, LocalRuntimeBackendPolicy.GPU)
                    } else {
                        listOf(LocalRuntimeBackendPolicy.GPU, LocalRuntimeBackendPolicy.CPU)
                    }
                }
            }.distinct()
            if (ggufGpuLayers(performance.availableRamBytes) == 0) {
                candidates = candidates.filterNot { it == LocalRuntimeBackendPolicy.GPU }
                    .ifEmpty { listOf(LocalRuntimeBackendPolicy.CPU) }
            }
            if (NexoLocalEngines.crashGuard.gpuRequiresCpuFallback(descriptor.record, NativeModelEngine.LLAMA_CPP)) {
                candidates = candidates.filterNot { it == LocalRuntimeBackendPolicy.GPU }
                    .ifEmpty { listOf(LocalRuntimeBackendPolicy.CPU) }
                AndroidAgentLogger.warn("GGUF GPU previously terminated the native host; using CPU fallback")
            }
            if (launchKind == NativeLaunchKind.AUTOMATIC) {
                candidates = candidates.filterNot { backend ->
                    val backendId = if (backend == LocalRuntimeBackendPolicy.GPU) "gpu" else "cpu-${effectiveSettings.threads}"
                    NexoLocalEngines.crashGuard.automaticStartBlocked(
                        record = descriptor.record,
                        engine = NativeModelEngine.LLAMA_CPP,
                        backend = backendId,
                    )
                }
                check(candidates.isNotEmpty()) {
                    "此模型的所有候选后端都发生过连续原生崩溃；已停止自动重试，请手动启动、缩短上下文或更换模型"
                }
            }
            var lastFailure: Throwable? = null
            val loadStartedAt = SystemClock.elapsedRealtime()
            for (candidate in candidates) {
                currentCoroutineContext().ensureActive()
                val loadContext = currentCoroutineContext()
                val backendId = if (candidate == LocalRuntimeBackendPolicy.GPU) "gpu" else "cpu-${effectiveSettings.threads}"
                runController?.throwIfCancelled()
                val session = GgufRemoteSession.bind(context, ::onHostDisconnected)
                val attempt = try {
                    NexoLocalEngines.crashGuard.beginAttempt(
                        record = descriptor.record,
                        engine = NativeModelEngine.LLAMA_CPP,
                        backend = backendId,
                        phase = "native-create",
                        launchKind = launchKind,
                        processId = session.pid,
                        processName = "${context.packageName}:gguf",
                    )
                } catch (failure: Throwable) {
                    runCatching { session.close() }
                    throw failure
                }
                val cancellation = runController?.register { runCatching { session.engine.cancel() } }
                try {
                    runController?.throwIfCancelled()
                    val gpu = candidate == LocalRuntimeBackendPolicy.GPU
                    NexoLocalEngines.crashGuard.phase(attempt, "native-load")
                    val metadata = session.load(descriptor.file.absolutePath, effectiveSettings.contextWindow,
                        effectiveSettings.threads, if (gpu) ggufGpuLayers(performance.availableRamBytes) else 0) { percent ->
                        if (!loadContext.isActive || runController?.isCancelled == true) return@load false
                        startup.publish(LocalModelRuntimeSnapshot(
                            recordId = recordId,
                            state = LocalModelRuntimeState.STARTING,
                            message = "正在加载 GGUF 模型 · $percent%",
                        ))
                        true
                    }
                    currentCoroutineContext().ensureActive()
                    runController?.throwIfCancelled()
                    val meta = JSONObject(metadata)
                    if (modelMetadata.isMiniCpm) {
                        check(meta.optBoolean("hasChatTemplate", false)) {
                            "内置引擎未识别此 MiniCPM 的聊天模板，请更换兼容的纯文本 GGUF"
                        }
                    }
                    val gpuName = meta.optString("gpu").trim()
                    if (gpu && gpuName.isBlank()) {
                        throw IllegalStateException("设备没有可用的 GPU 推理后端")
                    }
                    val backendName = if (gpu) {
                        "GPU · ${gpuName.ifBlank { "OpenCL" }}"
                    } else {
                        "CPU · ${effectiveSettings.threads} 线程"
                    }
                    val loaded = ActiveRuntime(
                        recordId = recordId,
                        session = session,
                        settings = effectiveSettings,
                        requestedSettings = requestedSettings,
                        backendId = backendId,
                        backendPolicy = candidate,
                        backendName = backendName,
                        loadedAt = System.currentTimeMillis(),
                        loadDurationMs = SystemClock.elapsedRealtime() - loadStartedAt,
                    )
                    // Skip redundant token prefill warmup on automatic re-loads only when no unresolved crash/disconnect exists.
                    val hasUnresolvedCrash = NexoLocalEngines.crashGuard.hasUnresolvedCrashOrDisconnect(
                        record = descriptor.record,
                        engine = NativeModelEngine.LLAMA_CPP,
                        backend = backendId,
                    )
                    if (descriptor.record.lastVerifiedAt != null && launchKind == NativeLaunchKind.AUTOMATIC && !hasUnresolvedCrash) {
                        NexoLocalEngines.crashGuard.phase(attempt, "warmup-skipped")
                        check(loaded.session.alive) { "GGUF 引擎在预热时退出" }
                        NexoLocalEngines.crashGuard.finishWarmupSkipped(attempt)
                    } else {
                        warmLoadedRuntime(loaded, attempt, runController)
                    }
                    runController?.throwIfCancelled()
                    active = loaded
                    startup.publish(
                        LocalModelRuntimeSnapshot(
                            recordId = recordId,
                            state = LocalModelRuntimeState.READY,
                            backend = backendName,
                            message = "已就绪",
                            loadedAt = loaded.loadedAt,
                        ),
                    )
                    return@trackRuntimeStartup loaded
                } catch (failure: Throwable) {
                    finishFailedAttempt(attempt, session, failure)
                    runCatching { session.close() }
                    runController?.throwIfCancelled()
                    if (failure is CancellationException) throw failure
                    lastFailure = failure
                } finally {
                    cancellation?.close()
                }
            }
            startup.fail("GGUF 模型加载失败：${lastFailure?.message ?: lastFailure?.javaClass?.simpleName.orEmpty()}")
        }
    }

    private fun generate(
        runtime: ActiveRuntime,
        runId: String,
        roles: Array<ByteArray>,
        contents: Array<ByteArray>,
        floats: FloatArray,
        ints: IntArray,
        runController: RunLifecycle,
        onDelta: (String) -> Unit,
    ): JSONObject {
        if (runController.isCancelled) throw AgentRunCancelledException()
        val record = requireNotNull(NexoLocalEngines.catalog.ggufDescriptor(runtime.recordId)).record
        val attempt = NexoLocalEngines.crashGuard.beginTurnAttempt(
            record = record,
            engine = NativeModelEngine.LLAMA_CPP,
            backend = runtime.backendId,
            phase = "generation",
            processId = runtime.session.pid,
            processName = runtime.session.processName,
        )
        val sink: (ByteArray) -> Boolean = sink@{ bytes ->
            if (runController.isCancelled) return@sink false
            val text = bytes.toString(Charsets.UTF_8)
            if (text.isNotEmpty()) {
                attempt.firstTokenReceived()
                onDelta(text)
            }
            true
        }
        var nativeStats: JSONObject? = null
        try {
            runtime.session.engine.clearCancel()
            runController.throwIfCancelled()
            val result = JSONObject(
                runtime.session.generate(roles, contents, floats, ints, sink),
            ).also { nativeStats = it }
            val stop = result.optInt("stop", 3)
            val error = result.optString("error").trim()
            if (runController.isCancelled || stop == 2) throw AgentRunCancelledException()
            if (error.isNotEmpty()) throw IllegalStateException(error)
            if (stop == 3) {
                throw IllegalStateException("GGUF 上下文已满，请缩短对话、压缩上下文或调大模型上下文长度")
            }
            if (stop == 4) throw IllegalStateException(error.ifBlank { "GGUF 引擎执行失败" })
            attempt.completed()
            return result
        } catch (failure: Throwable) {
            val hostLost = failure is DeadObjectException || !runtime.session.alive
            finishFailedAttempt(attempt, runtime.session, failure)
            val mapped = if (hostLost) {
                requestJournal?.markUnknown(runId, "BINDER_DIED")
                if (active === runtime) active = null
                closeRuntime(runtime)
                LocalModelRuntimeStateHost.publishRuntimeSnapshot(
                    LocalModelRuntimeSnapshot(
                        recordId = runtime.recordId,
                        state = LocalModelRuntimeState.FAILED,
                        backend = runtime.backendName,
                        message = "GGUF 引擎进程已退出；本次结果未知，请确认后再重试",
                    ),
                )
                AgentModelFailure(
                    code = "GGUF_OUTCOME_UNKNOWN",
                    retryable = false,
                    message = "GGUF 引擎进程已退出；本次生成结果未知，已停止自动重放。",
                    cause = failure,
                )
            } else {
                LocalRuntimePromptBudget.failure("llama.cpp", runtime.recordId, failure)
            }
            throw LlamaNativeGenerationFailure(
                stats = nativeStats,
                cause = mapped,
            )
        }
    }

    /**
     * Performs one greedy token, then resets the conversation slot. The native call is blocking,
     * so a watchdog cancels it from a separate dispatcher when initialisation or the first graph
     * stalls. A failed warm-up is not allowed to destroy an otherwise usable model.
     */
    private suspend fun warmLoadedRuntime(
        runtime: ActiveRuntime, attempt: NativeAttemptLease, runController: RunLifecycle?,
    ) {
        val timedOut = AtomicBoolean(false)
        val produced = AtomicBoolean(false)
        val caller = currentCoroutineContext()
        var healthy = false
        val watchdog = scope.launch {
            delay(WARM_UP_TIMEOUT_MS)
            timedOut.set(true)
            nativeCancel(runtime)
        }
        try {
            runtime.session.engine.clearCancel()
            runController?.throwIfCancelled()
            NexoLocalEngines.crashGuard.phase(attempt, "warmup-generate")
            val result = JSONObject(
                runtime.session.generate(
                    arrayOf("user".toByteArray(Charsets.UTF_8)),
                    arrayOf("你好".toByteArray(Charsets.UTF_8)),
                    floatArrayOf(0f, 1f, 0f, 1f, 0f, 0f),
                    intArrayOf(1, 64, 1, -1, 1, 1, 0, 4),
                    { bytes ->
                        if (!caller.isActive || runController?.isCancelled == true) return@generate false
                        if (bytes.isNotEmpty()) {
                            produced.set(true)
                            attempt.firstTokenReceived()
                        }
                        true
                    },
                ),
            )
            currentCoroutineContext().ensureActive()
            val error = result.optString("error").trim()
            if (error.isNotEmpty()) throw IllegalStateException("GGUF 预热失败：$error")
            if (timedOut.get() || result.optInt("stop", 3) == 2) {
                throw IllegalStateException("GGUF 预热超时")
            }
            check(produced.get()) { "GGUF 预热没有产生 token" }
            healthy = true
        } finally {
            watchdog.cancel()
            runCatching { runtime.session.engine.clearCancel() }
            runCatching { runtime.session.engine.reset() }
        }
        check(runtime.session.alive) { "GGUF 引擎在预热时退出" }
        if (healthy) attempt.completed()
    }

    private fun nativeCancel(runtime: ActiveRuntime) {
        runCatching { runtime.session.engine.cancel() }
    }

    private fun finishFailedAttempt(attempt: NativeAttemptLease, session: GgufRemoteSession, failure: Throwable) {
        if (failure is DeadObjectException || !session.alive) {
            NexoLocalEngines.crashGuard.hostDisconnected(attempt)
        } else {
            NexoLocalEngines.crashGuard.failed(attempt)
        }
    }

    private fun onHostDisconnected() {
        scope.launch {
            mutex.withLock {
                val current = active ?: return@withLock
                if (current.session.alive) return@withLock
                active = null
                closeRuntime(current)
                LocalModelRuntimeStateHost.publishRuntimeSnapshot(LocalModelRuntimeSnapshot(
                    recordId = current.recordId, state = LocalModelRuntimeState.FAILED,
                    message = "GGUF 引擎已退出，下次使用时将重新连接",
                ))
            }
        }
    }

    private fun checkResources(recordId: String) {
        val context = requireNotNull(appContext)
        val descriptor = NexoLocalEngines.catalog.ggufDescriptor(recordId) ?: return
        val performance = NexoLocalEngines.capture(context)
        enforcePolicies(recordId, descriptor.settings, performance.powerSaveMode, performance.thermalStatus)
    }

    private fun enforcePolicies(
        recordId: String,
        settings: LocalModelRuntimeSettings,
        powerSaveMode: Boolean,
        thermalStatus: Int,
        reject: (String) -> Nothing = { fail(recordId, it) },
    ) {
        if (settings.powerPolicy == LocalRuntimePowerPolicy.PAUSE_IN_BATTERY_SAVER && powerSaveMode) {
            reject("省电模式已启用；可在本地模型运行设置中允许省电模式执行")
        }
        if (settings.thermalPolicy == LocalRuntimeThermalPolicy.PAUSE_WHEN_SEVERE &&
            thermalStatus >= PowerManager.THERMAL_STATUS_SEVERE
        ) {
            reject("设备温度过高，已暂停本地推理")
        }
    }

    /** Releases an idle GGUF model under memory pressure; an active turn completes first. */
    internal fun requestMemoryRelief(critical: Boolean) {
        val recordId = active?.recordId ?: return
        if (!critical && isBusy()) return
        scope.launch {
            mutex.withLock {
                val current = active ?: return@withLock
                if (current.recordId != recordId) return@withLock
                if (!critical && isBusy()) return@withLock
                active = null
                closeRuntime(current)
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

    private fun closeRuntime(runtime: ActiveRuntime) {
        runCatching { runtime.session.close() }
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

    private fun parseTurns(messages: JSONArray, fallbackSystem: String): List<LlamaTurn> {
        val explicit = buildList {
            for (index in 0 until messages.length()) {
                val row = messages.optJSONObject(index) ?: continue
                val role = row.optString("role").lowercase().ifBlank { "user" }
                val text = contentText(row.opt("content")).trim()
                if (text.isNotEmpty()) add(LlamaTurn(role, text))
            }
        }
        if (explicit.any { it.role == "system" } || fallbackSystem.isBlank()) return explicit
        return listOf(LlamaTurn("system", fallbackSystem)) + explicit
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

    private data class LlamaTurn(val role: String, val text: String)
    private class LlamaNativeGenerationFailure(
        val stats: JSONObject?,
        override val cause: Throwable,
    ) : RuntimeException(cause)

    private data class ActiveRuntime(
        val recordId: String,
        val session: GgufRemoteSession,
        /** Settings constrained by the native allocation; used for the active prompt/generation. */
        var settings: LocalModelRuntimeSettings,
        /** Last validated user request, used to decide whether a native reload is necessary. */
        var requestedSettings: LocalModelRuntimeSettings,
        val backendId: String,
        val backendPolicy: LocalRuntimeBackendPolicy,
        val backendName: String,
        val loadedAt: Long,
        val loadDurationMs: Long,
    )

    private const val WARM_UP_TIMEOUT_MS = 60_000L
}

private fun Double.formatRate(): String = String.format(Locale.US, "%.1f", this)

internal fun ggufGpuLayers(availableRamBytes: Long): Int = when {
    availableRamBytes >= 8L * 1024 * 1024 * 1024 -> 8
    availableRamBytes >= 4L * 1024 * 1024 * 1024 -> 4
    availableRamBytes >= 2L * 1024 * 1024 * 1024 -> 1
    else -> 0
}
