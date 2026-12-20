package io.github.mangi.nexo.agent.capability

import io.github.mangi.nexo.data.model.CloudToolsRuntimeConfig
import io.github.mangi.nexo.data.model.ProviderSetting

/** Per-directory cache. Settings generation and provider snapshot identity both invalidate credentials. */
class CloudCapabilityCache(
    private val currentGeneration: () -> Long,
    private val providers: () -> List<ProviderSetting>?,
    private val load: () -> CloudToolsRuntimeConfig?,
) {
    private data class CachedCloudConfig(
        val generation: Long,
        val providersSnapshot: List<ProviderSetting>?,
        val cachedAtNanos: Long,
        val config: CloudToolsRuntimeConfig,
    )

    @Volatile
    private var cachedCloudConfig: CachedCloudConfig? = null

    fun invalidate() {
        cachedCloudConfig = null
    }

    fun current(
        nowNanos: Long = System.nanoTime(),
        loader: () -> CloudToolsRuntimeConfig? = load,
    ): CloudToolsRuntimeConfig? {
        val generation = currentGeneration()
        val providersSnapshot = providers()
        cachedCloudConfig?.let { cached ->
            if (cached.generation == generation &&
                cached.providersSnapshot === providersSnapshot &&
                nowNanos - cached.cachedAtNanos in 0L until CLOUD_CONFIG_CACHE_TTL_NANOS
            ) {
                return cached.config
            }
        }
        return try {
            loader()?.also { resolved ->
                if (currentGeneration() == generation) {
                    cachedCloudConfig = CachedCloudConfig(
                        generation = generation,
                        providersSnapshot = providersSnapshot,
                        cachedAtNanos = nowNanos,
                        config = resolved,
                    )
                }
            }
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            null
        }
    }

    companion object {
        private const val CLOUD_CONFIG_CACHE_TTL_NANOS = 3_000_000_000L
    }
}
