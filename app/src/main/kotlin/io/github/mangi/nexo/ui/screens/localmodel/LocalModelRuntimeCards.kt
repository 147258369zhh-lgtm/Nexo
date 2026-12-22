package io.github.mangi.nexo.ui.screens.localmodel

import android.os.Build
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import io.github.zhh_lgtm.nexo.ui.foundation.NexoIcons
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.mangi.nexo.R
import io.github.mangi.nexo.agent.model.NpuModelTargeting
import io.github.mangi.nexo.agent.model.QualcommNpuRuntimeManager
import io.github.mangi.nexo.agent.model.QualcommNpuRuntimeState
import io.github.mangi.nexo.agent.model.generationOutputBudget
import io.github.mangi.nexo.agent.voice.localSpeechKind
import io.github.mangi.nexo.data.repository.LocalModelFormat
import io.github.mangi.nexo.data.repository.LocalModelRecord
import io.github.mangi.nexo.data.repository.LocalModelRuntimeSettings
import io.github.mangi.nexo.data.repository.LocalRuntimeBackendPolicy
import io.github.mangi.nexo.ui.components.NexoSettingsDropdownPreference as OverlayDropdownPreference
import io.github.mangi.nexo.ui.components.NexoSettingsSwitchPreference as SwitchPreference
import io.github.mangi.nexo.ui.components.PreferenceIcon
import io.github.mangi.nexo.ui.components.UnifiedBrandAvatar
import io.github.mangi.nexo.ui.components.localModelBrandLogoRes
import io.github.mangi.nexo.ui.pages.providers.ProviderSection
import io.github.zhh_lgtm.nexo.ui.foundation.NexoHairlineDivider
import kotlinx.coroutines.launch
import top.yukonga.miuix.kmp.basic.BasicComponent
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme

@Composable
internal fun LocalRuntimeModelSelectorCard(
    models: List<LocalModelRecord>,
    record: LocalModelRecord?,
    onSelect: (LocalModelRecord) -> Unit,
) {
    ProviderSection(title = null) {
        if (models.isEmpty()) {
            BasicComponent(
                title = stringResource(R.string.local_models_runtime_no_models_hint),
                startAction = { PreferenceIcon(NexoIcons.Memory) },
            )
        } else {
            val activeRecord = record ?: models.first()
            val modelType = localModelType(activeRecord)
            OverlayDropdownPreference(
                title = stringResource(R.string.local_models_runtime_model),
                items = models.map(LocalModelRecord::displayName),
                selectedIndex = models.indexOfFirst { it.id == activeRecord.id }.coerceAtLeast(0),
                startAction = {
                    UnifiedBrandAvatar(
                        logoRes = localModelBrandLogoRes(activeRecord.displayName)
                            ?: localModelBrandLogoRes(activeRecord.id),
                        fallbackIcon = localModelTypeFallbackIcon(modelType),
                        tint = localModelTypeTint(modelType),
                        size = 28.dp,
                        cornerRadius = 8.dp,
                    )
                },
                onSelectedIndexChange = { index -> models.getOrNull(index)?.let(onSelect) },
            )
        }
    }
}

