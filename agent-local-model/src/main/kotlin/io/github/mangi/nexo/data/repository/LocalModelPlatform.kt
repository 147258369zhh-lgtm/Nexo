package io.github.mangi.nexo.data.repository

import android.content.Context
import io.github.mangi.nexo.data.model.Model
import io.github.mangi.nexo.data.model.ProviderSetting
import java.io.File
import java.io.InputStream
import java.util.UUID
import org.json.JSONObject

/** Only Android work dispatch, installed provider state and the speech package reader depend on the host. */
interface LocalModelWork {
    fun active(context: Context): Boolean
    fun enqueue(context: Context, request: LocalModelDownloadState, preset: LocalModelPreset?, workId: UUID)
    fun cancel(context: Context, workId: UUID?)
}

interface LocalModelProviders {
    suspend fun providerById(id: String): ProviderSetting?
    suspend fun addProvider(provider: ProviderSetting): ProviderSetting
    suspend fun updateProvider(provider: ProviderSetting)
    suspend fun saveModel(providerId: String, model: Model)
    suspend fun deleteModel(providerId: String, modelId: String)
    suspend fun selectAfterWarmup(context: Context, providerId: String, modelId: String, revision: Long): JSONObject
}

interface LocalModelArchives {
    fun extract(input: InputStream, name: String, target: File, maxBytes: Long, checkActive: () -> Unit): File
    fun speechDirectory(root: File, checkActive: () -> Unit): File?
    fun speechOutputsAudio(root: File): Boolean?
}
