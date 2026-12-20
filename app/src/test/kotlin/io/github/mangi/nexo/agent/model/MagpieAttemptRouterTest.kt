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
        router.failed(first)
        val second = router.select(input)!!
        assertEquals("workbuddy/b", second.config.customHeaders.last().value)
        router.failed(second)
        assertNull(router.select(input))
    }

    @Test
    fun explicitAccountAndMissingAccountsAreSentOnce() = runBlocking {
        val router = MagpieAttemptRouter(accounts = { error("must not query") })
        val input = request("workbuddy@alias/model")
        assertSame(input, router.select(input))
        router.failed(input)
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
        val entries = listOf(account("workbuddy/sticky-a"), account("workbuddy/sticky-b"))
        val input = request(session = "sticky-test")
        val first = MagpieAttemptRouter(accounts = { entries }, now = { 2000L }).select(input)!!
        val nextRouter = MagpieAttemptRouter(accounts = { entries.reversed() }, now = { 2000L })
        val next = nextRouter.select(input)!!
        assertEquals(first.config.customHeaders.last().value, next.config.customHeaders.last().value)
        nextRouter.failed(next)
        val after = MagpieAttemptRouter(accounts = { entries }, now = { 2000L }).select(input)!!
        assertEquals("workbuddy/sticky-b", after.config.customHeaders.last().value)
    }
    @Test
    fun cachedSelectionHonorsCooldownWithoutCallingSuspendSource() {
        val entries = listOf(account("workbuddy/cache-a"))
        val input = request(session = "cached-cooldown")
        val router = MagpieAttemptRouter(accounts = { error("unexpected network call") }, now = { 5000L }, cachedAccounts = { entries })
        val first = router.selectCached(input)!!
        router.failed(first)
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
        work.failed(first)
        val qoder = MagpieAttemptRouter(now = { 6000L }, cachedAccounts = { listOf(account(pin, "qoder")) })
        assertEquals(pin, qoder.selectCached(request("qoder/model", "platform-cooldown"))!!.config.customHeaders.last().value)
    }

}
