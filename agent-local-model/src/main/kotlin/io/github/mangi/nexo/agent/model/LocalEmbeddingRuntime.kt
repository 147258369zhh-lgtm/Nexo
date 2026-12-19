package io.github.mangi.nexo.agent.model

import android.content.ComponentCallbacks2
import android.content.Context
import android.os.DeadObjectException
import android.os.SystemClock
import androidx.annotation.VisibleForTesting
import com.google.ai.edge.litertlm.Backend
import java.io.File
import java.util.UUID
import java.util.concurrent.atomic.AtomicReference
import io.github.mangi.nexo.agent.runtime.LocalInferenceScheduling
import io.github.mangi.nexo.data.repository.LocalModelFormat
import io.github.mangi.nexo.data.repository.LocalModelRecord
import io.github.mangi.nexo.data.repository.LocalRuntimeBackendPolicy
import org.json.JSONObject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/** Dedicated LiteRT-LM embedding owner. Embedding artifacts never enter the chat providers. */
object LocalEmbeddingRuntime {
    private const val STOP_TIMEOUT_MS = 5_000L
    internal const val HOST_DISCONNECTED_MESSAGE = "向量引擎进程已退出；本次结果未知，已停止自动重放"
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val mutex = Mutex()
    private val mutableState = MutableStateFlow(LocalEmbeddingRuntimeSnapshot())
    val state: StateFlow<LocalEmbeddingRuntimeSnapshot> = mutableState.asStateFlow()
    @Volatile private var engine: Engine? = null
    @Volatile private var recordId: String? = null
    @Volatile private var activeBackend: String = ""
    @Volatile private var dimension: Int? = null
    @Volatile private var loadedIdentity: EmbeddingIdentity? = null
    @Volatile private var busy: Boolean = false
    @Volatile private var testGuard: NativeModelCrashGuard? = null
    private val guard get() = testGuard ?: NexoLocalEngines.crashGuard
    private val recordCache = java.util.concurrent.ConcurrentHashMap<String, LocalModelRecord>()

    fun activeRecordId(): String? = recordId?.takeIf { engine?.alive == true }
    internal fun activeHostPid(): Int? = engine?.takeIf { it.alive }?.hostPid
    internal fun isBusy(): Boolean = busy
    internal fun idleTimeoutMs(): Long {
        val minutes = recordId?.let { resolveRecord(it) }?.runtimeSettings?.idleUnloadMinutes ?: 5
        return minutes.coerceIn(1, 120) * 60_000L
    }
    fun resolveRecord(id: String): LocalModelRecord? =
        recordCache[id] ?: NexoLocalEngines.record(id)

    private data class EmbeddingIdentity(val modelId: String, val sha256: String, val path: String, val settings: io.github.mangi.nexo.data.repository.LocalModelRuntimeSettings)

    interface Engine : AutoCloseable {
        val hostPid: Int get() = android.os.Process.myPid()
        val hostProcessName: String get() = android.app.Application.getProcessName()
        val alive: Boolean get() = true
        val modelDimension: Int? get() = null
        fun initialize()
        fun compute(text: String): FloatArray
        fun compute(text: String, requestId: String): FloatArray = compute(text)
    }

    private fun interface EngineFactory {
        suspend fun create(context: Context, record: LocalModelRecord, path: String, cacheDir: String, backend: Backend): Engine
    }

    private fun interface ModelInspector { fun dimension(path: String): Int? }
    private fun interface ArtifactResolver { fun path(context: Context, record: LocalModelRecord): File }
    @Volatile private var modelInspector = ModelInspector { null }
    @Volatile private var artifactResolver = ArtifactResolver { context, record -> NexoLocalEngines.catalog.artifactFile(context, record) }

