package io.github.mangi.nexo.ui.voice

import android.content.Context
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import io.github.mangi.nexo.R
import io.github.mangi.nexo.agent.voice.appSpeechSettingsEditor
import io.github.mangi.nexo.agent.voice.SpeechFailure
import io.github.mangi.nexo.agent.voice.SpeechInputController
import io.github.mangi.nexo.agent.voice.SpeechPlaybackController
import io.github.mangi.nexo.data.model.SpeechCredentialField
import io.github.mangi.nexo.data.model.SpeechCredentials
import io.github.mangi.nexo.data.model.SpeechSettings
import io.github.mangi.nexo.data.repository.SpeechCredentialsUnavailable
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

/**
 * 单个子页面的语音配置草稿：进入页面时加载，编辑只改内存，点击保存先执行页面自己的
 * 校验再整体落盘。跨页面不共享草稿，未保存的修改离开页面即丢弃。
 */
internal class SpeechSettingsStore(
    private val context: Context,
    private val scope: CoroutineScope,
) {
    var settings by mutableStateOf(SpeechSettings())
        private set
    var credentials by mutableStateOf(SpeechCredentials())
        private set
    var loaded by mutableStateOf(false)
        private set
    var saving by mutableStateOf(false)
        private set
    var credentialsAvailable by mutableStateOf(false)
        private set
    val editor = appSpeechSettingsEditor(context)
    var message by mutableStateOf<String?>(null)
        private set
    var messageIsError by mutableStateOf(false)
        private set
    var recognitionTestResult by mutableStateOf<String?>(null)
        private set
    val recognition = SpeechInputController(context, scope, onResult = {
        recognitionTestResult = context.getString(R.string.speech_test_result, it)
    })
    val playback = SpeechPlaybackController(context, scope)

    init {
        scope.launch {
            io.github.mangi.nexo.data.repository.ServiceConnectionsRepository.changes.collect {
                if (loaded && !saving && !editor.hasCredentialChanges) retryCredentials()
            }
        }
        scope.launch {
            try {
                settings = editor.loadSettings()
                try {
                    credentials = editor.loadCredentials()
                    credentialsAvailable = true
                } catch (_: SpeechCredentialsUnavailable) {
                    message = context.getString(R.string.speech_credentials_lost)
                    messageIsError = true
                }
                loaded = true
            } catch (error: Exception) {
                if (error is CancellationException) throw error
                message = context.getString(R.string.speech_load_failed)
                messageIsError = true
            }
        }
    }

    fun edit(value: SpeechSettings) {
        stop()
        recognitionTestResult = null
        settings = value
        message = null
    }

    fun credential(field: SpeechCredentialField, value: String) {
        if (!credentialsAvailable || saving) {
            message = context.getString(R.string.speech_deepseek_credentials_preserved)
            messageIsError = true
            return
        }
        stop()
        recognitionTestResult = null
        credentials = editor.changeCredential(credentials, field, value)
        message = null
    }

    fun retryCredentials() {
        if (saving || !loaded) return
        scope.launch {
            try {
                credentials = editor.loadCredentials()
                credentialsAvailable = true
                message = null
            } catch (error: Exception) {
                if (error is CancellationException) throw error
                message = context.getString(R.string.speech_deepseek_credentials_preserved)
                messageIsError = true
            }
        }
    }

    fun stop() {
        recognition.cancel()
        playback.stop()
    }

    fun startRecognitionTest() {
        if (saving) { message = context.getString(R.string.speech_saved_with_pending); messageIsError = true; return }
        recognitionTestResult = null
        recognition.start(settings, credentials)
    }

    /** 保存草稿；复用的提供商凭据只参与校验，不写入语音配置。 */
    fun save(synthesis: Boolean? = null) {
        if (!loaded || saving) return
        val config = settings
        val secrets = credentials
        val saveDraft = editor.prepareSave(config, secrets, synthesis)
        stop()
        saving = true
        scope.launch {
            try {
                saveDraft()
                message = context.getString(
                    if (settings === config && credentials === secrets) {
                        R.string.speech_saved
                    } else {
                        R.string.speech_saved_with_pending
                    },
                )
                messageIsError = false
            } catch (error: Exception) {
                if (error is CancellationException) throw error
                val reason = (error as? SpeechFailure)?.userMessage
                    ?: context.getString(R.string.speech_save_retry)
                message = context.getString(R.string.speech_save_failed, reason)
                messageIsError = true
            } finally {
                saving = false
            }
        }
    }
}
