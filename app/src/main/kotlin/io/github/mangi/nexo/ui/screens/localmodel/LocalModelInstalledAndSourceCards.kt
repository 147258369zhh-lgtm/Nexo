@file:OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)

package io.github.mangi.nexo.ui.screens.localmodel

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.Dns
import androidx.compose.material.icons.rounded.Download
import androidx.compose.material.icons.rounded.FileOpen
import androidx.compose.material.icons.rounded.Folder
import androidx.compose.material.icons.rounded.Link
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material.icons.rounded.Speed
import androidx.compose.material.icons.rounded.StarOutline
import androidx.compose.material.icons.rounded.Stop
import androidx.compose.material.icons.rounded.WarningAmber
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.mangi.nexo.R
import io.github.mangi.nexo.agent.model.LocalEmbeddingRuntimePhase
import io.github.mangi.nexo.agent.model.LocalEmbeddingRuntimeSnapshot
import io.github.mangi.nexo.agent.model.NativeCrashGuardStatus
import io.github.mangi.nexo.agent.model.policy.LocalModelLaunchPolicy
import io.github.mangi.nexo.agent.voice.LocalSpeechRuntimePhase
import io.github.mangi.nexo.agent.voice.LocalSpeechRuntimeSnapshot
import io.github.mangi.nexo.application.localmodel.LocalModelCatalogService
import io.github.mangi.nexo.data.model.catalogCapabilities
import io.github.mangi.nexo.data.repository.LocalModelDownloadStage
import io.github.mangi.nexo.data.repository.LocalModelDownloadState
import io.github.mangi.nexo.data.repository.LocalModelRecord
import io.github.mangi.nexo.data.repository.LocalModelRuntimeState
import io.github.mangi.nexo.ui.components.NexoDialogActionSpec
import io.github.mangi.nexo.ui.components.NexoDialogActionStack
import io.github.mangi.nexo.ui.components.NexoSettingsArrowPreference as ArrowPreference
import io.github.mangi.nexo.ui.components.NexoSettingsCard as Card
import io.github.mangi.nexo.ui.components.NexoTextField as TextField
import io.github.mangi.nexo.ui.components.NexoWindowDialog as WindowDialog
import io.github.mangi.nexo.ui.components.PreferenceIcon
import io.github.mangi.nexo.ui.components.StatusSuccess
import io.github.mangi.nexo.ui.components.UnifiedBrandAvatar
import io.github.mangi.nexo.ui.components.localModelBrandLogoRes
import io.github.mangi.nexo.ui.pages.providers.ProviderSection
import io.github.mangi.nexo.ui.pages.providers.TagChip
import io.github.mangi.nexo.ui.pages.providers.TagChipTone
import io.github.zhh_lgtm.nexo.ui.foundation.NexoHairlineDivider
import io.github.zhh_lgtm.nexo.ui.providers.LocalCatalogKind as LocalModelTypeFilter
import java.net.URI
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.InfiniteProgressIndicator
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.squircle.squircleSurface
import top.yukonga.miuix.kmp.theme.MiuixTheme

