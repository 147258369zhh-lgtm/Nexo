package io.github.mangi.nexo.agent.model

import android.app.ActivityManager
import android.content.ComponentCallbacks2
import android.content.Context
import android.os.Process
import androidx.annotation.VisibleForTesting
import io.github.mangi.nexo.data.repository.LocalDevicePerformanceSnapshot
import io.github.mangi.nexo.data.repository.LocalModelFormat
import io.github.mangi.nexo.data.repository.LocalModelStore
import io.github.mangi.nexo.data.repository.LocalModelRuntimeSnapshot
import io.github.mangi.nexo.data.repository.LocalModelRuntimeState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Guarded same-UID worker process reaper. Refuses to kill the current process (`myPid`) or
 * invalid PIDs (`<= 0`).
 */
internal object LocalHostProcessReaper {
    fun shouldReap(pid: Int, myPid: Int): Boolean = pid > 0 && pid != myPid

    fun reap(
        pid: Int,
        myPid: Int = Process.myPid(),
        kill: (Int) -> Unit = Process::killProcess,
    ): Boolean {
        if (!shouldReap(pid, myPid)) return false
        return try {
            kill(pid)
            true
        } catch (failure: RuntimeException) {
            io.github.mangi.nexo.core.AndroidAgentLogger.warn("Local engine cleanup failed: " + failure.javaClass.simpleName)
            false
        }
    }
}

data class LocalEngineHostDescriptor(
    val kind: LocalEngineKind,
    val processName: String,
    val slotClass: LocalEngineSlotClass,
    val providerId: String?,
    val clientId: String?,
)

private fun estimateModelRamBytes(recordId: String?): Long {
    val sizeBytes = recordId?.let { NexoLocalEngines.record(it) }?.sizeBytes ?: return 0L
    return estimateLocalModelRam(sizeBytes)
}

internal fun estimateLocalModelRam(sizeBytes: Long): Long {
    val size = sizeBytes.coerceAtLeast(0L)
    val extra = size / 10L * 3L + size % 10L * 3L / 10L
    return if (Long.MAX_VALUE - size < extra) Long.MAX_VALUE else size + extra
}

private fun LocalModelRuntimeSnapshot.toEngineStatus(
    kind: LocalEngineKind,
    hostPid: Int?,
    idleTimeoutMs: Long,
): LocalEngineStatus = LocalEngineStatus(
    kind = kind,
    phase = when (state) {
        LocalModelRuntimeState.STOPPED -> LocalEnginePhase.STOPPED
        LocalModelRuntimeState.STARTING -> LocalEnginePhase.STARTING
        LocalModelRuntimeState.READY -> LocalEnginePhase.READY
        LocalModelRuntimeState.GENERATING -> LocalEnginePhase.BUSY
        LocalModelRuntimeState.FAILED -> LocalEnginePhase.FAILED
    },
    recordId = recordId,
    hostPid = hostPid,
    estimatedRamBytes = if (state == LocalModelRuntimeState.STOPPED) 0L else estimateModelRamBytes(recordId),
    lastActivityAtMs = System.currentTimeMillis(),
    idleTimeoutMs = idleTimeoutMs,
    message = message.takeIf(String::isNotBlank),
)

internal interface LocalTextEngine {
    fun activeRecordId(): String?
    fun activeHostPid(): Int?
    fun isBusy(): Boolean
    fun idleTimeoutMs(): Long
    suspend fun warmUp(recordId: String, launchKind: NativeLaunchKind): LocalModelRuntimeSnapshot
    suspend fun stop(recordId: String?)
}

internal class TextEngineHost(
    override val kind: LocalEngineKind,
    private val engine: LocalTextEngine,
) : LocalEngineHost {
    private val mutableStatus = MutableStateFlow(LocalEngineStatus(kind))
    override val status: StateFlow<LocalEngineStatus> = mutableStatus.asStateFlow()

    override fun activeRecordId() = engine.activeRecordId()
    override fun activeHostPid() = engine.activeHostPid()
    override fun isBusy() = engine.isBusy()
    override fun idleTimeoutMs() = engine.idleTimeoutMs()
    override fun estimatedRamBytes(recordId: String?) = estimateModelRamBytes(recordId)

    override suspend fun warmUp(recordId: String, launchKind: NativeLaunchKind): LocalEngineStatus =
        engine.warmUp(recordId, launchKind).toEngineStatus(kind, activeHostPid(), idleTimeoutMs())
            .also { mutableStatus.value = it }

    override suspend fun stop(recordId: String?) {
        engine.stop(recordId)
        if (activeRecordId() == null) mutableStatus.value = LocalEngineStatus(kind, phase = LocalEnginePhase.STOPPED)
    }

    override suspend fun releaseForMemory(critical: Boolean) {
        if (!critical && isBusy()) return
        engine.stop(null)
        if (activeRecordId() == null) {
            mutableStatus.value = LocalEngineStatus(
                kind = kind,
                phase = LocalEnginePhase.STOPPED,
                message = if (kind == LocalEngineKind.MNN_TEXT) "系统内存不足，已释放 MNN 本地模型" else "系统内存不足，已释放本地模型",
            )
        }
    }
}

