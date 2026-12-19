package io.github.mangi.nexo.agent.runtime

import io.github.zhh_lgtm.nexo.metrics.MetricsBudget
import io.github.zhh_lgtm.nexo.metrics.MetricsBudgetSettings
import android.content.Context

class AgentMetricsBudgetStore(context: Context) : MetricsBudget {
    private companion object {
        private const val PREFS = "nexo_metrics_budget"
        private const val KEY_DAILY = "daily_limit_cny"
        private const val KEY_MONTHLY = "monthly_limit_cny"
        private const val KEY_WARN = "warn_percent"
    }

    private val prefs =
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    override fun read(): MetricsBudgetSettings {
        val daily = prefs.getString(KEY_DAILY, null)?.toDoubleOrNull()?.takeIf { it.isFinite() && it > 0.0 }
        val monthly = prefs.getString(KEY_MONTHLY, null)?.toDoubleOrNull()?.takeIf { it.isFinite() && it > 0.0 }
        val warn = prefs.getInt(KEY_WARN, 80).coerceIn(50, 99)
        return MetricsBudgetSettings(daily, monthly, warn)
    }

    override fun save(settings: MetricsBudgetSettings) {
        prefs.edit().apply {
            val d = settings.dailyLimitCny?.takeIf { it.isFinite() && it > 0.0 }
            val m = settings.monthlyLimitCny?.takeIf { it.isFinite() && it > 0.0 }
            if (d == null) remove(KEY_DAILY) else putString(KEY_DAILY, d.toString())
            if (m == null) remove(KEY_MONTHLY) else putString(KEY_MONTHLY, m.toString())
            putInt(KEY_WARN, settings.warnPercent.coerceIn(50, 99))
        }.apply()
    }
}
