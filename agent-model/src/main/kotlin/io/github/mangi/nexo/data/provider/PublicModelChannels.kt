package io.github.mangi.nexo.data.provider

import io.github.mangi.nexo.data.model.OpenAiCompatibleProviderSetting
import io.github.mangi.nexo.data.model.OpenAiEndpointMode
import io.github.mangi.nexo.data.model.ProviderAuthModes
import io.github.mangi.nexo.data.model.ProviderSetting
import java.util.concurrent.ConcurrentHashMap
import io.github.mangi.nexo.agent.model.AgentModelFailure

/** Public gateways require explicit creation and an in-process verified Kilo catalog. */
object PublicModelChannels {
    const val OPENCODE = "public-opencode"
    const val KILO = "public-kilo"
    private val cooldowns = ConcurrentHashMap<String, Long>()
    @Volatile private var freeModels: Set<String> = emptySet()

    fun isPublic(id: String) = id == OPENCODE || id == KILO
    fun preset(id: String): OpenAiCompatibleProviderSetting = when (id) {
        OPENCODE -> OpenAiCompatibleProviderSetting(id, "OpenCode 公共免密网关", "https://opencode.ai/inference/v1", apiKey = "public")
        KILO -> OpenAiCompatibleProviderSetting(id, "Kilo 公共免费池", "https://api.kilo.ai/api/gateway")
        else -> error("未知公共渠道")
    }

    fun validateSetting(value: ProviderSetting) {
        if (!isPublic(value.id)) return
        val expected = preset(value.id)
        require(value is OpenAiCompatibleProviderSetting && value.name == expected.name &&
            value.baseUrl == expected.baseUrl && value.apiKey == expected.apiKey &&
            value.authMode == ProviderAuthModes.API_KEY && value.endpointMode == OpenAiEndpointMode.CHAT_COMPLETIONS &&
            value.customHeaders.isEmpty() && value.customBody.isEmpty() && !value.allowInsecureHttp &&
            value.models.all { it.customHeaders.isEmpty() && it.customBody.isEmpty() }) {
            "公共渠道配置无效"
        }
    }

    fun validate(id: String, url: okhttp3.HttpUrl, authorization: String?, model: String?) {
        if (!isPublic(id)) return
        val base = preset(id).baseUrl
        require(url.toString() == "$base/models" || url.toString() == "$base/chat/completions") { "公共渠道地址无效" }
        require(authorization == if (id == OPENCODE) "Bearer public" else null) { "公共渠道认证无效" }
        check((cooldowns[id] ?: 0L) <= System.currentTimeMillis()) { "公共渠道正在限流冷却，请稍后重试" }
        if (id == KILO && model != null) require(model in freeModels) { "请手动刷新 Kilo 免费模型目录后再使用" }
    }

    fun updateFreeModels(ids: Set<String>) { freeModels = ids.toSet() }
    fun rateLimited(id: String, retryAfter: String?) {
        if (!isPublic(id)) return
        val delay = AgentModelFailure.parseRetryAfterMillis(retryAfter) ?: 60_000L
        val now = System.currentTimeMillis()
        val deadline = if (delay > Long.MAX_VALUE - now) Long.MAX_VALUE else now + delay
        cooldowns.merge(id, deadline, ::maxOf)
    }
}