@Composable
internal fun LocalModelDownloadCard(
    download: LocalModelDownloadState,
    onCancel: () -> Unit,
    onDismiss: () -> Unit,
    onRetry: () -> Unit,
) {
    val active = download.stage in setOf(
        LocalModelDownloadStage.QUEUED,
        LocalModelDownloadStage.DOWNLOADING,
        LocalModelDownloadStage.VERIFYING,
    )
    Card(Modifier.padding(horizontal = 16.dp, vertical = 4.dp)) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Icon(
                    when (download.stage) {
                        LocalModelDownloadStage.COMPLETED -> Icons.Rounded.CheckCircle
                        LocalModelDownloadStage.FAILED -> Icons.Rounded.WarningAmber
                        else -> Icons.Rounded.Download
                    },
                    null,
                    tint = when (download.stage) {
                        LocalModelDownloadStage.FAILED -> MiuixTheme.colorScheme.error
                        else -> MiuixTheme.colorScheme.primary
                    },
                )
                Text(
                    text = downloadTitle(download),
                    style = MiuixTheme.textStyles.body1,
                    fontWeight = FontWeight.Medium,
                    modifier = Modifier.weight(1f),
                )
                if (active) {
                    InfiniteProgressIndicator(size = 18.dp)
                    LocalCompactAction(
                        icon = Icons.Rounded.Stop,
                        description = stringResource(R.string.local_models_cancel_download),
                        danger = true,
                        height = 32.dp,
                        onClick = onCancel,
                    )
                } else {
                    if (download.sourceUrl != null &&
                        download.stage in setOf(LocalModelDownloadStage.FAILED, LocalModelDownloadStage.CANCELLED)
                    ) {
                        LocalCompactAction(
                            icon = Icons.Rounded.Refresh,
                            description = stringResource(R.string.local_models_retry_download),
                            height = 32.dp,
                            onClick = onRetry,
                        )
                    }
                    LocalCompactAction(
                        icon = Icons.Rounded.Close,
                        description = stringResource(R.string.local_models_clear_download),
                        iconOnly = true,
                        height = 32.dp,
                        onClick = onDismiss,
                    )
                }
            }
            val progress = download.progress
            if (active && download.stage != LocalModelDownloadStage.VERIFYING && progress != null) {
                Box(
                    Modifier.fillMaxWidth().height(5.dp).squircleSurface(
                        color = MiuixTheme.colorScheme.secondaryContainer,
                        cornerRadius = 3.dp,
                    ),
                ) {
                    Box(
                        Modifier.fillMaxWidth(progress).height(5.dp).squircleSurface(
                            color = MiuixTheme.colorScheme.primary,
                            cornerRadius = 3.dp,
                        ),
                    )
                }
            }
            if (download.bytesDownloaded > 0 ||
                download.message != null ||
                download.stage == LocalModelDownloadStage.VERIFYING
            ) {
                Text(
                    text = when (download.stage) {
                        LocalModelDownloadStage.VERIFYING -> stringResource(R.string.local_models_download_verifying)
                        LocalModelDownloadStage.FAILED,
                        LocalModelDownloadStage.CANCELLED,
                        -> download.message.orEmpty()
                        else -> stringResource(
                            R.string.local_models_download_progress,
                            formatLocalModelBytes(download.bytesDownloaded),
                            download.totalBytes?.let(::formatLocalModelBytes) ?: "—",
                        )
                    },
                    style = MiuixTheme.textStyles.footnote1,
                    color = if (download.stage == LocalModelDownloadStage.FAILED) {
                        MiuixTheme.colorScheme.error
                    } else {
                        MiuixTheme.colorScheme.onSurfaceVariantSummary
                    },
                )
            }
        }
    }
}

