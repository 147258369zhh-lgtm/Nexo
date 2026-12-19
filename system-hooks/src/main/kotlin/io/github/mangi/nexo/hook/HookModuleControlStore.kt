package io.github.mangi.nexo.hook

import android.content.Context
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.os.Build
import io.github.libxposed.service.HookedTarget
import io.github.libxposed.service.XposedService
import io.github.mangi.nexo.agent.accessibility.AccessibilityProtectionClient
import io.github.mangi.nexo.config.Prefs
import io.github.mangi.nexo.core.AuxiliaryHookBreakerTelemetry
import io.github.mangi.nexo.core.AuxiliaryHookSubsystemId
import io.github.mangi.nexo.core.AuxiliaryHookTelemetryStore
import io.github.mangi.nexo.core.HookSupport
import io.github.mangi.nexo.core.HookTelemetryStore
import io.github.zhh_lgtm.nexo.kernel.api.HookModuleDescriptor
import io.github.zhh_lgtm.nexo.kernel.api.HookModuleHealthEvaluation
import io.github.zhh_lgtm.nexo.kernel.api.HookModuleHealthEvaluator
import io.github.zhh_lgtm.nexo.kernel.api.HookModuleHealthInput
import io.github.zhh_lgtm.nexo.kernel.api.HookModuleHealthStatus
import io.github.zhh_lgtm.nexo.kernel.api.HookModuleId
import io.github.zhh_lgtm.nexo.kernel.api.HookModuleTelemetry
import io.github.zhh_lgtm.nexo.kernel.api.HookRunningTargetSnapshot
import io.github.zhh_lgtm.nexo.kernel.api.HookTargetRunState
import io.github.zhh_lgtm.nexo.kernel.api.OfficialHookModuleRegistry
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

data class HookModuleUiItem(
    val descriptor: HookModuleDescriptor,
    val enabled: Boolean,
    val health: HookModuleHealthEvaluation,
    val resetGeneration: Long,
    val telemetry: HookModuleTelemetry?,
) {
    val canToggle: Boolean
        get() = health.status != HookModuleHealthStatus.SYSTEM_INCOMPATIBLE &&
            health.status != HookModuleHealthStatus.FRAMEWORK_NOT_CONNECTED
}

data class AuxiliaryHookBreakerUiItem(
    val subsystem: AuxiliaryHookSubsystemId,
    val tripped: Boolean,
    val resetGeneration: Long,
    val telemetry: AuxiliaryHookBreakerTelemetry?,
) {
    val lastErrorType: String
        get() = telemetry?.lastErrorType.orEmpty()
}

data class HookModuleBarState(
    val frameworkConnected: Boolean = false,
    val remoteWritable: Boolean = false,
    val refreshing: Boolean = false,
    val items: List<HookModuleUiItem> = emptyList(),
    val auxiliaryItems: List<AuxiliaryHookBreakerUiItem> = emptyList(),
    val feedbackMessage: String? = null,
) {
    val trippedAuxiliaryCount: Int
        get() = auxiliaryItems.count { it.tripped }
}

/**
 * UI-side controller for the Official 6-Module Hook Bar and the 11 isolated auxiliary/gesture
 * hook circuit breakers. Combines live [XposedService] scope/running targets, RemotePreferences,
 * [HookTelemetryStore], [AuxiliaryHookTelemetryStore], and pure [HookModuleHealthEvaluator]
 * strictly through UI-safe ports.
 */
