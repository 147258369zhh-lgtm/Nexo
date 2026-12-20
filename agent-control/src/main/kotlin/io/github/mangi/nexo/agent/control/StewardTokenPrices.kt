package io.github.mangi.nexo.agent.control

import android.content.Context
import io.github.mangi.nexo.agent.runtime.CustomPriceScheduleStore
import io.github.zhh_lgtm.nexo.metrics.AgentTokenPrice
import io.github.zhh_lgtm.nexo.metrics.CustomModelPriceRule
import io.github.zhh_lgtm.nexo.metrics.RunMetricsPrices
import org.json.JSONArray
import org.json.JSONObject

internal fun configureTokenPriceRegistration(
    schedules: CustomPriceScheduleStore,
    prices: (Context) -> RunMetricsPrices,
): NexoControlRegistration = NexoControlRegistration(
    info = NexoControlCapabilityInfo(
        id = "settings.token_price.configure",
        title = "软件管家 · 写入模型计价/免费/分时规则",
        category = "模型",
        summary = "写入指定模型的每百万 Token 价格，或一键设为免费 (¥0)，或配置峰谷分时计价规则",
        danger = NexoControlDanger.WRITE,
        parameters = JSONObject()
            .put("type", "object")
            .put(
                "properties",
                JSONObject()
                    .put("providerId", JSONObject().put("type", "string").put("minLength", 1).put("maxLength", 128))
                    .put("modelId", JSONObject().put("type", "string").put("minLength", 1).put("maxLength", 200))
                    .put("isFree", JSONObject().put("type", "boolean"))
                    .put("currency", JSONObject().put("type", "string").put("minLength", 3).put("maxLength", 3))
                    .put("input", JSONObject().put("type", "string").put("maxLength", 24))
                    .put("output", JSONObject().put("type", "string").put("maxLength", 24))
                    .put("cacheRead", JSONObject().put("type", "string").put("maxLength", 24))
                    .put("cacheWrite", JSONObject().put("type", "string").put("maxLength", 24))
                    .put("scheduleEnabled", JSONObject().put("type", "boolean"))
                    .put("timezoneId", JSONObject().put("type", "string").put("maxLength", 64))
                    .put("discountStartHour", JSONObject().put("type", "integer").put("minimum", 0).put("maximum", 23))
                    .put("discountEndHour", JSONObject().put("type", "integer").put("minimum", 0).put("maximum", 23))
                    .put("discountInput", JSONObject().put("type", "string").put("maxLength", 24))
                    .put("discountOutput", JSONObject().put("type", "string").put("maxLength", 24))
                    .put("discountCacheRead", JSONObject().put("type", "string").put("maxLength", 24)),
            )
            .put("required", JSONArray(listOf("providerId", "modelId")))
            .put("additionalProperties", false),
        canRead = false,
    ),
    execute = { context, args ->
        val providerId = args.getString("providerId").trim()
        val modelId = args.getString("modelId").trim()
        val isFree = args.optBoolean("isFree", false)
        val scheduleEnabled = args.optBoolean("scheduleEnabled", false) && !isFree
        val currency = args.optString("currency", if (isFree) "CNY" else "USD").trim().uppercase()
        val input = if (isFree) "0" else args.optString("input").trim()
        val output = if (isFree) "0" else args.optString("output").trim()
        val cacheRead = if (isFree) "0" else args.optString("cacheRead").trim()
        val cacheWrite = if (isFree) "0" else args.optString("cacheWrite").trim()
        val price = runCatching {
            AgentTokenPrice.create(
                currency = currency,
                input = input,
                output = output,
                cacheRead = cacheRead,
                cacheWrite = cacheWrite,
                revision = if (isFree) CustomModelPriceRule.FREE_REVISION else "steward:v1",
            )
        }.getOrElse {
            throw NexoControlException("INVALID_PRICE", "价格参数无效，请提供合法的币种和数字单价（每百万 Token）")
        }
        if (isFree || scheduleEnabled) {
            schedules.save(
                context,
                CustomModelPriceRule(
                    providerId = providerId,
                    modelId = modelId,
                    isFree = isFree,
                    scheduleEnabled = scheduleEnabled,
                    currency = currency,
                    timezoneId = args.optString("timezoneId", "Asia/Shanghai").ifBlank { "Asia/Shanghai" },
                    discountStartHour = args.optInt("discountStartHour", 0).coerceIn(0, 23),
                    discountEndHour = args.optInt("discountEndHour", 8).coerceIn(0, 23),
                    standardInput = input,
                    standardOutput = output,
                    standardCacheRead = cacheRead,
                    standardCacheWrite = cacheWrite,
                    discountInput = args.optString("discountInput", input).trim(),
                    discountOutput = args.optString("discountOutput", output).trim(),
                    discountCacheRead = args.optString("discountCacheRead", cacheRead).trim(),
                ),
            )
        } else {
            schedules.remove(context, providerId, modelId)
        }
        prices(context).save(providerId, modelId, price)
        JSONObject()
            .put("providerId", providerId)
            .put("modelId", modelId)
            .put("isFree", isFree)
            .put("scheduleEnabled", scheduleEnabled)
            .put("currency", price.currency)
            .put("input", price.input)
            .put("output", price.output)
    },
)
