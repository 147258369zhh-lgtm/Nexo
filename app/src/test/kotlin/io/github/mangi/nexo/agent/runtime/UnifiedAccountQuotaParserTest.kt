package io.github.mangi.nexo.agent.runtime

import io.github.mangi.nexo.agent.model.MagpieQuotaCard
import io.github.mangi.nexo.agent.model.MagpieQuotaWindow
import io.github.mangi.nexo.agent.runtime.UnifiedAccountQuotaRepository.toAccountQuotaSnapshot
import io.github.mangi.nexo.agent.runtime.UnifiedAccountQuotaRepository.toQuotaSnapshot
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
    fun openRouterRequiresBothOperandsAndKeepsDebtAndSubCentPrecision() {
        fun credits(json: String) = UpstreamAccountBillingClient.parseOpenRouterCredits("or", "OR", json)
        assertNull(credits("""{"total_credits":5}"""))
        assertNull(credits("""{"total_credits":5,"total_usage":"N/A"}"""))
        assertNull(credits("""{"total_credits":"1e9999","total_usage":1}"""))
        val snap = checkNotNull(credits("""{"total_credits":"5.005","total_usage":"5.014"}"""))
        assertEquals("$-0.01 USD", snap.primaryBalance)
        assertTrue(snap.toQuotaSnapshot().balanceCalculated)
        assertNull(snap.actualKeyCharge)
    }

    @Test
    fun keyLimitsAndUsageNeverBecomeWalletBalanceOrActualCharge() {
        fun key(json: String) = UpstreamAccountBillingClient.parseOpenRouterKey("or", "OR", JSONObject(json))
        val usage = key("""{"usage":14,"is_free_tier":true}""")
        assertNull(usage.primaryBalance)
        assertNull(usage.toQuotaSnapshot().primaryLabel)
        assertTrue(usage.toQuotaSnapshot().secondaryLabel.orEmpty().contains("已用 $14"))
        assertTrue(usage.toQuotaSnapshot().hasData)
        val key = key("""{"limit_remaining":0,"usage":14}""")
        assertNull(key.primaryBalance)
        assertEquals("Key 余 $0 USD", key.toQuotaSnapshot().primaryLabel)
        assertNull(key.toQuotaSnapshot().actualKeyCharge)
    }

    @Test
    fun relayUsesOnlyExplicitActualCostAndNeverSubstitutesTotalQuotaForRemaining() {
        val onlyLimit = RelayAccountInfo.Result("One API / 中转站", listOf(RelayAccountInfo.Field("总额度", "$50 USD")))
        val limit = UpstreamAccountBillingClient.parseRelayBalance("r", "R", onlyLimit)
        assertNull(limit.primaryBalance)
        assertEquals("总额度 $50 USD", limit.secondaryMetric)
        fun relay(json: String) = UpstreamAccountBillingClient.parseRelayBalance(
            "r", "R", checkNotNull(RelayAccountInfo.parse(JSONObject(json), sub2 = true)),
        )
        val billed = relay("""{"mode":"unrestricted","isValid":true,"balance":9,"unit":"USD",
            "quota":{"remaining":0,"unit":"USD"},"usage":{"total":{"actual_cost":0,"cost":12}}}""")
        assertEquals("9 USD", billed.primaryBalance)
        assertEquals("0 USD", billed.keyQuota)
        assertEquals("0 USD", billed.toQuotaSnapshot().actualKeyCharge)
        val estimated = relay("""{"mode":"quota_limited","isValid":true,"quota":{"remaining":7,"unit":"USD"},
            "usage":{"total":{"cost":12}}}""")
        assertNull(estimated.primaryBalance)
        assertNull(estimated.actualKeyCharge)
        assertEquals("Key 余 7 USD", estimated.toQuotaSnapshot().primaryLabel)
    }

    @Test
    fun missingOrInvalidAmountsNeverGainAnInventedCurrencyOrGift() {
        val generic = UpstreamAccountBillingClient.parseGenericBalance("q", "Q", """{"remain_quota":46}""", "Q", "¥", "CNY")
        assertEquals("46 额度单位", generic?.primaryBalance)
        assertEquals(AccountQuotaKind.POINTS, generic?.toQuotaSnapshot()?.kind)
        assertNull(UpstreamAccountBillingClient.parseCustomBalance("c", "C", """{"balance":"invalid"}""",
            CustomBalanceConfig(url = "https://relay.example", jsonPath = "balance", unit = "USD")))
        val result = UpstreamAccountBillingClient.parseDeepSeekBalance("d", "D", """{"balance_infos":[
            {"currency":"USD","topped_up_balance":1},{"currency":"CNY","total_balance":5,"topped_up_balance":5},
            {"currency":"USD","total_balance":12,"granted_balance":11}]}""")
        assertEquals("5 CNY", result?.primaryBalance)
        assertEquals("充值 5 CNY", result?.secondaryMetric)
    }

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
        assertEquals("WorkBuddy 国内(主号)·容灾", ev.formatUpstreamRouteLabel())
        assertEquals("WorkBuddy 国际", Model.formatUpstreamProviderName("workbuddy-ai"))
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
        val first = cards.first()
        assertEquals(38f, first.toAccountQuotaSnapshot().usedPercent)
        val broken = cards.last().copy(error = "刷新失败")
        val mixed = checkNotNull(UnifiedAccountQuotaRepository.summarizeMagpieCards(listOf(first, broken)))
        assertFalse(mixed.lowWarning)
        assertEquals("2账号 · 1暂无额度数据", mixed.primaryLabel)
        assertFalse(mixed.secondaryLabel.orEmpty().contains("余 50"))
        assertNull(broken.toAccountQuotaSnapshot().primaryLabel)
        val unlimited = first.copy(windows = listOf(first.windows.single().copy(unlimited = true)))
        assertNull(unlimited.toAccountQuotaSnapshot().usedPercent)
        val pctOnly = first.copy(windows = listOf(first.windows.single().copy(amount = 0.0, used = 77.0)))
        assertEquals(77f, pctOnly.toAccountQuotaSnapshot().usedPercent)
    }
}