    private fun createRemoteEngineFactory(): EngineFactory = EngineFactory { context, record, path, cachePath, backend ->
        val engineRef = AtomicReference<Engine?>(null)
        val remote = EmbeddingRemoteEngine.bind(
            context = context,
            recordId = record.id,
            sha256 = record.sha256,
            modelPath = path,
            cachePath = cachePath,
            backend = backend,
            onDisconnect = { onEmbeddingHostDisconnected(record.id, engineRef.get()) },
            ledger = ledger(context),
        )
        val wrapper = object : Engine {
            override val hostPid get() = remote.hostPid
            override val hostProcessName get() = remote.hostProcessName
            override val alive get() = remote.alive
            override val modelDimension get() = remote.modelDimension
            override fun initialize() = remote.initialize()
            override fun compute(text: String) = remote.compute(text)
            override fun compute(text: String, requestId: String) = remote.compute(text, requestId)
            override fun close() = remote.close()
        }
        engineRef.set(wrapper)
        if (!remote.alive) onEmbeddingHostDisconnected(record.id, wrapper)
        wrapper
    }

    @Volatile private var engineFactory = createRemoteEngineFactory()
    @Volatile private var requestLedger: EmbeddingRequestLedger? = null
    private fun ledger(context: Context) = requestLedger ?: synchronized(this) {
        requestLedger ?: EmbeddingRequestLedger(persistence = EmbeddingRequestFilePersistence(context)).also { requestLedger = it }
    }

    @VisibleForTesting
    internal fun setEngineFactoryForTesting(factory: ((String, String, Backend) -> Engine)?) {
        engineFactory = factory?.let { value -> EngineFactory { _, _, path, cachePath, backend -> value(path, cachePath, backend) } }
            ?: createRemoteEngineFactory()
    }

    suspend fun warmUp(
        context: Context,
        record: LocalModelRecord,
        launchKind: NativeLaunchKind = NativeLaunchKind.USER,
    ) {
        requireEmbeddingRecord(record)
        val app = context.applicationContext
        NexoLocalEngines.bindContext(app)
        recordCache[record.id] = record
        // Strict lock order: acquire LocalInferenceScheduler BEFORE LocalEngineSlotArbiter.slotMutex.
        LocalInferenceScheduling.warmUp(record.id, automatic = launchKind == NativeLaunchKind.AUTOMATIC) {
            NexoLocalEngines.arbiter.acquireEmbedding(record.id, launchKind)
        }
    }

    internal suspend fun warmUpDirect(
        context: Context,
        record: LocalModelRecord,
        launchKind: NativeLaunchKind = NativeLaunchKind.USER,
    ) {
        requireEmbeddingRecord(record)
        val app = context.applicationContext
        recordCache[record.id] = record
        guard.initialize(app)
        try {
            // Called while LocalEngineSlotArbiter.slotMutex may be held; NEVER wait on LocalInferenceScheduler here.
            mutex.withLock { ensureLoadedLocked(app, record, launchKind) }
        } catch (failure: Throwable) {
            if (failure is CancellationException) {
                mutableState.value = mutableState.value.copy(
                    phase = if (recordId == record.id && engine?.alive == true) {
                        LocalEmbeddingRuntimePhase.READY
                    } else {
                        LocalEmbeddingRuntimePhase.STOPPED
                    },
                    updatedAt = System.currentTimeMillis(),
                )
            } else if (mutableState.value.recordId == record.id && mutableState.value.phase != LocalEmbeddingRuntimePhase.FAILED) {
                mutableState.value = mutableState.value.copy(
                    phase = LocalEmbeddingRuntimePhase.FAILED,
                    message = failure.message?.take(180) ?: failure.javaClass.simpleName,
                    updatedAt = System.currentTimeMillis(),
                )
            }
            throw failure
        }
    }

