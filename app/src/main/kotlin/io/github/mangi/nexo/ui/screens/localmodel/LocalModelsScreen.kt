@file:OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)

package io.github.mangi.nexo.ui.screens.localmodel

import androidx.compose.foundation.layout.Column

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Storage
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.mangi.nexo.R
import io.github.mangi.nexo.agent.memory.LocalEmbeddingMemoryProvider
import io.github.mangi.nexo.agent.model.LocalEmbeddingRuntimePhase
import io.github.mangi.nexo.agent.model.LocalModelApplicationService
import io.github.mangi.nexo.agent.model.LocalModelLaunchDecision
import io.github.mangi.nexo.agent.model.LocalModelNativeCrashGuard
import io.github.mangi.nexo.agent.model.NativeCrashGuardStatus
import io.github.mangi.nexo.agent.model.localModelLaunchDecision
import io.github.mangi.nexo.agent.model.supportsBuiltInRuntime
import io.github.mangi.nexo.agent.runtime.LocalModelMetricsStore
import io.github.mangi.nexo.agent.voice.LocalSpeechKind
import io.github.mangi.nexo.agent.voice.LocalSpeechRuntimePhase
import io.github.mangi.nexo.agent.voice.localSpeechKind
import io.github.mangi.nexo.application.localmodel.LocalModelCatalogService
import io.github.mangi.nexo.application.model.NexoModelCatalog
import io.github.mangi.nexo.data.model.SpeechSettings
import io.github.mangi.nexo.data.repository.LocalModelDownloadStage
import io.github.mangi.nexo.data.repository.LocalModelFormat
import io.github.mangi.nexo.data.repository.LocalModelPerformanceMonitor
import io.github.mangi.nexo.data.repository.LocalModelPreset
import io.github.mangi.nexo.data.repository.LocalModelRecord
import io.github.mangi.nexo.data.repository.LocalModelRuntimeSettings
import io.github.mangi.nexo.data.repository.LocalModelRuntimeState
import io.github.mangi.nexo.data.repository.SpeechSettingsRepository
import io.github.mangi.nexo.ui.components.MiuixDialogActions
import io.github.mangi.nexo.ui.components.MiuixScaffoldPage
import io.github.mangi.nexo.ui.components.NexoIconButton as IconButton
import io.github.mangi.nexo.ui.components.NexoSettingsCard as Card
import io.github.mangi.nexo.ui.components.NexoSettingsSmallTitle as SmallTitle
import io.github.mangi.nexo.ui.components.NexoSettingsTabs
import io.github.mangi.nexo.ui.components.NexoWindowDialog as WindowDialog
import io.github.mangi.nexo.ui.components.PreferenceIcon
import io.github.mangi.nexo.ui.navigation.EntryBackHandler
import io.github.mangi.nexo.ui.pages.providers.ProviderSection
import io.github.zhh_lgtm.nexo.ui.providers.LocalCatalogKind as LocalModelTypeFilter
import io.github.zhh_lgtm.nexo.ui.providers.LocalModelSlotBoard
import io.github.zhh_lgtm.nexo.ui.providers.LocalModelSlotCategory
import io.github.zhh_lgtm.nexo.ui.providers.LocalModelSlotItem
import io.github.zhh_lgtm.nexo.ui.providers.LocalModelSlotState
import io.github.zhh_lgtm.nexo.ui.providers.LocalRuntimeOperations
import io.github.zhh_lgtm.nexo.ui.providers.LocalRuntimeOperations.Notice as RuntimeNotice
import io.github.zhh_lgtm.nexo.ui.providers.LocalRuntimeOperations.Operation as RuntimeOperation
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import top.yukonga.miuix.kmp.basic.BasicComponent
import top.yukonga.miuix.kmp.basic.Icon

private const val TAB_OVERVIEW = 0
private const val TAB_MODELS = 1
private const val TAB_RUNTIME = 2
private const val TAB_TOOLS = 3
private const val NOTICE_AUTO_DISMISS_MS = 3_500L

internal val LocalServicePresets = listOf(
    "Ollama" to "http://127.0.0.1:11434/v1",
    "LM Studio" to "http://127.0.0.1:1234/v1",
    "llama.cpp" to "http://127.0.0.1:8080/v1",
)

