package io.github.mangi.nexo.agent.accessibility

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import androidx.core.content.ContextCompat
import io.github.mangi.nexo.NexoApp
import io.github.mangi.nexo.agent.device.RootAccess
import io.github.mangi.nexo.core.AndroidAgentLogger

internal val RootAccessibilityRecovery = RootAccessibilityRecoveryCoordinator(
    connection = AgentAccessibilityBridge,
    rootState = { RootAccess.state },
    protectionActive = { NexoApp.serviceInstance != null && AccessibilityProtectionClient.isEnabled(it) },
    registerScreenReceiver = ::registerRecoveryReceiver,
    scheduleWatchdog = { AccessibilityWatchdogScheduler.ensureScheduled(it) },
    logger = AndroidAgentLogger,
    serviceClass = AgentAccessibilityService::class.java,
)

private fun registerRecoveryReceiver(app: Context, onUnlock: () -> Unit) {
    runCatching {
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_USER_PRESENT)
            addAction(Intent.ACTION_SCREEN_ON)
        }
        ContextCompat.registerReceiver(
            app,
            object : BroadcastReceiver() {
                override fun onReceive(receiverContext: Context, intent: Intent?) {
                    onUnlock()
                }
            },
            filter,
            ContextCompat.RECEIVER_NOT_EXPORTED,
        )
    }
}
