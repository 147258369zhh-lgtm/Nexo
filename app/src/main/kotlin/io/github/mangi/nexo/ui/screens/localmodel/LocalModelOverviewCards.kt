package io.github.mangi.nexo.ui.screens.localmodel

import android.os.Build
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import io.github.zhh_lgtm.nexo.ui.foundation.NexoIcons
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.mangi.nexo.R
import io.github.mangi.nexo.agent.device.AndroidCpuTopology
import io.github.mangi.nexo.agent.model.NpuModelTargeting
import io.github.mangi.nexo.agent.voice.LocalSpeechRuntimePhase
import io.github.mangi.nexo.agent.voice.LocalSpeechRuntimeSnapshot
import io.github.mangi.nexo.agent.voice.localSpeechKind
import io.github.mangi.nexo.data.repository.LocalDevicePerformanceSnapshot
import io.github.mangi.nexo.data.repository.LocalModelFormat
import io.github.mangi.nexo.data.repository.LocalModelRecord
import io.github.mangi.nexo.data.repository.LocalModelRuntimeSnapshot
import io.github.mangi.nexo.data.repository.LocalModelRuntimeState
import io.github.mangi.nexo.data.repository.LocalRuntimeBackendPolicy
import io.github.mangi.nexo.ui.app.LocalNexoThemeTokens
import io.github.mangi.nexo.ui.components.DialogChoicePreference
import io.github.mangi.nexo.ui.components.NexoIconTile
import io.github.mangi.nexo.ui.components.NexoIconTone
import io.github.mangi.nexo.ui.components.NexoSettingsCard as Card
import io.github.mangi.nexo.ui.components.UnifiedBrandAvatar
import io.github.mangi.nexo.ui.components.localModelBrandLogoRes
import io.github.mangi.nexo.ui.components.smoothShape
import io.github.zhh_lgtm.nexo.metrics.LocalRuntimeMetrics
import io.github.zhh_lgtm.nexo.ui.foundation.NexoHairlineDivider
import java.util.Locale
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme

