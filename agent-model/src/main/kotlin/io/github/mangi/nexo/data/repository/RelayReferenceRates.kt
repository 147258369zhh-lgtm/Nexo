package io.github.mangi.nexo.data.repository

import io.github.zhh_lgtm.nexo.metrics.AgentTokenPrice
import org.json.JSONObject

/** models.dev quotes USD per million tokens. Never guess an alias or choose an arbitrary vendor. */
object RelayReferenceRates {
    fun parse(raw: String, capturedAt: Long): Map<String, AgentTokenPrice> {
        val root = JSONObject(raw)
        val exact = LinkedHashMap<String, AgentTokenPrice>()
        val unqualified = LinkedHashMap<String, AgentTokenPrice>()
        val conflicting = HashSet<String>()
        val official = LinkedHashMap<String, AgentTokenPrice>()
        val origins = setOf("openai", "anthropic", "google", "deepseek", "xai", "mistral", "cohere", "moonshotai", "zai", "minimax")
        val ambiguousOfficial = HashSet<String>()
        root.keys().forEach { provider ->
            val models = root.optJSONObject(provider)?.optJSONObject("models") ?: return@forEach
            models.keys().forEach modelLoop@{ model ->
                val cost = models.optJSONObject(model)?.optJSONObject("cost") ?: return@modelLoop
                fun rate(key: String): String = (cost.opt(key) as? Number)?.toString()?.takeIf { it.length <= 48 }
                    ?.toBigDecimalOrNull()?.stripTrailingZeros()?.takeIf { it.scale() in -7..8 }
                    ?.toPlainString().orEmpty()
                val price = runCatching {
                    AgentTokenPrice.create("USD", rate("input"), rate("output"), rate("cache_read"), rate("cache_write"),
                        capturedAt, revision = "models.dev:$capturedAt")
                }.getOrNull() ?: return@modelLoop
                val previous = unqualified.putIfAbsent(model, price)
                if (previous != null && previous != price) conflicting.add(model)
                if ('/' !in model) exact["$provider/$model"] = price
                if (provider in origins) {
                    val prior = official.putIfAbsent(model, price)
                    if (prior != null && prior != price) ambiguousOfficial.add(model)
                }
            }
        }
        conflicting.forEach(unqualified::remove)
        // An explicit catalog model ID wins over the generated provider/model spelling.
        ambiguousOfficial.forEach(official::remove)
        return exact + unqualified + official
    }
}
