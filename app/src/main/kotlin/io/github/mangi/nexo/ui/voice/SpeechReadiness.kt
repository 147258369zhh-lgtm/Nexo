package io.github.mangi.nexo.ui.voice

import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import io.github.mangi.nexo.data.repository.ProviderRepository
import io.github.mangi.nexo.data.repository.ServiceConnectionsRepository
import androidx.compose.runtime.produceState
import androidx.compose.ui.platform.LocalContext
import io.github.mangi.nexo.agent.voice.appSpeechSettingsEditor
import io.github.mangi.nexo.agent.voice.SpeechSettingsEditor
import io.github.mangi.nexo.agent.voice.SpeechSettingsEditor.Readiness
import io.github.mangi.nexo.data.model.SpeechSettings

internal data class SpeechReadiness(val ready: Boolean, val label: String)

@Composable
internal fun rememberSpeechReadiness(
    settings: SpeechSettings?,
    synthesis: Boolean = false,
    pageEditor: SpeechSettingsEditor? = null,
): State<SpeechReadiness> {
    val context = LocalContext.current.applicationContext
    val editor = pageEditor ?: remember(context) { appSpeechSettingsEditor(context) }
    val pending = SpeechReadiness(false, "正在检查配置")
    val revision by ServiceConnectionsRepository.changes.collectAsStateWithLifecycle()
    val accountEligible = settings?.let { editor.supportsProviderAccount(it, synthesis) } == true
    val providers = if (accountEligible) {
        val flow = remember { ProviderRepository.providersFlow() }
        flow.collectAsStateWithLifecycle(initialValue = emptyList()).value
    } else emptyList()
    return produceState(pending, editor, settings, synthesis, revision, providers) {
        value = pending
        if (settings == null) return@produceState
        value = when (val result = editor.readiness(settings, synthesis)) {
            Readiness.Disabled -> SpeechReadiness(false, "未启用")
            Readiness.Ready -> SpeechReadiness(true, "已配置 · 可试用")
            is Readiness.Failed -> SpeechReadiness(false, result.error.userMessage)
        }
    }
}
