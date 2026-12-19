package io.github.mangi.nexo.data.repository

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

@org.junit.runner.RunWith(org.robolectric.RobolectricTestRunner::class)
@org.robolectric.annotation.Config(sdk = [36])
class RelayMetadataTest {
    @Test fun alternateCatalogEnvelopePreservesModelIdAndProviderCapabilities() {
        val models = RemoteModelCatalogParser.parseOpenAiModels("""{"models":[{"slug":"relay-model","id":"display-only","context_length":32000,"tool_call":false},{"id":"another"}]}""")
        assertEquals(listOf("relay-model", "another"), models.map { it.modelId })
        assertEquals(32000, models[0].contextWindow)
        assertEquals(false, models[0].toolCall)
    }

    @Test fun endpointsPreserveSchemeAuthorityAndPrefixWithoutDuplicatingV1() {
        val urls = RelayAccountInfo.endpoints("https://relay.example:8443/proxy/v1/").map { it.toString() }
        assertEquals(listOf(
            "https://relay.example:8443/proxy/v1/usage",
            "https://relay.example:8443/proxy/api/usage/token/",
            "https://relay.example:8443/proxy/v1/dashboard/billing/subscription",
        ), urls)
        assertTrue(RelayAccountInfo.endpoints("https://relay.example/v1?redirect=other").isEmpty())
        assertTrue(RelayAccountInfo.endpoints("http://relay.example/v1").isEmpty())
    }

    @Test fun parsesNewApiActualEnvelopeAndDoesNotConvertQuotaToCurrency() {
        val response = JSONObject("""{"code":true,"data":{"object":"token_usage","total_available":0,"total_used":42,"user_quota":{"total_available":100}}}""")
        val summary = checkNotNull(RelayAccountInfo.parse(response, sub2 = false))
        assertEquals(listOf(RelayAccountInfo.Field("Key 剩余", "0 额度单位"),
            RelayAccountInfo.Field("账户剩余", "100 额度单位")), summary.balances)
        assertEquals(listOf(RelayAccountInfo.Field("Key 已用", "42 额度单位")), summary.usage)
        assertNull(RelayAccountInfo.parse(JSONObject("""{"code":true,"data":{"total_available":0}}"""), sub2 = false))
    }

    @Test fun separatesSub2KeyBalanceFromStationActualCostEvenWithZeroRemaining() {
        val response = JSONObject("""{"mode":"quota_limited","isValid":true,"quota":{"remaining":0,"used":2,"unit":"USD"},"usage":{"total":{"actual_cost":1.25,"cost":5}}}""")
        val summary = checkNotNull(RelayAccountInfo.parse(response, sub2 = true))
        assertEquals(listOf(RelayAccountInfo.Field("Key 剩余", "0 USD")), summary.balances)
        assertTrue(summary.usage.contains(RelayAccountInfo.Field("此 Key 站方累计实扣", "1.25 站方单位")))
        assertTrue(summary.usage.none { it.value.startsWith("5 ") })
    }

    @Test fun usageOnlyDoesNotInventABalanceAndUnlimitedIsNotZero() {
        val usageOnly = checkNotNull(RelayAccountInfo.parse(JSONObject("""{
            "mode":"unrestricted","isValid":true,"usage":{"total":{"total_tokens":14}}
        }"""), sub2 = true))
        assertTrue(usageOnly.hasData)
        assertTrue(usageOnly.balances.isEmpty())
        assertEquals(listOf(RelayAccountInfo.Field("累计 Token", "14")), usageOnly.usage)
        val unlimited = checkNotNull(RelayAccountInfo.parse(JSONObject("""{
            "success":true,"data":{"object":"token_usage","unlimited_quota":true,"total_available":0}
        }"""), sub2 = false))
        assertEquals(listOf(RelayAccountInfo.Field("Key 额度", "不限")), unlimited.balances)
    }

    @Test fun exactPublicPriceSourcesWinAndAmbiguousUnqualifiedRelayIdsStayUnknown() {
        val rates = RelayReferenceRates.parse("""{
          "relayA":{"models":{"gpt-4o":{"cost":{"input":4,"output":10}},"custom":{"cost":{"input":1,"output":2}}}},
          "relayB":{"models":{"custom":{"cost":{"input":2,"output":2}}}},
          "openai":{"models":{"gpt-4o":{"cost":{"input":2.5,"output":10,"cache_read":1.25}}}}
        }""", 42)
        assertEquals("2.5", rates.getValue("gpt-4o").input)
        assertEquals("1.25", rates.getValue("openai/gpt-4o").cacheRead)
        assertEquals("models.dev:42", rates.getValue("gpt-4o").revision)
        assertEquals("4", rates.getValue("relayA/gpt-4o").input)
        assertNull(rates["custom"])
        assertNull(rates["gpt-4o-unknown"])
    }

    @Test fun balanceValuesRoundToAtMostTwoDecimals() {
        assertEquals("12.35", RelayAccountInfo.formatBalanceMaxTwoDecimals("12.3456"))
        assertEquals("12.3", RelayAccountInfo.formatBalanceMaxTwoDecimals("12.3000"))
        assertEquals("12", RelayAccountInfo.formatBalanceMaxTwoDecimals("12.004"))
        assertEquals("0", RelayAccountInfo.formatBalanceMaxTwoDecimals("0.004"))
        val response = JSONObject("""{"mode":"unrestricted","isValid":true,"balance":18.98765,"unit":"USD","usage":{"total":{"requests":123,"actual_cost":3.4567}}}""")
        val summary = checkNotNull(RelayAccountInfo.parse(response, sub2 = true))
        assertEquals(listOf(RelayAccountInfo.Field("钱包余额", "18.99 USD")), summary.balances)
        assertTrue(summary.usage.contains(RelayAccountInfo.Field("累计请求", "123")))
        assertTrue(summary.usage.contains(RelayAccountInfo.Field(RelayAccountInfo.ACTUAL_COST_LABEL, "3.46 USD")))
    }
}
