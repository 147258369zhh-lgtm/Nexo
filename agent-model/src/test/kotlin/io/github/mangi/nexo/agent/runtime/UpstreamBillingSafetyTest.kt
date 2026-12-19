package io.github.mangi.nexo.agent.runtime

import io.github.mangi.nexo.agent.model.MagpieQuotaCard
import io.github.mangi.nexo.agent.model.parseMagpieQuotaCards
import io.github.mangi.nexo.data.model.OpenAiCompatibleProviderSetting
import io.github.mangi.nexo.data.model.ProviderAuthModes
import io.github.mangi.nexo.data.model.ProviderSourceTypes
import io.github.mangi.nexo.data.repository.RelayAccountInfo
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class UpstreamBillingSafetyTest {
    @Test fun upstreamDecimalExponentsAreBoundedBeforeExpansion() {
        val sync = UpstreamPriceSync { _, _, _, _ -> error("unexpected write") }
        assertNull(sync.perTokenToPerMillion("1e1000000000"))
        assertNull(sync.perTokenToPerMillion("1e-1000000000"))
        assertNull(sync.perTokenToPerMillion("-0.1"))
        assertNull(sync.perTokenToPerMillion("1".repeat(60)))
        assertEquals("0.125", sync.perTokenToPerMillion("1.25e-7"))
        assertEquals("0", sync.perTokenToPerMillion("0"))
    }

    @Test fun onlyExactDomainsAndSubdomainsUseVendorAdapters() {
        fun provider(host: String) = OpenAiCompatibleProviderSetting(
            id = "test", name = "test", baseUrl = "https://$host/v1",
            apiKey = "unused", sourceType = ProviderSourceTypes.DEEPSEEK,
        )
        assertTrue(UpstreamAccountBillingClient.supportsBalanceQuery(provider("deepseek.com")))
        assertTrue(UpstreamAccountBillingClient.supportsBalanceQuery(provider("api.deepseek.com")))
        assertFalse(UpstreamAccountBillingClient.supportsBalanceQuery(provider("deepseek.com.example")))
        assertFalse(UpstreamAccountBillingClient.supportsBalanceQuery(provider("notopenrouter.ai")))
        assertFalse(RelayAccountInfo.supports(provider("aihubmix.com.example")))
        assertTrue(RelayAccountInfo.supports(provider("example.com").copy(sourceType = ProviderSourceTypes.CUSTOM)))
    }

    @Test fun oauthCannotUseAStaleApiKey() = runBlocking {
        val account = OpenAiCompatibleProviderSetting(
            id = "test", name = "test", baseUrl = "https://api.deepseek.com/v1",
            apiKey = "unused", authMode = ProviderAuthModes.OPENAI_CHATGPT,
        )
        assertFalse(UpstreamAccountBillingClient.supportsBalanceQuery(account))
        assertEquals("未查询", UpstreamAccountBillingClient.queryBalance(account).source)
    }

    @Test fun gatewayFailureFallsBackButCancellationAndRunStopEscape() = runBlocking {
        val cards = parseMagpieQuotaCards(JSONArray("""[{"name":"a","windows":[{"balance":"Infinity"}]}]"""))
        assertNull(cards.single().windows.single().balance)
        var failure: RuntimeException? = null
        val cache = object : AccountQuotaCache() {
            override suspend fun fetchGatewayQuotas(force: Boolean): List<MagpieQuotaCard> {
                failure?.let { throw it }
                return cards
            }
        }
        assertEquals(cards, cache.refreshMagpie(force = true))
        failure = IllegalStateException("transient")
        assertEquals(cards, cache.refreshMagpie(force = true))
        for (stop in listOf(CancellationException("cancel"), AgentRunCancelledException())) {
            failure = stop
            val result = runCatching { cache.refreshMagpie(force = true) }
            assertEquals(stop.javaClass, result.exceptionOrNull()?.javaClass)
            assertFalse(cache.isRefreshing.value)
        }
    }

    @Test fun concurrentRefreshesPublishInOrderAndShareCachedData() = runBlocking {
        withTimeout(5000) {
            val started = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            var calls = 0
            val cache = object : AccountQuotaCache() {
                override suspend fun fetchGatewayQuotas(force: Boolean): List<MagpieQuotaCard> {
                    calls++
                    started.complete(Unit)
                    release.await()
                    return parseMagpieQuotaCards(JSONArray("""[{"name":"a"}]"""))
                }
            }
            val first = async { cache.refreshMagpie() }
            started.await()
            assertTrue(cache.isRefreshing.value)
            val second = async { cache.refreshMagpie() }
            release.complete(Unit)
            assertEquals(first.await(), second.await())
            assertEquals(1, calls)
            assertFalse(cache.isRefreshing.value)
        }
    }
}
