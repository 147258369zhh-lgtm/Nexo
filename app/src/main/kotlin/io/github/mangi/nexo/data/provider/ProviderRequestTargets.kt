package io.github.mangi.nexo.data.provider

import io.github.mangi.nexo.BuildConfig
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl

internal val ProviderConnectionProfile.modelsUrl: String get() = "$baseUrl/models".toHttpUrl().newBuilder().apply {
    if (this@modelsUrl == ProviderConnectionProfile.OPENAI_CODEX) {
        val clientVersion = BuildConfig.VERSION_NAME
            .substringBefore('-')
            .substringBefore('+')
            .split('.')
            .take(3)
            .joinToString(".")
        addQueryParameter("client_version", clientVersion)
    }
}.build().toString()

internal fun ProviderConnectionProfile.requireRequestTarget(url: HttpUrl) {
    require(url == modelsUrl.toHttpUrl() || url == inferenceUrl.toHttpUrl()) {
        "订阅凭据只能用于对应服务商的官方模型接口"
    }
}
