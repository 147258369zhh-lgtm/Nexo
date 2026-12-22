package io.github.mangi.nexo.data.repository

import android.content.Context
import io.github.mangi.nexo.agent.control.ProviderSettingsControlProvider
import io.github.mangi.nexo.data.model.ProviderSetting
import io.github.mangi.nexo.data.model.GeminiEndpointMode
import io.github.mangi.nexo.data.model.GeminiProviderSetting
import io.github.mangi.nexo.data.model.ProviderAuthModes
import io.github.mangi.nexo.data.model.withId
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.sync.withLock
import org.json.JSONObject

class ProviderSettingsService(
    private val context: Context,
    private val fetchCatalog: suspend (ProviderSetting) -> Result<RemoteModelCatalog>,
    private val providers: ProviderStore<*>,
    private val models: ProviderModelStore,
    private val health: ProviderConnectionHealthStore,
    private val discovery: ProviderDiscovery,
    private val controlProvider: () -> ProviderSettingsControlProvider,
    private val mutate: suspend (String, JSONObject, String, suspend () -> JSONObject) -> JSONObject,
) {
    suspend fun save(value: ProviderSetting, expected: ProviderSetting? = null): ProviderSetting {
        val draft = if (value.id.isBlank()) value.withId(providers.newId()) else value
        io.github.mangi.nexo.data.provider.PublicModelChannels.validateSetting(draft)
        val before = providers.providerById(draft.id)
        val control = controlProvider()
        val privateChange = before != null && (control.privateHash(before) != control.privateHash(draft))
        val parameters = JSONObject().put("providerId", draft.id).put("value", control.publicModel(draft))
            .put("privateChange", privateChange)
        mutate("settings.provider.configure", parameters, "provider_settings") {
            val current = providers.providerById(draft.id)
            if (expected != null) check(current != null && control.fingerprint(current) == control.fingerprint(expected)) {
                "提供商配置已变化，请重新打开"
            }
            if (before == null) {
                check(current == null) { "提供商编号已存在" }
                providers.addProvider(draft)
            } else providers.updateProvider(draft)
            control.snapshot(draft.id, privateChange)
        }
        if (before != null && (!RemoteModelCatalog(emptyList(), before, null).matches(draft) ||
                before.customBody != draft.customBody)) {
            health.clear(context, draft.id)
        }
        val saved = requireNotNull(providers.providerById(draft.id))
        if (before != null && !RemoteModelCatalog(emptyList(), before, null).matches(saved)) {
            discovery.cancelDiscovery(saved.id)
        }
        if (shouldDiscover(before, saved)) scheduleDiscovery(saved)
        return saved
    }

    private fun scheduleDiscovery(saved: ProviderSetting) {
        discovery.schedule(saved.id) {
            try {
                val catalog = withTimeout(20_000) { fetchCatalog(saved).getOrThrow() }
                models.addDiscoveredCatalog(catalog)
                recordDiscoveryResult(saved, success = true)
            } catch (cancelled: kotlinx.coroutines.TimeoutCancellationException) {
                recordDiscoveryResult(saved, success = false)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                recordDiscoveryResult(saved, success = false)
            }
        }
    }

    private suspend fun recordDiscoveryResult(saved: ProviderSetting, success: Boolean) {
        providers.mutationMutex.withLock {
            val current = providers.providerById(saved.id)
            if (current != null && RemoteModelCatalog(emptyList(), saved, null).matches(current)) {
                health.observe(context)
                if (success) health.recordCatalogSuccess(context, saved.id)
                else health.recordCatalogFailure(context, saved.id)
            }
        }
    }

    private fun shouldDiscover(before: ProviderSetting?, after: ProviderSetting): Boolean =
        !io.github.mangi.nexo.data.provider.PublicModelChannels.isPublic(after.id) &&
            after.isEnabled && after.authMode == ProviderAuthModes.API_KEY && after.apiKey.isNotBlank() &&
            (after !is GeminiProviderSetting || after.geminiEndpointMode == GeminiEndpointMode.AI_STUDIO) &&
            (before == null || !RemoteModelCatalog(emptyList(), before, null).matches(after))
}

/** One owner per provider store, shared across screens and provider deletion. */
class ProviderDiscovery(
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
) {
    private val jobs = mutableMapOf<String, Job>()

    fun cancelDiscovery(providerId: String) {
        synchronized(jobs) { jobs.remove(providerId)?.cancel() }
    }

    internal fun schedule(providerId: String, discover: suspend () -> Unit) {
        synchronized(jobs) {
            jobs.remove(providerId)?.cancel()
            val job = scope.launch(start = kotlinx.coroutines.CoroutineStart.LAZY) { discover() }
            jobs[providerId] = job
            job.invokeOnCompletion {
                synchronized(jobs) {
                    if (jobs[providerId] === job) jobs.remove(providerId)
                }
            }
            job.start()
        }
    }
}
