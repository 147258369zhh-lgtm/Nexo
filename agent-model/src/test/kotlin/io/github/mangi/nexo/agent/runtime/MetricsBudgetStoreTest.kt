package io.github.mangi.nexo.agent.runtime

import android.app.Application
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class MetricsBudgetStoreTest {
    @Test fun readRejectsNonFiniteBudgetAndKeepsTheValidLimit() {
        val app = RuntimeEnvironment.getApplication()
        app.getSharedPreferences("nexo_metrics_budget", 0).edit()
            .putString("daily_limit_cny", "Infinity")
            .putString("monthly_limit_cny", "32.5")
            .apply()
        val budget = AgentMetricsBudgetStore(app).read()
        assertNull(budget.dailyLimitCny)
        assertEquals(32.5, requireNotNull(budget.monthlyLimitCny), 0.0)
    }
}
