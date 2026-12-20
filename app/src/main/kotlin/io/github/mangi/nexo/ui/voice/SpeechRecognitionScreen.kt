package io.github.mangi.nexo.ui.voice

import io.github.mangi.nexo.application.capability.ConfiguredCapabilities
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import io.github.mangi.nexo.R
import io.github.mangi.nexo.data.model.AsrProvider
import io.github.mangi.nexo.agent.voice.SpeechEndpointModels
import io.github.mangi.nexo.agent.voice.SpeechEndpointModel
import io.github.mangi.nexo.agent.voice.SpeechModelState
import io.github.mangi.nexo.agent.voice.SpeechModelStatus
import io.github.zhh_lgtm.nexo.ui.capabilities.SpeechEndpointModelsPanel
import io.github.zhh_lgtm.nexo.ui.capabilities.SpeechEndpointModelRow
import kotlinx.coroutines.launch
import io.github.mangi.nexo.ui.components.MiuixScaffoldPage
import io.github.mangi.nexo.ui.components.StatusError
import top.yukonga.miuix.kmp.basic.BasicComponent
import top.yukonga.miuix.kmp.basic.BasicComponentDefaults
import io.github.mangi.nexo.ui.components.NexoSettingsCard as Card
import io.github.mangi.nexo.ui.components.NexoSettingsSmallTitle as SmallTitle
import io.github.mangi.nexo.ui.components.NexoTextButton as TextButton
import io.github.mangi.nexo.ui.components.NexoSettingsArrowPreference as ArrowPreference
import io.github.mangi.nexo.ui.components.NexoSettingsSwitchPreference as SwitchPreference
import top.yukonga.miuix.kmp.theme.MiuixTheme

@Composable
internal fun SpeechRecognitionScreen(
    onBack: () -> Unit,
    onOpenOss: () -> Unit,
    onOpenLocalModels: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val store = remember { SpeechSettingsStore(context, scope) }
    SpeechLifecycle { store.stop() }
    val settings = store.settings
    val endpointModels by SpeechEndpointModels.states.collectAsStateWithLifecycle()
    LaunchedEffect(context) { SpeechEndpointModels.refresh(context.applicationContext) }
    val serviceListState = rememberLazyListState()
    val recognitionState by store.recognition.state.collectAsStateWithLifecycle()
    val showRecognitionStatus = recognitionState.active || recognitionState.error != null ||
        recognitionState.preview.isNotBlank() || store.recognitionTestResult != null

    MiuixScaffoldPage(
        title = stringResource(R.string.speech_recognition_title),
        onBack = onBack,
        modifier = Modifier.imePadding(),
        listState = serviceListState,
        aboveContent = {
            if (showRecognitionStatus) SpeechRecognitionTestSection(store, compact = true)
        },
    ) {
        if (!store.loaded) {
            item(key = "loading") { SpeechLoadingState(store.message) }
            return@MiuixScaffoldPage
        }
        item(key = "recognition_enabled") {
            Card(
                modifier = Modifier
                    .padding(horizontal = 16.dp)
                    .padding(bottom = 8.dp),
            ) {
                SwitchPreference(
                    title = stringResource(R.string.speech_recognition_enabled),
                    checked = settings.recognitionEnabled,
                    onCheckedChange = { store.edit(settings.copy(recognitionEnabled = it)) },
                )
            }
        }
        if (settings.recognitionEnabled) {
            item(key = "service") {
                Column {
                    SmallTitle(stringResource(R.string.speech_group_service))
                    Card(
                        modifier = Modifier
                            .padding(horizontal = 16.dp)
                            .padding(bottom = 8.dp),
                    ) {
                        ConfiguredSpeechPreference(settings, synthesis = false,
                            title = stringResource(R.string.speech_service_and_model), enabled = !store.saving, includeSetup = true) { choice ->
                            store.edit(ConfiguredCapabilities.selectSpeech(store.settings, choice))
                        }
                    }
                    SpeechNote(
                        stringResource(
                            when (settings.asr) {
                                AsrProvider.QWEN_REALTIME, AsrProvider.DOUBAO -> R.string.speech_asr_note_streaming
                                AsrProvider.QWEN_FLASH -> R.string.speech_asr_note_flash
                                AsrProvider.QWEN_FILE -> R.string.speech_asr_note_file
                                AsrProvider.LOCAL -> R.string.speech_asr_note_local
                                AsrProvider.AZURE -> R.string.speech_azure_asr_note
                                AsrProvider.BAIDU -> R.string.speech_baidu_asr_note
                                AsrProvider.IFLYTEK -> R.string.speech_iflytek_asr_note
                                AsrProvider.TENCENT -> R.string.speech_tencent_asr_note
                                AsrProvider.XIAOMI -> R.string.speech_xiaomi_asr_note
                                AsrProvider.DEEPSEEK -> R.string.speech_deepseek_asr_note
                            },
                        ),
                    )
                }
            }
            if (!showRecognitionStatus) item(key = "test") {
                SpeechRecognitionTestSection(store)
            }
            item(key = "connection") {
                SpeechConnectionSection(store, synthesis = false, onOpenLocalModels = onOpenLocalModels)
            }
            if (settings.asr in setOf(AsrProvider.QWEN_REALTIME, AsrProvider.QWEN_FLASH, AsrProvider.QWEN_FILE)) {
                item(key = "language") {
                    Card(
                        modifier = Modifier
                            .padding(horizontal = 16.dp)
                            .padding(bottom = 8.dp),
                    ) {
                        SpeechFieldColumn {
                            SpeechField(
                                label = stringResource(R.string.speech_language_hint),
                                value = settings.language,
                                onChange = { store.edit(settings.copy(language = it.trim())) },
                            )
                        }
                    }
                }
            }
            if (settings.asr == AsrProvider.QWEN_FILE) {
                item(key = "oss") {
                    Card(
                        modifier = Modifier
                            .padding(horizontal = 16.dp)
                            .padding(bottom = 8.dp),
                    ) {
                        ArrowPreference(
                            title = stringResource(R.string.speech_oss_title),
                            summary = settings.oss.bucket.ifBlank { stringResource(R.string.speech_oss_configure) },
                            onClick = onOpenOss,
                        )
                    }
                }
            }
        } else {
            item(key = "recognition_disabled_note") {
                SpeechNote(stringResource(R.string.speech_recognition_disabled_note))
            }
        }
        item(key = "endpoint_models") {
            SmallTitle("自动断句模型")
            Card(Modifier.padding(horizontal = 16.dp).padding(bottom = 8.dp)) {
                val downloading = listOf(endpointModels.vad, endpointModels.turn).any { it.status == SpeechModelStatus.DOWNLOADING }
                fun row(name: String, model: SpeechEndpointModel, state: SpeechModelState): SpeechEndpointModelRow {
                    val available = !downloading && state.status in setOf(SpeechModelStatus.MISSING, SpeechModelStatus.FAILED)
                    return SpeechEndpointModelRow(name, endpointModelLabel(state, available), if (available) {
                        { scope.launch { SpeechEndpointModels.install(context.applicationContext, model) } }
                    } else null)
                }
                SpeechEndpointModelsPanel(
                    rows = listOf(
                        row("Silero VAD", SpeechEndpointModel.SILERO_VAD, endpointModels.vad),
                        row("Smart Turn", SpeechEndpointModel.SMART_TURN, endpointModels.turn),
                    ),
                )
            }
        }
        item(key = "save") {
            SpeechSaveBlock(store, synthesis = false)
        }
    }
}

