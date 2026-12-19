package io.github.mangi.nexo.ui.screens.tools

import android.content.Context
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import io.github.mangi.nexo.R
import io.github.mangi.nexo.data.model.WebToolsCredentials
import io.github.mangi.nexo.data.model.WebToolsSettings
import io.github.mangi.nexo.data.repository.WebToolsCredentialsUnavailable
import io.github.mangi.nexo.data.repository.WebToolsSettingsRepository
import io.github.mangi.nexo.data.repository.WebToolsValidationFailure
import io.github.mangi.nexo.data.repository.validateWebToolsConfiguration
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

internal class WebToolsSettingsStore(
    private val context: Context,
    private val scope: CoroutineScope,
) {
    private var savedSettings by mutableStateOf<WebToolsSettings?>(null)
    private var savedCredentials by mutableStateOf<WebToolsCredentials?>(null)

    var settings by mutableStateOf(WebToolsSettings())
        private set
    var credentials by mutableStateOf(WebToolsCredentials())
        private set
    var hasProviderDeepSeekKey by mutableStateOf(false)
        private set
    var loaded by mutableStateOf(false)
        private set
    var saving by mutableStateOf(false)
        private set
    private var credentialsReadable by mutableStateOf(false)
    var message by mutableStateOf<String?>(null)
        private set
    var messageIsError by mutableStateOf(false)
        private set
    val hasUnsavedChanges: Boolean
        get() = loaded && (settings != savedSettings || credentials != savedCredentials)
    val editable: Boolean get() = loaded && credentialsReadable && !saving

    init {
        scope.launch {
            io.github.mangi.nexo.data.repository.ServiceConnectionsRepository.changes.collect {
                if (loaded && !saving) {
                    try {
                        val latest = WebToolsSettingsRepository.credentials(context)
                        savedCredentials = latest
                        credentials = latest
                        credentialsReadable = true
                    } catch (_: WebToolsCredentialsUnavailable) {
                        credentialsReadable = false
                    }
                }
            }
        }
        scope.launch {
            try {
                settings = WebToolsSettingsRepository.settings()
                savedSettings = settings
                hasProviderDeepSeekKey = WebToolsSettingsRepository.hasSharedDeepSeekWebKey(settings.deepSeek.baseUrl, settings.deepSeekAccountId)
                try {
                    credentials = WebToolsSettingsRepository.credentials(context)
                    credentialsReadable = true
                } catch (_: WebToolsCredentialsUnavailable) {
                    message = context.getString(R.string.web_tools_credentials_lost)
                    messageIsError = true
                }
                savedCredentials = credentials
                loaded = true
            } catch (error: Exception) {
                if (error is CancellationException) throw error
                message = context.getString(R.string.web_tools_load_failed)
                messageIsError = true
            }
        }
    }

    fun edit(value: WebToolsSettings) {
        if (!editable) return
        settings = value
        message = null
    }

    fun editCredentials(value: WebToolsCredentials) {
        if (!editable) return
        credentials = value
        message = null
    }

    fun discardDraft() {
        if (saving) return
        savedSettings?.let { settings = it }
        savedCredentials?.let { credentials = it }
        message = null
    }

    fun save() {
        if (!editable) return
        val config = settings
        saving = true
        scope.launch {
            try {
                val secrets = WebToolsSettingsRepository.credentials(context)
                val latestProviderDeepSeek = WebToolsSettingsRepository.hasSharedDeepSeekWebKey(config.deepSeek.baseUrl, config.deepSeekAccountId)
                hasProviderDeepSeekKey = latestProviderDeepSeek
                validateWebToolsConfiguration(config, secrets, latestProviderDeepSeek)
                io.github.mangi.nexo.data.repository.WebToolsSettingsService(context).save(config, secrets)
                savedSettings = config
                savedCredentials = secrets
                credentials = secrets
                message = context.getString(
                    if (settings == config && credentials == secrets) {
                        R.string.speech_saved
                    } else {
                        R.string.speech_saved_with_pending
                    },
                )
                messageIsError = false
            } catch (error: Exception) {
                if (error is CancellationException) throw error
                val reason = (error as? WebToolsValidationFailure)?.userMessage
                    ?: context.getString(R.string.speech_save_retry)
                message = context.getString(R.string.speech_save_failed, reason)
                messageIsError = true
            } finally {
                saving = false
            }
        }
    }
}
