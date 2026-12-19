package io.github.mangi.nexo.agent.cloud

import io.github.mangi.nexo.data.model.CloudCapabilityRoute
import io.github.mangi.nexo.data.model.CloudToolsRuntimeConfig
import io.github.mangi.nexo.data.model.CustomProviderSetting
import io.github.mangi.nexo.data.model.Model
import io.github.mangi.nexo.data.model.ModelSource
import io.github.mangi.nexo.data.model.OpenAiCompatibleProviderSetting
import io.github.mangi.nexo.data.model.ProviderAuthModes
import io.github.mangi.nexo.data.model.ProviderModel
import io.github.mangi.nexo.data.model.ProviderSetting
import io.github.mangi.nexo.data.model.ProviderSourceTypes
import io.github.mangi.nexo.data.model.VideoModelBinding
import io.github.mangi.nexo.data.provider.ProviderSourceRegistry
import io.github.mangi.nexo.data.repository.RelayCapabilityOverrideStore
import io.github.mangi.nexo.data.repository.RelayMultimodalCapability
import io.github.mangi.nexo.data.repository.RelayProviderCapabilities
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.json.JSONObject

/** Connected Bailian video uses an explicit account; it is never a fallback for the legacy route. */
object OnlineVideoGeneration {
    // Only models covered by CloudMediaProtocol.video's input/parameter shape.
    private val textModels = setOf("wan2.7-t2v", "wan2.7-t2v-2026-06-12")
    private val imageModels = setOf("wan2.6-i2v", "wan2.6-i2v-flash")
    private val publicHosts = setOf("dashscope.aliyuncs.com", "dashscope-intl.aliyuncs.com", "dashscope-us.aliyuncs.com")
    private val workspaceHost = Regex(
        "[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?\\.(?:cn-beijing|ap-southeast-1|us-east-1|eu-central-1)\\.maas\\.aliyuncs\\.com"
    )
    private val basePaths = setOf("", "/compatible-mode/v1", "/api/v1")

    fun imageReference(args: JSONObject): String? = args.optString("image_path").ifBlank {
        args.optString("path")
    }.trim().takeIf(String::isNotEmpty)

    fun candidates(
        providers: List<ProviderSetting>,
        fromImage: Boolean,
        relayOverrides: Map<String, RelayProviderCapabilities> = RelayCapabilityOverrideStore.loadAll(),
    ): List<ProviderModel> {
        val supported = if (fromImage) imageModels else textModels
        return uniqueProviders(providers).flatMap { provider ->
            val bailian = if (!canPoll(provider) || provider.customHeaders.isNotEmpty() || provider.customBody.isNotEmpty()) emptyList()
            else provider.models.groupBy { it.id }.values.mapNotNull { rows ->
                rows.singleOrNull()?.takeIf { model ->
                    model.id.isNotBlank() && model.isEnabled && model.modelId in supported &&
                        model.customHeaders.isEmpty() && model.customBody.isEmpty()
                }?.let { ProviderModel(provider, it) }
            }
            val relay = relayVideoCandidates(provider, fromImage, relayOverrides[provider.id])
            if (relay.isEmpty()) bailian else {
                val seen = bailian.mapTo(hashSetOf()) { it.model.modelId.lowercase() }
                bailian + relay.filter { seen.add(it.model.modelId.lowercase()) }
            }
        }
    }

    private fun relayVideoCandidates(
        provider: ProviderSetting,
        fromImage: Boolean,
        override: RelayProviderCapabilities?,
    ): List<ProviderModel> {
        if (!provider.isEnabled || provider.authMode != ProviderAuthModes.API_KEY || !validKey(provider.apiKey)) return emptyList()
        if (!RelayCapabilityOverrideStore.isRelayCandidate(provider) || !validRelayEndpoint(provider)) return emptyList()
        val hasDeclaredVideoModels = provider.models.any { m ->
            m.isEnabled && m.outputModalities.any { it.equals("video", ignoreCase = true) }
        }
        val overrideEnabled = override != null && RelayMultimodalCapability.VIDEO_GEN in override.enabledCapabilities
        if (!overrideEnabled && !hasDeclaredVideoModels) return emptyList()
        val inputs = if (fromImage) listOf(Model.TEXT_MODALITY, Model.IMAGE_MODALITY) else listOf(Model.TEXT_MODALITY)
        val explicitId = override?.takeIf { overrideEnabled }?.capabilityModels?.get(RelayMultimodalCapability.VIDEO_GEN)?.trim().orEmpty()
        if (explicitId.isNotEmpty()) {
            val existing = provider.models.firstOrNull { it.isEnabled && it.modelId.equals(explicitId, ignoreCase = true) }
            val model = existing ?: Model(
                id = "relay:video_gen:$explicitId",
                modelId = explicitId,
                displayName = explicitId,
                inputModalities = inputs,
                outputModalities = listOf("video"),
                toolCall = false,
                source = ModelSource.MANUAL,
            )
            return listOf(ProviderModel(provider, model))
        }
        val matched = provider.models.filter { m ->
            m.isEnabled && (
                m.outputModalities.any { it.equals("video", ignoreCase = true) } ||
                    (overrideEnabled && RelayCapabilityOverrideStore.matchesCapability(m, RelayMultimodalCapability.VIDEO_GEN))
                )
        }
        if (matched.isNotEmpty()) return matched.map { ProviderModel(provider, it) }
        if (!overrideEnabled) return emptyList()
        val fallbackId = RelayCapabilityOverrideStore.defaultPlaceholderModel(RelayMultimodalCapability.VIDEO_GEN)
        return listOf(
            ProviderModel(
                provider,
                Model(
                    id = "relay:video_gen:$fallbackId",
                    modelId = fallbackId,
                    displayName = fallbackId,
                    inputModalities = inputs,
                    outputModalities = listOf("video"),
                    toolCall = false,
                    source = ModelSource.MANUAL,
                ),
            ),
        )
    }