    @VisibleForTesting
    suspend fun withTestEngine(
        factory: (String, String, Backend) -> Engine,
        block: suspend () -> Unit,
        inspect: (String) -> Int? = { null },
        resolve: (Context, LocalModelRecord) -> File = { _, record -> File(record.fileName) },
    ) {
        val previousGuard = testGuard
        testGuard = NexoLocalEngines.boundGuard ?: NativeModelCrashGuard("test")
        val previousFactory = engineFactory
        val previousInspector = modelInspector
        val previousResolver = artifactResolver
        engineFactory = EngineFactory { _, _, path, cachePath, backend -> factory(path, cachePath, backend) }
        modelInspector = ModelInspector(inspect)
        artifactResolver = ArtifactResolver(resolve)
        try { block() } finally {
            try {
                withContext(NonCancellable) { releaseCached() }
            } finally {
                testGuard = previousGuard
                engineFactory = previousFactory
                modelInspector = previousInspector
                artifactResolver = previousResolver
            }
        }
    }

    private suspend fun ensureLoadedLocked(
        app: Context,
        record: LocalModelRecord,
        launchKind: NativeLaunchKind = NativeLaunchKind.USER,
    ) {
        val path = artifactResolver.path(app, record)
        val validatedSettings = record.runtimeSettings.validated()
        val identity = EmbeddingIdentity(record.id, record.sha256, path.absolutePath, validatedSettings)
        if (engine != null && loadedIdentity == identity && engine?.alive == true) return
        if (engine != null) releaseLocked(recordId)
        mutableState.value = LocalEmbeddingRuntimeSnapshot(
            recordId = record.id,
            phase = LocalEmbeddingRuntimePhase.STARTING,
            requestedBackend = record.runtimeSettings.backend.name,
            updatedAt = System.currentTimeMillis(),
        )
        require(record.format == LocalModelFormat.LITERT_LM && path.isFile) {
            "本地向量模型文件不存在或格式不受支持"
        }
        val effectiveSettings = guard.memoryPlan(
            context = app,
            record = record,
            settings = validatedSettings,
            engine = NativeModelEngine.LITERT_LM,
        ).settings
        var candidates = embeddingBackends(record.copy(runtimeSettings = effectiveSettings), app)
        if (launchKind == NativeLaunchKind.AUTOMATIC) {
            candidates = candidates.filterNot { (name, _) ->
                guard.automaticStartBlocked(record, NativeModelEngine.LITERT_LM, name)
            }
            check(candidates.isNotEmpty()) {
                "本地向量模型所有候选后端都发生过连续原生崩溃；已停止自动重试，请手动启动或更换模型"
            }
        }
        var failure: Throwable? = null
        for ((backendName, backend) in candidates) {
            var candidate: Engine? = null
            var attempt: NativeAttemptLease? = null
            try {
                val created = engineFactory.create(app, record, path.absolutePath, app.cacheDir.absolutePath, backend)
                candidate = created
                val lease = guard.beginAttempt(
                    record = record,
                    engine = NativeModelEngine.LITERT_LM,
                    backend = backendName,
                    phase = "embedding_load",
                    launchKind = launchKind,
                    processId = created.hostPid,
                    processName = created.hostProcessName,
                )
                attempt = lease
                created.initialize()
                currentCoroutineContext().ensureActive()
                lease.completed()
                val loadedDimension = created.modelDimension ?: modelInspector.dimension(path.absolutePath)
                engine = candidate
                candidate = null
                recordId = record.id
                loadedIdentity = identity
                activeBackend = backendName
                dimension = loadedDimension
                mutableState.value = LocalEmbeddingRuntimeSnapshot(
                    recordId = record.id,
                    phase = LocalEmbeddingRuntimePhase.READY,
                    requestedBackend = record.runtimeSettings.backend.name,
                    activeBackend = backendName,
                    dimension = dimension,
                    message = backendFallbackMessage(record.runtimeSettings.backend, backendName),
                    updatedAt = System.currentTimeMillis(),
                )
                return
            } catch (failureForBackend: Throwable) {
                if (attempt != null) {
                    if (failureForBackend is DeadObjectException || candidate?.alive == false) {
                        guard.hostDisconnected(attempt)
                    } else {
                        guard.failed(attempt)
                    }
                }
                runCatching { candidate?.close() }
                failure = failureForBackend
                if (failureForBackend is CancellationException) throw failureForBackend
            }
        }
        val cause = failure ?: IllegalStateException("没有可用的向量模型后端")
        mutableState.value = LocalEmbeddingRuntimeSnapshot(
            recordId = record.id,
            phase = LocalEmbeddingRuntimePhase.FAILED,
            requestedBackend = record.runtimeSettings.backend.name,
            message = cause.message?.take(180) ?: cause.javaClass.simpleName,
            updatedAt = System.currentTimeMillis(),
        )
        throw cause
    }

