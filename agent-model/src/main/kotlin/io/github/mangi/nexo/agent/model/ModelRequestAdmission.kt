package io.github.mangi.nexo.agent.model

import org.json.JSONArray
import org.json.JSONObject

/** Keep compaction on the current client only for the same provider connection and model. */
fun <P : Any> ModelConfig.compactionClient(
    provider: P,
    compactionConfig: ModelConfig?,
    compactionProvider: P?,
    resolve: (ModelConfig) -> P,
): P {
    if (compactionProvider != null) return compactionProvider
    if (compactionConfig == null || providerId == compactionConfig.providerId &&
        baseUrl == compactionConfig.baseUrl &&
        geminiEndpointMode == compactionConfig.geminiEndpointMode &&
        authMode == compactionConfig.authMode &&
        model == compactionConfig.model
    ) return provider
    return resolve(compactionConfig)
}

/** Extension filtering happens later, after preparation. Reuse the original web schema there. */
class ModelRequestAdmission(
    requested: ModelConfig,
    costLimited: Boolean,
    hasBudgetOwner: () -> Boolean,
    hasImages: Boolean,
    webAllowed: () -> Boolean,
    toolFilter: ((JSONArray) -> JSONArray)?,
    gatewayManaged: Boolean,
) {
    constructor(
        requested: ModelConfig, costLimited: Boolean, hasBudgetOwner: () -> Boolean,
        hasImages: Boolean, webAllowed: () -> Boolean, toolFilter: ((JSONArray) -> JSONArray)?,
    ) : this(requested, costLimited, hasBudgetOwner, hasImages, webAllowed, toolFilter, false)

    private val webSchema: JSONArray
    val config: ModelConfig

    init {
        if (costLimited && !hasBudgetOwner()) {
            throw AgentModelFailure("MODEL_COST_BUDGET_OWNER_REQUIRED", false, "费用预算缺少可靠执行记录，本次请求未启动。")
        }
        webSchema = JSONArray().put(
            JSONObject().put("type", "function").put("function", JSONObject().put("name", "web_search")),
        )
        config = if (requested.hostedWebSearchEnabled &&
            (!webAllowed() || toolFilter?.invoke(webSchema)?.length() == 0)
        ) requested.copy(hostedWebSearchEnabled = false) else requested
        if (!gatewayManaged) config.validate()
        if (hasImages && !config.supportsImageInput) {
            throw AgentModelFailure(
                code = "MODEL_IMAGE_INPUT_UNSUPPORTED",
                retryable = false,
                message = "当前模型未声明图片输入能力。请在模型设置中启用“图片输入”，或切换到支持视觉的模型。",
            )
        }
    }

    fun afterExtensions(filter: (JSONArray) -> JSONArray): ModelConfig =
        if (config.hostedWebSearchEnabled && filter(webSchema).length() == 0) {
            config.copy(hostedWebSearchEnabled = false)
        } else config
}
