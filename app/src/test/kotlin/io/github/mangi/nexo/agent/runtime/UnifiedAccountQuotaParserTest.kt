package io.github.mangi.nexo.agent.runtime

import io.github.mangi.nexo.agent.model.MagpieQuotaCard
import io.github.mangi.nexo.agent.model.MagpieQuotaWindow
import io.github.mangi.nexo.data.model.Model
import io.github.mangi.nexo.data.repository.RelayAccountInfo
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class UnifiedAccountQuotaParserTest {

    @Test
    fun jsonPathExtractorSupportsNestedObjectsAndArrayIndices() {
        val root = JSONObject(
            """
            {
              "data": {
                "available_balance": 42.5,
                "items": [
                  {"label": "first", "remaining": 1200},
                  {"label": "second", "remaining": 300}
                ]
              }
            }
            """.trimIndent(),
        )
        assertEquals("42.5", CustomBalanceConfigStore.extractJsonPath(root, "data.available_balance"))
        assertEquals("1200", CustomBalanceConfigStore.extractJsonPath(root, "$.data.items[0].remaining"))
        assertEquals("300", CustomBalanceConfigStore.extractJsonPath(root, "data.items[1].remaining"))
        assertNull(CustomBalanceConfigStore.extractJsonPath(root, "data.items[5].remaining"))
        assertNull(CustomBalanceConfigStore.extractJsonPath(root, "data.missing.field"))
    }

    @Test
    fun parsesOpenRouterCreditsMoonshotSiliconFlowVercelAndCustomBalances() {
        val orSnap = UpstreamAccountBillingClient.parseOpenRouterCredits(
            providerId = "or",
            providerName = "OpenRouter",
            body = """{"data":{"total_credits":25.0,"total_usage":7.25}}""",
        )
        assertNotNull(orSnap)
        assertEquals("$17.75 USD", orSnap?.primaryBalance)

        val msSnap = UpstreamAccountBillingClient.parseMoonshotBalance(
            providerId = "ms",
            providerName = "Moonshot",
            body = """{"data":{"available_balance":88.5,"cash_balance":50.0,"voucher_balance":38.5}}""",
            currency = "CNY",
        )
        assertNotNull(msSnap)
        assertEquals("¥88.5 CNY", msSnap?.primaryBalance)
        assertTrue(msSnap?.secondaryMetric.orEmpty().contains("代金券"))

        val sfSnap = UpstreamAccountBillingClient.parseSiliconFlowBalance(
            providerId = "sf",
            providerName = "硅基流动",
            body = """{"data":{"totalBalance":"19.2","chargeBalance":"15.0","balance":"4.2"}}""",
            currency = "CNY",
        )
        assertNotNull(sfSnap)
        assertEquals("¥19.2 CNY", sfSnap?.primaryBalance)

        val vercelSnap = UpstreamAccountBillingClient.parseVercelCredits(
            providerId = "vc",
            providerName = "Vercel",
            body = """{"balance":"12.345","total_used":"2.5"}""",
        )
        assertNotNull(vercelSnap)
        assertEquals("$12.35 USD", vercelSnap?.primaryBalance)

        val customSnap = UpstreamAccountBillingClient.parseCustomBalance(
            providerId = "custom",
            providerName = "MyRelay",
            body = """{"wallet":{"points":9876.5}}""",
            config = CustomBalanceConfig(url = "https://relay.example.com/bal", jsonPath = "wallet.points", unit = "积分"),
        )
        assertNotNull(customSnap)
        assertEquals("9876.5 积分", customSnap?.primaryBalance)
    }

    @Test
    fun relayEndpointsAllowInsecureHttpOnlyForLocalOrPrivateHosts() {
        assertTrue(RelayAccountInfo.endpoints("http://192.168.1.10:3000/v1", allowInsecureHttp = false).isEmpty())
        assertEquals(3, RelayAccountInfo.endpoints("http://192.168.1.10:3000/v1", allowInsecureHttp = true).size)
        assertTrue(RelayAccountInfo.endpoints("http://api.public-relay.example.com/v1", allowInsecureHttp = true).isEmpty())
        assertEquals(3, RelayAccountInfo.endpoints("https://api.public-relay.example.com/v1", allowInsecureHttp = false).size)
    }

    @Test
    fun upstreamRouteLabelsFormatFriendlyProviderAndAccountNames() {
        val model = Model(
            id = "m1",
            modelId = "workbuddy/glm-5.3",
            displayName = "GLM-5.3",
            ownedBy = "workbuddy",
            upstreamProviderName = "WorkBuddy",
            upstreamAccountCount = 2,
        )
        assertEquals("workbuddy", model.effectiveUpstreamProviderId)
        assertEquals("WorkBuddy", model.upstreamDisplayLabel())
        assertEquals("TRAE CN", Model.formatUpstreamProviderName("trae-cn"))
        assertEquals("Qoder 国内", Model.formatUpstreamProviderName("qoder-cn"))

        val ev = AgentEvent.ProviderResponseStarted(
            round = 1,
            httpCode = 200,
            upstreamProvider = "workbuddy",
            upstreamAccount = "主号",
            routeFallback = "true",
        )
        assertEquals("WorkBuddy(主号)·容灾", ev.formatUpstreamRouteLabel())
    }

    @Test
    fun summarizesMagpieQuotaCardsForGatewayBadge() {
        val cards = listOf(
            MagpieQuotaCard(
                provider = "workbuddy",
                name = "WorkBuddy",
                user = "alice",
                uid = "u1",
                alias = "主号",
                pin = "workbuddy/主号",
                plan = "Pro",
                balance = "",
                primaryLabel = "余 1240 积分",
                secondaryLabel = "套餐 1000 · 赠送 240",
                windows = listOf(
                    MagpieQuotaWindow(
                        name = "Total",
                        used = 38.0,
                        amount = 760.0,
                        limit = 2000.0,
                        balance = 1240.0,
                        unit = "积分",
                        display = "1240 / 2000",
                        resetsAt = "",
                        runsOut = 0.0,
                        runsOutAt = "",
                        unlimited = false,
                        free = false,
                    ),
                ),
                error = "",
                lowWarning = false,
                inFlight = 1,
                cooldownUntil = 0L,
                fetchedAtMs = 1000L,
            ),
            MagpieQuotaCard(
                provider = "trae-cn",
                name = "TRAE CN",
                user = "bob",
                uid = "u2",
                alias = "",
                pin = "trae-cn/bob",
                plan = "Free",
                balance = "",
                primaryLabel = "余 50 积分",
                secondaryLabel = "即将过期",
                windows = emptyList(),
                error = "",
                lowWarning = true,
                inFlight = 0,
                cooldownUntil = 0L,
                fetchedAtMs = 1000L,
            ),
        )
        val summary = UnifiedAccountQuotaRepository.summarizeMagpieCards(cards, nowMs = 2000L)
        assertNotNull(summary)
        assertTrue(summary!!.lowWarning)
        assertEquals("2账号 · 1预警", summary.primaryLabel)
        assertFalse(summary.secondaryLabel.isNullOrBlank())
    }
}