    suspend fun embed(
        context: Context,
        record: LocalModelRecord,
        text: String,
        requestId: String = UUID.randomUUID().toString(),
    ): LocalEmbeddingResult {
        require(text.isNotBlank() && text.length <= MAX_INPUT_CHARS) { "向量文本必须为非空且不超过 $MAX_INPUT_CHARS 字符" }
        requireEmbeddingRecord(record)
        val app = context.applicationContext
        NexoLocalEngines.bindContext(app)
        recordCache[record.id] = record
        guard.initialize(app)
        // Strict lock order: acquire LocalInferenceScheduler BEFORE LocalEngineSlotArbiter.slotMutex.
        return LocalInferenceScheduling.warmUp(record.id, automatic = false) {
            NexoLocalEngines.arbiter.acquireForInference(LocalEngineKind.EMBEDDING, record.id)
            busy = true
            try {
                mutex.withLock {
                    ensureLoadedLocked(app, record, NativeLaunchKind.USER)
                    mutableState.value = mutableState.value.copy(phase = LocalEmbeddingRuntimePhase.GENERATING)
                    val started = SystemClock.elapsedRealtime()
                    val currentEngine = requireNotNull(engine)
                    val attempt = guard.beginTurnAttempt(
                        record, NativeModelEngine.LITERT_LM, activeBackend, "embedding_compute",
                        processId = currentEngine.hostPid, processName = currentEngine.hostProcessName,
                    )
                    try {
                        val values = currentEngine.compute(text, requestId).copyOf()
                        currentCoroutineContext().ensureActive()
                        validateEmbeddingResult(values, dimension, "向量模型返回了无效结果")
                        val elapsed = (SystemClock.elapsedRealtime() - started).coerceAtLeast(0)
                        attempt.completed()
                        dimension = values.size
                        val metrics = LocalEmbeddingMetrics(record.id, values.size, elapsed, activeBackend, true, null)
                        mutableState.value = mutableState.value.copy(
                            phase = LocalEmbeddingRuntimePhase.READY,
                            dimension = values.size,
                            metrics = metrics,
                            updatedAt = System.currentTimeMillis(),
                        )
                        LocalEmbeddingResult(values, values.size, elapsed, activeBackend)
                    } catch (failure: Throwable) {
                        val hostLost = failure is DeadObjectException || !currentEngine.alive
                        val failedBackend = activeBackend
                        val failedDimension = dimension ?: 0
                        if (hostLost) {
                            guard.hostDisconnected(attempt)
                            // Always close/unbind BEFORE clearing reference so Android does not respawn a zombie :embedding process.
                            runCatching { currentEngine.close() }
                            if (engine === currentEngine) {
                                engine = null
                                recordId = null
                                loadedIdentity = null
                                activeBackend = ""
                                dimension = null
                            }
                            ledger(app).markActiveUnknown(record.id)
                        } else {
                            guard.failed(attempt)
                        }
                        val elapsed = (SystemClock.elapsedRealtime() - started).coerceAtLeast(0)
                        if (failure is CancellationException) {
                            try {
                                releaseLocked(record.id)
                            } catch (cleanup: Exception) {
                                failure.addSuppressed(cleanup)
                            }
                            throw failure
                        }
                        val code = when {
                            hostLost -> "EMBEDDING_OUTCOME_UNKNOWN"
                            failure is TimeoutCancellationException -> "TIMEOUT"
                            else -> "EMBEDDING_FAILED"
                        }
                        val errorMessage = if (hostLost) {
                            HOST_DISCONNECTED_MESSAGE
                        } else {
                            failure.message?.take(180) ?: failure.javaClass.simpleName
                        }
                        mutableState.value = mutableState.value.copy(
                            phase = LocalEmbeddingRuntimePhase.FAILED,
                            metrics = LocalEmbeddingMetrics(record.id, failedDimension, elapsed, failedBackend, false, code),
                            message = errorMessage,
                            updatedAt = System.currentTimeMillis(),
                        )
                        throw failure
                    }
                }
            } finally {
                busy = false
                withContext(NonCancellable) {
                    NexoLocalEngines.arbiter.releaseAfterInference(LocalEngineKind.EMBEDDING, record.id)
                }
            }
        }
    }

