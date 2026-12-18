package io.github.mangi.nexo.agent.runtime

import io.github.zhh_lgtm.nexo.metrics.CustomModelPriceRule
import android.content.Context
import io.github.zhh_lgtm.nexo.metrics.AgentTokenPrice
import org.json.JSONObject

internal object CustomPriceScheduleStore {
    private const val PREFS = "nexo_custom_price_rules"
    private const val KEY_PREFIX = "rule."

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    private fun storageKey(providerId: String, modelId: String): String =
        "$KEY_PREFIX${providerId.length}:$providerId$modelId"

    fun get(context: Context, providerId: String, modelId: String): CustomModelPriceRule? {
        val raw = prefs(context).getString(storageKey(providerId, modelId), null) ?: return null
        return runCatching { decode(JSONObject(raw)) }.getOrNull()
    }

    fun listAll(context: Context): List<CustomModelPriceRule> =
        prefs(context).all.values.mapNotNull { raw ->
            (raw as? String)?.let { runCatching { decode(JSONObject(it)) }.getOrNull() }
        }

    fun save(context: Context, rule: CustomModelPriceRule) {
        require(rule.providerId.isNotBlank() && rule.modelId.isNotBlank())
        val encoded = encode(rule.copy(updatedAt = System.currentTimeMillis())).toString()
        prefs(context).edit().putString(storageKey(rule.providerId, rule.modelId), encoded).apply()
    }

    fun remove(context: Context, providerId: String, modelId: String) {
        prefs(context).edit().remove(storageKey(providerId, modelId)).apply()
    }

    fun resolveNow(
        context: Context,
        providerId: String,
        modelId: String,
        now: Long = System.currentTimeMillis(),
    ): AgentTokenPrice? = get(context, providerId, modelId)?.resolvePrice(now)

    private fun encode(rule: CustomModelPriceRule): JSONObject = JSONObject()
        .put("providerId", rule.providerId)
        .put("modelId", rule.modelId)
        .put("isFree", rule.isFree)
        .put("scheduleEnabled", rule.scheduleEnabled)
        .put("currency", rule.currency)
        .put("timezoneId", rule.timezoneId)
        .put("discountStartHour", rule.discountStartHour)
        .put("discountEndHour", rule.discountEndHour)
        .put("weekendAlwaysDiscount", rule.weekendAlwaysDiscount)
        .put("standardInput", rule.standardInput)
        .put("standardOutput", rule.standardOutput)
        .put("standardCacheRead", rule.standardCacheRead)
        .put("standardCacheWrite", rule.standardCacheWrite)
        .put("discountInput", rule.discountInput)
        .put("discountOutput", rule.discountOutput)
        .put("discountCacheRead", rule.discountCacheRead)
        .put("discountCacheWrite", rule.discountCacheWrite)
        .put("updatedAt", rule.updatedAt)

    private fun decode(json: JSONObject): CustomModelPriceRule = CustomModelPriceRule(
        providerId = json.getString("providerId"),
        modelId = json.getString("modelId"),
        isFree = json.optBoolean("isFree", false),
        scheduleEnabled = json.optBoolean("scheduleEnabled", false),
        currency = json.optString("currency", "CNY"),
        timezoneId = json.optString("timezoneId", "UTC"),
        discountStartHour = json.optInt("discountStartHour", 0).coerceIn(0, 23),
        discountEndHour = json.optInt("discountEndHour", 8).coerceIn(0, 23),
        weekendAlwaysDiscount = json.optBoolean("weekendAlwaysDiscount", false),
        standardInput = json.optString("standardInput", ""),
        standardOutput = json.optString("standardOutput", ""),
        standardCacheRead = json.optString("standardCacheRead", ""),
        standardCacheWrite = json.optString("standardCacheWrite", ""),
        discountInput = json.optString("discountInput", ""),
        discountOutput = json.optString("discountOutput", ""),
        discountCacheRead = json.optString("discountCacheRead", ""),
        discountCacheWrite = json.optString("discountCacheWrite", ""),
        updatedAt = json.optLong("updatedAt", 0L),
    )
}
