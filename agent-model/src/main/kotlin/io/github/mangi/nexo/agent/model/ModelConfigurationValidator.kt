package io.github.mangi.nexo.agent.model

import io.github.mangi.nexo.data.provider.PublicModelChannels

/** Validation facts adapted from the settings/provider domain without carrying credentials elsewhere. */
interface ModelConfigurationInput {
    val baseUrl: String
    val apiKey: String
    val providerId: String
    val model: String
    val extraBodyJson: String
    val apiKeyAuthentication: Boolean
    val accountAuthentication: Boolean
    val gatewayAuthentication: Boolean
    val localOrPrivateEndpoint: Boolean
    val dedicatedImageGenerationModel: Boolean
    val reasoningMandatory: Boolean
    val reasoningDisabled: Boolean
}

object ModelConfigurationValidator {
    fun validate(input: ModelConfigurationInput) {
        require(input.baseUrl.isNotBlank()) { "请先配置 API 地址" }
        when {
            input.apiKeyAuthentication -> require(
                input.apiKey.isNotBlank() || input.gatewayAuthentication || input.localOrPrivateEndpoint ||
                    (input.providerId == PublicModelChannels.KILO && input.apiKey.isEmpty() &&
                        input.baseUrl == PublicModelChannels.preset(PublicModelChannels.KILO).baseUrl),
            ) { "请先配置 API Key" }
            input.accountAuthentication -> {
                require(input.providerId.isNotBlank()) { "账号登录缺少服务商标识，请重新选择服务商" }
                require(input.apiKey.isEmpty()) { "账号登录配置不能包含 API Key" }
            }
            else -> error("不支持的服务商认证方式")
        }
        require(input.model.isNotBlank()) { "请先配置模型名" }
        if (input.dedicatedImageGenerationModel) throw AgentModelFailure(
            "IMAGE_MODEL_IS_NOT_CHAT", false,
            "这是专用生图模型，请在模型策略中选为默认生图，再用支持工具的聊天模型发起请求。",
        )
        require(!input.reasoningMandatory || !input.reasoningDisabled) {
            "当前模型强制启用思考，不能选择 Off 或禁用思考权限"
        }
        if (input.extraBodyJson.isNotBlank()) {
            runCatching { org.json.JSONObject(input.extraBodyJson) }
                .getOrElse { failure -> error("额外请求体 JSON 无效：${failure.message ?: failure.javaClass.simpleName}") }
        }
    }
}
