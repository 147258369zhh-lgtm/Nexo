package io.github.mangi.nexo.ui.screens.tools

import android.content.Context
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import io.github.mangi.nexo.R
import io.github.mangi.nexo.data.model.CloudCapabilityRoute
import io.github.mangi.nexo.data.model.CloudToolsCredentials
import io.github.mangi.nexo.data.model.CloudToolsSettings
import io.github.mangi.nexo.data.repository.CloudSettingsIssue
import io.github.mangi.nexo.data.repository.CloudSettingsValidationFailure
import io.github.mangi.nexo.data.repository.CloudToolsSettingsRepository
import io.github.mangi.nexo.data.repository.providerCredential
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

internal class CloudToolsSettingsStore(context: Context, private val scope: CoroutineScope) {
    private val context = context.applicationContext
    private var savedSettings by mutableStateOf<CloudToolsSettings?>(null)
    private var savedCredentials by mutableStateOf<CloudToolsCredentials?>(null)

    var settings by mutableStateOf(CloudToolsSettings())
        private set
    var credentials by mutableStateOf(CloudToolsCredentials())
        private set
    var loaded by mutableStateOf(false)
        private set
    var loading by mutableStateOf(false)
        private set
    var saving by mutableStateOf(false)
        private set
    var credentialsReadable by mutableStateOf(false)
        private set
    var credentialsError by mutableStateOf<String?>(null)
        private set
    var message by mutableStateOf<String?>(null)
        private set
    var messageIsError by mutableStateOf(false)
        private set
    val hasUnsavedChanges: Boolean
        get() = loaded && (settings != savedSettings ||
            (credentialsReadable && credentials != savedCredentials))
    val editable: Boolean get() = loaded && !loading && !saving

    init { reload() }

    init {
        scope.launch {
            io.github.mangi.nexo.data.repository.ServiceConnectionsRepository.changes.collect {
                if (loaded && editable) readCredentials()
            }
        }
    }

    fun reload() {
        if (loading || saving || loaded) return
        loading = true
        message = null
        scope.launch {
            try {
                val value = CloudToolsSettingsRepository.settings()
                settings = value
                savedSettings = value
                readCredentials()
                loaded = true
            } catch (error: Exception) {
                if (error is CancellationException) throw error
                message = context.getString(R.string.cloud_tools_load_failed)
                messageIsError = true
            } finally {
                loading = false
            }
        }
    }

    fun retryCredentials() {
        if (!editable || credentialsReadable) return
        loading = true
        scope.launch {
            try { readCredentials() } finally { loading = false }
        }
    }

    private suspend fun readCredentials() {
        try {
            val value = CloudToolsSettingsRepository.credentials(context)
            credentials = value
            savedCredentials = value
            credentialsReadable = true
            credentialsError = null
        } catch (error: Exception) {
            if (error is CancellationException) throw error
            // Keep the stored ciphertext untouched; a blank fallback must never be saved over it.
            credentialsReadable = false
            credentialsError = context.getString(R.string.cloud_tools_credentials_unreadable)
        }
    }

    fun edit(value: CloudToolsSettings) {
        if (!editable) return
        settings = value
        message = null
    }

    fun editRoute(operation: String, value: CloudCapabilityRoute) {
        edit(settings.copy(routes = settings.routes + (operation to value)))
    }

    fun editCredentials(value: CloudToolsCredentials) {
        if (!editable || !credentialsReadable) return
        credentials = value
        message = null
    }

    fun credentialChanged(provider: String): Boolean = savedCredentials?.let {
        providerCredential(credentials, provider) != providerCredential(it, provider)
    } ?: false

    fun discardDraft() {
        if (saving) return
        savedSettings?.let { settings = it }
        savedCredentials?.let { credentials = it }
        message = null
    }

    fun save() {
        if (!editable || !hasUnsavedChanges) return
        val config = settings
        val secrets = credentials
        val settingsChanged = config != savedSettings
        val credentialsChanged = credentialsReadable && secrets != savedCredentials
        saving = true
        message = null
        scope.launch {
            var credentialsWritten = false
            try {
                CloudToolsSettingsRepository.saveDraft(
                    context, config, settingsChanged,
                    changedCredentials = secrets.takeIf { credentialsChanged },
                    expectedCredentials = { savedCredentials },
                    conflictMessage = { context.getString(R.string.cloud_tools_credentials_changed_elsewhere) },
                    onCredentialsSaved = {
                        savedCredentials = secrets
                        credentialsWritten = true
                    },
                )
                if (settingsChanged) savedSettings = config
                message = context.getString(R.string.cloud_tools_saved)
                messageIsError = false
            } catch (error: Exception) {
                if (error is CancellationException) throw error
                val validation = (error as? CloudSettingsValidationFailure)?.issue?.let { issue ->
                    context.getString(when (issue) {
                        CloudSettingsIssue.ENDPOINT -> R.string.cloud_tools_invalid_endpoint
                        CloudSettingsIssue.WORKSPACE -> R.string.cloud_tools_invalid_workspace
                        CloudSettingsIssue.REGION -> R.string.cloud_tools_invalid_region
                        CloudSettingsIssue.MODEL -> R.string.cloud_tools_invalid_model
                        CloudSettingsIssue.BIZ_TYPE -> R.string.cloud_tools_invalid_biz_type
                        CloudSettingsIssue.LIMITS -> R.string.cloud_tools_invalid_limits
                        CloudSettingsIssue.ROUTE -> R.string.cloud_tools_invalid_route
                        CloudSettingsIssue.CREDENTIALS -> R.string.cloud_tools_invalid_credentials
                    })
                }
                message = when {
                    validation != null -> validation
                    credentialsWritten -> context.getString(R.string.cloud_tools_settings_save_partial)
                    error.message == context.getString(R.string.cloud_tools_credentials_changed_elsewhere) -> error.message
                    else -> context.getString(R.string.cloud_tools_save_failed)
                }
                messageIsError = true
            } finally {
                saving = false
            }
        }
    }
}