/** 使用当前草稿调用正式识别链路；进行中点击行完成，右侧可取消。 */
@Composable
private fun SpeechRecognitionTestSection(store: SpeechSettingsStore, compact: Boolean = false) {
    val state by store.recognition.state.collectAsStateWithLifecycle()
    val request = rememberSpeechPermission { store.startRecognitionTest() }
    val summary = state.error
        ?: state.preview.take(200).ifBlank { state.progress }.ifBlank { store.recognitionTestResult.orEmpty() }.ifBlank { null }

    Column {
        if (!compact) SmallTitle(stringResource(R.string.speech_test_recognition))
        Card(
            modifier = Modifier
                .padding(horizontal = 16.dp)
                .padding(bottom = 8.dp),
        ) {
            BasicComponent(
                title = stringResource(
                    if (state.active) R.string.speech_test_finish else R.string.speech_test_recognition,
                ),
                summary = summary,
                summaryColor = BasicComponentDefaults.summaryColor(
                    color = if (state.error != null) StatusError else MiuixTheme.colorScheme.onSurfaceVariantSummary,
                ),
                enabled = !store.saving,
                onClick = { if (state.active) store.recognition.finish() else request() },
                endActions = if (state.active) {
                    {
                        TextButton(
                            text = stringResource(R.string.action_cancel),
                            onClick = { store.recognition.cancel() },
                            minWidth = 0.dp,
                            minHeight = 32.dp,
                            insideMargin = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                        )
                    }
                } else null,
            )
        }
        if (!compact) SpeechNote(stringResource(R.string.speech_test_note))
    }
}

private fun endpointModelLabel(state: SpeechModelState, available: Boolean): String = when (state.status) {
    SpeechModelStatus.CHECKING -> "正在检查"
    SpeechModelStatus.MISSING -> if (available) "点按下载" else "未下载"
    SpeechModelStatus.DOWNLOADING -> "下载中"
    SpeechModelStatus.READY -> "已就绪"
    SpeechModelStatus.FAILED -> if (available) "下载失败，点按重试" else "下载失败"
}
