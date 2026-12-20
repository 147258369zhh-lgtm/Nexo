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
        val sessionKey = "$prefix|${request.sessionId}"
        val chosen = synchronized(sharedLock) {
            cooldown.entries.removeAll { it.value <= timestamp }
            val healthy = candidates.filter { (cooldown["$prefix|${it.pin}"] ?: 0L) <= timestamp }
            healthy.firstOrNull { it.pin == sticky[sessionKey] } ?: healthy.minByOrNull { it.inFlight }
        }
        if (chosen == null) return null
        attempted.add(chosen.pin)
        synchronized(sharedLock) {
            if (sticky.size >= 512) sticky.clear()
            sticky[sessionKey] = chosen.pin
        }
        val headers = config.customHeaders + CustomHeader("X-Magpie-Account", chosen.pin)
        return request.copy(config = request.config.copy(customHeaders = headers))
    }

    fun failed(request: ProviderRequest) {
        if (explicitPin) return
        val pin = request.effectiveConfig.customHeaders.firstOrNull {
            it.name.equals("X-Magpie-Account", true) || it.name.equals("X-Nexo-Account", true)
        }?.value?.trim().orEmpty()
        if (pin !in attempted) return
        synchronized(sharedLock) {
            val prefix = request.effectiveConfig.model.substringBefore('/', "").trim().lowercase()
            cooldown["$prefix|$pin"] = now() + 45_000L
            sticky.entries.removeAll { it.key.startsWith("$prefix|") && it.value == pin }
        }
    }

    private fun unpinnedIfSafe(request: ProviderRequest): ProviderRequest? {
        val prefix = request.effectiveConfig.model.substringBefore('/', "").trim().lowercase()
        val timestamp = now()
        val hasCoolingAccount = synchronized(sharedLock) {
            cooldown.any { (key, until) -> key.startsWith("$prefix|") && until > timestamp }
        }
        return if (hasCoolingAccount) null else originalOnce(request)
    }

    private fun originalOnce(request: ProviderRequest): ProviderRequest? {
        if (returnedOriginal || attempted.isNotEmpty()) return null
        returnedOriginal = true
        return request
    }

    private companion object {
        val sharedLock = Any()
        val sticky = mutableMapOf<String, String>()
        val cooldown = mutableMapOf<String, Long>()
    }
}
