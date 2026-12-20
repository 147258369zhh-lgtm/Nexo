package io.github.mangi.nexo.agent.permission

import android.content.Context
import android.os.SystemClock
import android.provider.Settings
import io.github.mangi.nexo.agent.accessibility.AccessibilityConnectionHistory
import io.github.mangi.nexo.agent.accessibility.AccessibilityConnectionStatus
import io.github.mangi.nexo.agent.accessibility.AccessibilityHealthSnapshot
import io.github.mangi.nexo.agent.tool.AgentToolCapabilities
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

data class SettingsRuntimeSnapshot(
    val capabilities: AgentToolCapabilities,
    val overlayGranted: Boolean = false,
    val assistantActive: Boolean = false,
    val accessibilityHealth: AccessibilityHealthSnapshot = AccessibilityHealthSnapshot(
        status = AccessibilityConnectionStatus.UNKNOWN,
        history = AccessibilityConnectionHistory(),
    ),
    val accessibilityProtectionEnabled: Boolean = false,
)

/**
 * Settings pages and capability surfaces share a process-wide snapshot. System and permission
 * reads are performed off the main thread and serialized so multiple visible readers do not issue
 * duplicate binder checks while a settings transition is rendering.
 */
class SettingsRuntimeSnapshotStore(
    initial: AgentToolCapabilities,
    private val capabilities: (Context) -> AgentToolCapabilities,
    private val assistantActive: (Context) -> Boolean,
    private val accessibilityHealth: (Context) -> AccessibilityHealthSnapshot,
    private val protectionEnabled: (Context) -> Boolean,
    private val elapsedRealtime: () -> Long = SystemClock::elapsedRealtime,
) {
    private val mutableState = MutableStateFlow(SettingsRuntimeSnapshot(initial))
    val state = mutableState.asStateFlow()
    private val refreshMutex = Mutex()
    private val requestedCapture = AtomicLong()
    private var completedCapture = 0L
    @Volatile private var lastCapturedAtMs = 0L

    suspend fun refresh(context: Context, maxAgeMillis: Long = 0L) {
        val ticket = requestedCapture.incrementAndGet()
        refreshMutex.withLock {
            if (completedCapture >= ticket) return@withLock
            val now = elapsedRealtime()
            if (maxAgeMillis > 0L && lastCapturedAtMs != 0L && now - lastCapturedAtMs in 0..maxAgeMillis) {
                return@withLock
            }
            val appContext = context.applicationContext
            do {
                val through = requestedCapture.get()
                val fresh = withContext(Dispatchers.IO) {
                    SettingsRuntimeSnapshot(
                        capabilities = capabilities(appContext),
                        overlayGranted = Settings.canDrawOverlays(appContext),
                        assistantActive = assistantActive(appContext),
                        accessibilityHealth = accessibilityHealth(appContext),
                        accessibilityProtectionEnabled = protectionEnabled(appContext),
                    )
                }
                mutableState.value = fresh
                lastCapturedAtMs = elapsedRealtime()
                completedCapture = through
                // Requests queued during capture need one trailing sample (the permission could have
                // changed mid-capture), rather than one full Binder scan per waiting settings page.
            } while (requestedCapture.get() > completedCapture)
        }
    }
}
