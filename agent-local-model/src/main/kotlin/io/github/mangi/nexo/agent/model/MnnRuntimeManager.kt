package io.github.mangi.nexo.agent.model

import io.github.mangi.nexo.agent.device.AndroidCpuTopology

import android.content.Context
import android.os.PowerManager
import android.os.SystemClock
import io.github.mangi.nexo.agent.runtime.AgentRunCancelledException
import io.github.mangi.nexo.agent.runtime.RunLifecycle
import io.github.zhh_lgtm.nexo.metrics.LocalRuntimeBackend
import io.github.zhh_lgtm.nexo.metrics.LocalRuntimeMetrics
import io.github.mangi.nexo.data.repository.LocalModelRuntimeSettings
import io.github.mangi.nexo.data.repository.LocalModelRuntimeSnapshot
import io.github.mangi.nexo.data.repository.LocalModelRuntimeState
import io.github.mangi.nexo.data.repository.LocalRuntimeBackendPolicy
import io.github.mangi.nexo.data.repository.LocalRuntimePowerPolicy
import io.github.mangi.nexo.data.repository.LocalRuntimeThermalPolicy
import java.util.Locale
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
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import org.json.JSONArray
import org.json.JSONObject

/**
 * Process-wide MNN-LLM runtime for complete model directories.
 *
 * The adapter is deliberately independent from LiteRT-LM and llama.cpp. It uses IRIDIS's
 * Apache-2.0 MNN JNI ABI, keeps one model resident, supports CPU/OpenCL, streams text, exposes a
 * native cancel path and keeps native loading behind the shared crash and memory guards.
 */
object MnnRuntimeManager : LocalTextEngine {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val inferenceDispatcher = Dispatchers.IO.limitedParallelism(1)
    private val mutex = Mutex()

    @Volatile private var appContext: Context? = null
    @Volatile private var active: ActiveRuntime? = null
    @Volatile private var busy: Boolean = false
    @Volatile private var requestJournal: MnnRequestJournal? = null

    @Synchronized
    fun initialize(context: Context) {
        synchronized(NexoLocalEngines) {
            if (requestJournal != null) return
            appContext = context.applicationContext
            NexoLocalEngines.bindContext(context.applicationContext)
            NexoLocalEngines.catalog.init(context.applicationContext)
            NexoLocalEngines.crashGuard.initialize(context.applicationContext)
            requestJournal = MnnRequestJournal(MnnFileRequestJournalPersistence(context.applicationContext))
        }
    }

