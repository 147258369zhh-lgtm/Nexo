package io.github.mangi.nexo.agent.accessibility

import io.github.mangi.nexo.NexoApp
import io.github.mangi.nexo.core.AndroidAgentLogger

internal val AgentAccessibilityKeeper = AccessibilityKeeper(
    connection = AgentAccessibilityBridge,
    canRecover = { RootAccessibilityRecovery.canRecover(it) },
    recover = { context ->
        RootAccessibilityRecovery.onPreGuiRecovery(context)
        RootAccessibilityRecovery.recoverBlocking(context)
    },
    protectionAvailable = { NexoApp.serviceInstance != null },
    protectionEnabled = { AccessibilityProtectionClient.isEnabled(it) },
    requestProtectionRecovery = {
        AccessibilityProtectionClient.requestRecoveryBlocking(it) == AccessibilityProtectionClient.ControlStatus.APPLIED
    },
    logger = AndroidAgentLogger,
)