@Composable
internal fun LocalModelsScreen(
    onBack: () -> Unit,
    onOpenSpeechSynthesis: () -> Unit = {},
    onOpenLocalService: () -> Unit = {},
) {
    val context = LocalContext.current.applicationContext
    val scope = rememberCoroutineScope()
    val models by LocalModelCatalogService.models.collectAsStateWithLifecycle()
    val speechSettings by remember { SpeechSettingsRepository.settingsFlow() }
        .collectAsStateWithLifecycle(initialValue = SpeechSettings())
    val downloadFlow = LocalModelCatalogService.download
    val downloadStatus by LocalModelCatalogService.downloadStatus.collectAsStateWithLifecycle()
    val runtime by LocalModelCatalogService.runtime.collectAsStateWithLifecycle()
    val catalogSnapshot by NexoModelCatalog.snapshot.collectAsStateWithLifecycle()
    val modelService = remember { LocalModelApplicationService() }
    val speechRuntime by modelService.speechStates.collectAsStateWithLifecycle()
    val embeddingRuntime by modelService.embeddingState.collectAsStateWithLifecycle()
    var crashGuardRev by remember { mutableIntStateOf(0) }
    val crashGuardByModel by produceState<Map<String, NativeCrashGuardStatus>>(emptyMap(), models, crashGuardRev) {
        value = withContext(Dispatchers.IO) { LocalModelNativeCrashGuard.activeStatuses(context, models) }
    }
    val memoryBoundRecordId by produceState<String?>(null, models, embeddingRuntime) {
        value = withContext(Dispatchers.IO) { LocalEmbeddingMemoryProvider.resolveInstalledEmbeddingRecord(context)?.id }
    }
    val latestMetricSamples by remember(context) {
        LocalModelMetricsStore.samples(context, limit = 5)
    }.collectAsStateWithLifecycle(initialValue = emptyList())
    var tab by rememberSaveable { mutableStateOf(TAB_OVERVIEW) }
    var downloadUrl by rememberSaveable { mutableStateOf(LocalModelCatalogService.defaultDownloadUrl(context)) }
    var notice by remember { mutableStateOf<String?>(null) }
    var noticeTone by remember { mutableStateOf(LocalModelNoticeTone.INFO) }
    var noticeOffersRuntimeSettings by remember { mutableStateOf(false) }
    var modelTypeFilterIndex by rememberSaveable { mutableStateOf(0) }
    var importing by remember { mutableStateOf(false) }
    var importingMnnFolder by remember { mutableStateOf(false) }
    var bindingRecordId by rememberSaveable { mutableStateOf<String?>(null) }
    var bindingSaving by rememberSaveable { mutableStateOf(false) }
    var bindingError by remember { mutableStateOf<String?>(null) }
    var deletingRecordId by rememberSaveable { mutableStateOf<String?>(null) }
    var benchmarkingId by remember { mutableStateOf<String?>(null) }
    val runtimeOperations = remember(modelService, scope) {
        LocalRuntimeOperations(scope, LocalModelRuntimePageHost(modelService, ::localModelType))
    }
    val runtimeBusy = runtimeOperations.busy
    var selectedRuntimeId by rememberSaveable { mutableStateOf<String?>(null) }
    var selectedTextSlotId by rememberSaveable { mutableStateOf<String?>(null) }
    var selectedVisionSlotId by rememberSaveable { mutableStateOf<String?>(null) }
    var selectedAsrSlotId by rememberSaveable { mutableStateOf<String?>(null) }
    var selectedTtsSlotId by rememberSaveable { mutableStateOf<String?>(null) }
    var selectedEmbeddingSlotId by rememberSaveable { mutableStateOf<String?>(null) }
    var startAfterRecommendationDownload by rememberSaveable { mutableStateOf(false) }
    var performanceSnapshot by remember {
        mutableStateOf(LocalModelPerformanceMonitor.bestAvailableSnapshot())
    }

    LocalDevicePerformanceEffects(context = context) {
        performanceSnapshot = it
    }

    LaunchedEffect(notice, noticeTone) {
        if (notice != null && noticeTone != LocalModelNoticeTone.ERROR) {
            delay(NOTICE_AUTO_DISMISS_MS)
            notice = null
            noticeOffersRuntimeSettings = false
        }
    }

    fun noticeOf(
        message: String,
        tone: LocalModelNoticeTone,
        offersRuntimeSettings: Boolean = false,
    ) {
        notice = message
        noticeTone = tone
        noticeOffersRuntimeSettings = offersRuntimeSettings
    }

    fun startDownload(preset: LocalModelPreset, sourceUrl: String) {
        if (downloadStatus.stage in setOf(
                LocalModelDownloadStage.QUEUED,
                LocalModelDownloadStage.DOWNLOADING,
                LocalModelDownloadStage.VERIFYING,
            )
        ) {
            return
        }
        scope.launch {
            try {
                val title = preset.displayName.takeIf(String::isNotBlank) ?: when (preset.id) {
                    LocalModelPreset.Qwen3DynamicInt4.id -> context.getString(R.string.local_models_qwen3_title)
                    LocalModelPreset.Qwen3OnePointSevenB.id -> context.getString(R.string.local_models_qwen17_title)
                    LocalModelPreset.Qwen3FourB.id -> context.getString(R.string.local_models_qwen4_title)
                    LocalModelPreset.Gemma3OneBInt4.id -> context.getString(R.string.local_models_gemma3_title)
                    LocalModelPreset.Gemma4E2B.id -> context.getString(R.string.local_models_gemma4_title)
                    LocalModelPreset.Qwen25Small.id -> context.getString(R.string.local_models_qwen_title)
                    LocalModelPreset.Qwen25OnePointFiveB.id -> context.getString(R.string.local_models_qwen15_title)
                    LocalModelPreset.Qwen25ThreeB.id -> context.getString(R.string.local_models_qwen25_3b_title)
                    else -> sourceUrl.substringAfterLast('/').substringBefore('?').ifBlank { "local-model" }
                }
                LocalModelCatalogService.startDownload(context, title, sourceUrl)
                noticeOf(context.getString(R.string.local_models_download_active, title), LocalModelNoticeTone.INFO)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                startAfterRecommendationDownload = false
                noticeOf(
                    context.getString(
                        R.string.local_models_download_failed,
                        failure.message ?: failure.javaClass.simpleName,
                    ),
                    LocalModelNoticeTone.ERROR,
                )
            }
        }
    }

    fun saveRuntimeSettings(
        record: LocalModelRecord,
        transform: (LocalModelRuntimeSettings) -> LocalModelRuntimeSettings,
    ) {
        scope.launch {
            try {
                LocalModelCatalogService.updateRuntimeSettings(record.id, transform)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                noticeOf(
                    context.getString(
                        R.string.local_models_runtime_settings_failed,
                        failure.message ?: failure.javaClass.simpleName,
                    ),
                    LocalModelNoticeTone.ERROR,
                )
            }
        }
    }

    fun reportRuntime(notice: LocalRuntimeOperations.Notice): String {
        val message = when (notice) {
            RuntimeNotice.Stopped -> context.getString(R.string.local_models_runtime_stopped)
            RuntimeNotice.UnsupportedSpeech -> "请选择完整的 LiteRT-LM 或 ONNX 语音包"
            is RuntimeNotice.Attached -> context.getString(R.string.local_models_attach_success, notice.label)
            is RuntimeNotice.Started -> context.getString(R.string.local_models_runtime_started, notice.name)
            is RuntimeNotice.Registered -> context.getString(R.string.local_models_runtime_registered_only, notice.name)
            is RuntimeNotice.SpeechReady -> "已启动 ${notice.name}" +
                notice.backend?.takeIf(String::isNotBlank)?.let { " · $it" }.orEmpty()
            is RuntimeNotice.VectorReady -> "向量推理成功：${notice.dimension} 维 · ${notice.elapsedMs} ms · ${notice.backend}"
            is RuntimeNotice.Failed -> when (notice.operation) {
                RuntimeOperation.STOP -> context.getString(R.string.local_models_runtime_stop_failed, notice.detail)
                RuntimeOperation.ATTACH -> context.getString(R.string.local_models_attach_not_found, notice.detail)
                RuntimeOperation.START_SPEECH -> "语音模型绑定失败：${notice.detail}"
                RuntimeOperation.START_VECTOR -> "向量模型启动或推理失败：${notice.detail}"
                RuntimeOperation.START_TEXT -> context.getString(R.string.local_models_runtime_start_failed, notice.name, notice.detail)
                RuntimeOperation.REGISTER -> context.getString(R.string.local_models_runtime_register_failed, notice.name, notice.detail)
            }
        }
        val tone = when (notice) {
            RuntimeNotice.Stopped -> LocalModelNoticeTone.INFO
            is RuntimeNotice.Failed, RuntimeNotice.UnsupportedSpeech -> LocalModelNoticeTone.ERROR
            else -> LocalModelNoticeTone.SUCCESS
        }
        noticeOf(
            message,
            tone,
            notice is RuntimeNotice.Failed && notice.operation in setOf(RuntimeOperation.START_TEXT, RuntimeOperation.REGISTER),
        )
        return message
    }

    fun stopRecord(record: LocalModelRecord) = runtimeOperations.stop(record, ::reportRuntime)

    fun attachExternally(record: LocalModelRecord, onFinished: (String, Boolean) -> Unit) =
        runtimeOperations.attach(record, ::reportRuntime, onFinished)

    fun startRecord(record: LocalModelRecord, automatic: Boolean = false) = runtimeOperations.start(
        record,
        automatic,
        { selectedRuntimeId = it },
        ::reportRuntime,
        openBinding = {
            bindingError = it
            bindingRecordId = record.id
        },
    )

    fun registerRecord(record: LocalModelRecord) =
        runtimeOperations.register(record, { selectedRuntimeId = it }, ::reportRuntime)

    fun setPrimaryRecord(record: LocalModelRecord) {
        scope.launch {
            try {
                modelService.setAsPrimary(record)
                LocalModelCatalogService.refresh()
                noticeOf("已将 ${record.displayName} 设为当前主力模型", LocalModelNoticeTone.SUCCESS)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                noticeOf(
                    "设为主力失败：${failure.message ?: failure.javaClass.simpleName}",
                    LocalModelNoticeTone.ERROR,
                )
            }
        }
    }

    suspend fun finishImport(record: LocalModelRecord) {
        LocalModelCatalogService.refresh()
        selectedRuntimeId = record.id
        when (localModelLaunchDecision(
            startAfterDownload = false,
            format = record.format,
            settings = record.runtimeSettings,
            supportsChat = localModelType(record) in setOf(LocalModelTypeFilter.TEXT, LocalModelTypeFilter.VISION),
        )) {
            LocalModelLaunchDecision.START -> startRecord(record, automatic = true)
            LocalModelLaunchDecision.REGISTER_ONLY -> registerRecord(record)
            LocalModelLaunchDecision.NONE -> noticeOf(
                context.getString(R.string.local_models_import_success, record.displayName),
                LocalModelNoticeTone.SUCCESS,
            )
        }
    }

    fun benchmark(record: LocalModelRecord) {
        if (record.boundProviderId == null || record.boundModelSelectionId == null) {
            bindingRecordId = record.id
            bindingError = context.getString(R.string.local_models_benchmark_bind_first)
            return
        }
        if (benchmarkingId != null) return
        benchmarkingId = record.id
        scope.launch {
            try {
                modelService.benchmark(record)
                noticeOf(context.getString(R.string.local_models_benchmark_success), LocalModelNoticeTone.SUCCESS)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                noticeOf(
                    context.getString(
                        R.string.local_models_benchmark_failed,
                        failure.message ?: failure.javaClass.simpleName,
                    ),
                    LocalModelNoticeTone.ERROR,
                )
            } finally {
                benchmarkingId = null
            }
        }
    }

    LaunchedEffect(Unit) {
        modelService.refreshCatalog(context)
    }
    LaunchedEffect(models, runtime.recordId) {
        val current = selectedRuntimeId
        if (current == null || models.none { it.id == current }) {
            selectedRuntimeId = runtime.recordId?.takeIf { id -> models.any { it.id == id } }
                ?: models.firstOrNull { it.sourceUrl == LocalModelPreset.Qwen3DynamicInt4.url }?.id
                ?: models.firstOrNull { it.format.supportsBuiltInRuntime() }?.id
                ?: models.firstOrNull()?.id
        }
    }
    LaunchedEffect(downloadStatus.stage, downloadStatus.id) {
        when (downloadStatus.stage) {
            LocalModelDownloadStage.COMPLETED -> {
                LocalModelCatalogService.refresh()
                val completed = LocalModelCatalogService.models.value.firstOrNull { it.id == downloadStatus.id }
                if (completed == null) {
                    noticeOf(context.getString(R.string.local_models_download_complete), LocalModelNoticeTone.SUCCESS)
                } else {
                    selectedRuntimeId = completed.id
                    if (startAfterRecommendationDownload && localSpeechKind(completed) != null) {
                        startRecord(completed)
                    } else when (localModelLaunchDecision(
                        startAfterDownload = startAfterRecommendationDownload,
                        format = completed.format,
                        settings = completed.runtimeSettings,
                        supportsChat = localModelType(completed) in setOf(
                            LocalModelTypeFilter.TEXT,
                            LocalModelTypeFilter.VISION,
                        ),
                    )) {
                        LocalModelLaunchDecision.START -> startRecord(completed)
                        LocalModelLaunchDecision.REGISTER_ONLY -> registerRecord(completed)
                        LocalModelLaunchDecision.NONE -> noticeOf(
                            context.getString(R.string.local_models_download_complete),
                            LocalModelNoticeTone.SUCCESS,
                        )
                    }
                }
                startAfterRecommendationDownload = false
            }
            LocalModelDownloadStage.FAILED -> noticeOf(
                context.getString(R.string.local_models_download_failed, downloadStatus.message.orEmpty()),
                LocalModelNoticeTone.ERROR,
            ).also { startAfterRecommendationDownload = false }
            LocalModelDownloadStage.CANCELLED -> noticeOf(
                context.getString(R.string.local_models_download_cancelled),
                LocalModelNoticeTone.INFO,
            ).also { startAfterRecommendationDownload = false }
            LocalModelDownloadStage.QUEUED,
            LocalModelDownloadStage.DOWNLOADING,
            -> Unit
            LocalModelDownloadStage.VERIFYING -> noticeOf(
                context.getString(R.string.local_models_download_verifying),
                LocalModelNoticeTone.INFO,
            )
            null -> Unit
        }
    }

    val bindingRecord = bindingRecordId?.let { id -> models.firstOrNull { it.id == id } }
    fun closeBinding() {
        if (!bindingSaving) {
            bindingRecordId = null
            bindingError = null
        }
    }
    EntryBackHandler(enabled = bindingRecord != null, onBack = ::closeBinding)
    if (bindingRecord != null) {
        LocalModelBindingScreen(
            record = bindingRecord,
            snapshot = performanceSnapshot,
            saving = bindingSaving,
            autoAttaching = runtimeOperations.attachingId == bindingRecord.id,
            serverError = bindingError,
            onBack = ::closeBinding,
            onAutoAttach = {
                bindingError = null
                attachExternally(bindingRecord) { message, success ->
                    if (success) bindingRecordId = null else bindingError = message
                }
            },
            onConfirm = { endpoint, serverModelId, contextWindow, tools, vision ->
                if (!bindingSaving) {
                    bindingSaving = true
                    bindingError = null
                    scope.launch {
                        try {
                            LocalModelCatalogService.bindToProvider(
                                recordId = bindingRecord.id,
                                endpoint = endpoint,
                                serverModelId = serverModelId,
                                contextWindow = contextWindow,
                                supportsTools = tools,
                                supportsVision = vision,
                            )
                            bindingRecordId = null
                            noticeOf(context.getString(R.string.local_models_bind_success), LocalModelNoticeTone.SUCCESS)
                            LocalModelCatalogService.refresh()
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (failure: Exception) {
                            bindingError = failure.message ?: context.getString(R.string.local_models_bind_failed)
                        } finally {
                            bindingSaving = false
                        }
                    }
                }
            },
        )
        return
    }

    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri == null || importing || importingMnnFolder) return@rememberLauncherForActivityResult
        importing = true
        scope.launch {
            try {
                val record = withContext(Dispatchers.IO) { LocalModelCatalogService.importUri(context, uri) }
                finishImport(record)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                noticeOf(
                    context.getString(
                        R.string.local_models_import_failed,
                        failure.message ?: failure.javaClass.simpleName,
                    ),
                    LocalModelNoticeTone.ERROR,
                )
            } finally {
                importing = false
            }
        }
    }

    val mnnFolderPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri == null || importingMnnFolder || importing) return@rememberLauncherForActivityResult
        importingMnnFolder = true
        scope.launch {
            try {
                val record = withContext(Dispatchers.IO) { LocalModelCatalogService.importMnnTreeUri(context, uri) }
                finishImport(record)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                noticeOf(
                    context.getString(
                        R.string.local_models_import_failed,
                        failure.message ?: failure.javaClass.simpleName,
                    ),
                    LocalModelNoticeTone.ERROR,
                )
            } finally {
                importingMnnFolder = false
            }
        }
    }

    val activeDownload = downloadStatus.stage in setOf(
        LocalModelDownloadStage.QUEUED,
        LocalModelDownloadStage.DOWNLOADING,
        LocalModelDownloadStage.VERIFYING,
    )
    val activeDownloadPresetId = if (activeDownload) {
        LocalModelCatalogService.presetFor(downloadStatus.sourceUrl.orEmpty())?.id
    } else {
        null
    }
    val installedPresetRecords = remember(models) {
        models.mapNotNull { record ->
            LocalModelCatalogService.presetForRecord(record)?.let { preset -> preset.id to record }
        }.toMap()
    }
    val runtimeRecord = models.firstOrNull { it.id == selectedRuntimeId }
    val runtimeRunning = runtime.state in setOf(
        LocalModelRuntimeState.STARTING,
        LocalModelRuntimeState.READY,
        LocalModelRuntimeState.GENERATING,
    )
    val parameterModels = models.filter {
        localModelType(it) in setOf(LocalModelTypeFilter.TEXT, LocalModelTypeFilter.VISION) ||
            it.format == LocalModelFormat.ONNX && ("audio" in it.inputModalities || "audio" in it.outputModalities)
    }
    val runtimeParameterRecord = (parameterModels + models.filter { localModelType(it) == LocalModelTypeFilter.EMBEDDING })
        .firstOrNull { it.id == selectedRuntimeId }
        ?: parameterModels.firstOrNull { it.id == runtime.recordId }
    val overviewRecord = runtimeRecord
        ?: models.firstOrNull { candidate ->
            val kind = localSpeechKind(candidate) ?: return@firstOrNull false
            speechRuntime[kind]?.recordId == candidate.id &&
                speechRuntime[kind]?.phase in setOf(
                    LocalSpeechRuntimePhase.STARTING,
                    LocalSpeechRuntimePhase.READY,
                    LocalSpeechRuntimePhase.STOPPING,
                    LocalSpeechRuntimePhase.FAILED,
                )
        }
        ?: models.firstOrNull { it.id == runtime.recordId }
        ?: models.firstOrNull { it.sourceUrl == LocalModelPreset.Qwen3DynamicInt4.url }
        ?: models.firstOrNull {
            localModelType(it) in setOf(LocalModelTypeFilter.TEXT, LocalModelTypeFilter.VISION)
        }
        ?: models.firstOrNull()

    val overviewListState = rememberLazyListState()
    val modelsListState = rememberLazyListState()
    val runtimeListState = rememberLazyListState()
    val toolListState = rememberLazyListState()
    MiuixScaffoldPage(
        listState = listOf(overviewListState, modelsListState, runtimeListState, toolListState)[tab],
        aboveContent = {
            NexoSettingsTabs(
                listOf(
                    stringResource(R.string.local_models_tab_overview),
                    stringResource(R.string.local_models_tab_models),
                    stringResource(R.string.local_models_tab_runtime),
                    "工具",
                ),
                tab,
                { tab = it },
            )
        },
        title = stringResource(R.string.local_models_title),
        onBack = onBack,
        actions = {
            IconButton(onClick = { scope.launch { LocalModelCatalogService.refresh() } }) {
                Icon(Icons.Rounded.Refresh, stringResource(R.string.local_models_refresh))
            }
        },
    ) {
        notice?.let { message ->
            item(key = "local_model_notice") {
                LocalModelNotice(
                    message = message,
                    tone = noticeTone,
                    actionLabel = if (noticeOffersRuntimeSettings) {
                        stringResource(R.string.local_models_adjust_runtime)
                    } else {
                        null
                    },
                    onAction = if (noticeOffersRuntimeSettings) {
                        { tab = TAB_RUNTIME }
                    } else {
                        null
                    },
                    onDismiss = {
                        notice = null
                        noticeOffersRuntimeSettings = false
                    },
                )
            }
        }
        when (tab) {
            TAB_OVERVIEW -> {
                overviewRecord?.let { rec ->
                    crashGuardByModel[rec.id]?.takeIf { it.hasActiveProtection }?.let { guard ->
                        item(key = "local_model_overview_crash_guard") {
                            LocalModelCrashGuardWarningBanner(
                                status = guard,
                                modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
                                onResetGuard = {
                                    scope.launch {
                                        withContext(Dispatchers.IO) {
                                            LocalModelNativeCrashGuard.resetCrashGuard(context, rec.id, rec.sha256)
                                        }
                                        crashGuardRev++
                                        noticeOf("已解除 ${rec.displayName} 的崩溃保护，可重新尝试启动", LocalModelNoticeTone.SUCCESS)
                                    }
                                },
                            )
                        }
                    }
                }
                item(key = "local_model_launch") {
                    val latestMetric = overviewRecord?.let { rec ->
                        latestMetricSamples.firstOrNull { it.metrics.modelId == rec.id }?.metrics
                    } ?: latestMetricSamples.firstOrNull()?.metrics
                    LocalModelLaunchCard(
                        models = models,
                        record = overviewRecord,
                        runtime = runtime,
                        speechRuntime = overviewRecord?.let { localSpeechKind(it) }?.let(speechRuntime::get),
                        snapshot = performanceSnapshot,
                        latestMetric = latestMetric,
                        downloadActive = activeDownload,
                        busy = runtimeBusy,
                        onSelectModel = { selectedRuntimeId = it.id },
                        onBackend = { target, backend ->
                            saveRuntimeSettings(target) { it.copy(backend = backend) }
                        },
                        onStart = ::startRecord,
                        onStop = ::stopRecord,
                        onCancelDownload = { LocalModelCatalogService.cancelDownload(context) },
                        onDownloadAndStart = {
                            if (!activeDownload) {
                                startAfterRecommendationDownload = true
                                startDownload(LocalModelPreset.Qwen3DynamicInt4, LocalModelPreset.Qwen3DynamicInt4.url)
                            }
                        },
                    )
                }
                item(key = "local_model_slot_board") {
                    fun slotItem(record: LocalModelRecord): LocalModelSlotItem {
                        val speechKind = localSpeechKind(record)
                        val isEmbedding = "embedding" in record.outputModalities
                        val running = when {
                            speechKind != null -> speechRuntime[speechKind]?.recordId == record.id &&
                                speechRuntime[speechKind]?.phase == LocalSpeechRuntimePhase.READY
                            isEmbedding -> embeddingRuntime.recordId == record.id &&
                                embeddingRuntime.phase in setOf(LocalEmbeddingRuntimePhase.READY, LocalEmbeddingRuntimePhase.GENERATING)
                            else -> runtime.recordId == record.id &&
                                runtime.state in setOf(LocalModelRuntimeState.READY, LocalModelRuntimeState.GENERATING)
                        }
                        val starting = when {
                            speechKind != null -> speechRuntime[speechKind]?.recordId == record.id &&
                                speechRuntime[speechKind]?.phase in setOf(LocalSpeechRuntimePhase.STARTING, LocalSpeechRuntimePhase.STOPPING)
                            isEmbedding -> embeddingRuntime.recordId == record.id &&
                                embeddingRuntime.phase in setOf(LocalEmbeddingRuntimePhase.STARTING, LocalEmbeddingRuntimePhase.STOPPING)
                            else -> runtime.recordId == record.id && runtime.state == LocalModelRuntimeState.STARTING
                        }
                        val failed = when {
                            speechKind != null -> speechRuntime[speechKind]?.recordId == record.id &&
                                speechRuntime[speechKind]?.phase == LocalSpeechRuntimePhase.FAILED
                            isEmbedding -> embeddingRuntime.recordId == record.id &&
                                embeddingRuntime.phase == LocalEmbeddingRuntimePhase.FAILED
                            else -> runtime.recordId == record.id && runtime.state == LocalModelRuntimeState.FAILED
                        }
                        return LocalModelSlotItem(
                            id = record.id,
                            name = record.displayName,
                            detail = formatLocalModelMeta(record.displayName, record.format, record.sizeBytes),
                            running = running,
                            starting = starting,
                            failed = failed,
                        )
                    }
                    val visionRecords = models.filter { localModelMatchesType(it, LocalModelTypeFilter.VISION) }
                    val textRecords = models.filter {
                        localModelMatchesType(it, LocalModelTypeFilter.TEXT) && !localModelMatchesType(it, LocalModelTypeFilter.VISION)
                    }
                    val asrRecords = models.filter { localSpeechKind(it) == LocalSpeechKind.ASR }
                    val ttsRecords = models.filter { localSpeechKind(it) == LocalSpeechKind.TTS }
                    val embeddingRecords = models.filter { "embedding" in it.outputModalities }
                    val slots = listOf(
                        LocalModelSlotState(
                            category = LocalModelSlotCategory.TEXT,
                            title = "文本对话",
                            subtitle = "未安装",
                            items = textRecords.map(::slotItem),
                            selectedId = selectedTextSlotId,
                            busy = runtimeBusy,
                        ),
                        LocalModelSlotState(
                            category = LocalModelSlotCategory.VISION,
                            title = "视觉理解",
                            subtitle = "未安装",
                            items = visionRecords.map(::slotItem),
                            selectedId = selectedVisionSlotId,
                            busy = runtimeBusy,
                        ),
                        LocalModelSlotState(
                            category = LocalModelSlotCategory.ASR,
                            title = "语音识别",
                            subtitle = "未安装",
                            items = asrRecords.map(::slotItem),
                            selectedId = selectedAsrSlotId,
                            busy = runtimeBusy,
                        ),
                        LocalModelSlotState(
                            category = LocalModelSlotCategory.TTS,
                            title = "语音合成",
                            subtitle = "未安装",
                            items = ttsRecords.map(::slotItem),
                            selectedId = selectedTtsSlotId,
                            busy = runtimeBusy,
                        ),
                        LocalModelSlotState(
                            category = LocalModelSlotCategory.EMBEDDING,
                            title = "向量检索",
                            subtitle = "未安装",
                            items = embeddingRecords.map(::slotItem),
                            selectedId = selectedEmbeddingSlotId,
                            busy = runtimeBusy,
                        ),
                    )
                    ProviderSection(title = "模型能力") {
                        LocalModelSlotBoard(
                            slots = slots,
                            slotIcon = { slot -> LocalModelSlotIcon(slot) },
                            onSelect = { category, id ->
                                when (category) {
                                    LocalModelSlotCategory.TEXT -> selectedTextSlotId = id
                                    LocalModelSlotCategory.VISION -> selectedVisionSlotId = id
                                    LocalModelSlotCategory.ASR -> selectedAsrSlotId = id
                                    LocalModelSlotCategory.TTS -> selectedTtsSlotId = id
                                    LocalModelSlotCategory.EMBEDDING -> selectedEmbeddingSlotId = id
                                }
                            },
                            onToggleStartStop = { _, id, isRunning ->
                                val target = models.firstOrNull { it.id == id } ?: return@LocalModelSlotBoard
                                if (isRunning) stopRecord(target) else startRecord(target)
                            },
                            onBrowseCatalog = { category ->
                                modelTypeFilterIndex = when (category) {
                                    LocalModelSlotCategory.TEXT -> LocalModelTypeFilter.TEXT.ordinal
                                    LocalModelSlotCategory.VISION -> LocalModelTypeFilter.VISION.ordinal
                                    LocalModelSlotCategory.ASR -> LocalModelTypeFilter.ASR.ordinal
                                    LocalModelSlotCategory.TTS -> LocalModelTypeFilter.TTS.ordinal
                                    LocalModelSlotCategory.EMBEDDING -> LocalModelTypeFilter.EMBEDDING.ordinal
                                }
                                tab = TAB_MODELS
                            },
                        )
                    }
                }
            }
            TAB_MODELS -> {
                val modelTypeFilter = LocalModelTypeFilter.entries[modelTypeFilterIndex]
                val visibleModels = models.filter { localModelMatchesType(it, modelTypeFilter) }
                item(key = "model_library_filter") {
                    LocalModelTypeFilterBar(
                        selectedType = modelTypeFilter,
                        onSelectType = { modelTypeFilterIndex = it.ordinal },
                    )
                }
                item(key = "model_library_catalog") {
                    LocalPremiumModelsCard(
                        downloadInProgress = activeDownload,
                        activeDownloadPresetId = activeDownloadPresetId,
                        installedRecords = installedPresetRecords,
                        busy = runtimeBusy,
                        typeFilter = modelTypeFilter,
                        presets = LocalModelPreset.featured,
                        snapshot = performanceSnapshot,
                        onDownload = { preset -> startDownload(preset, preset.url) },
                        onStart = ::startRecord,
                    )
                }
                if (downloadStatus.stage != null) {
                    item(key = "local_model_download_progress") {
                        val download by downloadFlow.collectAsStateWithLifecycle()
                        LocalModelDownloadCard(
                            download = download,
                            onCancel = { LocalModelCatalogService.cancelDownload(context) },
                            onDismiss = { LocalModelCatalogService.clearFinishedDownload(context) },
                            onRetry = {
                                downloadStatus.sourceUrl?.let { sourceUrl ->
                                    val preset = LocalModelCatalogService.presetFor(sourceUrl)
                                        ?: LocalModelPreset.Qwen3DynamicInt4.copy(
                                            id = "custom-download",
                                            url = sourceUrl,
                                            expectedSizeBytes = null,
                                            expectedSha256 = null,
                                            license = "by-source",
                                            inputModalities = listOf("text"),
                                            outputModalities = listOf("text"),
                                        )
                                    startDownload(preset, sourceUrl)
                                }
                            },
                        )
                    }
                }
                item(key = "installed_header") {
                    SmallTitle(stringResource(R.string.local_models_models_installed_title) + " · " + visibleModels.size)
                }
                if (visibleModels.isEmpty()) {
                    item(key = "local_models_empty") {
                        Card(Modifier.padding(horizontal = 16.dp, vertical = 4.dp)) {
                            BasicComponent(
                                title = stringResource(R.string.local_models_empty),
                                summary = stringResource(R.string.local_models_empty_summary),
                                startAction = { PreferenceIcon(Icons.Rounded.Storage) },
                            )
                        }
                    }
                }
                visibleModels.forEach { record ->
                    item(key = record.id) {
                        val isPrimaryModel = record.boundProviderId != null &&
                            record.boundModelSelectionId != null &&
                            catalogSnapshot.primaryChat?.providerId == record.boundProviderId &&
                            catalogSnapshot.primaryChat?.modelId == record.boundModelSelectionId
                        LocalModelRecordCard(
                            record = record,
                            running = runtime.recordId == record.id && runtimeRunning,
                            runtimeFailed = runtime.recordId == record.id && runtime.state == LocalModelRuntimeState.FAILED,
                            embeddingSnapshot = embeddingRuntime.takeIf { it.recordId == record.id },
                            crashGuard = crashGuardByModel[record.id],
                            speechBound = when (localModelType(record)) {
                                LocalModelTypeFilter.TTS -> speechSettings.localTtsModelId == record.id
                                LocalModelTypeFilter.ASR -> speechSettings.localAsrModelId == record.id
                                else -> false
                            },
                            speechRuntime = when (localModelType(record)) {
                                LocalModelTypeFilter.TTS -> speechRuntime[LocalSpeechKind.TTS]
                                LocalModelTypeFilter.ASR -> speechRuntime[LocalSpeechKind.ASR]
                                else -> null
                            },
                            busy = runtimeBusy && selectedRuntimeId == record.id,
                            benchmarking = benchmarkingId != null,
                            isPrimary = isPrimaryModel,
                            onSetPrimary = { setPrimaryRecord(record) },
                            onStart = { startRecord(record) },
                            onStop = { stopRecord(record) },
                            onResetCrashGuard = {
                                scope.launch {
                                    withContext(Dispatchers.IO) {
                                        LocalModelNativeCrashGuard.resetCrashGuard(context, record.id, record.sha256)
                                    }
                                    crashGuardRev++
                                    noticeOf("已解除 ${record.displayName} 的崩溃保护，可重新尝试启动", LocalModelNoticeTone.SUCCESS)
                                }
                            },
                            onBenchmark = { benchmark(record) },
                            onDelete = { deletingRecordId = record.id },
                        )
                    }
                }
                item(key = "local_model_add_models") {
                    LocalAddModelsSection(
                        importing = importing,
                        importingMnnFolder = importingMnnFolder,
                        onImport = { picker.launch(arrayOf("*/*")) },
                        onImportMnnFolder = { mnnFolderPicker.launch(null) },
                    )
                }
                item(key = "source_custom") {
                    LocalCustomSourceCard(
                        downloadUrl = downloadUrl,
                        onUrlChange = { downloadUrl = it.take(4_000) },
                        activeDownload = activeDownload,
                        onRestoreRecommended = {
                            downloadUrl = LocalModelPreset.Qwen3DynamicInt4.url
                            LocalModelCatalogService.setDefaultDownloadUrl(context, downloadUrl)
                        },
                        onSaveAddress = {
                            runCatching { LocalModelCatalogService.validateDownloadUrl(downloadUrl) }
                                .onSuccess { normalized ->
                                    downloadUrl = normalized
                                    LocalModelCatalogService.setDefaultDownloadUrl(context, normalized)
                                    noticeOf(context.getString(R.string.local_models_address_saved), LocalModelNoticeTone.SUCCESS)
                                }
                                .onFailure { failure ->
                                    noticeOf(
                                        failure.message ?: context.getString(R.string.local_models_address_invalid),
                                        LocalModelNoticeTone.ERROR,
                                    )
                                }
                        },
                        onDownload = {
                            val preset = LocalModelCatalogService.presetFor(downloadUrl)
                                ?: LocalModelPreset.Qwen3DynamicInt4.copy(
                                    id = "custom-download",
                                    url = downloadUrl,
                                    expectedSizeBytes = null,
                                    expectedSha256 = null,
                                    license = "by-source",
                                    inputModalities = listOf("text"),
                                    outputModalities = listOf("text"),
                                )
                            startDownload(preset, downloadUrl)
                        },
                    )
                }
            }
            TAB_TOOLS -> {
                val records = parameterModels.filter { it.supportsTools && it.format.supportsBuiltInRuntime() &&
                    it.runtime.name.startsWith("BUILT_IN_") && localSpeechKind(it) == null }
                if (records.isEmpty()) {
                    item(key = "tools_empty") {
                        Card(Modifier.padding(horizontal = 16.dp, vertical = 6.dp)) {
                            BasicComponent(title = "还没有可用模型", summary = "连接支持工具的内置本地模型后，可在这里单独设置。")
                        }
                    }
                }
                records.forEach { record ->
                    item(key = "tools_${record.id}") {
                        Column {
                            SmallTitle(record.displayName)
                            Card(Modifier.padding(horizontal = 16.dp, vertical = 4.dp)) {
                                io.github.mangi.nexo.ui.components.NexoSettingsSwitchPreference(
                                    checked = record.runtimeSettings.lightweightChatTools,
                                    onCheckedChange = { on -> saveRuntimeSettings(record) { it.copy(lightweightChatTools = on) } },
                                    title = "普通会话使用轻量工具",
                                    summary = if (record.runtimeSettings.lightweightChatTools)
                                        "优先提供点名工具和当前任务需要的工具" else "提供全部获准工具，可能占用更多上下文",
                                )
                            }
                        }
                    }
                }
            }
            TAB_RUNTIME -> {
                item(key = "advanced_runtime_header") {
                    SmallTitle(stringResource(R.string.local_models_section_runtime))
                }
                item(key = "runtime_model") {
                    LocalRuntimeModelSelectorCard(
                        models = parameterModels,
                        record = runtimeParameterRecord,
                        onSelect = { selectedRuntimeId = it.id },
                    )
                }
                runtimeParameterRecord?.let { record ->
                    item(key = "runtime_parameters") {
                        if (localModelType(record) == LocalModelTypeFilter.EMBEDDING) {
                            LocalEmbeddingRuntimeSettingsCard(
                                record = record,
                                memoryBindingReady = memoryBoundRecordId != null,
                                memoryBoundRecordId = memoryBoundRecordId,
                                onSettings = { transform -> saveRuntimeSettings(record, transform) },
                            )
                        } else {
                            LocalRuntimeParametersCard(
                                record = record,
                                onSettings = { transform -> saveRuntimeSettings(record, transform) },
                            )
                        }
                    }
                    if (localModelType(record) != LocalModelTypeFilter.EMBEDDING && localSpeechKind(record) == null) {
                        item(key = "runtime_policy") {
                            LocalRuntimePolicyCard(
                                record = record,
                                snapshot = performanceSnapshot,
                                onSettings = { transform -> saveRuntimeSettings(record, transform) },
                            )
                        }
                    }
                }
            }
        }
        item(key = "local_model_bottom_space") { Spacer(Modifier.height(16.dp)) }
    }

    deletingRecordId?.let { id -> models.firstOrNull { it.id == id } }?.let { record ->
        WindowDialog(
            show = true,
            title = stringResource(R.string.local_models_delete_title),
            summary = stringResource(R.string.local_models_delete_body, record.displayName),
            onDismissRequest = { deletingRecordId = null },
        ) {
            MiuixDialogActions(
                confirmText = stringResource(R.string.local_models_delete),
                destructive = true,
                onCancel = { deletingRecordId = null },
                onConfirm = {
                    deletingRecordId = null
                    scope.launch {
                        try {
                            modelService.delete(context, record)
                            noticeOf(context.getString(R.string.local_models_delete_success), LocalModelNoticeTone.SUCCESS)
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (failure: Exception) {
                            noticeOf(
                                failure.message ?: context.getString(R.string.local_models_delete_failed),
                                LocalModelNoticeTone.ERROR,
                            )
                        }
                    }
                },
            )
        }
    }
}

