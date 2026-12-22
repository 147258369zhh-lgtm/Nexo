package io.github.mangi.nexo.agent.model

import io.github.mangi.nexo.data.model.CustomHeader
import io.github.mangi.nexo.data.model.EmbeddedMagpieConnection
import kotlinx.coroutines.CancellationException

/** Selects at most one account for each physical attempt in a logical model call. */
internal class MagpieAttemptRouter(
    private val accounts: suspend () -> List<MagpieAccountEntry> = { EmbeddedMagpieDaemon.listAccounts() },
    private val now: () -> Long = System::currentTimeMillis,
    private val cachedAccounts: () -> List<MagpieAccountEntry>? = { EmbeddedMagpieDaemon.cachedAccounts() },
) {
    private val attempted = mutableSetOf<String>()
    private var returnedOriginal = false
    private var explicitPin = false
    private var selectedKey: String? = null
    private var selectedSticky = false

    suspend fun select(request: ProviderRequest): ProviderRequest? {
        if (returnedOriginal) return null
        if (shouldUseOriginal(request)) return originalOnce(request)
        val available = try {
            accounts()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (e is io.github.zhh_lgtm.nexo.run.RunStopSignal) throw e
            return unpinnedIfSafe(request)
        }
        return selectFrom(request, available)
    }

    fun selectCached(request: ProviderRequest): ProviderRequest? {
        if (returnedOriginal) return null
        if (shouldUseOriginal(request)) return originalOnce(request)
        return selectFrom(request, cachedAccounts() ?: return unpinnedIfSafe(request))
    }

    private fun shouldUseOriginal(request: ProviderRequest): Boolean {
        val config = request.effectiveConfig
        val prefix = config.model.substringBefore('/', "").trim()
        val hasExplicitPin = config.customHeaders.any {
            (it.name.equals("X-Nexo-Account", true) || it.name.equals("X-Magpie-Account", true)) && it.value.isNotBlank()
        } || ('@' in prefix)
        explicitPin = hasExplicitPin
        return config.openAiEndpointMode != EmbeddedMagpieConnection.GATEWAY_MODE || hasExplicitPin || prefix.isBlank()
    }

    private fun selectFrom(request: ProviderRequest, available: List<MagpieAccountEntry>): ProviderRequest? {
        val config = request.effectiveConfig
        val prefix = config.model.substringBefore('/', "").trim().lowercase()
        if (available.none { it.agent.equals(prefix, true) }) return unpinnedIfSafe(request)
        val timestamp = now()
        val candidates = available.filter {
            it.agent.equals(prefix, true) && it.enabled && it.lapsed.isBlank() && it.pin.isNotBlank() &&
                it.cooldownUntil <= timestamp && it.pin !in attempted
        }
        val session = request.sessionId.trim()
        val sessionKey = if (session.isEmpty()) null else "$prefix|$session"
        val chosen = synchronized(sharedLock) {
            val healthy = candidates.filter { cooldown.remaining(accountKey(prefix, it.pin), timestamp) == 0L }
            val stickyEnabled = healthy.firstOrNull()?.routingSticky == true
            val remembered = if (stickyEnabled && sessionKey != null) sticky[sessionKey] else null
            val preferred = healthy.firstOrNull { it.pin == remembered } ?: when (healthy.firstOrNull()?.routingStrategy) {
                MagpieRoutingConfig.STRATEGY_ROUND_ROBIN -> {
                    val cursor = roundRobin[prefix] ?: 0L
                    if (healthy.isEmpty()) null else healthy[(cursor % healthy.size).toInt()].also {
                        roundRobin[prefix] = (cursor + 1) % healthy.size
                    }
                }
                MagpieRoutingConfig.STRATEGY_FILL_FIRST -> healthy.firstOrNull()
                else -> healthy.filter { it.routingOrder != null }.minByOrNull { it.routingOrder!! }
                    ?: healthy.minByOrNull { it.inFlight }
            }
            preferred?.takeIf { acquire(prefix, it.pin, timestamp) }
        }
        if (chosen == null) return null
        attempted.add(chosen.pin)
        selectedSticky = chosen.routingSticky
        val headers = config.customHeaders + CustomHeader("X-Magpie-Account", chosen.pin)
        return request.copy(config = request.config.copy(customHeaders = headers))
    }

    fun succeeded(request: ProviderRequest) {
        selectedKey?.let { cooldown.succeeded(it, now()) }
        val session = request.sessionId.trim()
        if (explicitPin || !selectedSticky || session.isEmpty()) return
        val pin = request.effectiveConfig.customHeaders.lastOrNull {
            it.name.equals("X-Magpie-Account", true)
        }?.value ?: return
        if (pin !in attempted) return
        val prefix = request.effectiveConfig.model.substringBefore('/', "").trim().lowercase()
        synchronized(sharedLock) {
            if (sticky.size >= 512) sticky.clear()
            sticky["$prefix|$session"] = pin
        }
    }

    fun failed(request: ProviderRequest, failure: AgentModelFailure) {
        val key = selectedKey ?: return
        if (!failure.isPassiveFailure) return
        cooldown.failed(key, failure, now())
        val prefix = request.effectiveConfig.model.substringBefore('/', "").substringBefore('@').trim().lowercase()
        synchronized(sharedLock) {
            sticky.entries.removeAll { it.key.startsWith("$prefix|") && accountKey(prefix, it.value) == key }
        }
    }

    fun release() {
        selectedKey?.let(cooldown::release)
        selectedKey = null
    }

    private fun accountKey(prefix: String, pin: String) = "$prefix|" + pin.removePrefix("$prefix/")

    private fun acquire(prefix: String, pin: String, timestamp: Long): Boolean {
        val key = accountKey(prefix, pin)
        if (!cooldown.acquire(key, timestamp)) return false
        selectedKey = key
        return true
    }

    private fun unpinnedIfSafe(request: ProviderRequest): ProviderRequest? {
        val prefix = request.effectiveConfig.model.substringBefore('/', "").trim().lowercase()
        val timestamp = now()
        val hasCoolingAccount = cooldown.needsRouting(timestamp) { it.startsWith("$prefix|") }
        return if (hasCoolingAccount) null else originalOnce(request)
    }

    private fun originalOnce(request: ProviderRequest): ProviderRequest? {
        if (returnedOriginal || attempted.isNotEmpty()) return null
        val config = request.effectiveConfig
        if (explicitPin && config.gatewayAuthentication) {
            val route = config.model.substringBefore('/', "").trim()
            val pin = config.customHeaders.firstOrNull {
                (it.name.equals("X-Magpie-Account", true) || it.name.equals("X-Nexo-Account", true)) && it.value.isNotBlank()
            }?.value?.trim() ?: route.substringAfter('@')
            if (!acquire(route.substringBefore('@').lowercase(), pin, now())) return null
        }
        returnedOriginal = true
        return request
    }

    private companion object {
        val sharedLock = Any()
        val sticky = mutableMapOf<String, String>()
        val cooldown = PassiveCooldown<String>(45_000L)
        val roundRobin = mutableMapOf<String, Long>()
    }
}
