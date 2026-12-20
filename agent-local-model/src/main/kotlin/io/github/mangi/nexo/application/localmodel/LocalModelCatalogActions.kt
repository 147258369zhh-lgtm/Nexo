package io.github.mangi.nexo.application.localmodel

import android.content.Context
import android.net.Uri
import io.github.mangi.nexo.data.repository.LocalModelRecord
import io.github.mangi.nexo.data.repository.LocalModelRuntimeSettings
import io.github.mangi.nexo.data.repository.LocalModelServiceDiscovery
import io.github.mangi.nexo.data.repository.LocalModelStore
import io.github.zhh_lgtm.nexo.application.api.localmodel.LocalModelRuntimeSnapshot
import kotlinx.coroutines.flow.StateFlow

class LocalModelCatalogActions(
    private val store: LocalModelStore,
    val runtime: StateFlow<LocalModelRuntimeSnapshot>,
    private val discover: suspend (String) -> LocalModelServiceDiscovery,
    private val syncPreferences: suspend () -> Unit,
) {
    val models = store.models
    val download = store.download
    val downloadStatus = store.downloadStatus

    fun defaultDownloadUrl(context: Context) = store.defaultDownloadUrl(context)
    fun setDefaultDownloadUrl(context: Context, url: String) = store.setDefaultDownloadUrl(context, url)
    fun presetFor(url: String) = store.presetFor(url)
    fun presetForRecord(record: LocalModelRecord) = store.presetForRecord(record)
    fun validateDownloadUrl(url: String) = store.validateDownloadUrl(url)
    fun validateServiceEndpoint(endpoint: String) = store.validateServiceEndpoint(endpoint)

    suspend fun refresh() = store.refresh()
    suspend fun startDownload(context: Context, displayName: String, url: String) =
        store.startDownload(context, displayName, url)
    fun cancelDownload(context: Context) = store.cancelDownload(context)
    fun clearFinishedDownload(context: Context) = store.clearFinishedDownload(context)

    suspend fun importUri(context: Context, uri: Uri) = store.importUri(context, uri)
    suspend fun importMnnTreeUri(context: Context, uri: Uri) = store.importMnnTreeUri(context, uri)

    suspend fun updateRuntimeSettings(recordId: String, transform: (LocalModelRuntimeSettings) -> LocalModelRuntimeSettings) {
        store.updateRuntimeSettings(recordId, transform)
        syncPreferences()
    }

    suspend fun discoverAndBindLocalService(record: LocalModelRecord, contextWindow: Int): String =
        attachLocalService(record.displayName, discover) { endpoint, serverModelId ->
            bindToProvider(
                recordId = record.id,
                endpoint = endpoint,
                serverModelId = serverModelId,
                contextWindow = contextWindow,
                supportsTools = record.supportsTools,
                supportsVision = record.supportsVision,
            )
        }

    suspend fun bindToProvider(
        recordId: String,
        endpoint: String,
        serverModelId: String,
        contextWindow: Int,
        supportsTools: Boolean,
        supportsVision: Boolean,
    ) = store.bindToProvider(recordId, endpoint, serverModelId, contextWindow, supportsTools, supportsVision)
}