internal suspend fun discoverAndBindLocalService(
    record: LocalModelRecord,
    contextWindow: Int,
): String {
    var lastFailure: Exception? = null
    for ((label, endpoint) in LocalServicePresets) {
        try {
            val discovery = LocalModelPerformanceMonitor.discoverModels(endpoint)
            if (discovery.modelIds.isEmpty()) continue
            val serverModelId = chooseLocalServerModelId(discovery.modelIds, record.displayName)
            LocalModelCatalogService.bindToProvider(
                recordId = record.id,
                endpoint = endpoint,
                serverModelId = serverModelId,
                contextWindow = contextWindow,
                supportsTools = record.supportsTools,
                supportsVision = record.supportsVision,
            )
            return "$label · $serverModelId"
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            lastFailure = failure
        }
    }
    throw lastFailure ?: IllegalStateException("local service unavailable")
}

internal fun chooseLocalServerModelId(modelIds: List<String>, displayName: String): String {
    if (modelIds.isEmpty()) return ""
    val tokens = displayName.lowercase()
        .split(Regex("[^a-z0-9]+"))
        .filter { it.length >= 3 }
    val scores = modelIds.associateWith { id ->
        val lower = id.lowercase()
        tokens.count { token -> lower.contains(token) }
    }
    val best = scores.maxByOrNull { it.value }
    return if (best != null && best.value > 0) best.key else modelIds.first()
}
