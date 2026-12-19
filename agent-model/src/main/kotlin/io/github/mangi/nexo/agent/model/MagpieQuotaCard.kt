package io.github.mangi.nexo.agent.model

import org.json.JSONArray

data class MagpieQuotaWindow(
    val name: String,
    val used: Double,
    val amount: Double,
    val limit: Double,
    val balance: Double?,
    val unit: String,
    val display: String,
    val resetsAt: String,
    val runsOut: Double,
    val runsOutAt: String,
    val unlimited: Boolean,
    val free: Boolean,
)

data class MagpieQuotaCard(
    val provider: String,
    val name: String,
    val user: String,
    val uid: String,
    val alias: String,
    val pin: String,
    val plan: String,
    val balance: String,
    val primaryLabel: String,
    val secondaryLabel: String,
    val windows: List<MagpieQuotaWindow>,
    val error: String,
    val lowWarning: Boolean,
    val inFlight: Int,
    val cooldownUntil: Long,
    val fetchedAtMs: Long,
) {
    val accountDisplayName: String
        get() = alias.ifBlank { user }.ifBlank { name.ifBlank { provider } }
}

fun parseMagpieQuotaCards(array: JSONArray?): List<MagpieQuotaCard> {
    if (array == null) return emptyList()
    return buildList {
        for (i in 0 until array.length()) {
            val row = array.optJSONObject(i) ?: continue
            val windowsArr = row.optJSONArray("windows")
            val windows = buildList {
                if (windowsArr != null) {
                    for (j in 0 until windowsArr.length()) {
                        val w = windowsArr.optJSONObject(j) ?: continue
                        val balanceVal = if (w.has("balance") && !w.isNull("balance")) w.optDouble("balance") else null
                        add(
                            MagpieQuotaWindow(
                                name = w.optString("name"),
                                used = w.optDouble("used", 0.0),
                                amount = w.optDouble("amount", 0.0),
                                limit = w.optDouble("limit", 0.0),
                                balance = balanceVal?.takeIf { it.isFinite() },
                                unit = w.optString("unit"),
                                display = w.optString("display"),
                                resetsAt = w.optString("resetsAt"),
                                runsOut = w.optDouble("runsOut", 0.0),
                                runsOutAt = w.optString("runsOutAt"),
                                unlimited = w.optBoolean("unlimited", false),
                                free = w.optBoolean("free", false),
                            ),
                        )
                    }
                }
            }
            add(
                MagpieQuotaCard(
                    provider = row.optString("provider"),
                    name = row.optString("name"),
                    user = row.optString("user"),
                    uid = row.optString("uid"),
                    alias = row.optString("alias"),
                    pin = row.optString("pin"),
                    plan = row.optString("plan"),
                    balance = row.optString("balance"),
                    primaryLabel = row.optString("primaryLabel"),
                    secondaryLabel = row.optString("secondaryLabel"),
                    windows = windows,
                    error = row.optString("error"),
                    lowWarning = row.optBoolean("lowWarning", false),
                    inFlight = row.optInt("inFlight", 0),
                    cooldownUntil = row.optLong("cooldownUntil", 0L),
                    fetchedAtMs = row.optLong("fetchedAtMs", 0L),
                ),
            )
        }
    }
}