@Composable
internal fun LocalModelLaunchCard(
    models: List<LocalModelRecord>,
    record: LocalModelRecord?,
    runtime: LocalModelRuntimeSnapshot,
    speechRuntime: LocalSpeechRuntimeSnapshot?,
    snapshot: LocalDevicePerformanceSnapshot,
    latestMetric: LocalRuntimeMetrics? = null,
    downloadActive: Boolean,
    busy: Boolean,
    onSelectModel: (LocalModelRecord) -> Unit,
    onBackend: (LocalModelRecord, LocalRuntimeBackendPolicy) -> Unit,
    onStart: (LocalModelRecord) -> Unit,
    onStop: (LocalModelRecord) -> Unit,
    onCancelDownload: () -> Unit,
    onDownloadAndStart: () -> Unit,
) {
    val colors = MiuixTheme.colorScheme
    val isDark = LocalNexoThemeTokens.current.isDark
    val total = models.sumOf(LocalModelRecord::sizeBytes)
    val speechKind = record?.let(::localSpeechKind)
    val speechSnapshot = speechRuntime?.takeIf { record != null && it.recordId == record.id }
    val speechState = when (speechSnapshot?.phase) {
        LocalSpeechRuntimePhase.STARTING -> LocalModelRuntimeState.STARTING
        LocalSpeechRuntimePhase.READY -> LocalModelRuntimeState.READY
        LocalSpeechRuntimePhase.STOPPING -> LocalModelRuntimeState.STARTING
        LocalSpeechRuntimePhase.FAILED -> LocalModelRuntimeState.FAILED
        else -> LocalModelRuntimeState.STOPPED
    }
    val visibleRuntimeState = if (speechKind != null) speechState else runtime.state
    val active = if (speechKind != null) {
        speechSnapshot?.recordId == record?.id && speechSnapshot?.phase in setOf(
            LocalSpeechRuntimePhase.STARTING,
            LocalSpeechRuntimePhase.READY,
        )
    } else {
        record != null && runtime.recordId == record.id && runtime.state in setOf(
            LocalModelRuntimeState.STARTING,
            LocalModelRuntimeState.READY,
            LocalModelRuntimeState.GENERATING,
        )
    }
    val npuTarget = record?.let { NpuModelTargeting.targetOf(it.fileName) }
    val npuModel = record?.format == LocalModelFormat.LITERT_LM && npuTarget != null
    val npuCompatible = npuModel && NpuModelTargeting.matches(npuTarget, Build.SOC_MODEL)
    val backendOptions = when {
        record == null -> emptyList()
        record.format == LocalModelFormat.ONNX && ("audio" in record.inputModalities || "audio" in record.outputModalities) ->
            listOf(LocalRuntimeBackendPolicy.CPU)
        speechKind != null -> listOf(
            LocalRuntimeBackendPolicy.AUTO,
            LocalRuntimeBackendPolicy.CPU,
            LocalRuntimeBackendPolicy.GPU,
            LocalRuntimeBackendPolicy.NPU,
        )
        npuCompatible -> listOf(LocalRuntimeBackendPolicy.NPU)
        else -> listOf(
            LocalRuntimeBackendPolicy.AUTO,
            LocalRuntimeBackendPolicy.GPU,
            LocalRuntimeBackendPolicy.CPU,
        )
    }
    val automaticLabel = stringResource(R.string.local_models_runtime_backend_auto)
    val cpuLabel = stringResource(R.string.local_models_runtime_backend_cpu)
    val gpuLabel = stringResource(R.string.local_models_runtime_backend_gpu)
    val npuLabel = stringResource(R.string.local_models_runtime_backend_npu)
    val backendLabels = backendOptions.map { backend ->
        when (backend) {
            LocalRuntimeBackendPolicy.AUTO -> automaticLabel
            LocalRuntimeBackendPolicy.CPU -> cpuLabel
            LocalRuntimeBackendPolicy.GPU -> gpuLabel
            LocalRuntimeBackendPolicy.NPU -> npuLabel
        }
    }
    val limited = snapshot.measured && (
        snapshot.thermalStatus >= 2 ||
            snapshot.powerSaveMode ||
            snapshot.availableRamBytes < 2L * 1024 * 1024 * 1024
        )
    val perfCoreCount = remember { AndroidCpuTopology.performanceCoreIds().size }
    val perfStatusLabel = stringResource(
        if (limited) R.string.local_models_performance_limited
        else R.string.local_models_performance_ready,
    )
    val deviceFootnote = remember(snapshot.socLabel, perfCoreCount, perfStatusLabel) {
        listOfNotNull(
            snapshot.socLabel.takeIf(String::isNotBlank),
            perfCoreCount.takeIf { it > 0 }?.let { "${it} 性能核" },
            perfStatusLabel,
        ).joinToString(" · ")
    }
    val metricFootnote = remember(latestMetric) {
        if (latestMetric == null || latestMetric.failureCode != null) {
            null
        } else {
            listOfNotNull(
                latestMetric.firstTokenMs?.let { "首字 $it ms" },
                latestMetric.tokensPerSecond?.let { String.format(Locale.US, "%.1f tok/s", it) },
            ).takeIf { it.isNotEmpty() }?.joinToString(" · ")
        }
    }
    val metricsShape = smoothShape(14.dp)

    Card(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp)) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            Row(
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                NexoIconTile(
                    icon = NexoIcons.Memory,
                    tone = NexoIconTone.MODEL,
                    size = 38.dp,
                    glyphSize = 20.dp,
                )
                Text(
                    text = "本地模型",
                    style = MiuixTheme.textStyles.headline2,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.weight(1f),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                LocalRuntimeStatusBadge(
                    state = visibleRuntimeState,
                    running = active,
                    hasModel = record != null,
                    stopping = speechSnapshot?.phase == LocalSpeechRuntimePhase.STOPPING,
                )
            }

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(metricsShape)
                    .background(colors.onSurface.copy(alpha = if (isDark) 0.055f else 0.028f), metricsShape)
                    .border(0.5.dp, colors.outline.copy(alpha = if (isDark) 0.16f else 0.12f), metricsShape)
                    .padding(vertical = 11.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                LocalLaunchMetric(
                    value = models.size.toString(),
                    label = stringResource(R.string.local_models_metric_installed),
                    icon = NexoIcons.Storage,
                    modifier = Modifier.weight(1f),
                )
                Box(Modifier.size(width = 0.5.dp, height = 30.dp).background(colors.outline.copy(alpha = 0.14f)))
                LocalLaunchMetric(
                    value = formatLocalModelBytes(total),
                    label = stringResource(R.string.local_models_metric_storage),
                    icon = NexoIcons.Download,
                    modifier = Modifier.weight(1f),
                )
                Box(Modifier.size(width = 0.5.dp, height = 30.dp).background(colors.outline.copy(alpha = 0.14f)))
                LocalLaunchMetric(
                    value = if (snapshot.measured) formatLocalModelBytes(snapshot.availableRamBytes) else "—",
                    label = stringResource(R.string.local_models_metric_available_memory),
                    icon = NexoIcons.Speed,
                    modifier = Modifier.weight(1f),
                )
            }

            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    val recordType = record?.let(::localModelType)
                    UnifiedBrandAvatar(
                        logoRes = record?.let { localModelBrandLogoRes(it.displayName) ?: localModelBrandLogoRes(it.id) },
                        fallbackIcon = recordType?.let(::localModelTypeFallbackIcon) ?: NexoIcons.Memory,
                        tint = recordType?.let(::localModelTypeTint) ?: colors.primary,
                        size = 40.dp,
                        cornerRadius = 11.dp,
                    )
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text(
                            text = record?.displayName ?: stringResource(R.string.local_models_primary_recommendation),
                            style = MiuixTheme.textStyles.body1.copy(fontSize = 15.sp, lineHeight = 20.sp),
                            fontWeight = FontWeight.SemiBold,
                            color = colors.onSurface,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Text(
                            text = record?.let {
                                formatLocalModelMeta(it.displayName, it.format, it.sizeBytes)
                            } ?: stringResource(R.string.local_models_primary_missing_summary),
                            style = MiuixTheme.textStyles.footnote1.copy(fontSize = 12.sp, lineHeight = 16.sp),
                            color = colors.onSurfaceVariantSummary,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    when {
                        downloadActive -> LocalCompactAction(
                            icon = NexoIcons.Stop,
                            description = stringResource(R.string.local_models_cancel_download),
                            enabled = !busy,
                            danger = true,
                            height = 34.dp,
                            onClick = onCancelDownload,
                        )
                        active -> LocalCompactAction(
                            icon = NexoIcons.Stop,
                            description = if (busy) stringResource(R.string.local_models_runtime_stopping) else "停止",
                            enabled = !busy,
                            danger = true,
                            height = 34.dp,
                            onClick = { onStop(requireNotNull(record)) },
                        )
                        else -> LocalCompactAction(
                            icon = if (record == null) NexoIcons.Download else NexoIcons.PlayArrow,
                            description = when {
                                busy -> stringResource(R.string.local_models_runtime_starting)
                                record == null -> stringResource(R.string.local_models_download)
                                else -> "启动"
                            },
                            enabled = !busy,
                            prominent = true,
                            height = 34.dp,
                            onClick = { if (record != null) onStart(record) else onDownloadAndStart() },
                        )
                    }
                }

                val hasChoices = models.size > 1 || (record != null && backendOptions.isNotEmpty())
                if (hasChoices) {
                    NexoHairlineDivider()
                    Column(modifier = Modifier.fillMaxWidth()) {
                        if (models.size > 1) {
                            DialogChoicePreference(
                                title = "切换模型",
                                value = record?.displayName ?: stringResource(R.string.local_models_primary_recommendation),
                                options = models.map(LocalModelRecord::displayName),
                                selectedIndex = models.indexOfFirst { it.id == record?.id }.coerceAtLeast(0),
                                onSelectedIndexChange = { index -> models.getOrNull(index)?.let(onSelectModel) },
                            )
                        }
                        if (models.size > 1 && record != null && backendOptions.isNotEmpty()) {
                            NexoHairlineDivider()
                        }
                        if (record != null && backendOptions.isNotEmpty()) {
                            DialogChoicePreference(
                                title = "运行设备",
                                value = backendLabels.getOrElse(
                                    backendOptions.indexOf(record.runtimeSettings.backend).coerceAtLeast(0),
                                ) { automaticLabel },
                                options = backendLabels,
                                selectedIndex = backendOptions.indexOf(record.runtimeSettings.backend).coerceAtLeast(0),
                                onSelectedIndexChange = { index ->
                                    backendOptions.getOrNull(index)?.let { backend -> onBackend(record, backend) }
                                },
                            )
                        }
                    }
                }
            }

            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                if (deviceFootnote.isNotBlank()) {
                    Text(
                        text = deviceFootnote,
                        style = MiuixTheme.textStyles.footnote1.copy(fontSize = 12.sp, lineHeight = 16.sp),
                        color = colors.onSurfaceVariantSummary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                if (metricFootnote != null) {
                    Text(
                        text = metricFootnote,
                        style = MiuixTheme.textStyles.footnote1.copy(fontSize = 12.sp, lineHeight = 16.sp),
                        color = colors.primary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }

            val runtimeMessage = if (speechKind != null) speechSnapshot?.message else runtime.message
            if (visibleRuntimeState == LocalModelRuntimeState.FAILED && !runtimeMessage.isNullOrBlank()) {
                Text(
                    text = runtimeMessage,
                    style = MiuixTheme.textStyles.footnote1,
                    color = colors.error,
                )
            }
        }
    }
}

@Composable
private fun LocalLaunchMetric(
    value: String,
    label: String,
    icon: ImageVector,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier.padding(horizontal = 4.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        Icon(icon, null, modifier = Modifier.size(15.dp), tint = MiuixTheme.colorScheme.primary)
        Text(
            value,
            style = MiuixTheme.textStyles.body2.copy(fontSize = 14.5.sp, lineHeight = 19.sp),
            fontWeight = FontWeight.SemiBold,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        Text(
            label,
            style = MiuixTheme.textStyles.footnote1.copy(fontSize = 11.5.sp, lineHeight = 15.sp),
            color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}
