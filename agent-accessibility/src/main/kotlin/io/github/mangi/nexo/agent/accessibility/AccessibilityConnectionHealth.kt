package io.github.mangi.nexo.agent.accessibility

import android.content.Context
import android.os.SystemClock
import android.provider.Settings
import io.github.mangi.nexo.core.AgentLogger
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

enum class AccessibilityDisconnectReason { UNBOUND, DESTROYED, PROCESS_EXIT_UNREPORTED }

data class AccessibilityConnectionHistory(
    val connected: Boolean = false,
    val lastConnectedAtMs: Long? = null,
    val lastDisconnectedAtMs: Long? = null,
    /** Boot in which the elapsed timestamp pair was recorded; null when identity is unavailable. */
    val connectionBootCount: Int? = null,
    val disconnectCount: Int = 0,
    val lastDisconnectReason: AccessibilityDisconnectReason? = null,
)

data class AccessibilityHealthSnapshot(
    val status: AccessibilityConnectionStatus,
    val history: AccessibilityConnectionHistory,
)

private const val PREFS = "nexo_accessibility_connection_health"
private const val KEY_CONNECTED = "connected"
private const val KEY_DISCONNECT_COUNT = "disconnect_count"
private const val KEY_DISCONNECT_REASON = "disconnect_reason"
private const val KEY_CONNECTION_BOOT_COUNT = "connection_boot_count"

/** 系统授权与实际连接是两种状态。读取与订阅均不申请 Root、不写系统设置、不轮询。 */
class AccessibilityConnectionHealth internal constructor(
    private val monitor: AccessibilityHealthMonitor,
    private val available: (Context) -> Boolean,
    private val connectedLocally: () -> Boolean,
    private val remoteHistory: (Context) -> AccessibilityConnectionHistory?,
    private val logger: AgentLogger,
) {
    private val mutableHistory = MutableStateFlow(AccessibilityConnectionHistory())
    val history = mutableHistory.asStateFlow()
    private var initialized = false

    @Synchronized
    fun onConnected(context: Context) {
        initialize(context)
        mutableHistory.value = mutableHistory.value.copy(
            connected = true,
            lastConnectedAtMs = SystemClock.elapsedRealtime(),
            connectionBootCount = bootCount(context),
        )
        persist(context, mutableHistory.value)
        logger.info("Agent accessibility state=connected disconnect_count=${history.value.disconnectCount}")
    }

    @Synchronized
    fun onDisconnected(context: Context, reason: AccessibilityDisconnectReason) {
        initialize(context)
        val previous = mutableHistory.value
        if (!previous.connected) return
        val updated = previous.copy(
            connected = false,
            lastDisconnectedAtMs = SystemClock.elapsedRealtime(),
            connectionBootCount = previous.connectionBootCount ?: bootCount(context),
            disconnectCount = previous.disconnectCount + 1,
            lastDisconnectReason = reason,
        )
        mutableHistory.value = updated
        persist(context, updated)
        logger.warn("Agent accessibility state=disconnected callback=$reason disconnect_count=${history.value.disconnectCount}")
    }

    @Synchronized
    private fun initialize(context: Context) {
        if (initialized) return
        val prefs = preferences(context)
        val wasConnected = prefs.getBoolean(KEY_CONNECTED, false)
        val count = prefs.getInt(KEY_DISCONNECT_COUNT, 0).coerceAtLeast(0)
        val previousReason = prefs.getString(KEY_DISCONNECT_REASON, null)
            ?.let { runCatching { AccessibilityDisconnectReason.valueOf(it) }.getOrNull() }
        val previousBootCount = if (prefs.contains(KEY_CONNECTION_BOOT_COUNT)) {
            prefs.getInt(KEY_CONNECTION_BOOT_COUNT, 0)
        } else {
            null
        }
        val currentBootCount = bootCount(context)
        // Elapsed timestamps do not survive reboot/process restart. Carry boot identity through so a
        // stable window can only be evaluated when the history belongs to this same boot.
        val recovered = recoverPreviousProcessState(
            wasConnected,
            count,
            previousReason,
            SystemClock.elapsedRealtime(),
            currentBootCount.takeIf { previousBootCount == null || previousBootCount == currentBootCount },
        )
        mutableHistory.value = recovered
        if (wasConnected) persist(context, recovered)
        initialized = true
    }

    /** Local-only history read for `:accessibility` process; never calls back over Binder. */
    @Synchronized
    fun localHistory(context: Context): AccessibilityConnectionHistory {
        initialize(context)
        return history.value
    }

    @Synchronized
    fun snapshot(context: Context): AccessibilityHealthSnapshot {
        initialize(context)
        val connected = available(context)
        val resolvedHistory = if (connectedLocally() || isAccessibilityProcess(context)) {
            history.value
        } else {
            remoteHistory(context) ?: history.value
        }
        return AccessibilityHealthSnapshot(
            status = monitor.classify(connected, configured(context)),
            history = resolvedHistory,
        )
    }

    private fun isAccessibilityProcess(context: Context): Boolean {
        val proc = runCatching { android.app.Application.getProcessName() }.getOrNull().orEmpty()
        return proc.endsWith(":accessibility") || proc == "${context.packageName}:accessibility"
    }

    private fun preferences(context: Context) = context.applicationContext
        .getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    private fun persist(context: Context, value: AccessibilityConnectionHistory) {
        preferences(context).edit()
            .putBoolean(KEY_CONNECTED, value.connected)
            .putInt(KEY_DISCONNECT_COUNT, value.disconnectCount.coerceAtLeast(0))
            .apply {
                value.lastDisconnectReason?.let { putString(KEY_DISCONNECT_REASON, it.name) }
                    ?: remove(KEY_DISCONNECT_REASON)
                value.connectionBootCount?.let { putInt(KEY_CONNECTION_BOOT_COUNT, it) }
                    ?: remove(KEY_CONNECTION_BOOT_COUNT)
            }
            .commit()
    }

    private fun bootCount(context: Context): Int? = runCatching {
        Settings.Global.getInt(context.contentResolver, "boot_count").takeIf { it >= 0 }
    }.getOrNull()

    fun configured(context: Context): Boolean? = monitor.configured(context)

    fun observeChanges(context: Context) = monitor.observeChanges(context, history)
}

internal fun recoverPreviousProcessState(
    wasConnected: Boolean,
    disconnectCount: Int,
    previousReason: AccessibilityDisconnectReason?,
    nowElapsedMs: Long,
    bootCount: Int? = null,
): AccessibilityConnectionHistory = if (wasConnected) {
    AccessibilityConnectionHistory(
        connected = false,
        lastDisconnectedAtMs = nowElapsedMs,
        connectionBootCount = bootCount,
        disconnectCount = disconnectCount.coerceAtLeast(0) + 1,
        lastDisconnectReason = AccessibilityDisconnectReason.PROCESS_EXIT_UNREPORTED,
    )
} else {
    AccessibilityConnectionHistory(
        disconnectCount = disconnectCount.coerceAtLeast(0),
        lastDisconnectReason = previousReason,
        connectionBootCount = bootCount,
    )
}