@Composable
internal fun LocalRuntimeParametersCard(
    record: LocalModelRecord,
    onSettings: (((LocalModelRuntimeSettings) -> LocalModelRuntimeSettings)) -> Unit,
) {
    if (record.format == LocalModelFormat.LITERT_LM && localSpeechKind(record) != null) {
        val backends = listOf(
            LocalRuntimeBackendPolicy.AUTO,
            LocalRuntimeBackendPolicy.CPU,
            LocalRuntimeBackendPolicy.GPU,
            LocalRuntimeBackendPolicy.NPU,
        )
        val labels = listOf(
            R.string.local_models_runtime_backend_auto,
            R.string.local_models_runtime_backend_cpu,
            R.string.local_models_runtime_backend_gpu,
            R.string.local_models_runtime_backend_npu,
        ).map { stringResource(it) }
        ProviderSection(title = stringResource(R.string.local_models_runtime_compute_group)) {
            OverlayDropdownPreference(
                title = stringResource(R.string.local_models_launch_backend),
                summary = stringResource(R.string.local_models_speech_litert_parameters),
                items = labels,
                selectedIndex = backends.indexOf(record.runtimeSettings.backend).coerceAtLeast(0),
                onSelectedIndexChange = { index ->
                    backends.getOrNull(index)?.let { backend ->
                        onSettings { it.copy(backend = backend) }
                    }
                },
            )
            NexoHairlineDivider(startInset = 16.dp, endInset = 16.dp)
            LocalSpeechIdlePreference(record, onSettings)
        }
        return
    }
    if (record.format == LocalModelFormat.ONNX && ("audio" in record.inputModalities || "audio" in record.outputModalities)) {
        val threadLimit = 8
        ProviderSection(title = stringResource(R.string.local_models_runtime_compute_group)) {
            OverlayDropdownPreference(
                title = stringResource(R.string.local_models_runtime_threads),
                items = (1..threadLimit).map(Int::toString),
                selectedIndex = (record.runtimeSettings.threads - 1).coerceIn(0, threadLimit - 1),
                onSelectedIndexChange = { index ->
                    onSettings { it.copy(threads = (index + 1).coerceIn(1, threadLimit)) }
                },
            )
            if (localSpeechKind(record) != null) {
                NexoHairlineDivider(startInset = 16.dp, endInset = 16.dp)
                LocalSpeechIdlePreference(record, onSettings)
            }
        }
        return
    }
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val settings = record.runtimeSettings
    val npuTarget = NpuModelTargeting.targetOf(record.fileName)
    val npuModel = record.format == LocalModelFormat.LITERT_LM && npuTarget != null
    val npuCompatible = npuModel && NpuModelTargeting.matches(npuTarget, Build.SOC_MODEL)
    val embeddedContext = NpuModelTargeting.historyBudget(record.fileName)
    val outputBudget = (if (npuModel) settings.copy(contextWindow = embeddedContext) else settings)
        .generationOutputBudget()
    var npuError by remember(record.id) { mutableStateOf<String?>(null) }
    val threadChoices = (1..8).toList()
    val contextChoices = if (npuModel) {
        listOf(embeddedContext)
    } else {
        listOf(2_048, 4_096, 8_192, 16_384, 32_768, 65_536, 131_072)
            .let { choices -> (choices + settings.contextWindow).distinct().sorted() }
    }
    val outputChoices = listOf(256, 512, 1_024, 2_048, 4_096, 8_192)
        .let { choices -> (choices + settings.maxOutputTokens).distinct().sorted() }
    val temperatureChoices = listOf(0f, 0.2f, 0.4f, 0.6f, 0.7f, 0.8f, 1.0f, 1.2f, 1.5f)
        .let { choices -> (choices + settings.temperature).distinct().sorted() }
    val topKChoices = listOf(20, 40, 64, 96, 128)
        .let { choices -> (choices + settings.topK).distinct().sorted() }
    val topPChoices = listOf(0.7f, 0.8f, 0.9f, 0.95f, 1f)
        .let { choices -> (choices + settings.topP).distinct().sorted() }
    Column(Modifier.fillMaxWidth()) {
        ProviderSection(title = stringResource(R.string.local_models_runtime_compute_group)) {
            if (npuModel && !npuCompatible) {
                Text(
                    stringResource(R.string.local_models_npu_runtime_incompatible, npuTarget.orEmpty().uppercase()),
                    style = MiuixTheme.textStyles.footnote1,
                    color = MiuixTheme.colorScheme.error,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
                )
            }
            if (npuModel) {
                val npuState by QualcommNpuRuntimeManager.state.collectAsStateWithLifecycle()
                LaunchedEffect(record.id) { QualcommNpuRuntimeManager.initialize(context) }
                BasicComponent(
                    title = stringResource(R.string.local_models_npu_runtime_title),
                    summary = when (val state = npuState) {
                        is QualcommNpuRuntimeState.Installed -> stringResource(
                            R.string.local_models_npu_runtime_installed,
                            state.arch,
                        )
                        is QualcommNpuRuntimeState.Unsupported -> state.reason
                        QualcommNpuRuntimeState.NotInstalled -> stringResource(R.string.local_models_npu_runtime_missing)
                        QualcommNpuRuntimeState.Downloading -> stringResource(R.string.local_models_npu_runtime_downloading)
                        is QualcommNpuRuntimeState.Verifying -> stringResource(R.string.local_models_npu_runtime_verifying)
                        is QualcommNpuRuntimeState.NeedsRepair -> state.reason
                        is QualcommNpuRuntimeState.Failed -> state.reason
                    },
                    startAction = { PreferenceIcon(NexoIcons.Memory) },
                    endActions = {
                        val busy = npuState is QualcommNpuRuntimeState.Downloading ||
                            npuState is QualcommNpuRuntimeState.Verifying
                        LocalCompactAction(
                            icon = if (npuState is QualcommNpuRuntimeState.Installed) {
                                NexoIcons.Refresh
                            } else {
                                NexoIcons.Download
                            },
                            description = stringResource(
                                if (npuState is QualcommNpuRuntimeState.Installed) {
                                    R.string.local_models_npu_runtime_check
                                } else {
                                    R.string.local_models_npu_runtime_install
                                },
                            ),
                            enabled = !busy && npuState !is QualcommNpuRuntimeState.Unsupported,
                            prominent = npuState !is QualcommNpuRuntimeState.Installed,
                            height = 32.dp,
                            onClick = {
                                scope.launch {
                                    npuError = runCatching {
                                        QualcommNpuRuntimeManager.ensureInstalled(context)
                                    }.exceptionOrNull()?.message
                                }
                            },
                        )
                    },
                )
                npuError?.takeIf(String::isNotBlank)?.let { message ->
                    Text(
                        message,
                        style = MiuixTheme.textStyles.footnote1,
                        color = MiuixTheme.colorScheme.error,
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
                    )
                }
                NexoHairlineDivider(startInset = 16.dp, endInset = 16.dp)
            }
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
                title = stringResource(R.string.local_models_runtime_context),
                items = contextChoices.map(::formatCompactLocalContext),
                selectedIndex = contextChoices.indexOf(
                    if (npuModel) embeddedContext else settings.contextWindow,
                ).coerceAtLeast(0),
                onSelectedIndexChange = { index ->
                    contextChoices.getOrNull(index)?.let { ctx ->
                        if (!npuModel) onSettings { it.copy(contextWindow = ctx) }
                    }
                },
            )
            NexoHairlineDivider(startInset = 16.dp, endInset = 16.dp)
            OverlayDropdownPreference(
                title = stringResource(R.string.local_models_runtime_max_output),
                summary = if (outputBudget < settings.maxOutputTokens) {
                    stringResource(R.string.local_models_runtime_output_context_limit, outputBudget)
                } else null,
                items = outputChoices.map(Int::toString),
                selectedIndex = outputChoices.indexOf(settings.maxOutputTokens).coerceAtLeast(0),
                onSelectedIndexChange = { index ->
                    outputChoices.getOrNull(index)?.let { output ->
                        onSettings { it.copy(maxOutputTokens = output) }
                    }
                },
            )
        }
        ProviderSection(title = stringResource(R.string.local_models_runtime_sampling_group)) {
            OverlayDropdownPreference(
                title = stringResource(R.string.local_models_runtime_temperature),
                items = temperatureChoices.map(Float::toString),
                selectedIndex = temperatureChoices.indexOf(settings.temperature).coerceAtLeast(0),
                onSelectedIndexChange = { index ->
                    temperatureChoices.getOrNull(index)?.let { temperature ->
                        onSettings { it.copy(temperature = temperature) }
                    }
                },
            )
            NexoHairlineDivider(startInset = 16.dp, endInset = 16.dp)
            OverlayDropdownPreference(
                title = stringResource(R.string.local_models_runtime_top_p),
                items = topPChoices.map(Float::toString),
                selectedIndex = topPChoices.indexOf(settings.topP).coerceAtLeast(0),
                onSelectedIndexChange = { index ->
                    topPChoices.getOrNull(index)?.let { topP ->
                        onSettings { it.copy(topP = topP) }
                    }
                },
            )
            NexoHairlineDivider(startInset = 16.dp, endInset = 16.dp)
            OverlayDropdownPreference(
                title = stringResource(R.string.local_models_runtime_top_k),
                items = topKChoices.map(Int::toString),
                selectedIndex = topKChoices.indexOf(settings.topK).coerceAtLeast(0),
                onSelectedIndexChange = { index ->
                    topKChoices.getOrNull(index)?.let { topK ->
                        onSettings { it.copy(topK = topK) }
                    }
                },
            )
        }
        ProviderSection(title = stringResource(R.string.local_models_runtime_capabilities_group)) {
            SwitchPreference(
                title = stringResource(R.string.local_models_runtime_thinking),
                checked = settings.thinkingEnabled,
                onCheckedChange = { enabled ->
                    onSettings { it.copy(thinkingEnabled = enabled) }
                },
            )
            if (record.supportsVision) {
                NexoHairlineDivider(startInset = 16.dp, endInset = 16.dp)
                SwitchPreference(
                    title = stringResource(R.string.local_models_runtime_vision),
                    checked = settings.imageInputEnabled,
                    onCheckedChange = { enabled ->
                        onSettings { it.copy(imageInputEnabled = enabled) }
                    },
                )
            }
        }
    }
}
