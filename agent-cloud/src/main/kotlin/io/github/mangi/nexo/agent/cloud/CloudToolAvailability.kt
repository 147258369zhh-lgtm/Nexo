package io.github.mangi.nexo.agent.cloud

import io.github.mangi.nexo.agent.model.AgentCloudToolCatalog
import io.github.mangi.nexo.data.model.CloudCapabilities
import io.github.mangi.nexo.data.model.CloudToolsRuntimeConfig
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.json.JSONObject

/** Discovery and execution share the same explicit configuration and credential boundary. */
object CloudToolAvailability {
    fun isCloudTool(toolName: String): Boolean = toolName in AgentCloudToolCatalog.names

    fun isAvailable(toolName: String, config: CloudToolsRuntimeConfig): Boolean =
        isCloudTool(toolName) && CloudCapabilities.definitions.any { definition ->
            val code = unavailableCode(toolName, definition.operation, config)
            code == null || (toolName == AgentCloudToolCatalog.MEDIA && definition.operation == "video_generate" &&
                runCatching { OnlineVideoGeneration.route(config, definition.operation) }.isSuccess &&
                (OnlineVideoGeneration.candidates(config.imageProviders, fromImage = false).isNotEmpty() ||
                    OnlineVideoGeneration.candidates(config.imageProviders, fromImage = true).isNotEmpty())) ||
                (code == "default_image_model_unavailable" &&
                OnlineImageGeneration.candidates(config.imageProviders, definition.operation == "image_edit")
                    .any(OnlineImageGeneration::candidateValid))
        }

    /** Null permits this operation with its configured route or an eligible, explicitly selected model. */
    fun unavailableCode(toolName: String, operation: String, config: CloudToolsRuntimeConfig, args: JSONObject? = null): String? {
        if (operation == OnlineMusicGeneration.OPERATION) return if (toolName == AgentCloudToolCatalog.MEDIA) {
            OnlineMusicGeneration.unavailableCode(config, args)
        } else "unknown_cloud_operation"
        if (toolName == AgentCloudToolCatalog.MEDIA && operation in setOf("image_generate", "image_edit")) {
            val route = config.settings.routes[operation]
            if (route?.enabled == false) return "cloud_operation_disabled"
            if (route != null && (route.timeoutSeconds !in 1..600 || route.maxFileMiB !in 1..100)) return "cloud_configuration_invalid"
            val edit = operation == "image_edit"
            val explicit = args?.let { it.optString("provider_id").isNotBlank() || it.optString("model").isNotBlank() } == true
            val binding = if (edit) config.settings.defaultImageEditing else config.settings.defaultImageGeneration
            if (binding != null && !explicit) {
                return if (OnlineImageGeneration.boundCandidate(config.imageProviders, edit, binding) == null &&
                    OnlineImageGeneration.orderedCandidate(config, edit) == null) "default_image_model_unavailable" else null
            }
            val candidates = OnlineImageGeneration.candidates(config.imageProviders, edit)
            if (candidates.isNotEmpty()) {
                if (candidates.any(OnlineImageGeneration::candidateValid)) return null
                if (operation == "image_generate") return "cloud_configuration_invalid"
            }
        }
        if (toolName == AgentCloudToolCatalog.MEDIA && operation == "image_generate" && config.settings.onlineImage.enabled) {
            if (config.settings.routes[operation]?.enabled == false) return "cloud_operation_disabled"
            val key = config.credentials.onlineImageApiKey
            if (key.isBlank()) return "cloud_credentials_missing"
            if (key.length > 8192 || key.any { it == '\r' || it == '\n' }) return "cloud_configuration_invalid"
            val route = config.settings.routes[operation]
            if (route != null && (route.timeoutSeconds !in 1..600 || route.maxFileMiB !in 1..100)) return "cloud_configuration_invalid"
            return if (runCatching { OnlineImageGeneration.endpoint(config.settings.onlineImage) }.isSuccess) null
                else "cloud_configuration_invalid"
        }
        if (toolName == AgentCloudToolCatalog.MEDIA && operation in setOf("image_status", "media_tasks") &&
            OnlineImageGeneration.hasAsyncBailian(config.imageProviders)) {
            val route = config.settings.routes[operation] ?: return null
            if (!route.enabled) return "cloud_operation_disabled"
            return if (route.primary == "bailian" && route.timeoutSeconds in 1..600 && route.maxFileMiB in 1..100) null
                else "cloud_configuration_invalid"
        }
        if (!config.settings.enabled) return "cloud_tools_disabled"
        val media = operation in CloudMediaTools.operations
        val expectedTool = if (media) AgentCloudToolCatalog.MEDIA else AgentCloudToolCatalog.DOCUMENT
        if (toolName != expectedTool || CloudCapabilities.definitions.none { it.operation == operation }) {
            return "unknown_cloud_operation"
        }
        if (config.settings.routes[operation]?.enabled == false) return "cloud_operation_disabled"
        // route() supplies defaults for older saved configurations and validates the provider set.
        val route = try { config.route(operation) }
        catch (_: IllegalArgumentException) { return "cloud_configuration_invalid" }
        catch (_: IllegalStateException) { return "cloud_configuration_invalid" }
        if (toolName == AgentCloudToolCatalog.MEDIA && operation == "video_generate") {
            try {
                if (OnlineVideoGeneration.resolve(config, args) != null) return null
            } catch (failure: CloudApiException) {
                return failure.code
            }
        }
        if (toolName == AgentCloudToolCatalog.MEDIA && operation in setOf("video_status", "media_tasks") &&
            OnlineVideoGeneration.hasPollingAccount(config.imageProviders)) return null
        val provider = when {
            config.credentials.configured(route.primary) -> route.primary
            route.backup.isNotBlank() && config.credentials.configured(route.backup) -> route.backup
            else -> return "cloud_credentials_missing"
        }
        val endpoint = try {
            when (provider) {
                "deepseek" -> config.deepSeekBaseUrl()
                "bailian" -> config.bailianBaseUrl()
                "baidu" -> config.settings.baidu.baseUrl.trim()
                "tencent" -> config.settings.tencent.baseUrl.trim()
                else -> return "cloud_configuration_invalid"
            }.toHttpUrlOrNull()
        } catch (_: IllegalArgumentException) { return "cloud_configuration_invalid" }
        if (endpoint == null || !endpoint.isHttps || endpoint.username.isNotEmpty() || endpoint.password.isNotEmpty() ||
            endpoint.query != null || endpoint.fragment != null || provider == "tencent" && endpoint.encodedPath != "/") {
            return "cloud_configuration_invalid"
        }
        return null
    }
}
