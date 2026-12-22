package io.github.mangi.nexo.agent.model

import io.github.mangi.nexo.data.model.CustomHeader
import io.github.mangi.nexo.data.model.EmbeddedMagpieConnection
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test

class MagpieAttemptRouterTest {
    private fun request(model: String = "workbuddy/model", session: String = "test-session") = ProviderRequest(
        ModelConfig(baseUrl = "https://magpie.local/v1", apiKey = "", model = model, systemPrompt = "",
            openAiEndpointMode = EmbeddedMagpieConnection.GATEWAY_MODE),
        JSONArray(), JSONArray(), sessionId = session,
    )

    private fun account(pin: String, agent: String = "workbuddy", cooldown: Long = 0L) = MagpieAccountEntry(
        agent = agent, user = pin, pin = pin, plan = "", active = true, enabled = true,
        lapsed = "", cooldownUntil = cooldown,
    )

    @Test
    fun failureRotatesOnlyWithinPlatformAndPreservesModel() = runBlocking {
        val router = MagpieAttemptRouter(accounts = { listOf(account("workbuddy/a"), account("workbuddy/b"), account("qoder/c", "qoder")) }, now = { 1000L })
        val input = request(session = "rotation-test")
        val first = router.select(input)!!
        assertEquals("workbuddy/model", first.config.model)
        assertEquals("workbuddy/a", first.config.customHeaders.last().value)
        router.failed(first, AgentModelFailure.http(429, ""))
        val second = router.select(input)!!
        assertEquals("workbuddy/b", second.config.customHeaders.last().value)
        router.failed(second, AgentModelFailure.http(429, ""))
        assertNull(router.select(input))
    }

    @Test
    fun explicitAccountAndMissingAccountsAreSentOnce() = runBlocking {
        val router = MagpieAttemptRouter(accounts = { error("must not query") })
        val input = request("workbuddy@alias/model")
        assertSame(input, router.select(input))
        router.failed(input, AgentModelFailure.http(403, ""))
        assertNull(router.select(input))
        val headerInput = request().let { it.copy(config = it.config.copy(customHeaders = listOf(CustomHeader("X-Nexo-Account", "workbuddy/alias")))) }
        val headerRouter = MagpieAttemptRouter(accounts = { error("must not query") })
        assertSame(headerInput, headerRouter.select(headerInput))
        assertNull(headerRouter.select(headerInput))
        val empty = MagpieAttemptRouter(accounts = { emptyList() })
        val plain = request()
        assertSame(plain, empty.select(plain))
        assertNull(empty.select(plain))
    }

    @Test
    fun stickySelectionAndCooldownApplyAcrossCalls() = runBlocking {
        val entries = listOf(account("workbuddy/sticky-a").copy(routingSticky = true), account("workbuddy/sticky-b").copy(routingSticky = true))
        val input = request(session = "sticky-test")
        val firstRouter = MagpieAttemptRouter(accounts = { entries }, now = { 2000L })
        val first = firstRouter.select(input)!!
        firstRouter.succeeded(first)
        val nextRouter = MagpieAttemptRouter(accounts = { entries.reversed() }, now = { 2000L })
        val next = nextRouter.select(input)!!
        assertEquals(first.config.customHeaders.last().value, next.config.customHeaders.last().value)
        nextRouter.failed(next, AgentModelFailure.http(429, ""))
        val after = MagpieAttemptRouter(accounts = { entries }, now = { 2000L }).select(input)!!
        assertEquals("workbuddy/sticky-b", after.config.customHeaders.last().value)
    }
    @Test
    fun cachedSelectionHonorsCooldownWithoutCallingSuspendSource() {
        val entries = listOf(account("workbuddy/cache-a"))
        val input = request(session = "cached-cooldown")
        val router = MagpieAttemptRouter(accounts = { error("unexpected network call") }, now = { 5000L }, cachedAccounts = { entries })
        val first = router.selectCached(input)!!
        router.failed(first, AgentModelFailure.http(429, ""))
        val next = MagpieAttemptRouter(now = { 5000L }, cachedAccounts = { entries })
        assertNull(next.selectCached(input))
        val unknown = MagpieAttemptRouter(now = { 5000L }, cachedAccounts = { null })
        assertNull(unknown.selectCached(input))
    }

