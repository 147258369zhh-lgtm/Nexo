package io.github.mangi.nexo.agent.accessibility

import io.github.mangi.nexo.agent.virtualdisplay.CanvasRoutingPolicy
import io.github.mangi.nexo.agent.virtualdisplay.VirtualDisplayController
import io.github.mangi.nexo.agent.virtualdisplay.VirtualDisplayGestureTarget
import io.github.mangi.nexo.agent.virtualdisplay.VirtualDisplayLease
import io.github.mangi.nexo.core.AndroidAgentLogger
import io.github.mangi.nexo.data.datastore.SettingsDataStore
import io.github.zhh_lgtm.nexo.run.DeviceExecutionChannel
import io.github.zhh_lgtm.nexo.run.DeviceExecutionStage
import io.github.zhh_lgtm.nexo.run.RunExecutionScope
import io.github.zhh_lgtm.nexo.run.RunStopSignal

/** Both local actions and Binder calls must hold the same lease through dispatch. */
internal fun accessibilityDispatchGuard(
    expectedLease: VirtualDisplayLease?,
    verifyLeaseInProcess: Boolean,
    manualTarget: VirtualDisplayGestureTarget? = null,
): AccessibilityDispatchGuard = AccessibilityDispatchGuard { displayId, dispatch ->
    when {
        // The Binder client holds the lease through the synchronous remote call.
        !verifyLeaseInProcess -> { dispatch(); true }
        manualTarget != null -> manualTarget.lease.displayId == displayId && manualTarget.lease == expectedLease &&
            VirtualDisplayController.dispatchIfManualTargetCurrent(manualTarget, dispatch)
        CanvasRoutingPolicy.isVirtualDisplay(displayId) -> expectedLease?.displayId == displayId &&
            VirtualDisplayController.dispatchIfLeaseCurrent(expectedLease, dispatch)
        else -> { dispatch(); true }
    }
}

private class RunAccessibilityObserver : AccessibilityExecutionObserver {
    override fun throwIfStopped() { RunExecutionScope.current()?.throwIfStopped() }
    override fun isStopSignal(failure: Throwable) = failure is RunStopSignal
    override fun serviceEntered() = record(DeviceExecutionStage.SERVICE_ENTERED)
    override fun requestStarted() = record(DeviceExecutionStage.REQUEST_STARTED)
    override fun replyReceived() = record(DeviceExecutionStage.REPLY_RECEIVED)

    private fun record(stage: DeviceExecutionStage) {
        RunExecutionScope.current()?.recordDeviceExecution(DeviceExecutionChannel.ACCESSIBILITY, stage)
    }
}

internal val AgentAccessibilityBridge = AccessibilityConnection(
    serviceClass = AgentAccessibilityService::class.java,
    currentService = { AgentAccessibilityService.current() },
    execution = RunAccessibilityObserver(),
    guardFor = AccessibilityGuardFactory(::accessibilityDispatchGuard),
    screenshotCache = { SettingsDataStore.applicationContext().cacheDir },
    logger = AndroidAgentLogger,
)

internal val AgentAccessibilityHealth = AgentAccessibilityBridge.health
