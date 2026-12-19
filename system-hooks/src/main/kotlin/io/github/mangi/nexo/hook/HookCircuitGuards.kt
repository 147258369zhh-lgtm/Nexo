package io.github.mangi.nexo.hook

import android.os.Process
import io.github.mangi.nexo.config.PowerAssistantTarget
import io.github.mangi.nexo.config.Prefs
import io.github.mangi.nexo.core.AuxiliaryHookBreakerTelemetry
import io.github.mangi.nexo.core.AuxiliaryHookSubsystemId
import io.github.mangi.nexo.core.HookModuleGuard
import io.github.mangi.nexo.core.HookTelemetryProtocol
import io.github.zhh_lgtm.nexo.kernel.api.HookBreakerSnapshot
import io.github.zhh_lgtm.nexo.kernel.api.HookCircuitBreaker

/**
 * Isolated per-subsystem [HookModuleGuard] instances providing hot-toggle passthrough,
 * 2-strike consecutive-error circuit breaker protection, real per-subsystem `resetGeneration`
 * recovery, and bounded telemetry uplink across `system_server`, SystemUI, launchers,
 * Google App, ColorDirect, and assistant bridges.
 *
 * Non-card enhancement guards isolate their own [HookCircuitBreaker] so an error in one
 * subsystem never trips or mislabels an official 6-module card or another auxiliary hook.
 */
internal object HookCircuitGuards {
    @Volatile
    internal var resetGenerationProviderForTests: ((AuxiliaryHookSubsystemId) -> Long)? = null

    @Volatile
    internal var telemetryReporterForTests: ((AuxiliaryHookSubsystemId, HookBreakerSnapshot) -> Unit)? = null

    /**
     * `SystemServer.startOtherServices` runs once at boot and installs the RemotePreferences
     * hot-toggle listener inside [io.github.mangi.nexo.hook.system.AccessibilityServiceEnforcer].
     * Keep boot registration enabled while sharing `ACCESSIBILITY_KEEP_ALIVE`'s official breaker.
     */
    val accessibilityBootstrap: HookModuleGuard = HookModuleGuard(
        isEnabled = { true },
        resetGeneration = Prefs::hookResetGeneration,
        breaker = HookModuleGuard.shared.breaker,
    )

    val assistantLifecycle: HookModuleGuard = isolatedGuard(
        subsystem = AuxiliaryHookSubsystemId.ASSISTANT_LIFECYCLE,
        isEnabled = { true },
    )
    val contextualSearch: HookModuleGuard = isolatedGuard(
        subsystem = AuxiliaryHookSubsystemId.CONTEXTUAL_SEARCH,
        isEnabled = { true },
    )
    val powerKey: HookModuleGuard = isolatedGuard(
        subsystem = AuxiliaryHookSubsystemId.POWER_KEY,
        isEnabled = { Prefs.powerAssistantTarget() != PowerAssistantTarget.OEM },
    )
    val hyperOsPowerKey: HookModuleGuard = isolatedGuard(
        subsystem = AuxiliaryHookSubsystemId.HYPEROS_POWER_KEY,
        isEnabled = { Prefs.powerAssistantTarget() != PowerAssistantTarget.OEM },
    )
    val hotwordScreenOff: HookModuleGuard = isolatedGuard(
        subsystem = AuxiliaryHookSubsystemId.HOTWORD_SCREEN_OFF,
        isEnabled = { Prefs.isEnabled(Prefs.Keys.HOTWORD_SELF_HEAL) },
    )
    val hotwordScreenOn: HookModuleGuard = isolatedGuard(
        subsystem = AuxiliaryHookSubsystemId.HOTWORD_SCREEN_ON,
        isEnabled = { true },
    )
    val systemUiGesture: HookModuleGuard = isolatedGuard(
        subsystem = AuxiliaryHookSubsystemId.SYSTEM_UI_GESTURE,
        isEnabled = { Prefs.isEnabled(Prefs.Keys.GESTURE_BAR_CIRCLE_TO_SEARCH) },
    )
    val colorDirect: HookModuleGuard = isolatedGuard(
        subsystem = AuxiliaryHookSubsystemId.COLOR_DIRECT,
        isEnabled = { Prefs.isEnabled(Prefs.Keys.DOUBLE_FINGER_CIRCLE_TO_SEARCH) },
    )
    val googleVoiceCommand: HookModuleGuard = isolatedGuard(
        subsystem = AuxiliaryHookSubsystemId.GOOGLE_VOICE_COMMAND,
        isEnabled = {
            Prefs.isEnabled(Prefs.Keys.LOCKSCREEN_VOICE_COMMAND) ||
                Prefs.isEnabled(Prefs.Keys.SCREEN_ON_VOICE_COMMAND)
        },
    )
    val googleEligibility: HookModuleGuard = isolatedGuard(
        subsystem = AuxiliaryHookSubsystemId.GOOGLE_ELIGIBILITY,
        isEnabled = { true },
    )
    val hyperOsGesture: HookModuleGuard = isolatedGuard(
        subsystem = AuxiliaryHookSubsystemId.HYPEROS_GESTURE,
        isEnabled = { Prefs.isEnabled(Prefs.Keys.GESTURE_BAR_CIRCLE_TO_SEARCH) },
    )

