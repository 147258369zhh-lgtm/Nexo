package io.github.mangi.nexo.agent.tool

import android.content.Context
import io.github.mangi.nexo.agent.device.AgentNotificationHistoryService
import io.github.mangi.nexo.agent.device.BoundedRootCommandExecutor
import io.github.mangi.nexo.agent.device.RootAccess
import io.github.mangi.nexo.agent.runtime.RuntimeInvocationScope
import io.github.zhh_lgtm.nexo.approval.OtpPlaceholderVault
import io.github.mangi.nexo.core.AgentLogger
import io.github.mangi.nexo.data.repository.NotificationHistoryRepository
import org.json.JSONObject

/** Read the active host identity before handing a local action to the OTP vault. */
internal object OtpRunKeyNormalizer {
    fun current(fallbackRunId: String? = null): String {
        val controller = RuntimeInvocationScope.controller
        val raw = controller?.executionIdentity?.runId?.value
            ?: controller?.approvalPolicy?.runId
            ?: fallbackRunId
        return SmsCodeResult.runKey(raw)
    }
}

/** Bind process-owned listeners and the current invocation at the app boundary. */
internal fun AgentStructuredDeviceTools(
    context: Context,
    logger: AgentLogger,
    root: BoundedRootCommandExecutor,
    rootAvailable: () -> Boolean = { RootAccess.isGranted },
    colorOs: () -> Boolean = { AgentToolCapabilities.isColorOsDevice() },
    foregroundAction: (String, () -> JSONObject) -> JSONObject = { _, action -> action() },
    runIdProvider: () -> String = { OtpRunKeyNormalizer.current() },
    otpVault: OtpPlaceholderVault = OtpPlaceholderVault.Default,
    smsQueryRunner: (String) -> BoundedRootCommandExecutor.Result = { cmd ->
        root.execute(cmd, maxOutputBytes = 512 * 1024)
    },
): AgentStructuredDeviceTools = AgentStructuredDeviceTools(
    context = context,
    logger = logger,
    root = root,
    rootAvailable = rootAvailable,
    colorOs = colorOs,
    foregroundAction = foregroundAction,
    runIdProvider = runIdProvider,
    otpVault = otpVault,
    smsQueryRunner = smsQueryRunner,
    notificationHistory = object : DeviceNotificationAccess {
        private val history by lazy { NotificationHistoryRepository(context) }
        override fun isEnabled() = AgentNotificationHistoryService.isEnabled(context)
        override fun currentNotifications() = AgentNotificationHistoryService.currentNotifications()
        override fun search(query: String, packageName: String, maxAgeHours: Int, limit: Int) =
            history.search(query, packageName, maxAgeHours, limit)
    },
)