@Composable
internal fun LocalModelRecordCard(
    record: LocalModelRecord,
    running: Boolean,
    runtimeFailed: Boolean,
    embeddingSnapshot: LocalEmbeddingRuntimeSnapshot? = null,
    crashGuard: NativeCrashGuardStatus? = null,
    speechBound: Boolean,
    speechRuntime: LocalSpeechRuntimeSnapshot?,
    busy: Boolean,
    benchmarking: Boolean,
    isPrimary: Boolean = false,
    onSetPrimary: (() -> Unit)? = null,
    onStart: () -> Unit,
    onStop: () -> Unit,
    onResetCrashGuard: () -> Unit = {},
    onBenchmark: () -> Unit,
    onDelete: () -> Unit,
) {
    val builtIn = LocalModelLaunchPolicy.supportsBuiltInRuntime(record.format)
    val modelType = localModelType(record)
    val chatCapable = modelType == LocalModelTypeFilter.TEXT || modelType == LocalModelTypeFilter.VISION
    val speechRunning = speechRuntime?.recordId == record.id &&
        speechRuntime.phase in setOf(LocalSpeechRuntimePhase.READY, LocalSpeechRuntimePhase.STARTING)
    val embeddingRunning = embeddingSnapshot?.phase in setOf(
        LocalEmbeddingRuntimePhase.STARTING,
        LocalEmbeddingRuntimePhase.READY,
    )
    val active = running || speechRunning || embeddingRunning
    val isFailed = runtimeFailed || (speechRuntime?.recordId == record.id && speechRuntime.phase == LocalSpeechRuntimePhase.FAILED)

    Card(Modifier.padding(horizontal = 16.dp, vertical = 4.dp)) {
        Column(
            Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                UnifiedBrandAvatar(
                    logoRes = localModelBrandLogoRes(record.displayName) ?: localModelBrandLogoRes(record.id),
                    fallbackIcon = localModelTypeFallbackIcon(modelType),
                    tint = localModelTypeTint(modelType),
                    size = 40.dp,
                    cornerRadius = 10.dp,
                )
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                    Text(
                        record.displayName,
                        style = MiuixTheme.textStyles.body1.copy(fontSize = 15.sp, lineHeight = 20.sp),
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(5.dp),
                    ) {
                        LocalRuntimeSignal(
                            when {
                                isFailed -> LocalModelRuntimeState.FAILED
                                active -> LocalModelRuntimeState.READY
                                else -> LocalModelRuntimeState.STOPPED
                            },
                        )
                        Text(
                            text = when {
                                isFailed -> "运行失败"
                                active -> "运行中"
                                speechBound -> stringResource(R.string.local_models_speech_bound)
                                else -> "已安装"
                            },
                            style = MiuixTheme.textStyles.footnote1.copy(fontSize = 11.5.sp, lineHeight = 15.sp),
                            fontWeight = FontWeight.SemiBold,
                            color = when {
                                isFailed -> MiuixTheme.colorScheme.error
                                active -> StatusSuccess
                                else -> MiuixTheme.colorScheme.onSurfaceVariantSummary
                            },
                            maxLines = 1,
                        )
                        Text(
                            text = "· ${formatLocalModelMeta(record.displayName, record.format, record.sizeBytes)}",
                            style = MiuixTheme.textStyles.footnote1.copy(fontSize = 11.5.sp, lineHeight = 15.sp),
                            color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    if (chatCapable && !builtIn) {
                        LocalCompactAction(
                            icon = Icons.Rounded.Speed,
                            description = stringResource(R.string.local_models_benchmark_action),
                            enabled = !busy && !benchmarking,
                            iconOnly = true,
                            height = 32.dp,
                            onClick = onBenchmark,
                        )
                    }
                    LocalCompactAction(
                        icon = Icons.Rounded.DeleteOutline,
                        description = stringResource(R.string.local_models_delete),
                        enabled = !busy && !benchmarking,
                        danger = true,
                        iconOnly = true,
                        height = 32.dp,
                        onClick = onDelete,
                    )
                    LocalCompactAction(
                        icon = when {
                            active -> Icons.Rounded.Stop
                            modelType == LocalModelTypeFilter.TTS || modelType == LocalModelTypeFilter.ASR -> Icons.Rounded.PlayArrow
                            chatCapable && builtIn -> Icons.Rounded.PlayArrow
                            chatCapable -> Icons.Rounded.Dns
                            else -> Icons.Rounded.Settings
                        },
                        description = when {
                            busy -> stringResource(R.string.local_models_runtime_starting)
                            active -> "停止"
                            speechBound && modelType == LocalModelTypeFilter.TTS -> "已播报"
                            speechBound && modelType == LocalModelTypeFilter.ASR -> "已识别"
                            chatCapable && builtIn -> "启动"
                            chatCapable -> "启动"
                            modelType == LocalModelTypeFilter.TTS -> "设为播报"
                            modelType == LocalModelTypeFilter.ASR -> "设为识别"
                            else -> "启动"
                        },
                        enabled = !busy,
                        prominent = !active && !speechBound,
                        danger = active,
                        height = 32.dp,
                        onClick = if (active) onStop else onStart,
                    )
                }
            }

            val capabilities = remember(record.inputModalities, record.outputModalities, record.supportsTools) {
                catalogCapabilities(
                    record.inputModalities,
                    record.outputModalities,
                    text = localModelMatchesType(record, LocalModelTypeFilter.TEXT),
                    tools = record.supportsTools,
                ).filter { cap -> cap.label != "文本" }
            }
            val hasContextTag = chatCapable && record.contextWindow > 0
            val hasBenchmark = record.lastBenchmark != null
            val showSetPrimary = chatCapable && builtIn && !isPrimary && onSetPrimary != null
            if (isPrimary || capabilities.isNotEmpty() || hasContextTag || hasBenchmark || showSetPrimary) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    FlowRow(
                        modifier = Modifier.weight(1f),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        if (isPrimary) {
                            TagChip("当前主力", TagChipTone.Emphasized)
                        }
                        capabilities.forEach { TagChip(it.label) }
                        if (hasContextTag) {
                            TagChip(stringResource(R.string.local_models_context_chip, formatCompactLocalContext(record.contextWindow)))
                        }
                        record.lastBenchmark?.let { bench ->
                            TagChip(
                                stringResource(R.string.local_models_benchmark_latency, bench.latencyMs),
                                TagChipTone.Emphasized,
                            )
                            bench.tokensPerSecond?.let { speed ->
                                TagChip(stringResource(R.string.local_models_benchmark_throughput, speed))
                            }
                        }
                    }
                    if (showSetPrimary) {
                        LocalCompactAction(
                            icon = Icons.Rounded.StarOutline,
                            description = "设为主力",
                            enabled = !busy,
                            height = 28.dp,
                            onClick = onSetPrimary,
                        )
                    }
                }
            }

            if (crashGuard?.hasActiveProtection == true) {
                LocalModelCrashGuardWarningBanner(
                    status = crashGuard,
                    onResetGuard = onResetCrashGuard,
                )
            }
        }
    }
}

