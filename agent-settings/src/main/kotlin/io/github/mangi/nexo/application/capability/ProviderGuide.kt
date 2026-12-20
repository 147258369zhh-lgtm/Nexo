package io.github.mangi.nexo.application.capability

import android.content.Context
import io.github.mangi.nexo.agent.cloud.OnlineImageGeneration
import io.github.mangi.nexo.agent.cloud.OnlineMusicGeneration
import io.github.mangi.nexo.agent.cloud.OnlineVideoGeneration
import io.github.mangi.nexo.data.model.*
import io.github.mangi.nexo.data.repository.RelayCapabilityOverrideStore
import io.github.mangi.nexo.data.repository.RelayProviderCapabilities
import io.github.mangi.nexo.data.repository.SpeechCredentialsUnavailable
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

data class ModelSettingsOption(val providerId: String, val providerName: String, val modelId: String, val modelName: String) {
    constructor(providerId: String, providerName: String, model: io.github.mangi.nexo.data.model.Model) :
        this(providerId, providerName, model.id, model.displayName)
}

data class MediaSettingsOptions(
    val image: List<ModelSettingsOption> = emptyList(),
    val imageEdit: List<ModelSettingsOption> = emptyList(),
    val textVideo: List<ModelSettingsOption> = emptyList(),
    val imageVideo: List<ModelSettingsOption> = emptyList(),
    val music: List<ModelSettingsOption> = emptyList(),
)

data class UnlockedProviderItem(
    val account: ConfiguredCapabilities.Account,
    val provider: ProviderSetting?,
)

data class ProviderGuideState(
    val unlocked: List<UnlockedProviderItem>,
    val unlockable: List<ConfiguredCapabilities.UnlockableProvider>,
    val relayProviders: List<ProviderSetting>,
    val relayOverrides: Map<String, RelayProviderCapabilities>,
)

class ProviderGuide(
    private val speech: SpeechChoices,
    private val readSpeech: suspend (Context) -> SpeechCredentials,
    private val readCloud: suspend (Context) -> CloudToolsCredentials,
    private val loadOverrides: (Context) -> Map<String, RelayProviderCapabilities>,
    private val account: (String, String) -> ProviderAccountSummary?,
) {
    fun media(context: Context, providers: List<ProviderSetting>): MediaSettingsOptions {
        val relayOverrides = loadOverrides(context)
        fun List<ProviderModel>.display() = map { ModelSettingsOption(it.provider.id, it.provider.name, it.model) }
        return MediaSettingsOptions(
            OnlineImageGeneration.candidates(providers, relayOverrides = relayOverrides).filter(OnlineImageGeneration::candidateValid).display(),
            OnlineImageGeneration.candidates(providers, edit = true, relayOverrides = relayOverrides).filter(OnlineImageGeneration::candidateValid).display(),
            OnlineVideoGeneration.candidates(providers, fromImage = false, relayOverrides = relayOverrides).display(),
            OnlineVideoGeneration.candidates(providers, fromImage = true, relayOverrides = relayOverrides).display(),
            OnlineMusicGeneration.candidates(providers, relayOverrides = relayOverrides).display(),
        )
    }

    suspend fun choices(
        context: Context,
        settings: SpeechSettings,
        providers: List<ProviderSetting>,
        cloud: CloudToolsSettings?,
        synthesis: Boolean,
        hasLocal: Boolean,
        includeSetup: Boolean,
    ): List<ConfiguredCapabilities.SpeechChoice> = withContext(Dispatchers.IO) {
        try {
            val stored = try { readSpeech(context) }
                catch (_: SpeechCredentialsUnavailable) { null }
            val cloudConnection = cloud?.let { config ->
                try { config to readCloud(context) }
                catch (cancelled: CancellationException) { throw cancelled }
                catch (_: Exception) { null }
            }
            speech.available(settings, stored, providers, cloudConnection, synthesis, hasLocal, includeSetup)
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (_: Exception) { emptyList() }
    }

    internal fun isConnected(provider: ProviderSetting): Boolean =
        if (ProviderAuthModes.isOAuth(provider.authMode)) {
            runCatching { account(provider.id, provider.authMode) }
                .getOrNull()?.let { !it.needsReauthentication && it.planEnabled } == true
        } else provider.hasUsableConnection() && provider.apiKey.isNotBlank()

    suspend fun overview(
        context: Context,
        rows: List<ProviderSetting>,
        cloudSettings: CloudToolsSettings,
        speechSettings: SpeechSettings,
        webSettings: WebToolsSettings,
    ): Result<ProviderGuideState> =
        try {
            val credentials = try { readSpeech(context) }
                catch (_: SpeechCredentialsUnavailable) { null }
            val asr = speech.available(speechSettings, credentials, rows, null, false, false)
            val tts = speech.available(speechSettings, credentials, rows, null, true, false)
            val relayOverrides = loadOverrides(context)
            val providerMap = rows.associateBy { it.id }
            val unlocked = ConfiguredCapabilities.accountOverview(
                providers = rows,
                cloud = cloudSettings,
                web = webSettings,
                asr = asr,
                tts = tts,
                relayOverrides = relayOverrides,
                connected = ::isConnected,
            ).map { UnlockedProviderItem(it, providerMap[it.id]) }
            val unlockable = ConfiguredCapabilities.unlockableProviders(rows, ::isConnected)
            val relayProviders = rows.distinctBy { it.id }.filter { it.isEnabled && RelayCapabilityOverrideStore.isRelayCandidate(it) }
            Result.success(
                ProviderGuideState(
                    unlocked = unlocked,
                    unlockable = unlockable,
                    relayProviders = relayProviders,
                    relayOverrides = relayOverrides,
                ),
            )
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (failure: Exception) { Result.failure(failure) }
}
