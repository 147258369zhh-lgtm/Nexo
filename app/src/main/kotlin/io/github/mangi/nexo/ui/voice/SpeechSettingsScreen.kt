package io.github.mangi.nexo.ui.voice

import io.github.mangi.nexo.application.capability.ConfiguredCapabilities
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.runtime.Composable
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import io.github.mangi.nexo.R
import io.github.mangi.nexo.agent.voice.appSpeechSettingsEditor
import io.github.mangi.nexo.data.model.SpeechSettings
import io.github.mangi.nexo.data.model.TtsProvider
import io.github.mangi.nexo.data.model.supportsLiveRecognition
import io.github.mangi.nexo.data.repository.SpeechSettingsRepository
import io.github.mangi.nexo.ui.components.MiuixScaffoldPage
import io.github.mangi.nexo.ui.components.NexoSettingsArrowPreference as ArrowPreference
import io.github.mangi.nexo.ui.components.NexoSettingsCard as Card
import io.github.mangi.nexo.ui.components.NexoSettingsDropdownPreference as DropdownPreference
import io.github.mangi.nexo.ui.components.NexoSettingsSmallTitle as SmallTitle
import io.github.mangi.nexo.ui.components.NexoSettingsSwitchPreference as SwitchPreference
import io.github.mangi.nexo.ui.navigation.AppRoute
import io.github.zhh_lgtm.nexo.ui.foundation.LocalNexoThemeTokens
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

@Composable
internal fun SpeechSettingsScreen(onBack: () -> Unit, onNavigate: (AppRoute) -> Unit) {
    val content = rememberSpeechSettingsContent(onNavigate)
    MiuixScaffoldPage(title = stringResource(R.string.speech_settings_title), onBack = onBack, content = content)
}

@Composable
internal fun rememberSpeechSettingsContent(
    onNavigate: (AppRoute) -> Unit,
    showCredentials: Boolean = true,
): LazyListScope.() -> Unit {
    val scope = rememberCoroutineScope()
    val pageHorizontal = LocalNexoThemeTokens.current.spacing.pageHorizontal
    val settings by remember { SpeechSettingsRepository.settingsFlow() }.collectAsStateWithLifecycle(initialValue = null)
    val context = LocalContext.current.applicationContext
    val editor = remember(context) { appSpeechSettingsEditor(context) }
    val asrStatus by rememberSpeechReadiness(settings, pageEditor = editor)
    val ttsStatus by rememberSpeechReadiness(settings, synthesis = true, pageEditor = editor)
    var failure by remember { mutableStateOf<String?>(null) }
    val update: ((SpeechSettings) -> SpeechSettings) -> Unit = { transform ->
        scope.launch {
            try {
                editor.update(transform)
                failure = null
            } catch (error: Exception) {
                if (error is CancellationException) throw error
                failure = "语音设置保存失败，请重试"
            }
        }
    }
    return content@{
        val current = settings
        if (current == null) {
            item(key = "loading") { SpeechLoadingState(failure = null) }
            return@content
        }
        if (showCredentials) item(key = "voice_credentials") {
            Card(Modifier.padding(horizontal = pageHorizontal).padding(bottom = 8.dp)) {
                ArrowPreference(
                    title = "服务账户与凭据",
                    onClick = { onNavigate(AppRoute.ServiceConnections()) },
                )
            }
        }
        item(key = "recognition") {
            SmallTitle("说话转文字")
            Card(Modifier.padding(horizontal = pageHorizontal).padding(bottom = 8.dp)) {
                SwitchPreference(title = "启用语音识别",
                    checked = current.recognitionEnabled, onCheckedChange = { value -> update { it.copy(recognitionEnabled = value) } })
                ConfiguredSpeechPreference(current, synthesis = false, title = "识别服务", summary = asrStatus.label) { choice ->
                    update { ConfiguredCapabilities.selectSpeech(it, choice) }
                }
                SwitchPreference(title = "整理识别结果",
                    checked = current.refineTranscript, enabled = current.recognitionEnabled,
                    onCheckedChange = { value -> update { it.copy(refineTranscript = value) } })
                ArrowPreference(title = "识别试录与模型",
                    onClick = { onNavigate(AppRoute.SpeechRecognition) })
            }
        }
        item(key = "synthesis") {
            SmallTitle("回答读出来")
            Card(Modifier.padding(horizontal = pageHorizontal).padding(bottom = 8.dp)) {
                ConfiguredSpeechPreference(current, synthesis = true, title = "朗读服务", summary = ttsStatus.label) { choice ->
                    update { ConfiguredCapabilities.selectSpeech(it, choice) }
                }
                SwitchPreference(title = "自动朗读聊天回答", checked = current.chatAutoSpeak,
                    enabled = current.tts != TtsProvider.NONE,
                    onCheckedChange = { value -> update { it.copy(chatAutoSpeak = value) } })
                ArrowPreference(title = "音色与试听",
                    onClick = { onNavigate(AppRoute.SpeechSynthesis) })
            }
        }
        item(key = "assistant") {
            SmallTitle("语音助手")
            Card(Modifier.padding(horizontal = pageHorizontal).padding(bottom = 8.dp)) {
                val live = current.recognitionEnabled && current.asr.supportsLiveRecognition()
                val options = SpeechSettings.AUTO_SEND_SILENCE_OPTIONS
                SwitchPreference(title = "自动朗读助手回答", checked = current.autoSpeak,
                    enabled = current.tts != TtsProvider.NONE,
                    onCheckedChange = { value -> update { it.copy(autoSpeak = value) } })
                SwitchPreference(title = "连续对话", checked = current.continuousConversation, enabled = current.recognitionEnabled,
                    onCheckedChange = { value -> update { it.copy(continuousConversation = value) } })
                DropdownPreference(title = "助手停顿后自动发送",
                    items = options.map { if (it == 0) "关闭" else "${it / 1000f} 秒" },
                    selectedIndex = options.indexOf(current.autoSendSilenceMs).coerceAtLeast(0), enabled = live,
                    onSelectedIndexChange = { index -> options.getOrNull(index)?.let { millis ->
                        update { it.copy(autoSendSilenceMs = millis) }
                    } })
                SwitchPreference(
                    title = "双工对话",
                    checked = current.duplexConversation,
                    summary = if (live) "仅用于系统语音助手浮层 · 随时插话" else "仅用于系统语音助手浮层 · 需实时识别",
                    enabled = live,
                    onCheckedChange = { value -> update { it.copy(duplexConversation = value) } },
                )
            }
        }
        failure?.let { message -> item(key = "failure") { SpeechNote(message) } }
    }
}