@Composable
internal fun LocalAddModelsSection(
    importing: Boolean,
    importingMnnFolder: Boolean,
    onImport: () -> Unit,
    onImportMnnFolder: () -> Unit,
) {
    ProviderSection(title = stringResource(R.string.local_models_models_add_title)) {
        ArrowPreference(
            title = "导入模型文件",
            summary = if (importing) stringResource(R.string.local_models_importing) else "LiteRT-LM · GGUF · MNN",
            enabled = !importing,
            startAction = {
                if (importing) InfiniteProgressIndicator(size = 20.dp)
                else PreferenceIcon(Icons.Rounded.FileOpen)
            },
            onClick = onImport,
        )
        NexoHairlineDivider(startInset = 52.dp, endInset = 16.dp)
        ArrowPreference(
            title = "导入模型目录",
            summary = if (importingMnnFolder) stringResource(R.string.local_models_importing_mnn) else "MNN · ONNX 语音包",
            enabled = !importingMnnFolder,
            startAction = {
                if (importingMnnFolder) InfiniteProgressIndicator(size = 20.dp)
                else PreferenceIcon(Icons.Rounded.Folder)
            },
            onClick = onImportMnnFolder,
        )
    }
}

@Composable
internal fun LocalCustomSourceCard(
    downloadUrl: String,
    onUrlChange: (String) -> Unit,
    activeDownload: Boolean,
    onRestoreRecommended: () -> Unit,
    onSaveAddress: () -> Unit,
    onDownload: () -> Unit,
) {
    var dialogOpen by rememberSaveable { mutableStateOf(false) }
    val matchedPreset = remember(downloadUrl) { LocalModelCatalogService.presetFor(downloadUrl) }
    val matchedName = matchedPreset?.let { localCatalogTitle(it) }
    val hostSummary = remember(downloadUrl) {
        runCatching { URI(downloadUrl.trim()).host?.takeIf(String::isNotBlank) }.getOrNull() ?: "已配置"
    }
    val collapsedSummary = if (matchedName != null) {
        "默认推荐源 · $matchedName"
    } else {
        "自定义源 · $hostSummary"
    }

    Card(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp)) {
        ArrowPreference(
            title = stringResource(R.string.local_models_section_source),
            summary = collapsedSummary,
            startAction = { PreferenceIcon(Icons.Rounded.Link) },
            onClick = { dialogOpen = true },
        )
    }

    if (dialogOpen) {
        WindowDialog(
            show = true,
            title = stringResource(R.string.local_models_section_source),
            onDismissRequest = { dialogOpen = false },
        ) {
            Column(Modifier.fillMaxWidth()) {
                TextField(
                    value = downloadUrl,
                    onValueChange = onUrlChange,
                    label = "模型下载地址",
                    supportingText = "支持 GGUF / LiteRT-LM 直链",
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true,
                )
                Spacer(Modifier.height(14.dp))
                NexoDialogActionStack(
                    primary = NexoDialogActionSpec(
                        text = "开始下载",
                        enabled = !activeDownload && downloadUrl.isNotBlank(),
                        primary = true,
                        onClick = {
                            dialogOpen = false
                            onDownload()
                        },
                    ),
                    secondaryPair = listOf(
                        NexoDialogActionSpec(
                            text = "保存地址",
                            enabled = downloadUrl.isNotBlank(),
                            onClick = {
                                onSaveAddress()
                                dialogOpen = false
                            },
                        ),
                        NexoDialogActionSpec(
                            text = "恢复默认",
                            onClick = onRestoreRecommended,
                        ),
                    ),
                    dismissText = stringResource(R.string.action_cancel),
                    onDismiss = { dialogOpen = false },
                )
            }
        }
    }
}
