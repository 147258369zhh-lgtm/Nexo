package io.github.mangi.nexo.agent.device

import android.content.Context
import android.content.SharedPreferences
import io.github.mangi.nexo.agent.device.privileged.NexoPrivilegedServerClient
import io.github.mangi.nexo.core.AndroidAgentLogger
import io.github.zhh_lgtm.nexo.kernel.api.PrivilegedTier
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible

enum class RootAccessStatus { UNKNOWN, UNAVAILABLE, NOT_GRANTED, GRANTED, DENIED, TIMED_OUT }

data class RootAccessState(
    val status: RootAccessStatus = RootAccessStatus.UNKNOWN,
    val suPresent: Boolean = false,
    val isChecking: Boolean = false,
) {
    val isGranted: Boolean get() = status == RootAccessStatus.GRANTED
}

/** Root 探测归 App 进程所有；读取能力不会执行 su 或弹出授权。 */
object RootAccess {
    private const val PREFERENCES = "nexo_root_access"
    private const val AUTOMATIC_REQUEST_ATTEMPTED = "automatic_request_attempted"
    private const val LAST_GRANTED = "last_granted"
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val mutableState = MutableStateFlow(RootAccessState())
    val state: StateFlow<RootAccessState> = mutableState.asStateFlow()
    val isGranted: Boolean get() = mutableState.value.isGranted
    @Volatile var executionLifetime = RootExecutionLifetime()
        private set
    private var preferences: SharedPreferences? = null
    private var probeJob: Job? = null

    fun initialize(context: Context) {
        synchronized(this) {
            if (preferences != null) return
            preferences = context.applicationContext.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE)
        }
        refresh(context)
    }

    /** 首次发现 su 时请求一次；拒绝后只有显式 request 才会再次申请。 */
    fun refresh(context: Context): Job = startProbe(context, explicit = false)

    fun request(context: Context): Job = startProbe(context, explicit = true)

    /** 仅由执行器确认 su 拒绝后调用；普通命令失败不代表授权被撤销。 */
    fun markDenied(lifetime: RootExecutionLifetime) {
        updateProbe(lifetime, mutableState.value.copy(status = RootAccessStatus.DENIED), confirmedLoss = true)
    }

    private fun updateProbe(
        lifetime: RootExecutionLifetime,
        state: RootAccessState,
        confirmedLoss: Boolean = false,
    ) {
        val revoked = synchronized(this) {
            if (lifetime !== executionLifetime) return
            if (state.isGranted || confirmedLoss) {
                preferences?.edit()?.putBoolean(LAST_GRANTED, state.isGranted)?.apply()
            }
            if (!confirmedLoss) {
                mutableState.value = state
                if (state.isGranted) NexoPrivilegedServerClient.default().onTierGranted(PrivilegedTier.TIER_1_ROOT)
                return
            }
            val processes = lifetime.revoke()
            mutableState.value = state
            executionLifetime = RootExecutionLifetime()
            processes
        }
        // Do not start another privileged command to stop a revoked transport.
        revoked.forEach { process -> runCatching { if (process.isAlive) process.destroyForcibly() } }
        NexoPrivilegedServerClient.default().revokeTier(PrivilegedTier.TIER_1_ROOT, "root_revoked")
    }

    private fun startProbe(context: Context, explicit: Boolean): Job = synchronized(this) {
        probeJob?.takeIf { it.isActive }?.let { return@synchronized it }
        val prefs = preferences ?: context.applicationContext
            .getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE)
            .also { preferences = it }
        mutableState.value = mutableState.value.copy(isChecking = true)
        val lifetime = executionLifetime
        scope.launch {
            try {
                val present = suExists()
                if (!present && !explicit) {
                    updateProbe(lifetime, RootAccessState(RootAccessStatus.UNAVAILABLE), confirmedLoss = true)
                    return@launch
                }
                val attempted = prefs.getBoolean(AUTOMATIC_REQUEST_ATTEMPTED, false)
                val wasGranted = prefs.getBoolean(LAST_GRANTED, false)
                if (!shouldRequestRoot(explicit, attempted, wasGranted)) {
                    updateProbe(lifetime, mutableState.value.copy(
                        status = if (mutableState.value.status == RootAccessStatus.UNKNOWN) {
                            RootAccessStatus.NOT_GRANTED
                        } else {
                            mutableState.value.status
                        },
                        suPresent = true,
                    ))
                    return@launch
                }
                // 先记住尝试，进程在授权弹窗期间退出也不会在下次启动再次打扰用户。
                if (!prefs.edit().putBoolean(AUTOMATIC_REQUEST_ATTEMPTED, true).commit()) {
                    updateProbe(lifetime, RootAccessState(RootAccessStatus.NOT_GRANTED, suPresent = true))
                    AndroidAgentLogger.warn("Root access probe outcome=preferences_unavailable")
                    return@launch
                }
                val result = runInterruptible {
                    BoundedRootCommandExecutor(AndroidAgentLogger, rootAvailable = { true }).use {
                        it.execute("id -u", timeoutMillis = 30_000L, maxOutputBytes = 256, lifetime = lifetime)
                    }
                }
                val granted = result.ok && result.stdout.trim() == "0"
                updateProbe(lifetime, RootAccessState(
                    status = when {
                        granted -> RootAccessStatus.GRANTED
                        result.errorCode == "ROOT_UNAVAILABLE" -> RootAccessStatus.UNAVAILABLE
                        result.timedOut -> RootAccessStatus.TIMED_OUT
                        result.errorCode == "ROOT_REQUIRED" -> RootAccessStatus.DENIED
                        else -> RootAccessStatus.NOT_GRANTED
                    },
                    suPresent = present || granted,
                ), confirmedLoss = result.ok && !granted)
            } finally {
                mutableState.update { it.copy(isChecking = false) }
            }
        }.also { probeJob = it }
    }

    private fun suExists(): Boolean = System.getenv("PATH").orEmpty()
        .split(File.pathSeparatorChar)
        .filter(String::isNotBlank)
        .any { path -> File(path, "su").let { it.isFile && it.canExecute() } }
}

internal fun shouldRequestRoot(explicit: Boolean, attempted: Boolean, wasGranted: Boolean): Boolean =
    explicit || !attempted || wasGranted
