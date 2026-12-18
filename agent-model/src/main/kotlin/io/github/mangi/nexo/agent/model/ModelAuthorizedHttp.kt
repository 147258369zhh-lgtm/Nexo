package io.github.mangi.nexo.agent.model

import io.github.mangi.nexo.data.provider.ProviderConnectionProfile
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response

/**
 * 凭据仅在请求发送前解析；401 恢复止于响应头，不重放已经开始的模型流。
 */
object ModelAuthorizedHttp {
    fun defaultValidateTarget(profile: ProviderConnectionProfile, url: HttpUrl) {
        val inferenceUrl = profile.inferenceUrl.toHttpUrl()
        val modelsBase = "${profile.baseUrl}/models".toHttpUrl()
        val matchesModels = url.scheme == modelsBase.scheme &&
            url.host == modelsBase.host &&
            url.port == modelsBase.port &&
            url.encodedPath == modelsBase.encodedPath
        require(url == inferenceUrl || matchesModels) {
            "订阅凭据只能用于对应服务商的官方模型接口"
        }
    }

    fun <T> execute(
        client: OkHttpClient,
        providerId: String,
        authMode: String,
        request: Request,
        controller: ModelCallControl,
        accessToken: (providerId: String, authMode: String, controller: ModelCallControl, rejectedToken: String?) -> String,
        codexAccountId: (token: String) -> String = { "" },
        validateTarget: (ProviderConnectionProfile, HttpUrl) -> Unit = ::defaultValidateTarget,
        onAuthenticationRetry: () -> Unit = {},
        consume: (Response) -> T,
    ): T {
        val profile = ProviderConnectionProfile.forAuthMode(authMode)
        profile?.let { validateTarget(it, request.url) }
        val httpClient = if (profile == null) client else client.newBuilder()
            .followRedirects(false)
            .followSslRedirects(false)
            .retryOnConnectionFailure(false)
            .build()
        var rejectedToken: String? = null
        var refreshed = false
        while (true) {
            controller.throwIfCancelled()
            val token = profile?.let { accessToken(providerId, authMode, controller, rejectedToken) }
            val authorized = if (token == null) request else request.newBuilder()
                .header("Authorization", "Bearer $token")
                .apply {
                    if (profile == ProviderConnectionProfile.OPENAI_CODEX) {
                        header("ChatGPT-Account-Id", codexAccountId(token))
                    }
                }
                .build()
            val call = httpClient.newCall(authorized)
            val binding = controller.registerCancel(call::cancel)
            try {
                controller.throwIfCancelled()
                call.execute().use { response ->
                    controller.throwIfCancelled()
                    if (profile != null && response.code == 401 && !refreshed) {
                        rejectedToken = token
                        refreshed = true
                        onAuthenticationRetry()
                    } else {
                        if (profile != null && response.code == 401) {
                            val failure = AgentModelFailure.http(response.code, response.peekBody(16_384).string())
                            if (failure.code != "HTTP_401") throw failure
                            throw AgentModelFailure(
                                "OAUTH_UNAUTHORIZED", false, "订阅登录已失效，请重新登录服务商账户。",
                            )
                        }
                        return consume(response)
                    }
                }
            } catch (failure: Throwable) {
                controller.throwIfCancelled()
                throw failure
            } finally {
                binding.close()
            }
        }
    }
}
