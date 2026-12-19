package io.github.mangi.nexo.data.repository

import android.content.Context
import io.github.mangi.nexo.data.datastore.SettingsStorage
import io.github.mangi.nexo.data.model.CloudToolsCredentials
import io.github.mangi.nexo.data.model.CloudToolsRuntimeConfig
import io.github.mangi.nexo.data.model.CloudToolsSettings
import io.github.mangi.nexo.data.model.ProviderSetting
import io.github.mangi.nexo.data.model.ImageModelBinding
import io.github.mangi.nexo.data.model.ModelCandidateBinding
import io.github.mangi.nexo.agent.cloud.OnlineImageGeneration
import io.github.mangi.nexo.agent.cloud.OnlineMusicGeneration
import io.github.mangi.nexo.agent.cloud.OnlineVideoGeneration
import io.github.mangi.nexo.data.model.VideoModelBinding
import io.github.mangi.nexo.data.provider.SharedProviderCredentials
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json

private const val CREDENTIAL_PROFILE = "nexo-cloud-tools-v1"

/** Non-secret settings follow normal app storage; only an explicit cloud credential profile is used. */
class CloudToolsStore(
    private val preferences: SettingsStorage,
    private val providers: suspend () -> List<ProviderSetting>,
    private val readToken: (Context, String) -> String?,
    private val writeToken: (Context, String, String) -> Unit,
    private val unreadable: (String) -> IllegalStateException,
) {
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private val cacheGenerationCounter = java.util.concurrent.atomic.AtomicLong(0L)

    fun cacheGeneration(): Long = cacheGenerationCounter.get()

    fun bumpCacheGeneration(): Long = cacheGenerationCounter.incrementAndGet()

    fun settingsFlow(): Flow<CloudToolsSettings> = preferences.cloudToolsSettingsFlow()

    suspend fun settings(): CloudToolsSettings = preferences.cloudToolsSettings()

    /** Publish the credential write before attempting ordinary settings, so a partial save remains visible. */
    suspend fun saveDraft(
        context: Context,
        config: CloudToolsSettings,
        settingsChanged: Boolean,
        changedCredentials: CloudToolsCredentials?,
        expectedCredentials: () -> CloudToolsCredentials?,
        conflictMessage: () -> String,
        onCredentialsSaved: () -> Unit,
    ) {
        validateCloudSettings(config)
        if (changedCredentials != null) {
            validateCloudCredentials(changedCredentials)
            val current = credentials(context)
            check(current == expectedCredentials()) { conflictMessage() }
            saveCredentials(context, changedCredentials)
            onCredentialsSaved()
        }
        if (settingsChanged) save(config)
    }

    suspend fun save(settings: CloudToolsSettings) {
        require(settings.routes.values.all { it.timeoutSeconds in 1..600 && it.maxFileMiB in 1..100 }) {
            "云能力超时或文件限制无效"
        }
        preferences.updateCloudToolsSettings { current -> settings.copy(
            onlineImage = current.onlineImage,
            defaultImageGeneration = current.defaultImageGeneration,
            defaultImageEditing = current.defaultImageEditing,
            defaultMusicGeneration = current.defaultMusicGeneration,
            defaultVideoGeneration = current.defaultVideoGeneration,
            defaultImageToVideo = current.defaultImageToVideo,
        ) }
        bumpCacheGeneration()
    }

    suspend fun disableOnlineImage(expected: io.github.mangi.nexo.data.model.OnlineImageGenerationConfig) {
        preferences.updateCloudToolsSettings { current ->
            check(current.onlineImage == expected) { "图片接口设置已变更，请重新打开" }
            current.copy(onlineImage = current.onlineImage.copy(enabled = false))
        }
        bumpCacheGeneration()
    }

    suspend fun setDefaultImageModel(edit: Boolean, binding: ImageModelBinding?) {
        if (binding != null) {
            check(OnlineImageGeneration.boundCandidate(providers(), edit, binding) != null) {
                "图片模型已不可用，请重新选择"
            }
        }
        preferences.updateCloudToolsSettings { current ->
            if (edit) current.copy(defaultImageEditing = binding) else current.copy(defaultImageGeneration = binding)
        }
        bumpCacheGeneration()
    }

    suspend fun setDefaultMusicModel(binding: ImageModelBinding?) {
        if (binding != null) check(OnlineMusicGeneration.bound(providers(), binding) != null) {
            "音乐模型已不可用，请重新选择"
        }
        preferences.updateCloudToolsSettings { current ->
            current.copy(
                enabled = if (binding != null) true else current.enabled,
                defaultMusicGeneration = binding,
            )
        }
        bumpCacheGeneration()
    }

    suspend fun setDefaultVideoModel(fromImage: Boolean, binding: VideoModelBinding?) {
        if (binding != null) check(OnlineVideoGeneration.bound(providers(), fromImage, binding) != null) {
            "视频模型已不可用，请重新选择"
        }
        preferences.updateCloudToolsSettings { current ->
            val enabled = if (binding != null) true else current.enabled
            if (fromImage) current.copy(enabled = enabled, defaultImageToVideo = binding)
            else current.copy(enabled = enabled, defaultVideoGeneration = binding)
        }
        bumpCacheGeneration()
    }

    suspend fun credentials(context: Context): CloudToolsCredentials = withContext(Dispatchers.IO) {
        val raw = readToken(context, CREDENTIAL_PROFILE)
            ?: return@withContext CloudToolsCredentials()
        try {
            json.decodeFromString<CloudToolsCredentials>(raw)
        } catch (_: Exception) {
            throw unreadable("云能力凭据无法解密或读取，请重新保存凭据")
        }
    }

    suspend fun saveCredentials(context: Context, credentials: CloudToolsCredentials) = withContext(Dispatchers.IO) {
        writeToken(context, CREDENTIAL_PROFILE, json.encodeToString(credentials))
        bumpCacheGeneration()
    }

    /** Availability and execution both see this same effective credential snapshot. */
    suspend fun resolveRuntimeConfig(context: Context): CloudToolsRuntimeConfig =
        resolveCloudProviderCredentials(settings(), credentials(context), providers(),
            preferences.modelCandidateSettings().candidates)
}

fun resolveCloudProviderCredentials(
    settings: CloudToolsSettings,
    stored: CloudToolsCredentials,
    providers: List<ProviderSetting>,
    order: List<ModelCandidateBinding> = emptyList(),
): CloudToolsRuntimeConfig {
    if (!settings.enabled) return CloudToolsRuntimeConfig(settings, stored, providers, order)
    fun key(dedicated: String, accountId: String?, lookup: (List<ProviderSetting>) -> String?): String =
        if (accountId == null && dedicated.isNotBlank()) dedicated
        else lookup(SharedProviderCredentials.accountScope(providers, accountId)).orEmpty()
    val effective = stored.copy(
        deepSeekApiKey = key(stored.deepSeekApiKey, settings.deepSeekAccountId) {
            SharedProviderCredentials.deepSeek(settings.deepSeek.baseUrl, it)
        },
        bailianApiKey = key(stored.bailianApiKey, settings.bailianAccountId) {
            // The account must match the public host; never infer Workspace credentials.
            SharedProviderCredentials.bailianCloud(settings.bailian.baseUrl, it)
        },
    )
    return CloudToolsRuntimeConfig(settings, effective, providers, order)
}
