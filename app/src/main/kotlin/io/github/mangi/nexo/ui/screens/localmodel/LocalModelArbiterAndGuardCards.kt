package io.github.mangi.nexo.ui.screens.localmodel

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Hub
import androidx.compose.material.icons.rounded.RestartAlt
import androidx.compose.material.icons.rounded.WarningAmber
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.github.mangi.nexo.R
import io.github.mangi.nexo.agent.model.LocalEngineKind
import io.github.mangi.nexo.agent.model.LocalEnginePhase
import io.github.mangi.nexo.agent.model.LocalEngineStatus
import io.github.mangi.nexo.agent.model.NativeCrashGuardStatus
import io.github.mangi.nexo.agent.model.policy.LocalModelLaunchPolicy
import io.github.mangi.nexo.data.repository.LocalDevicePerformanceSnapshot
import io.github.mangi.nexo.data.repository.LocalModelRecord
import io.github.mangi.nexo.data.repository.LocalModelRuntimeSettings
import io.github.mangi.nexo.data.repository.LocalRuntimeBackendPolicy
import io.github.mangi.nexo.data.repository.LocalRuntimePowerPolicy
import io.github.mangi.nexo.data.repository.LocalRuntimeThermalPolicy
import io.github.mangi.nexo.ui.components.NexoCompactAction
import io.github.mangi.nexo.ui.components.NexoSettingsDropdownPreference as OverlayDropdownPreference
import io.github.mangi.nexo.ui.components.NexoSettingsSwitchPreference as SwitchPreference
import io.github.mangi.nexo.ui.components.StatusError
import io.github.mangi.nexo.ui.components.StatusSuccess
import io.github.mangi.nexo.ui.components.StatusWarning
import io.github.mangi.nexo.ui.components.smoothShape
import io.github.mangi.nexo.ui.pages.providers.ProviderSection
import io.github.zhh_lgtm.nexo.ui.foundation.NexoHairlineDivider
import top.yukonga.miuix.kmp.basic.BasicComponent
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme

internal fun localEngineKindLabel(kind: LocalEngineKind): String = when (kind) {
    LocalEngineKind.LITERT_TEXT -> "LiteRT-LM"
    LocalEngineKind.GGUF_TEXT -> "GGUF (llama.cpp)"
    LocalEngineKind.MNN_TEXT -> "MNN"
    LocalEngineKind.EMBEDDING -> "Embedding"
}

internal fun formatCrashGuardRemainingCooldown(remainingMs: Long): String {
    val safeMs = remainingMs.coerceAtLeast(0L)
    val totalMinutes = (safeMs / 60_000L).toInt()
    val hours = totalMinutes / 60
    val minutes = totalMinutes % 60
    return when {
        hours > 0 && minutes > 0 -> "约 ${hours} 小时 ${minutes} 分钟后自动衰减"
        hours > 0 -> "约 ${hours} 小时后自动衰减"
        minutes > 0 -> "约 ${minutes} 分钟后自动衰减"
        else -> "即将自动衰减"
    }
}

internal fun formatArbiterIdleStatus(status: LocalEngineStatus): String {
    val idleMinutes = (status.idleTimeoutMs / 60_000L).coerceAtLeast(1L)
    return when (status.phase) {
        LocalEnginePhase.BUSY -> "推理中"
        LocalEnginePhase.STARTING -> "加载中…"
        LocalEnginePhase.READY -> "${idleMinutes} 分钟空闲卸载"
        LocalEnginePhase.STOPPING -> "回收中…"
        LocalEnginePhase.FAILED -> status.message?.takeIf(String::isNotBlank) ?: "运行异常"
        LocalEnginePhase.STOPPED -> "未加载"
    }
}

