package io.github.mangi.nexo.agent.permission

import android.content.Context
import io.github.mangi.nexo.agent.accessibility.AccessibilityConnectionHealth
import io.github.mangi.nexo.agent.accessibility.RootAccessibilityRecoveryCoordinator
import io.github.mangi.nexo.agent.device.privileged.NexoPrivilegedServerClient
import io.github.mangi.nexo.agent.device.wirelessadb.WirelessAdbSettings
import io.github.zhh_lgtm.nexo.approval.AgentPermissionMode
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class PermissionHealthMonitor<T>(
    context: Context,
    private val scope: CoroutineScope,
    private val reader: PermissionHealthReader,
    private val rootChanges: Flow<*>,
    private val wireless: WirelessAdbSettings,
    private val health: AccessibilityConnectionHealth,
    private val recovery: RootAccessibilityRecoveryCoordinator,
    private val client: NexoPrivilegedServerClient,
    private val modeFlow: () -> Flow<AgentPermissionMode>,
    private val setMode: suspend (AgentPermissionMode) -> Unit,
    private val project: (PermissionHealthSnapshot) -> T,
    private val publish: (T) -> Unit,
) {
    private val appContext = context.applicationContext
    private var observationJob: Job? = null
    private var permissionRefreshJob: Job? = null
    private var permissionMode = AgentPermissionMode.SMART_APPROVAL

    fun observe() {
        if (observationJob != null) return
        observationJob = scope.launch {
            launch { rootChanges.collectLatest { refresh() } }
            launch { wireless.connectionChanges.collectLatest { refresh() } }
            launch { health.observeChanges(appContext).collectLatest { refresh() } }
            launch { recovery.state.collectLatest { refresh() } }
            launch {
                modeFlow().collectLatest { mode ->
                    permissionMode = mode
                    refresh()
                }
            }
            launch { client.health.collectLatest { refresh() } }
        }
        refresh()
    }

    fun stopObserving() {
        observationJob?.cancel()
        observationJob = null
        permissionRefreshJob?.cancel()
        permissionRefreshJob = null
    }

    fun refresh() {
        if (observationJob == null) return
        permissionRefreshJob?.cancel()
        permissionRefreshJob = scope.launch(Dispatchers.IO) {
            // Root, recovery, permission mode and accessibility emit together on resume.
            // Coalesce the burst before starting non-cancellable PackageManager/Binder work.
            delay(80)
            val snapshot = reader.capture(appContext, { permissionMode }, { recovery.state.value }, health, client)
            val refreshed = project(snapshot)
            withContext(Dispatchers.Main) { publish(refreshed) }
        }
    }

    suspend fun pair(code: String) = withContext(Dispatchers.IO) {
        wireless.pair(appContext, code.toCharArray())
    }

    suspend fun enableWirelessAdb(enabled: Boolean) = withContext(Dispatchers.IO) {
        wireless.setEnabled(appContext, enabled)
    }

    suspend fun checkWirelessAdb() = withContext(Dispatchers.IO) { wireless.checkConnection(appContext) }

    suspend fun forgetWirelessAdb() = withContext(Dispatchers.IO) { wireless.forget(appContext) }

    suspend fun enableRecovery(enabled: Boolean) = withContext(Dispatchers.IO) {
        recovery.setEnabled(appContext, enabled)
    }

    fun retryRecovery(): Boolean = recovery.retry(appContext)

    suspend fun updateMode(mode: AgentPermissionMode) = withContext(Dispatchers.IO) { setMode(mode) }
}

fun normalizePairingCode(input: String): String? =
    input.filter(Char::isDigit).take(6).takeIf { it.length == 6 }