class EmbeddingLocalEngineHost : LocalEngineHost {
    override val kind: LocalEngineKind = LocalEngineKind.EMBEDDING
    private val mutableStatus = MutableStateFlow(LocalEngineStatus(kind))
    override val status: StateFlow<LocalEngineStatus> = mutableStatus.asStateFlow()

    override fun activeRecordId(): String? = LocalEmbeddingRuntime.activeRecordId()
    override fun activeHostPid(): Int? = LocalEmbeddingRuntime.activeHostPid()
    override fun isBusy(): Boolean = LocalEmbeddingRuntime.isBusy()
    override fun idleTimeoutMs(): Long = LocalEmbeddingRuntime.idleTimeoutMs()
    override fun estimatedRamBytes(recordId: String?): Long = estimateModelRamBytes(recordId)

    override suspend fun warmUp(recordId: String, launchKind: NativeLaunchKind): LocalEngineStatus {
        val context = NexoLocalEngines.boundContext()
            ?: throw IllegalStateException("本地向量运行时尚未绑定上下文")
        val record = LocalEmbeddingRuntime.resolveRecord(recordId)
            ?: throw IllegalArgumentException("本地向量模型记录不存在")
        LocalEmbeddingRuntime.warmUpDirect(context, record, launchKind)
        val snap = LocalEmbeddingRuntime.state.value
        return LocalEngineStatus(
            kind = kind,
            phase = when (snap.phase) {
                LocalEmbeddingRuntimePhase.STOPPED -> LocalEnginePhase.STOPPED
                LocalEmbeddingRuntimePhase.STARTING -> LocalEnginePhase.STARTING
                LocalEmbeddingRuntimePhase.READY -> LocalEnginePhase.READY
                LocalEmbeddingRuntimePhase.GENERATING -> LocalEnginePhase.BUSY
                LocalEmbeddingRuntimePhase.STOPPING -> LocalEnginePhase.STOPPING
                LocalEmbeddingRuntimePhase.FAILED -> LocalEnginePhase.FAILED
            },
            recordId = snap.recordId ?: recordId,
            hostPid = activeHostPid(),
            estimatedRamBytes = estimateModelRamBytes(recordId),
            lastActivityAtMs = System.currentTimeMillis(),
            idleTimeoutMs = idleTimeoutMs(),
            message = snap.message,
        ).also { mutableStatus.value = it }
    }

    override suspend fun stop(recordId: String?) {
        val target = recordId ?: activeRecordId()
        if (target != null) {
            LocalEmbeddingRuntime.stopDirect(target)
        } else {
            LocalEmbeddingRuntime.releaseCached()
        }
        if (activeRecordId() == null) {
            mutableStatus.value = LocalEngineStatus(kind, phase = LocalEnginePhase.STOPPED)
        }
    }

    override suspend fun releaseForMemory(critical: Boolean) {
        stop(activeRecordId())
    }
}

/**
 * Android host singleton wiring the 4 isolated engine adapters (`:litert`, `:gguf`, `:mnn`, `:embedding`)
 * into a single [LocalEngineSlotArbiter]. Lazy: instantiating the arbiter spawns 0 processes.
 */
object NexoLocalEngines {
    private class Environment(
        val catalog: LocalModelStore,
        val guard: NativeModelCrashGuard,
        val capture: (Context) -> LocalDevicePerformanceSnapshot,
        val releaseVoice: suspend (Int) -> Unit,
    )

    @Volatile private var environment: Environment? = null

    fun bind(
        context: Context,
        catalog: LocalModelStore,
        guard: NativeModelCrashGuard,
        capture: (Context) -> LocalDevicePerformanceSnapshot,
        releaseVoice: suspend (Int) -> Unit,
    ) {
        catalog.bind(context)
        bindContext(context)
        environment = Environment(catalog, guard, capture, releaseVoice)
    }

