package io.github.zhh_lgtm.nexo.metrics

import java.time.DayOfWeek
import java.time.Instant
import java.time.ZoneId
import java.util.Locale

/**
 * Per-model user pricing policy supporting:
 * 1. 1-tap Free override (`isFree = true` -> ¥0 / $0, revision `free:v1`).
 * 2. General custom time-of-day / peak-offpeak schedules for ANY provider/model
 *    (supporting overnight hour ranges such as 23..7, custom timezone, weekdays-only, and DeepSeek preset).
 */
data class CustomModelPriceRule(
    val providerId: String,
    val modelId: String,
    val isFree: Boolean = false,
    val scheduleEnabled: Boolean = false,
    val currency: String = "CNY",
    val timezoneId: String = "UTC",
    /** Inclusive start hour (0..23) of the off-peak/discount window. */
    val discountStartHour: Int = 0,
    /** Exclusive end hour (0..23) of the off-peak/discount window (supports overnight wrap when end <= start). */
    val discountEndHour: Int = 8,
    val weekendAlwaysDiscount: Boolean = false,
    val standardInput: String = "",
    val standardOutput: String = "",
    val standardCacheRead: String = "",
    val standardCacheWrite: String = "",
    val discountInput: String = "",
    val discountOutput: String = "",
    val discountCacheRead: String = "",
    val discountCacheWrite: String = "",
    val updatedAt: Long = System.currentTimeMillis(),
) {
    fun isDiscountWindow(now: Long = System.currentTimeMillis()): Boolean {
        val zone = runCatching { ZoneId.of(timezoneId) }.getOrElse { ZoneId.systemDefault() }
        val zoned = Instant.ofEpochMilli(now).atZone(zone)
        if (weekendAlwaysDiscount && zoned.dayOfWeek in setOf(DayOfWeek.SATURDAY, DayOfWeek.SUNDAY)) {
            return true
        }
        val hour = zoned.hour
        val start = discountStartHour.coerceIn(0, 23)
        val end = discountEndHour.coerceIn(0, 23)
        return when {
            start == end -> false
            start < end -> hour in start until end
            else -> hour >= start || hour < end
        }
    }

    fun resolvePrice(now: Long = System.currentTimeMillis()): AgentTokenPrice? {
        if (isFree) {
            return AgentTokenPrice.create(
                currency = currency.trim().uppercase(Locale.ROOT).takeIf { it.length == 3 } ?: "CNY",
                input = "0",
                output = "0",
                cacheRead = "0",
                cacheWrite = "0",
                now = now,
                revision = FREE_REVISION,
            )
        }
        if (!scheduleEnabled) return null
        val inDiscount = isDiscountWindow(now)
        val inRate = (if (inDiscount) discountInput else standardInput).trim()
        val outRate = (if (inDiscount) discountOutput else standardOutput).trim()
        val readRate = (if (inDiscount) discountCacheRead else standardCacheRead).trim()
        val writeRate = (if (inDiscount) discountCacheWrite else standardCacheWrite).trim()
        if (inRate.isEmpty() || outRate.isEmpty()) return null
        val tag = if (inDiscount) "schedule:offpeak:v1" else "schedule:peak:v1"
        return runCatching {
            AgentTokenPrice.create(
                currency = currency,
                input = inRate,
                output = outRate,
                cacheRead = readRate,
                cacheWrite = writeRate,
                now = now,
                revision = tag,
            )
        }.getOrNull()
    }

    companion object {
        const val FREE_REVISION = "free:v1"

        fun deepSeekPreset(providerId: String, modelId: String): CustomModelPriceRule {
            val isReasoner = modelId.contains("reasoner", ignoreCase = true) ||
                modelId.contains("r1", ignoreCase = true) ||
                modelId.contains("pro", ignoreCase = true)
            return CustomModelPriceRule(
                providerId = providerId,
                modelId = modelId,
                isFree = false,
                scheduleEnabled = true,
                currency = "CNY",
                timezoneId = "Asia/Shanghai",
                discountStartHour = 0,
                discountEndHour = 8,
                weekendAlwaysDiscount = false,
                standardInput = if (isReasoner) "4" else "2",
                standardOutput = if (isReasoner) "16" else "8",
                standardCacheRead = if (isReasoner) "1" else "0.5",
                standardCacheWrite = "",
                discountInput = if (isReasoner) "1" else "1",
                discountOutput = if (isReasoner) "4" else "4",
                discountCacheRead = if (isReasoner) "0.25" else "0.25",
                discountCacheWrite = "",
            )
        }
    }
}