    suspend fun stop(recordId: String? = null) {
        if (recordId == null) return
        NexoLocalEngines.arbiter.stop(LocalEngineKind.EMBEDDING, recordId)
    }

    internal suspend fun stopDirect(recordId: String? = null) {
        if (recordId == null) return
        LocalInferenceScheduling.stopModel(recordId).use {
            try {
                withTimeout(STOP_TIMEOUT_MS) { mutex.withLock { releaseLocked(recordId) } }
            } catch (failure: TimeoutCancellationException) {
                mutableState.value = mutableState.value.copy(
                    phase = LocalEmbeddingRuntimePhase.FAILED,
                    message = "停止仍在等待向量推理退出",
                    updatedAt = System.currentTimeMillis(),
                )
                throw failure
            }
        }
    }

    /** Caller already owns the shared inference slot. */
    internal suspend fun releaseCached() = mutex.withLock { releaseLocked(null) }

    internal suspend fun releaseForMemory(level: Int) {
        if (level != ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW &&
            level != ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL &&
            level != ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN &&
            level < ComponentCallbacks2.TRIM_MEMORY_BACKGROUND
        ) return
        stop(recordId ?: state.value.recordId)
    }

    private fun releaseLocked(expectedRecordId: String?) {
        if (expectedRecordId != null && recordId != expectedRecordId && state.value.recordId != expectedRecordId) return
        val oldId = recordId ?: state.value.recordId
        mutableState.value = mutableState.value.copy(
            phase = LocalEmbeddingRuntimePhase.STOPPING,
            updatedAt = System.currentTimeMillis(),
        )
        val closing = engine
        engine = null
        recordId = null
        loadedIdentity = null
        activeBackend = ""
        dimension = null
        try {
            closing?.close()
        } catch (failure: Throwable) {
            mutableState.value = LocalEmbeddingRuntimeSnapshot(
                recordId = oldId,
                phase = LocalEmbeddingRuntimePhase.FAILED,
                message = "向量引擎释放失败：${failure.message?.take(120) ?: failure.javaClass.simpleName}",
                updatedAt = System.currentTimeMillis(),
            )
            throw failure
        }
        mutableState.value = LocalEmbeddingRuntimeSnapshot(
            recordId = oldId,
            phase = LocalEmbeddingRuntimePhase.STOPPED,
            updatedAt = System.currentTimeMillis(),
        )
    }

    internal fun onEmbeddingHostDisconnected(modelId: String, disconnectedEngine: Engine? = null) {
        scope.launch {
            handleHostDisconnected(modelId, disconnectedEngine)
        }
    }

