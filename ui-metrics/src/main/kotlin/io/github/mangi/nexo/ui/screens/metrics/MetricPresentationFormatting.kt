package io.github.mangi.nexo.ui.screens.metrics

import java.math.BigDecimal
import java.math.RoundingMode
import io.github.zhh_lgtm.nexo.metrics.AgentRequestUsage

/** Formats request duration with the same units and precision used by metrics screens. */
fun metricDuration(value: Long?): String {
    if (value == null) return "—"
    return if (value < 1_000L) "${value} ms" else "%.2fs".format(value / 1_000.0)
}

/** Returns the displayed output speed, or null when the request has no usable timing/token data. */
fun requestOutputSpeed(usage: AgentRequestUsage, firstTextMs: Long?, totalMs: Long?): String? {
    val tokens = usage.billableOutputTokens ?: usage.outputTokens ?: return null
    val finished = totalMs ?: return null
    val streamingMs = (finished - (firstTextMs ?: 0L)).coerceAtLeast(0L)
    val durationMs = if (streamingMs > 0L) streamingMs else finished
    if (durationMs <= 0L) return null
    return java.text.NumberFormat.getNumberInstance().apply { maximumFractionDigits = 1 }
        .format(tokens * 1_000.0 / durationMs)
}

fun compactMetric(value: Long): String = when {
    value >= 1_000_000_000L -> "%.2fB".format(value / 1_000_000_000.0)
    value >= 1_000_000L -> "%.2fM".format(value / 1_000_000.0)
    value >= 10_000L -> "%.1fK".format(value / 1_000.0)
    else -> java.text.NumberFormat.getIntegerInstance().format(value)
}

fun cnyAmountText(amount: BigDecimal): String = when {
    amount.signum() > 0 && amount < BigDecimal("0.01") -> "＜¥0.01"
    else -> "¥" + amount.setScale(2, RoundingMode.HALF_UP).toPlainString()
}
