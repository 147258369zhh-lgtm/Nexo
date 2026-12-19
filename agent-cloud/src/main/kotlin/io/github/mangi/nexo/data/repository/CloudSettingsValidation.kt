package io.github.mangi.nexo.data.repository

import io.github.mangi.nexo.data.model.CloudCapabilities
import io.github.mangi.nexo.data.model.CloudToolsCredentials
import io.github.mangi.nexo.data.model.CloudToolsSettings
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

enum class CloudSettingsIssue { ENDPOINT, WORKSPACE, REGION, MODEL, BIZ_TYPE, LIMITS, ROUTE, CREDENTIALS }

class CloudSettingsValidationFailure(val issue: CloudSettingsIssue) : IllegalArgumentException()

fun validateCloudSettings(value: CloudToolsSettings) {
    fun invalid(issue: CloudSettingsIssue): Nothing = throw CloudSettingsValidationFailure(issue)
    fun endpoint(raw: String, optional: Boolean = false, rootOnly: Boolean = false) {
        if (raw.isBlank() && optional) return
        val url = raw.toHttpUrlOrNull() ?: invalid(CloudSettingsIssue.ENDPOINT)
        if (!url.isHttps || url.username.isNotEmpty() || url.password.isNotEmpty() ||
            url.query != null || url.fragment != null || (rootOnly && url.encodedPath != "/")) {
            invalid(CloudSettingsIssue.ENDPOINT)
        }
    }
    endpoint(value.deepSeek.baseUrl)
    endpoint(value.bailian.baseUrl, optional = true)
    endpoint(value.baidu.baseUrl, rootOnly = true)
    endpoint(value.tencent.baseUrl, rootOnly = true)
    val workspace = value.bailian.workspaceId
    if (workspace.isNotEmpty() && !workspace.matches(Regex("[A-Za-z0-9][A-Za-z0-9-]{0,127}"))) {
        invalid(CloudSettingsIssue.WORKSPACE)
    }
    if (!value.bailian.region.matches(Regex("[a-z][a-z0-9-]{1,40}")) ||
        !value.tencent.region.matches(Regex("[a-z][a-z0-9-]{1,40}"))) {
        invalid(CloudSettingsIssue.REGION)
    }
    // Legacy media models stay stored for old jobs but are no longer edited in this screen.
    val models = with(value.bailian) { listOf(embeddingModel, rerankModel, translationModel) } + value.deepSeek.model
    if (models.any { !it.matches(Regex("[A-Za-z0-9][A-Za-z0-9_.:-]{0,127}")) }) {
        invalid(CloudSettingsIssue.MODEL)
    }
    if (value.tencent.bizType.length > 128) invalid(CloudSettingsIssue.BIZ_TYPE)
    if (value.routes.values.any { it.timeoutSeconds !in 1..600 || it.maxFileMiB !in 1..100 }) {
        invalid(CloudSettingsIssue.LIMITS)
    }
    for (definition in CloudCapabilities.definitions) {
        val route = value.routes[definition.operation] ?: continue
        if (route.primary !in definition.providers ||
            (route.backup.isNotEmpty() && route.backup !in definition.providers)) {
            invalid(CloudSettingsIssue.ROUTE)
        }
    }
}

fun validateCloudCredentials(value: CloudToolsCredentials) {
    if (listOf(value.deepSeekApiKey, value.bailianApiKey, value.baiduApiKey, value.baiduSecretKey,
            value.tencentSecretId, value.tencentSecretKey).any { secret ->
            secret.length > 8192 || secret.any { it == '\r' || it == '\n' }
        }) throw CloudSettingsValidationFailure(CloudSettingsIssue.CREDENTIALS)
}

fun providerCredential(value: CloudToolsCredentials, provider: String): List<String> = when (provider) {
    "deepseek" -> listOf(value.deepSeekApiKey)
    "bailian" -> listOf(value.bailianApiKey)
    "baidu" -> listOf(value.baiduApiKey, value.baiduSecretKey)
    "tencent" -> listOf(value.tencentSecretId, value.tencentSecretKey)
    else -> emptyList()
}