    @VisibleForTesting
    internal suspend fun handleHostDisconnected(modelId: String, disconnectedEngine: Engine? = null) {
        mutex.withLock {
            val current = engine ?: return@withLock
            if (disconnectedEngine != null && current !== disconnectedEngine) return@withLock
            if (disconnectedEngine == null && current.alive) return@withLock
            if (recordId != modelId) return@withLock
            engine = null
            recordId = null
            loadedIdentity = null
            activeBackend = ""
            dimension = null
            runCatching { current.close() }
            mutableState.value = mutableState.value.copy(
                recordId = modelId,
                phase = LocalEmbeddingRuntimePhase.FAILED,
                message = HOST_DISCONNECTED_MESSAGE,
                updatedAt = System.currentTimeMillis(),
            )
        }
    }

    private fun requireEmbeddingRecord(record: LocalModelRecord) {
        require(record.format == LocalModelFormat.LITERT_LM && "embedding" in record.outputModalities && "text" in record.inputModalities) {
            "该模型不是受支持的本地向量模型"
        }
    }

    private fun embeddingBackends(record: LocalModelRecord, context: Context): List<Pair<String, Backend>> {
        val requested = record.runtimeSettings.backend
        val threads = record.runtimeSettings.threads
        val candidates = when (requested) {
        LocalRuntimeBackendPolicy.CPU -> listOf("CPU" to Backend.CPU(threads))
        LocalRuntimeBackendPolicy.GPU -> listOf("GPU" to Backend.GPU(), "CPU" to Backend.CPU(threads))
        LocalRuntimeBackendPolicy.NPU -> listOf(
            "NPU" to Backend.NPU(context.applicationInfo.nativeLibraryDir),
            "GPU" to Backend.GPU(),
            "CPU" to Backend.CPU(threads),
        )
        LocalRuntimeBackendPolicy.AUTO -> listOf("GPU" to Backend.GPU(), "CPU" to Backend.CPU(threads))
        }
        return candidates.filterNot { (name, _) ->
            name == "GPU" && guard.gpuRequiresCpuFallback(record, NativeModelEngine.LITERT_LM)
        }.ifEmpty { listOf("CPU" to Backend.CPU(threads)) }
    }

    private fun backendFallbackMessage(requested: LocalRuntimeBackendPolicy, active: String): String? =
        if (active == requested.name || requested == LocalRuntimeBackendPolicy.AUTO && active == "GPU") null
        else "请求 ${requested.name}，实际使用 $active"

    private const val MAX_INPUT_CHARS = 16_000
}

enum class LocalEmbeddingRuntimePhase { STOPPED, STARTING, READY, GENERATING, STOPPING, FAILED }

data class LocalEmbeddingMetrics(
    val modelId: String,
    val vectorDimension: Int,
    val elapsedMs: Long,
    val backend: String,
    val successful: Boolean,
    val failureCode: String?,
)

data class LocalEmbeddingRuntimeSnapshot(
    val recordId: String? = null,
    val phase: LocalEmbeddingRuntimePhase = LocalEmbeddingRuntimePhase.STOPPED,
    val requestedBackend: String = "",
    val activeBackend: String = "",
    val dimension: Int? = null,
    val message: String? = null,
    val metrics: LocalEmbeddingMetrics? = null,
    val updatedAt: Long = System.currentTimeMillis(),
) {
    fun json(): JSONObject = JSONObject()
        .put("recordId", recordId ?: JSONObject.NULL)
        .put("phase", phase.name)
        .put("requestedBackend", requestedBackend)
        .put("activeBackend", activeBackend)
        .put("message", message ?: JSONObject.NULL)
        .put("updatedAt", updatedAt)
        .put("dimension", dimension ?: JSONObject.NULL)
        .put("metrics", metrics?.let { metric ->
            JSONObject().put("modelId", metric.modelId)
                .put("vectorDimension", metric.vectorDimension)
                .put("elapsedMs", metric.elapsedMs)
                .put("backend", metric.backend)
                .put("successful", metric.successful)
                .put("failureCode", metric.failureCode ?: JSONObject.NULL)
        } ?: JSONObject.NULL)
}

data class LocalEmbeddingResult(
    val vector: FloatArray,
    val dimension: Int,
    val elapsedMs: Long,
    val backend: String,
)