class HookModuleControlStore(
    private val context: Context,
    private val scope: CoroutineScope,
    private val serviceProvider: () -> XposedService?,
    private val remotePrefsProvider: () -> SharedPreferences?,
    private val sdkIntProvider: () -> Int = { Build.VERSION.SDK_INT },
    private val accessibilityProtectionSync: (Context, Boolean) -> Unit = { ctx, enabled ->
        AccessibilityProtectionClient.setEnabled(ctx, enabled)
    },
) {
    private val appContext = context.applicationContext
    private val mutableState = MutableStateFlow(HookModuleBarState())
    val state: StateFlow<HookModuleBarState> = mutableState.asStateFlow()

    fun refresh(feedback: String? = null) {
        mutableState.value = mutableState.value.copy(refreshing = true)
        scope.launch(Dispatchers.IO) {
            val next = computeSnapshot(feedback = feedback)
            mutableState.value = next
        }
    }

    fun toggleModule(moduleId: HookModuleId, enabled: Boolean) {
        scope.launch(Dispatchers.IO) {
            val prefs = remotePrefsProvider()
            val saved = Prefs.setHookModuleEnabled(prefs, moduleId, enabled)
            if (saved && moduleId == HookModuleId.ACCESSIBILITY_KEEP_ALIVE) {
                runCatching { accessibilityProtectionSync(appContext, enabled) }
            }
            val descriptor = OfficialHookModuleRegistry.descriptor(moduleId)
            val message = if (saved) {
                if (enabled) "已开启「${descriptor.titleZh}」（即时生效，无需重启）"
                else "已关闭「${descriptor.titleZh}」（已直通放行，无需重启）"
            } else {
                "LSPosed 远程配置不可写，无法保存「${descriptor.titleZh}」"
            }
            mutableState.value = computeSnapshot(feedback = message)
        }
    }

    fun resetCircuitBreaker(moduleId: HookModuleId) {
        scope.launch(Dispatchers.IO) {
            val prefs = remotePrefsProvider()
            val nextGen = Prefs.incrementHookResetGeneration(prefs, moduleId)
            val descriptor = OfficialHookModuleRegistry.descriptor(moduleId)
            val message = if (nextGen != null) {
                HookTelemetryStore.clearCircuitLocally(appContext, moduleId, nextGen)
                "已重置「${descriptor.titleZh}」熔断器（代数 #$nextGen），无需重启即可恢复"
            } else {
                "LSPosed 服务未连接，无法重置「${descriptor.titleZh}」熔断状态"
            }
            mutableState.value = computeSnapshot(feedback = message)
        }
    }

    fun resetAuxiliaryBreaker(subsystem: AuxiliaryHookSubsystemId) {
        scope.launch(Dispatchers.IO) {
            val prefs = remotePrefsProvider()
            val nextGen = Prefs.incrementAuxiliaryHookResetGeneration(prefs, subsystem.wireId)
            val message = if (nextGen != null) {
                AuxiliaryHookTelemetryStore.clearCircuitLocally(appContext, subsystem, nextGen)
                "已重置「${subsystem.titleZh}」熔断器（代数 #$nextGen），无需重启即可恢复"
            } else {
                "LSPosed 服务未连接，无法重置「${subsystem.titleZh}」熔断状态"
            }
            mutableState.value = computeSnapshot(feedback = message)
        }
    }

    fun resetAllTrippedAuxiliaryBreakers() {
        scope.launch(Dispatchers.IO) {
            val prefs = remotePrefsProvider()
            if (prefs == null) {
                mutableState.value = computeSnapshot(feedback = "LSPosed 服务未连接，无法重置辅助 Hook 熔断状态")
                return@launch
            }
            val current = computeSnapshot(feedback = null)
            val tripped = current.auxiliaryItems.filter { it.tripped }
            var resetCount = 0
            tripped.forEach { item ->
                val nextGen = Prefs.incrementAuxiliaryHookResetGeneration(prefs, item.subsystem.wireId)
                if (nextGen != null) {
                    AuxiliaryHookTelemetryStore.clearCircuitLocally(appContext, item.subsystem, nextGen)
                    resetCount++
                }
            }
            val message = if (resetCount > 0) {
                "已重置 $resetCount 项辅助/手势 Hook 熔断器，无需重启即可恢复"
            } else {
                "当前没有处于熔断状态的辅助/手势 Hook"
            }
            mutableState.value = computeSnapshot(feedback = message)
        }
    }

    fun requestScope(moduleId: HookModuleId) {
        val service = serviceProvider() ?: run {
            mutableState.value = mutableState.value.copy(feedbackMessage = "LSPosed 服务未连接，请在管理器中启用模块")
            return
        }
        val descriptor = OfficialHookModuleRegistry.descriptor(moduleId)
        val packages = descriptor.targetPackages.toList()
        scope.launch(Dispatchers.IO) {
            runCatching {
                service.requestScope(
                    packages,
                    object : XposedService.OnScopeEventListener {
                        override fun onScopeRequestApproved(approved: MutableList<String>) {
                            refresh(feedback = "已批准「${descriptor.titleZh}」作用域，请重启目标进程生效")
                        }

                        override fun onScopeRequestFailed(message: String) {
                            refresh(feedback = "作用域申请未完成：$message")
                        }
                    },
                )
            }.onFailure {
                mutableState.value = computeSnapshot(feedback = "无法拉起作用域申请，请在 LSPosed 管理器中手动勾选")
            }
        }
    }

    internal fun computeSnapshot(feedback: String? = mutableState.value.feedbackMessage): HookModuleBarState {
        HookTelemetryStore.ensureLoaded(appContext)
        AuxiliaryHookTelemetryStore.ensureLoaded(appContext)
        val service = serviceProvider()
        val remotePrefs = remotePrefsProvider()
        val frameworkConnected = service != null
        val enabledScopes = if (service != null) {
            runCatching { service.scope.toSet() }.getOrDefault(emptySet())
        } else {
            emptySet()
        }
        val runningTargets = if (service != null) {
            runCatching { service.runningTargets.map(::toTargetSnapshot) }.getOrDefault(emptyList())
        } else {
            emptyList()
        }
        val telemetryMap = HookTelemetryStore.telemetryByModule.value
        val auxTelemetryMap = AuxiliaryHookTelemetryStore.telemetryBySubsystem.value
        val sdkInt = sdkIntProvider()
        val moduleVersionCode = currentModuleVersionCode()

        val items = OfficialHookModuleRegistry.modules.map { descriptor ->
            val targetInstalled = descriptor.isSystemServer || descriptor.targetPackages.any { pkg ->
                HookSupport.isPackageInstalled(appContext, pkg)
            }
            val enabled = Prefs.isHookModuleEnabled(remotePrefs, descriptor.id)
            val resetGen = Prefs.hookResetGeneration(remotePrefs, descriptor.id)
            val evaluation = HookModuleHealthEvaluator.evaluate(
                HookModuleHealthInput(
                    descriptor = descriptor,
                    sdkInt = sdkInt,
                    targetInstalled = targetInstalled,
                    frameworkConnected = frameworkConnected,
                    enabledScopes = enabledScopes,
                    runningTargets = runningTargets,
                    telemetry = telemetryMap[descriptor.id],
                    currentResetGeneration = resetGen,
                    currentModuleVersionCode = moduleVersionCode,
                ),
            )
            HookModuleUiItem(
                descriptor = descriptor,
                enabled = enabled,
                health = evaluation,
                resetGeneration = resetGen,
                telemetry = telemetryMap[descriptor.id],
            )
        }
        val auxiliaryItems = AuxiliaryHookSubsystemId.entries.map { subsystem ->
            val resetGen = Prefs.auxiliaryHookResetGeneration(remotePrefs, subsystem.wireId)
            val telemetry = auxTelemetryMap[subsystem]
            AuxiliaryHookBreakerUiItem(
                subsystem = subsystem,
                tripped = AuxiliaryHookTelemetryStore.isCircuitOpen(telemetry, resetGen),
                resetGeneration = resetGen,
                telemetry = telemetry,
            )
        }
        return HookModuleBarState(
            frameworkConnected = frameworkConnected,
            remoteWritable = remotePrefs != null,
            refreshing = false,
            items = items,
            auxiliaryItems = auxiliaryItems,
            feedbackMessage = feedback,
        )
    }

    private fun currentModuleVersionCode(): Long = runCatching {
        appContext.packageManager.getPackageInfo(
            appContext.packageName,
            PackageManager.PackageInfoFlags.of(0L),
        ).longVersionCode
    }.getOrDefault(0L)

    private fun toTargetSnapshot(target: HookedTarget): HookRunningTargetSnapshot {
        val processName = target.processName
        val pkgName = processName.substringBefore(':')
        val mappedState = when (target.state) {
            HookedTarget.State.UP_TO_DATE -> HookTargetRunState.UP_TO_DATE
            HookedTarget.State.STALE -> HookTargetRunState.STALE
            HookedTarget.State.RELOADING -> HookTargetRunState.RELOADING
            HookedTarget.State.FAILED -> HookTargetRunState.FAILED
        }
        return HookRunningTargetSnapshot(
            packageName = pkgName,
            processName = processName,
            pid = target.pid,
            state = mappedState,
            loadedVersionCode = target.loadedVersionCode,
        )
    }
}