    private fun environment() = checkNotNull(environment) { "LOCAL_ENGINE_ENVIRONMENT_UNBOUND" }
    internal val catalog get() = environment().catalog
    internal val boundGuard get() = environment?.guard
    internal val crashGuard get() = environment().guard
    internal fun capture(context: Context) = environment().capture(context)
    internal fun record(id: String) = environment?.catalog?.record(id)


    @Volatile
    private var appContext: Context? = null

    @Volatile
    private var testOverride: LocalEngineSlotArbiter? = null

    private val defaultHosts: Map<LocalEngineKind, LocalEngineHost> by lazy {
        mapOf(
            LocalEngineKind.LITERT_TEXT to TextEngineHost(LocalEngineKind.LITERT_TEXT, LiteRtLmRuntimeManager),
            LocalEngineKind.GGUF_TEXT to TextEngineHost(LocalEngineKind.GGUF_TEXT, LlamaCppRuntimeManager),
            LocalEngineKind.MNN_TEXT to TextEngineHost(LocalEngineKind.MNN_TEXT, MnnRuntimeManager),
            LocalEngineKind.EMBEDDING to EmbeddingLocalEngineHost(),
        )
    }

    private val defaultScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val defaultArbiter: LocalEngineSlotArbiter by lazy {
        LocalEngineSlotArbiter(
            hosts = defaultHosts,
            scope = defaultScope,
            isTightMemory = { isTightMemory(appContext) },
            isLowMemory = { isLowMemory(appContext) },
            processReaper = { pid -> LocalHostProcessReaper.reap(pid) },
            onVoiceEvict = { level, includeExclusive ->
                val speechLevel = mapVoiceReliefTrimLevel(level, includeExclusive)
                environment().releaseVoice(speechLevel)
            },
        )
    }

    internal fun mapVoiceReliefTrimLevel(level: Int, includeExclusive: Boolean): Int = when {
        includeExclusive -> ComponentCallbacks2.TRIM_MEMORY_COMPLETE
        level == ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN ||
            level >= ComponentCallbacks2.TRIM_MEMORY_BACKGROUND -> ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW
        else -> level
    }

    val arbiter: LocalEngineSlotArbiter
        get() = testOverride ?: defaultArbiter

    val state: StateFlow<LocalEngineArbiterState>
        get() = arbiter.state

    fun activeHostPid(kind: LocalEngineKind, recordId: String? = null): Int? =
        arbiter.activeHostPid(kind, recordId)
            ?: defaultHosts[kind]?.takeIf { recordId == null || it.activeRecordId() == recordId }?.activeHostPid()

    internal fun requireContext(): Context = checkNotNull(appContext) { "LOCAL_ENGINE_CONTEXT_UNBOUND" }

    fun bindContext(context: Context) {
        appContext = context.applicationContext
    }

    internal fun boundContext(): Context? = appContext

    fun hostDescriptors(): Map<LocalEngineKind, LocalEngineHostDescriptor> =
        LocalEngineKind.entries.associateWith { kind ->
            LocalEngineHostDescriptor(
                kind = kind,
                processName = kind.processName,
                slotClass = kind.slotClass,
                providerId = kind.providerId,
                clientId = kind.clientId,
            )
        }

    fun textEngineKindFor(format: LocalModelFormat): LocalEngineKind? =
        LocalEngineKind.fromFormat(format, isEmbedding = false)

    private fun isLowMemory(context: Context?): Boolean {
        val app = context ?: return false
        val info = ActivityManager.MemoryInfo()
        app.getSystemService(ActivityManager::class.java)?.getMemoryInfo(info)
        return LocalMemoryPressure.isLowMemoryInfo(info.lowMemory, info.availMem, info.totalMem, info.threshold)
    }

    internal fun isTightMemory(context: Context?): Boolean {
        val app = context ?: return false
        val info = ActivityManager.MemoryInfo()
        app.getSystemService(ActivityManager::class.java)?.getMemoryInfo(info)
        return LocalMemoryPressure.isTightMemoryInfo(info.lowMemory, info.availMem, info.totalMem, info.threshold)
    }

    @VisibleForTesting
    fun overrideForTesting(arbiter: LocalEngineSlotArbiter) {
        testOverride = arbiter
    }

    @VisibleForTesting
    fun resetForTesting() {
        testOverride = null
    }
}