    internal fun guardFor(subsystem: AuxiliaryHookSubsystemId): HookModuleGuard = when (subsystem) {
        AuxiliaryHookSubsystemId.ASSISTANT_LIFECYCLE -> assistantLifecycle
        AuxiliaryHookSubsystemId.CONTEXTUAL_SEARCH -> contextualSearch
        AuxiliaryHookSubsystemId.POWER_KEY -> powerKey
        AuxiliaryHookSubsystemId.HYPEROS_POWER_KEY -> hyperOsPowerKey
        AuxiliaryHookSubsystemId.HOTWORD_SCREEN_OFF -> hotwordScreenOff
        AuxiliaryHookSubsystemId.HOTWORD_SCREEN_ON -> hotwordScreenOn
        AuxiliaryHookSubsystemId.SYSTEM_UI_GESTURE -> systemUiGesture
        AuxiliaryHookSubsystemId.COLOR_DIRECT -> colorDirect
        AuxiliaryHookSubsystemId.GOOGLE_VOICE_COMMAND -> googleVoiceCommand
        AuxiliaryHookSubsystemId.GOOGLE_ELIGIBILITY -> googleEligibility
        AuxiliaryHookSubsystemId.HYPEROS_GESTURE -> hyperOsGesture
    }

    private fun isolatedGuard(
        subsystem: AuxiliaryHookSubsystemId,
        isEnabled: () -> Boolean,
    ): HookModuleGuard = HookModuleGuard(
        isEnabled = { isEnabled() },
        resetGeneration = {
            resetGenerationProviderForTests?.invoke(subsystem)
                ?: Prefs.auxiliaryHookResetGeneration(subsystem.wireId)
        },
        breaker = HookCircuitBreaker(),
        onCircuitTripped = { _, snapshot ->
            val testReporter = telemetryReporterForTests
            if (testReporter != null) {
                testReporter(subsystem, snapshot)
            } else {
                HookTelemetryProtocol.reportAuxiliaryAsync(
                    context = null,
                    telemetry = AuxiliaryHookBreakerTelemetry(
                        subsystemId = subsystem,
                        circuitOpen = true,
                        consecutiveFailures = snapshot.consecutiveFailures,
                        lastErrorType = snapshot.lastErrorType,
                        processName = HookModuleGuard.currentProcessName,
                        pid = runCatching { Process.myPid() }.getOrDefault(0),
                        resetGeneration = snapshot.resetGeneration,
                        updatedAtMs = System.currentTimeMillis(),
                    ),
                )
            }
        },
    )

    internal fun resetAllIsolatedForTests() {
        resetGenerationProviderForTests = null
        telemetryReporterForTests = null
        AuxiliaryHookSubsystemId.entries.forEach { guardFor(it).breaker.resetAll() }
    }
}