@Composable
internal fun LocalModelCrashGuardWarningBanner(
    status: NativeCrashGuardStatus,
    onResetGuard: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val accent = if (status.automaticStartBlocked) StatusError else StatusWarning
    val reasonParts = buildList {
        if (status.gpuForcedCpuFallback) add("已降级 CPU")
        if (status.automaticStartBlocked) add("连续崩溃 ${status.activeFailureCount} 次，暂停自启")
        else if (status.activeFailureCount > 0) add("24h 崩溃 ${status.activeFailureCount} 次")
        add(formatCrashGuardRemainingCooldown(status.remainingCooldownMs))
    }
    Row(
        modifier = modifier
            .fillMaxWidth()
            .clip(smoothShape(14.dp))
            .background(accent.copy(alpha = 0.12f))
            .padding(horizontal = 12.dp, vertical = 10.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(
            Icons.Rounded.WarningAmber,
            contentDescription = null,
            tint = accent,
            modifier = Modifier.size(18.dp),
        )
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(
                "24h 崩溃保护",
                style = MiuixTheme.textStyles.body2,
                fontWeight = FontWeight.SemiBold,
                color = accent,
            )
            Text(
                reasonParts.joinToString(" · "),
                style = MiuixTheme.textStyles.footnote1,
                color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }
        NexoCompactAction(
            text = "解除",
            icon = Icons.Rounded.RestartAlt,
            onClick = onResetGuard,
        )
    }
}

@Composable
internal fun LocalEmbeddingRuntimeSettingsCard(
    record: LocalModelRecord,
    memoryBindingReady: Boolean,
    memoryBoundRecordId: String?,
    onSettings: (((LocalModelRuntimeSettings) -> LocalModelRuntimeSettings)) -> Unit,
) {
    val settings = record.runtimeSettings
    val threadChoices = (1..8).toList()
    val idleChoices = (listOf(1, 5, 10, 15, 30, 60) + settings.idleUnloadMinutes).distinct().sorted()
    val backends = listOf(
        LocalRuntimeBackendPolicy.AUTO,
        LocalRuntimeBackendPolicy.GPU,
        LocalRuntimeBackendPolicy.CPU,
    )
    val autoLabel = stringResource(R.string.local_models_runtime_backend_auto)
    val gpuLabel = stringResource(R.string.local_models_runtime_backend_gpu)
    val cpuLabel = stringResource(R.string.local_models_runtime_backend_cpu)
    val backendLabels = backends.map {
        when (it) {
            LocalRuntimeBackendPolicy.AUTO -> autoLabel
            LocalRuntimeBackendPolicy.GPU -> gpuLabel
            else -> cpuLabel
        }
    }
    val isBoundHere = memoryBindingReady && memoryBoundRecordId == record.id
    val bindingSummary = when {
        isBoundHere -> "已绑定"
        memoryBindingReady -> "启动后切换绑定"
        else -> "启动后自动绑定"
    }

    ProviderSection(title = stringResource(R.string.local_models_runtime_compute_group)) {
        BasicComponent(
            title = "三层记忆语义召回绑定",
            summary = bindingSummary,
            startAction = {
                Icon(
                    Icons.Rounded.Hub,
                    contentDescription = null,
                    tint = if (isBoundHere) StatusSuccess else MiuixTheme.colorScheme.onSurfaceVariantSummary,
                    modifier = Modifier.size(20.dp),
                )
            },
        )
        NexoHairlineDivider(startInset = 16.dp, endInset = 16.dp)
        OverlayDropdownPreference(
            title = "向量推理后端",
            items = backendLabels,
            selectedIndex = backends.indexOf(settings.backend).coerceAtLeast(0),
            onSelectedIndexChange = { index ->
                backends.getOrNull(index)?.let { backend ->
                    onSettings { it.copy(backend = backend) }
                }
            },
        )
        NexoHairlineDivider(startInset = 16.dp, endInset = 16.dp)
        OverlayDropdownPreference(
            title = stringResource(R.string.local_models_runtime_threads),
            items = threadChoices.map(Int::toString),
            selectedIndex = threadChoices.indexOf(settings.threads).coerceAtLeast(0),
            onSelectedIndexChange = { index ->
                threadChoices.getOrNull(index)?.let { threads ->
                    onSettings { it.copy(threads = threads) }
                }
            },
        )
        NexoHairlineDivider(startInset = 16.dp, endInset = 16.dp)
        OverlayDropdownPreference(
            title = stringResource(R.string.local_models_runtime_idle),
            items = idleChoices.map { stringResource(R.string.local_models_runtime_idle_value, it) },
            selectedIndex = idleChoices.indexOf(settings.idleUnloadMinutes).coerceAtLeast(0),
            onSelectedIndexChange = { index ->
                idleChoices.getOrNull(index)?.let { minutes ->
                    onSettings { it.copy(idleUnloadMinutes = minutes) }
                }
            },
        )
    }
}

@Composable
internal fun LocalSpeechIdlePreference(
    record: LocalModelRecord,
    onSettings: (((LocalModelRuntimeSettings) -> LocalModelRuntimeSettings)) -> Unit,
) {
    val choices = (listOf(1, 5, 10, 15, 30, 60) + record.runtimeSettings.idleUnloadMinutes).distinct().sorted()
    OverlayDropdownPreference(
        title = stringResource(R.string.local_models_runtime_idle),
        items = choices.map { stringResource(R.string.local_models_runtime_idle_value, it) },
        selectedIndex = choices.indexOf(record.runtimeSettings.idleUnloadMinutes).coerceAtLeast(0),
        onSelectedIndexChange = { index ->
            choices.getOrNull(index)?.let { minutes ->
                onSettings { it.copy(idleUnloadMinutes = minutes) }
            }
        },
    )
}

@Composable
internal fun LocalRuntimePolicyCard(
    record: LocalModelRecord,
    snapshot: LocalDevicePerformanceSnapshot,
    onSettings: (((LocalModelRuntimeSettings) -> LocalModelRuntimeSettings)) -> Unit,
) {
    val settings = record.runtimeSettings
    val builtIn = LocalModelLaunchPolicy.supportsBuiltInRuntime(record.format)
    val idleChoices = listOf(5, 10, 15, 30, 60, 120)
        .let { choices -> (choices + settings.idleUnloadMinutes).distinct().sorted() }
    ProviderSection(title = stringResource(R.string.local_models_runtime_policy)) {
        if (builtIn) {
            SwitchPreference(
                title = stringResource(R.string.local_models_runtime_auto_connect),
                checked = settings.autoConnect,
                onCheckedChange = { enabled -> onSettings { it.copy(autoConnect = enabled) } },
            )
        }
        OverlayDropdownPreference(
            title = stringResource(R.string.local_models_runtime_idle),
            items = idleChoices.map { minutes -> stringResource(R.string.local_models_runtime_idle_value, minutes) },
            selectedIndex = idleChoices.indexOf(settings.idleUnloadMinutes).coerceAtLeast(0),
            onSelectedIndexChange = { index ->
                idleChoices.getOrNull(index)?.let { minutes ->
                    onSettings { it.copy(idleUnloadMinutes = minutes) }
                }
            },
        )
        NexoHairlineDivider(startInset = 16.dp, endInset = 16.dp)
        OverlayDropdownPreference(
            title = stringResource(R.string.local_models_runtime_power_policy),
            items = listOf(
                stringResource(R.string.local_models_runtime_power_follow),
                stringResource(R.string.local_models_runtime_power_pause),
            ),
            selectedIndex = when (settings.powerPolicy) {
                LocalRuntimePowerPolicy.FOLLOW_SYSTEM -> 0
                LocalRuntimePowerPolicy.PAUSE_IN_BATTERY_SAVER -> 1
            },
            onSelectedIndexChange = { index ->
                onSettings {
                    it.copy(
                        powerPolicy = if (index == 1) {
                            LocalRuntimePowerPolicy.PAUSE_IN_BATTERY_SAVER
                        } else {
                            LocalRuntimePowerPolicy.FOLLOW_SYSTEM
                        },
                    )
                }
            },
        )
        NexoHairlineDivider(startInset = 16.dp, endInset = 16.dp)
        OverlayDropdownPreference(
            title = stringResource(R.string.local_models_runtime_thermal_policy),
            items = listOf(
                stringResource(R.string.local_models_runtime_thermal_balanced),
                stringResource(R.string.local_models_runtime_thermal_stability),
                stringResource(R.string.local_models_runtime_thermal_pause),
            ),
            selectedIndex = when (settings.thermalPolicy) {
                LocalRuntimeThermalPolicy.BALANCED -> 0
                LocalRuntimeThermalPolicy.STABILITY_FIRST -> 1
                LocalRuntimeThermalPolicy.PAUSE_WHEN_SEVERE -> 2
            },
            onSelectedIndexChange = { index ->
                val policy = when (index) {
                    1 -> LocalRuntimeThermalPolicy.STABILITY_FIRST
                    2 -> LocalRuntimeThermalPolicy.PAUSE_WHEN_SEVERE
                    else -> LocalRuntimeThermalPolicy.BALANCED
                }
                onSettings { it.copy(thermalPolicy = policy) }
            },
        )
        if (snapshot.powerSaveMode) {
            Text(
                stringResource(R.string.local_models_warning_power_saving),
                style = MiuixTheme.textStyles.footnote1,
                color = MiuixTheme.colorScheme.error,
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
            )
        }
        if (snapshot.thermalStatus >= 2) {
            Text(
                stringResource(R.string.local_models_warning_thermal),
                style = MiuixTheme.textStyles.footnote1,
                color = MiuixTheme.colorScheme.error,
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
            )
        }
    }
}