    override fun activeRecordId(): String? = active?.takeIf { it.loaded && it.session.alive }?.recordId
    override fun activeHostPid(): Int? = active?.takeIf { it.loaded && it.session.alive }?.session?.pid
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
        runId: String,
        outputTokenCeiling: Int? = null,
        onDelta: (String) -> Unit,
    ): LocalRuntimeCompletion {
        AgentModelLocalTextModelStartPolicy.requireStarted(active?.takeIf { it.loaded && it.session.alive }?.recordId, recordId)
        val request = MnnIpcRequest(
            runId = runId,
            recordId = recordId,
            systemPrompt = systemPrompt,
            messagesJson = messages.toString(),
            outputTokenCeiling = outputTokenCeiling,
        )
        val journal = checkNotNull(requestJournal) { "MNN_REQUEST_JOURNAL_NOT_INITIALIZED" }
        check(journal.admit(request) == MnnRequestAdmission.NEW) { "MNN_RUN_NO_REPLAY_OR_ID_CONFLICT" }
        return try {
            val completion = withContext(inferenceDispatcher) {
        mutex.withLock {
            busy = true
            try {
            checkResources(recordId)
            AgentModelLocalTextModelStartPolicy.requireStarted(active?.takeIf { it.loaded && it.session.alive }?.recordId, recordId)
            val runtime = acquire(recordId, forceReload = false, launchKind = NativeLaunchKind.USER)
            val parsedTurns = parseTurns(messages, systemPrompt)
            require(parsedTurns.any { it.role == "user" }) { "MNN 本地模型请求中没有用户消息" }
            val outputBudget = runtime.settings.generationOutputBudget(outputTokenCeiling)
            val fitted = LocalRuntimePromptBudget.fit(
                assembled = true,
                turns = parsedTurns,
                contextWindow = runtime.settings.contextWindow,
                maxOutputTokens = outputBudget,
                roleOf = MnnTurn::role,
                textOf = MnnTurn::text,
                engine = "MNN",
                recordId = recordId,
            )
            val turns = fitted.turns
            val roles = turns.map { it.role.toByteArray(Charsets.UTF_8) }.toTypedArray()
            val contents = turns.map { it.text.toByteArray(Charsets.UTF_8) }.toTypedArray()
            val settings = runtime.settings
            LocalModelRuntimeStateHost.publishRuntimeSnapshot(
                LocalModelRuntimeSnapshot(
                    recordId = recordId,
                    state = LocalModelRuntimeState.GENERATING,
                    backend = runtime.backendName,
                    message = "正在生成",
                    loadedAt = runtime.loadedAt,
                ),
            )
            val record = requireNotNull(NexoLocalEngines.catalog.mnnDescriptor(recordId)).record
            val attempt = NexoLocalEngines.crashGuard.beginTurnAttempt(
                record = record,
                engine = NativeModelEngine.MNN,
                backend = runtime.backendId,
                phase = "generation",
                processId = runtime.session.pid,
                processName = runtime.session.processName,
            )
            val cancellation = runController.register { nativeCancel(runtime) }
            val rendered = StringBuilder()
            val generationStartedAt = SystemClock.elapsedRealtime()
            var firstTokenAt: Long? = null
            var nativeStats: JSONObject? = null
            val livePublisher = LocalRuntimeMetricsEstimator.createLivePublisher(
                recordId = recordId,
                backendName = runtime.backendName,
                loadedAt = runtime.loadedAt,
                generationStartedAt = generationStartedAt,
            )
            try {
                runtime.session.clearCancel()
                LocalRuntimePromptBudget.started(
                    engine = "MNN",
                    recordId = recordId,
                    messages = turns.size,
                    inputChars = turns.sumOf { it.text.length },
                    contextWindow = settings.contextWindow,
                    maxOutputTokens = outputBudget,
                    thinking = settings.thinkingEnabled,
                )
                val perfCores = if (runtime.backendId == "gpu") IntArray(0) else AndroidCpuTopology.performanceCoreIds()
                val generationArguments = settings.mnnGenerationArguments(
                    outputTokenCeiling = outputTokenCeiling,
                    applyCorePolicy = perfCores.isNotEmpty(),
                )
                val result = JSONObject(
                    runtime.session.generate(
                        runId, request.requestDigest(), roles, contents,
                        generationArguments.floats, generationArguments.ints, perfCores,
                    ) { bytes ->
                        if (runController.isCancelled) false else {
                            val text = bytes.toString(Charsets.UTF_8)
                            if (text.isNotEmpty()) {
                                if (firstTokenAt == null) {
                                    firstTokenAt = SystemClock.elapsedRealtime()
                                    LocalRuntimePromptBudget.firstToken("MNN", recordId, firstTokenAt!! - generationStartedAt)
                                }
                                attempt.firstTokenReceived()
                                rendered.append(text)
                                livePublisher(rendered, firstTokenAt)
                                onDelta(text)
                            }
                            true
                        }
                    },
                ).also { nativeStats = it }
                val stop = result.optInt("stop", 4)
                val error = result.optString("error").trim()
                if (runController.isCancelled || stop == 2) throw AgentRunCancelledException()
                if (error.isNotEmpty()) throw IllegalStateException(error)
                if (stop == 3) {
                    throw IllegalStateException("MNN 上下文已满，请缩短对话、压缩上下文或更换上下文设置")
                }
                if (stop == 4) throw IllegalStateException("MNN 引擎执行失败")
                val visible = LocalRuntimePromptBudget.visibleOutput(rendered.toString())
                if (visible.isEmpty()) {
                    throw AgentModelFailure(
                        code = "EMPTY_MODEL_RESPONSE",
                        retryable = false,
                        message = "MNN 模型只返回了空代码块或空白内容，请重试或更换模型。",
                    )
                }
                attempt.completed()
                val nativeTokenCount = result.optInt("generatedTokens", 0).takeIf { it > 0 }
                val generateUs = result.optLong("generateUs", 0L)
                val nativeRate = nativeTokenCount?.takeIf { generateUs > 0 }?.let {
                    it.toDouble() * 1_000_000.0 / generateUs
                }
                val finishReason = if (
                    nativeTokenCount != null && nativeTokenCount >= outputBudget
                ) "length" else "stop"
                val nativePromptTokens = result.optInt("promptTokens", -1).takeIf { it >= 0 }
                val reusedTokens = result.optInt("reusedTokens", -1).takeIf { it >= 0 }
                val prefillUs = result.optLong("prefillUs", -1L).takeIf { it >= 0L }
                val metrics = LocalRuntimeMetricsEstimator.buildMetrics(
                    backend = if (runtime.backendId == "gpu") LocalRuntimeBackend.GPU else LocalRuntimeBackend.CPU,
                    modelFormat = "MNN",
                    modelId = recordId,
                    backendDetail = runtime.backendName,
                    loadMs = runtime.loadDurationMs,
                    generationStartedAt = generationStartedAt,
                    firstTokenAt = firstTokenAt,
                    nativeFirstTokenMs = null,
                    nativePromptTokens = nativePromptTokens,
                    nativeGeneratedTokens = nativeTokenCount,
                    nativeDecodeRate = nativeRate,
                    nativePrefillMs = prefillUs?.div(1_000L),
                    nativeDecodeMs = generateUs.takeIf { it > 0 }?.div(1_000L),
                    promptChars = turns.sumOf { it.text.length },
                    visibleOutput = visible,
                    promptCacheHitTokens = reusedTokens,
                    promptCacheReusedTokens = reusedTokens,
                    kvCacheUsedTokens = nativePromptTokens,
                    contextWindow = runtime.settings.contextWindow,
                    finishReason = finishReason,
                )
                val tokenCount = metrics.generatedTokens
                val rate = metrics.tokensPerSecond
                LocalRuntimePromptBudget.finished(
                    engine = "MNN",
                    recordId = recordId,
                    outputChars = visible.length,
                    tokens = tokenCount,
                    elapsedMs = metrics.totalMs ?: (SystemClock.elapsedRealtime() - generationStartedAt),
                    stop = stop.toString(),
                )
                LocalModelRuntimeStateHost.publishRuntimeSnapshot(
                    LocalModelRuntimeSnapshot(
                        recordId = recordId,
                        state = LocalModelRuntimeState.READY,
                        backend = runtime.backendName,
                        message = rate?.let { "已就绪 · ${it.formatRate()} tok/s" } ?: "已就绪",
                        loadedAt = runtime.loadedAt,
                        lastTokenCount = tokenCount,
                        liveTokensPerSecond = rate,
                        liveFirstTokenMs = metrics.firstTokenMs,
                        liveGeneratedTokens = tokenCount,
                    ),
                )
                LocalRuntimeCompletion(
                    visible,
                    tokenCount,
                    contextTokenCount = metrics.kvCacheUsedTokens,
                    finishReason = finishReason,
                    metrics = metrics,
                )
            } catch (failure: Throwable) {
                if (failure is android.os.DeadObjectException || !runtime.session.alive) {
                    NexoLocalEngines.crashGuard.hostDisconnected(attempt)
                    journal.markUnknown(runId, "BINDER_DIED")
                    active = null
                    closeRuntime(runtime)
                    LocalModelRuntimeStateHost.publishRuntimeSnapshot(LocalModelRuntimeSnapshot(
                        recordId = recordId, state = LocalModelRuntimeState.FAILED,
                        message = "MNN 引擎进程已退出；本次结果未知，请确认后再重试",
                    ))
                } else {
                    NexoLocalEngines.crashGuard.failed(attempt)
                }
                val mapped = if (failure is android.os.DeadObjectException || !runtime.session.alive) {
                    AgentModelFailure(
                        code = "MNN_OUTCOME_UNKNOWN",
                        retryable = false,
                        message = "MNN 引擎进程已退出；本次生成结果未知，已停止自动重放。",
                        cause = failure,
                    )
                } else {
                    LocalRuntimePromptBudget.failure("MNN", recordId, failure)
                }
                val failureMetrics = LocalRuntimeFailureTelemetry.metrics(
                    format = "MNN",
                    modelId = recordId,
                    failure = mapped,
                    backend = if (runtime.backendId == "gpu") LocalRuntimeBackend.GPU else LocalRuntimeBackend.CPU,
                    backendDetail = runtime.backendName,
                    loadMs = runtime.loadDurationMs,
                    firstTokenMs = firstTokenAt?.let { it - generationStartedAt },
                    stats = nativeStats,
                    contextWindow = runtime.settings.contextWindow,
                    totalMs = SystemClock.elapsedRealtime() - generationStartedAt,
                )
                throw LocalRuntimeFailureTelemetry.attach(mapped, failureMetrics)
            } finally {
                cancellation.close()
                runCatching { runtime.session.clearCancel() }
            }
            } finally {
                busy = false
            }
            }
            }
            journal.finish(runId, MnnRequestOutcome.SUCCESS)
            completion
        } catch (failure: Throwable) {
            val outcome = when {
                journal.record(runId)?.outcome == MnnRequestOutcome.UNKNOWN -> MnnRequestOutcome.UNKNOWN
                failure is AgentRunCancelledException || runController.isCancelled || failure is CancellationException -> MnnRequestOutcome.CANCELED
                else -> MnnRequestOutcome.FAILED
            }
            journal.finish(runId, outcome, failure.javaClass.simpleName)
            throw failure
        }
    }

    private fun MnnIpcRequest.requestDigest(): String = MnnIpcRequest.digest(
        runId, recordId, systemPrompt, messagesJson, outputTokenCeiling,
    )

    private suspend fun acquire(
        recordId: String,
        forceReload: Boolean,
        launchKind: NativeLaunchKind,
    ): ActiveRuntime {
        val context = requireNotNull(appContext) { "MNN 本地模型运行时尚未初始化" }
        val descriptor = requireNotNull(NexoLocalEngines.catalog.mnnDescriptor(recordId)) {
            "本地模型记录不存在或不是 MNN 目录模型"
        }
        val requestedSettings = descriptor.settings.validated()
        active?.let { current ->
            if (!forceReload && current.recordId == recordId &&
                !current.requestedSettings.requiresNativeEngineReload(requestedSettings) &&
                current.loaded && current.session.alive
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
                message = "正在加载 MNN 模型",
            ),
        ) { startup ->
            require(descriptor.directory.isDirectory) { "MNN 模型目录已丢失，请重新导入" }
            io.github.mangi.nexo.agent.model.mnn.MnnModelPackage.validateForRuntime(descriptor.directory)
            val performance = NexoLocalEngines.capture(context)
            enforcePolicies(recordId, requestedSettings, performance.powerSaveMode, performance.thermalStatus) { startup.fail(it) }
            val effectiveSettings = NexoLocalEngines.crashGuard.memoryPlan(
                context = context,
                record = descriptor.record,
                settings = requestedSettings,
                engine = NativeModelEngine.MNN,
            ).settings
            var candidates = when (effectiveSettings.backend) {
                LocalRuntimeBackendPolicy.NPU -> startup.fail("MNN 运行时不支持 Qualcomm NPU；请选择 CPU 或 GPU，或改用芯片专用的 LiteRT-LM NPU 模型")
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
            if (NexoLocalEngines.crashGuard.gpuRequiresCpuFallback(descriptor.record, NativeModelEngine.MNN)) {
                candidates = candidates.filterNot { it == LocalRuntimeBackendPolicy.GPU }
                    .ifEmpty { listOf(LocalRuntimeBackendPolicy.CPU) }
            }
            if (launchKind == NativeLaunchKind.AUTOMATIC) {
                candidates = candidates.filterNot { backend ->
                    val backendId = if (backend == LocalRuntimeBackendPolicy.GPU) "gpu" else "cpu-${effectiveSettings.threads}"
                    NexoLocalEngines.crashGuard.automaticStartBlocked(
                        descriptor.record,
                        NativeModelEngine.MNN,
                        backendId,
                    )
                }
                check(candidates.isNotEmpty()) {
                    "MNN 模型所有候选后端都发生过连续原生崩溃；已停止自动重试，请手动启动、缩短上下文或更换模型"
                }
            }
            var lastFailure: Throwable? = null
            val loadStartedAt = SystemClock.elapsedRealtime()
            for (candidate in candidates) {
                currentCoroutineContext().ensureActive()
                val backendId = if (candidate == LocalRuntimeBackendPolicy.GPU) "gpu" else "cpu-${effectiveSettings.threads}"
                val session = MnnRemoteSession.bind(context, ::onHostDisconnected)
                val attempt = NexoLocalEngines.crashGuard.beginAttempt(
                    record = descriptor.record,
                    engine = NativeModelEngine.MNN,
                    backend = backendId,
                    phase = "native-create",
                    launchKind = launchKind,
                    processId = session.pid,
                    processName = session.processName,
                )
                try {
                    session.unavailableReason()?.let { throw IllegalStateException(it) }
                    session.create()
                    val gpu = candidate == LocalRuntimeBackendPolicy.GPU
                    if (gpu && !session.openClProbe().isNullOrBlank()) {
                        throw IllegalStateException("设备 OpenCL 不可用，准备回退 CPU")
                    }
                    val cache = context.filesDir.resolve(
                        "local_models/mnn-cache/${descriptor.record.sha256.take(24)}/$backendId",
                    ).apply { mkdirs() }
                    NexoLocalEngines.crashGuard.phase(attempt, "native-load")
                    val perfCores = if (gpu) IntArray(0) else AndroidCpuTopology.performanceCoreIds()
                    val useKleidi = !gpu && AndroidCpuTopology.supportsKleidiAi()
                    val backend = when {
                        gpu -> "opencl|normal|high"
                        useKleidi -> "cpu|normal|kleidi=1"
                        else -> "cpu|normal|kleidi=0"
                    }
                    val nativeThreads = if (gpu) 4 else effectiveSettings.threads
                    var loadError = session.load(
                        descriptor.directory.resolve("config.json").absolutePath,
                        backend,
                        nativeThreads,
                        effectiveSettings.contextWindow,
                        cache.absolutePath,
                        true,
                        perfCores,
                        if (perfCores.isNotEmpty()) -4 else 0,
                        perfCores.isNotEmpty(),
                    )
                    if (!loadError.isNullOrBlank() && useKleidi) {
                        runCatching { session.unload() }
                        loadError = session.load(
                            descriptor.directory.resolve("config.json").absolutePath,
                            "cpu|normal|kleidi=0",
                            nativeThreads,
                            effectiveSettings.contextWindow,
                            cache.absolutePath,
                            true,
                            perfCores,
                            if (perfCores.isNotEmpty()) -4 else 0,
                            perfCores.isNotEmpty(),
                        )
                    }
                    currentCoroutineContext().ensureActive()
                    if (!loadError.isNullOrBlank()) throw IllegalStateException(loadError)
                    val loaded = ActiveRuntime(
                        recordId = recordId,
                        session = session,
                        settings = effectiveSettings,
                        requestedSettings = requestedSettings,
                        backendId = backendId,
                        backendName = if (gpu) "GPU · OpenCL · MNN" else "CPU · ${effectiveSettings.threads} 线程 · MNN",
                        loadedAt = System.currentTimeMillis(),
                        loadDurationMs = SystemClock.elapsedRealtime() - loadStartedAt,
                    )
                    warmLoadedRuntime(loaded, attempt)
                    active = loaded
                    startup.publish(
                        LocalModelRuntimeSnapshot(
                            recordId = recordId,
                            state = LocalModelRuntimeState.READY,
                            backend = loaded.backendName,
                            message = "已就绪",
                            loadedAt = loaded.loadedAt,
                        ),
                    )
                    return@trackRuntimeStartup loaded
                } catch (failure: Throwable) {
                    if (failure is android.os.DeadObjectException || !session.alive) {
                        NexoLocalEngines.crashGuard.hostDisconnected(attempt)
                    } else {
                        NexoLocalEngines.crashGuard.failed(attempt)
                    }
                    runCatching { session.close() }
                    if (failure is CancellationException) throw failure
                    lastFailure = failure
                }
            }
            startup.fail("MNN 模型加载失败：${lastFailure?.message ?: lastFailure?.javaClass?.simpleName.orEmpty()}")
        }
    }

    private suspend fun warmLoadedRuntime(runtime: ActiveRuntime, attempt: NativeAttemptLease) {
        val produced = AtomicBoolean(false)
        val timedOut = AtomicBoolean(false)
        val caller = currentCoroutineContext()
        // A coroutine timeout alone cannot interrupt a blocking JNI call.
        val watchdog = scope.launch {
            delay(WARM_UP_TIMEOUT_MS)
            timedOut.set(true)
            nativeCancel(runtime)
        }
        NexoLocalEngines.crashGuard.phase(attempt, "warmup-generate")
        try {
            val finished = withTimeoutOrNull(WARM_UP_TIMEOUT_MS) {
                runtime.session.clearCancel()
                val result = JSONObject(
                    runtime.session.generate(
                        "warmup-${java.util.UUID.randomUUID()}",
                        MnnIpcRequest.digest("warmup", runtime.recordId, "", "warmup", null),
                        arrayOf("user".toByteArray(Charsets.UTF_8)),
                        arrayOf("你好".toByteArray(Charsets.UTF_8)),
                        floatArrayOf(0f, 1f, 0f, 1f),
                        intArrayOf(1, 1, 1, 0, 0),
                        IntArray(0),
                    ) { bytes ->
                        if (!caller.isActive || timedOut.get()) false else {
                            if (bytes.isNotEmpty()) { produced.set(true); attempt.firstTokenReceived() }
                            true
                        }
                    },
                )
                val error = result.optString("error").trim()
                currentCoroutineContext().ensureActive()
                check(!timedOut.get()) { "MNN 预热超时" }
                if (error.isNotEmpty()) throw IllegalStateException("MNN 预热失败：$error")
                if (result.optInt("stop", 4) in setOf(2, 4)) {
                    throw IllegalStateException("MNN 预热未完成")
                }
                check(produced.get() || result.optInt("generatedTokens", 0) > 0) {
                    "MNN 预热没有产生 token"
                }
                true
            }
            check(finished == true) { "MNN 预热超时" }
            attempt.completed()
        } finally {
            watchdog.cancel()
            runCatching { runtime.session.clearCancel() }
            runCatching { runtime.session.reset() }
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
                    recordId = current.recordId,
                    state = LocalModelRuntimeState.FAILED,
                    message = "MNN 引擎进程已退出；本次结果未知，请确认后再重试",
                ))
            }
        }
    }

    private fun checkResources(recordId: String) {
        val context = requireNotNull(appContext)
        val descriptor = NexoLocalEngines.catalog.mnnDescriptor(recordId) ?: return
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
            reject("省电模式已启用；可允许 MNN 在省电模式运行")
        }
        if (settings.thermalPolicy == LocalRuntimeThermalPolicy.PAUSE_WHEN_SEVERE &&
            thermalStatus >= PowerManager.THERMAL_STATUS_SEVERE
        ) {
            reject("设备温度过高，已暂停 MNN 推理")
        }
    }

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
                        message = "系统内存不足，已释放 MNN 本地模型",
                    ),
                )
            }
        }
    }

    private fun nativeCancel(runtime: ActiveRuntime) {
        runCatching { runtime.session.cancel() }
    }

    private fun closeRuntime(runtime: ActiveRuntime) {
        runCatching { runtime.session.close() }
        runtime.loaded = false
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

    private fun parseTurns(messages: JSONArray, fallbackSystem: String): List<MnnTurn> {
        val explicit = buildList {
            for (index in 0 until messages.length()) {
                val row = messages.optJSONObject(index) ?: continue
                val role = row.optString("role").lowercase().ifBlank { "user" }
                val text = contentText(row.opt("content")).trim()
                if (text.isNotEmpty()) add(MnnTurn(role, text))
            }
        }
        if (explicit.any { it.role == "system" } || fallbackSystem.isBlank()) return explicit
        return listOf(MnnTurn("system", fallbackSystem)) + explicit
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

    private data class MnnTurn(val role: String, val text: String)

    private data class ActiveRuntime(
        val recordId: String,
        val session: MnnRemoteSession,
        /** Settings constrained by the native allocation; used for the active prompt/generation. */
        var settings: LocalModelRuntimeSettings,
        /** Last validated user request, used to decide whether a native reload is necessary. */
        var requestedSettings: LocalModelRuntimeSettings,
        val backendId: String,
        val backendName: String,
        val loadedAt: Long,
        val loadDurationMs: Long,
        var loaded: Boolean = true,
    )

    private const val WARM_UP_TIMEOUT_MS = 120_000L
}

private fun Double.formatRate(): String = String.format(Locale.US, "%.1f", this)