    @Test
    fun cooldownIsIsolatedByPlatformEvenForMatchingPins() {
        val pin = "shared-identity"
        val work = MagpieAttemptRouter(now = { 6000L }, cachedAccounts = { listOf(account(pin)) })
        val first = work.selectCached(request(session = "platform-cooldown"))!!
        work.failed(first, AgentModelFailure.http(429, ""))
        val qoder = MagpieAttemptRouter(now = { 6000L }, cachedAccounts = { listOf(account(pin, "qoder")) })
        assertEquals(pin, qoder.selectCached(request("qoder/model", "platform-cooldown"))!!.config.customHeaders.last().value)
    }

    @Test
    fun daemonRoutingOrderControlsAutomaticPinAndRetry() = runBlocking {
        val entries = listOf(account("workbuddy/order-a").copy(routingOrder = 1), account("workbuddy/order-b").copy(routingOrder = 0))
        val router = MagpieAttemptRouter(accounts = { entries }, now = { 9000L })
        val input = request(session = "routing-order")
        val first = router.select(input)!!
        assertEquals("workbuddy/order-b", first.config.customHeaders.last().value)
        router.failed(first, AgentModelFailure.http(429, ""))
        assertEquals("workbuddy/order-a", router.select(input)!!.config.customHeaders.last().value)
    }

    @Test
    fun roundRobinAndStickyRespectConfigurationAndEmptySessions() = runBlocking {
        val entries = listOf(account("rr/a"), account("rr/b")).map {
            it.copy(routingStrategy = MagpieRoutingConfig.STRATEGY_ROUND_ROBIN, routingSticky = true)
        }
        val firstRouter = MagpieAttemptRouter(accounts = { entries })
        val first = firstRouter.select(request(session = "rr-session"))!!
        firstRouter.succeeded(first)
        val same = MagpieAttemptRouter(accounts = { entries }).select(request(session = "rr-session"))!!
        assertEquals(first.config.customHeaders.last().value, same.config.customHeaders.last().value)
        val empty1 = MagpieAttemptRouter(accounts = { entries })
        val selected1 = empty1.select(request(session = ""))!!
        empty1.succeeded(selected1)
        val selected2 = MagpieAttemptRouter(accounts = { entries }).select(request(session = ""))!!
        org.junit.Assert.assertNotEquals(selected1.config.customHeaders.last().value, selected2.config.customHeaders.last().value)
        val disabled = entries.map { it.copy(routingSticky = false) }
        val disabled1 = MagpieAttemptRouter(accounts = { disabled }).select(request(session = "rr-session"))!!
        val disabled2 = MagpieAttemptRouter(accounts = { disabled }).select(request(session = "rr-session"))!!
        org.junit.Assert.assertNotEquals(disabled1.config.customHeaders.last().value, disabled2.config.customHeaders.last().value)
    }

    @Test
    fun fillFirstDoesNotBindUntilSuccess() = runBlocking {
        val entries = listOf(account("fill/a"), account("fill/b")).map {
            it.copy(routingStrategy = MagpieRoutingConfig.STRATEGY_FILL_FIRST, routingSticky = true)
        }
        val first = MagpieAttemptRouter(accounts = { entries }).select(request(session = "fill-session"))!!
        val reversed = MagpieAttemptRouter(accounts = { entries.reversed() }).select(request(session = "fill-session"))!!
        org.junit.Assert.assertNotEquals(first.config.customHeaders.last().value, reversed.config.customHeaders.last().value)
    }


    @Test fun explicitAliasAndBothHeadersShareTheSamePassiveDeadline() = runBlocking {
        var time = 1_000_000L
        fun route() = MagpieAttemptRouter(accounts = { error("no probes") }, now = { time })
        val input = request("explicit@account/model")
        val first = route()
        assertSame(input, first.select(input))
        first.failed(input, AgentModelFailure.http(529, "", retryAfter = "11"))
        first.release()
        for (header in listOf("X-Nexo-Account", "X-Magpie-Account")) {
            val normal = request("explicit/model")
            val pinned = normal.copy(config = normal.config.copy(customHeaders = listOf(CustomHeader(header, "explicit/account"))))
            assertNull(route().selectCached(pinned))
        }
        time += 11_000L
        val next = route()
        assertSame(input, next.select(input))
        next.succeeded(input)
        next.release()
    }
}