    private fun validRelayEndpoint(provider: ProviderSetting): Boolean {
        val url = provider.baseUrl.trim().toHttpUrlOrNull() ?: return false
        // Ark's native video protocol is not the OpenAI relay route. A catalog modality
        // alone must never publish an unusable /api/v3/v1/videos/generations endpoint.
        if (url.host.trimEnd('.') == "ark.cn-beijing.volces.com") return false
        val schemeOk = url.isHttps || provider.allowInsecureHttp ||
            url.host.lowercase() in setOf("127.0.0.1", "localhost", "::1")
        return schemeOk && url.username.isEmpty() && url.password.isEmpty() && url.query == null && url.fragment == null
    }

    fun isBailianVideo(selected: ProviderModel): Boolean =
        isBailianAccount(selected.provider) && (selected.model.modelId in textModels || selected.model.modelId in imageModels)

    fun relayVideoGenerationUrl(provider: ProviderSetting): String? {
        if (!validRelayEndpoint(provider)) return null
        val trimmed = provider.baseUrl.trim().trimEnd('/')
        return if (trimmed.endsWith("/v1")) "$trimmed/videos/generations" else "$trimmed/v1/videos/generations"
    }

    fun bound(providers: List<ProviderSetting>, fromImage: Boolean, binding: VideoModelBinding): ProviderModel? =
        candidates(providers, fromImage).singleOrNull { it.provider.id == binding.providerId && it.model.id == binding.modelId }

    /** Null selects the legacy route only when there is no explicit account or saved binding for this mode. */
    fun resolve(config: CloudToolsRuntimeConfig, args: JSONObject?): ProviderModel? {
        val fromImage = args?.let(::imageReference) != null
        val model = args?.optString("model").orEmpty()
        if (args != null && (args.has("provider_id") || args.has("model_id"))) {
            val providerId = args.opt("provider_id") as? String
            val modelId = args.opt("model_id") as? String
            if (providerId.isNullOrBlank() || args.has("model_id") && modelId.isNullOrBlank()) {
                throw CloudApiException("video_model_not_found")
            }
            val matches = candidates(config.imageProviders, fromImage).filter { (provider, row) ->
                provider.id == providerId && (modelId == null || row.id == modelId) &&
                    (model.isBlank() || row.modelId == model || modelId == null && row.id == model)
            }
            if (matches.size > 1) throw CloudApiException("video_model_selection_required")
            return matches.singleOrNull() ?: throw CloudApiException("video_model_not_found")
        }
        val binding = (if (fromImage) config.settings.defaultImageToVideo else config.settings.defaultVideoGeneration)
            ?: return null
        val selected = bound(config.imageProviders, fromImage, binding)
            ?: throw CloudApiException("default_video_model_unavailable")
        // A model-only request may constrain the binding, not silently opt back into legacy billing.
        if (model.isNotBlank() && model != selected.model.modelId && model != selected.model.id) {
            throw CloudApiException("video_model_conflicts_with_default")
        }
        return selected
    }

    fun route(config: CloudToolsRuntimeConfig, operation: String): CloudCapabilityRoute {
        if (!config.settings.enabled) throw CloudApiException("cloud_tools_disabled")
        if (config.settings.routes[operation]?.enabled == false) throw CloudApiException("cloud_operation_disabled")
        return try { config.route(operation) }
        catch (_: IllegalArgumentException) { throw CloudApiException("cloud_configuration_invalid") }
        catch (_: IllegalStateException) { throw CloudApiException("cloud_configuration_invalid") }
    }

    // A submitted task remains queryable after its model row is removed or disabled.
    fun hasPollingAccount(providers: List<ProviderSetting>): Boolean = uniqueProviders(providers).any(::canPoll)

    fun taskProvider(providers: List<ProviderSetting>, providerId: String): ProviderSetting =
        providers.singleOrNull { it.id == providerId }?.takeIf(::isBailianAccount)
            ?: throw CloudApiException("media_task_provider_unavailable")

    fun validKey(key: String): Boolean = key.isNotBlank() && key.length <= 8192 &&
        key.all { it in '!'..'~' }

    fun endpoint(provider: ProviderSetting): String = checkedEndpoint(provider)
        ?: throw CloudApiException("media_task_endpoint_changed")

    private fun checkedEndpoint(provider: ProviderSetting): String? {
        val url = provider.baseUrl.toHttpUrlOrNull() ?: return null
        if (!url.isHttps || url.port != 443 || url.username.isNotEmpty() || url.password.isNotEmpty() ||
            url.query != null || url.fragment != null || url.encodedPath.trimEnd('/') !in basePaths ||
            url.host !in publicHosts && !workspaceHost.matches(url.host)) return null
        return "https://${url.host}"
    }

    private fun uniqueProviders(providers: List<ProviderSetting>): List<ProviderSetting> =
        providers.groupBy { it.id }.values.mapNotNull { it.singleOrNull() }

    private fun isBailianAccount(provider: ProviderSetting): Boolean = provider.id.isNotBlank() && provider.isEnabled &&
        provider.authMode == ProviderAuthModes.API_KEY &&
        (provider is OpenAiCompatibleProviderSetting || provider is CustomProviderSetting) &&
        ProviderSourceRegistry.resolve(provider) == ProviderSourceTypes.BAILIAN

    private fun canPoll(provider: ProviderSetting): Boolean = isBailianAccount(provider) && validKey(provider.apiKey) &&
        checkedEndpoint(provider) != null
}
