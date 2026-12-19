package io.github.mangi.nexo.agent.runtime

import io.github.mangi.nexo.storage.NexoMetricsDatabase
import io.github.zhh_lgtm.nexo.metrics.AgentTokenPrice
import android.app.Application
import io.github.mangi.nexo.data.provider.BuiltinProviders
import java.time.LocalDate
import java.time.Instant
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class AgentOfficialPriceCatalogTest {
    private val context get() = RuntimeEnvironment.getApplication()

    @Before fun setup() {
        NexoMetricsDatabase.closeForTests()
        io.github.mangi.nexo.storage.DatabaseRegistry.deleteAllForTests(context)
        context.getSharedPreferences("official_token_price_tombstones", 0).edit().clear().commit()
        AgentTokenPriceStore.resetForTests()
    }

    @After fun close() {
        NexoMetricsDatabase.closeForTests()
        AgentTokenPriceStore.resetForTests()
    }

    @Test fun verifiedOfficialRatesSeedWithoutReplacingManualRatesOrDeletedPrices() = runBlocking(kotlinx.coroutines.Dispatchers.IO) {
        val seeded = AgentTokenPriceStore(context).resolve(BuiltinProviders.OPENAI_ID, "gpt-6.1-sol")!!
        assertEquals("USD", seeded.currency)
        assertEquals("2", seeded.input)
        assertEquals("10", seeded.output)
        assertEquals("0.1", seeded.cacheRead)
        assertEquals("official:builtin-openai:2026-11-12:v1", seeded.revision)
        assertEquals(LocalDate.of(2026, 11, 12), AgentOfficialPriceCatalog.verifiedOn(seeded))

        val manual = AgentTokenPrice.create("CNY", "3", "9", now = 123)
        AgentTokenPriceStore(context).save(BuiltinProviders.OPENAI_ID, "gpt-6.1-sol", manual)
        AgentTokenPriceStore.resetForTests()
        val afterManual = AgentTokenPriceStore(context).resolve(BuiltinProviders.OPENAI_ID, "gpt-6.1-sol")!!
        assertEquals(manual, afterManual)
        assertNotEquals(seeded.revision, afterManual.revision)

        AgentTokenPriceStore(context).remove(BuiltinProviders.OPENAI_ID, "gpt-6-luna")
        AgentTokenPriceStore.resetForTests()
        assertNull(AgentTokenPriceStore(context).resolve(BuiltinProviders.OPENAI_ID, "gpt-6-luna"))
    }

    @Test fun automaticSyncCannotResurrectDeletedOrOverwriteManualRates() = runBlocking(kotlinx.coroutines.Dispatchers.IO) {
        val store = AgentTokenPriceStore(context)
        val provider = BuiltinProviders.OPENAI_ID
        val model = "gpt-6.1-sol"
        val auto = AgentTokenPrice.create("USD", "1", "2", revision = "upstream:openrouter:test")
        val manual = AgentTokenPrice.create("CNY", "3", "9")
        assertEquals(PriceSyncTarget.Result.UPDATED, store.updatePrice(provider, model, auto, false))
        assertEquals(PriceSyncTarget.Result.SKIPPED, store.updatePrice(provider, model, auto.copy(input = "9"), true))
        assertEquals(auto, store.resolve(provider, model))
        store.save(provider, model, manual)
        assertEquals(PriceSyncTarget.Result.PROTECTED, store.updatePrice(provider, model, auto, false))
        assertEquals(manual, store.resolve(provider, model))
        store.remove(provider, model)
        assertEquals(PriceSyncTarget.Result.PROTECTED, store.updatePrice(provider, model, auto, true))
        assertEquals(PriceSyncTarget.Result.PROTECTED, store.updatePrice(provider, model, auto, false))
        assertNull(store.resolve(provider, model))
        store.save(provider, model, manual)
        assertEquals(manual, store.resolve(provider, model))
    }

    @Test fun deepSeekOfficialScheduleIsDynamicButManualAndDeletionStillWin() = runBlocking(kotlinx.coroutines.Dispatchers.IO) {
        val peak = AgentDeepSeekPriceSchedule.currentPrice(
            context,
            BuiltinProviders.DEEPSEEK_ID,
            "deepseek-flash",
            Instant.parse("2026-11-12T02:00:00Z").toEpochMilli(),
        )!!
        assertEquals("0.3", peak.input)
        assertEquals("1.2", peak.output)
        assertEquals("0.006", peak.cacheRead)
        assertTrue(peak.revision.contains(":peak:"))
        val offPeak = AgentDeepSeekPriceSchedule.currentPrice(
            context,
            BuiltinProviders.DEEPSEEK_ID,
            "deepseek-flash",
            Instant.parse("2026-11-14T02:00:00Z").toEpochMilli(),
        )!!
        assertEquals("0.15", offPeak.input)
        assertTrue(offPeak.revision.contains(":offpeak:"))

        val manual = AgentTokenPrice.create("CNY", "1", "2", now = 1)
        AgentTokenPriceStore(context).save(BuiltinProviders.DEEPSEEK_ID, "deepseek-flash", manual)
        assertEquals(manual, AgentTokenPriceStore(context).resolve(BuiltinProviders.DEEPSEEK_ID, "deepseek-flash"))
        AgentTokenPriceStore(context).remove(BuiltinProviders.DEEPSEEK_ID, "deepseek-flash")
        assertNull(AgentTokenPriceStore(context).resolve(BuiltinProviders.DEEPSEEK_ID, "deepseek-flash"))
    }
}
