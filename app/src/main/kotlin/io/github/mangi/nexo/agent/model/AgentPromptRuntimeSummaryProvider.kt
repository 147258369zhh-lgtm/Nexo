package io.github.mangi.nexo.agent.model

import io.github.mangi.nexo.core.AndroidAgentLogger

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext

/** Android host adapter for live platform, plugin, MCP, and media-provider state. */
internal object AgentPromptRuntimeSummaryProvider {
    private const val PLATFORM_MINI_APPS_CACHE_TTL_NANOS = 5_000_000_000L

    private data class CachedMiniAppsCount(
        val contextId: Int,
        val cachedAtNanos: Long,
        val count: Int,
    )

    private data class CachedMediaModels(
        val cachedAtNanos: Long,
        val images: List<String>,
        val videos: List<String>,
        val musics: List<String>,
    )

    @Volatile
    private var cachedMiniAppsCount: CachedMiniAppsCount? = null

    @Volatile
    private var cachedMediaModels: CachedMediaModels? = null

    private suspend fun resolveMediaSummaries(): Triple<List<String>, List<String>, List<String>> {
        val nowNanos = System.nanoTime()
        val cached = cachedMediaModels
        if (cached != null && nowNanos - cached.cachedAtNanos in 0L until PLATFORM_MINI_APPS_CACHE_TTL_NANOS) {
            return Triple(cached.images, cached.videos, cached.musics)
        }
        val providers = catchingCancellation {
            withContext(Dispatchers.IO) {
                io.github.mangi.nexo.data.repository.ProviderRepository.allProviders()
            }
        }.getOrDefault(emptyList())
        val images = catchingCancellation {
            io.github.mangi.nexo.agent.cloud.OnlineImageGeneration.candidates(providers, edit = false)
                .filter(io.github.mangi.nexo.agent.cloud.OnlineImageGeneration::candidateValid)
                .take(4)
                .map { "${it.provider.name}/${it.model.displayName}(provider_id=${it.provider.id},model=${it.model.modelId})" }
        }.getOrDefault(emptyList())
        val videos = catchingCancellation {
            (io.github.mangi.nexo.agent.cloud.OnlineVideoGeneration.candidates(providers, fromImage = false) +
                io.github.mangi.nexo.agent.cloud.OnlineVideoGeneration.candidates(providers, fromImage = true))
                .distinctBy { it.provider.id to it.model.id }
                .take(4)
                .map { "${it.provider.name}/${it.model.displayName}(provider_id=${it.provider.id},model_id=${it.model.id},model=${it.model.modelId})" }
        }.getOrDefault(emptyList())
        val musics = catchingCancellation {
            io.github.mangi.nexo.agent.cloud.OnlineMusicGeneration.candidates(providers)
                .take(3)
                .map { "${it.provider.name}/${it.model.displayName}(provider_id=${it.provider.id},model=${it.model.modelId})" }
        }.getOrDefault(emptyList())
        cachedMediaModels = CachedMediaModels(nowNanos, images, videos, musics)
        return Triple(images, videos, musics)
    }

    fun resolvePreview(linuxReady: Boolean?): PromptPlatformSummary = runBlocking { resolve(linuxReady) }

    suspend fun resolve(linuxReady: Boolean?): PromptPlatformSummary {
        val ctx = catchingCancellation { io.github.mangi.nexo.agent.terminal.TerminalRuntime.applicationContextOrNull }.getOrNull()
        val activePorts = if (ctx != null) {
            catchingCancellation {
                io.github.mangi.nexo.agent.terminal.NexoRemoteDevService.get(ctx).state.value.ports.count { it.alive }
            }.getOrDefault(0)
        } else 0
        val miniApps = if (ctx != null) {
            val contextId = System.identityHashCode(ctx)
            val nowNanos = System.nanoTime()
            val cached = cachedMiniAppsCount
            if (cached != null &&
                cached.contextId == contextId &&
                nowNanos - cached.cachedAtNanos in 0L until PLATFORM_MINI_APPS_CACHE_TTL_NANOS
            ) {
                cached.count
            } else {
                catchingCancellation {
                    io.github.mangi.nexo.agent.plugin2.Plugin2RuntimeManager.get(ctx).store.listRecords().size
                }.onSuccess { count ->
                    cachedMiniAppsCount = CachedMiniAppsCount(contextId, nowNanos, count)
                }.getOrDefault(0)
            }
        } else 0
        val mcpCount = if (ctx != null) {
            io.github.mangi.nexo.data.repository.McpServerRepository.cachedEnabledServerCountOrNull()
                ?: catchingCancellation {
                    withContext(Dispatchers.IO) {
                        io.github.mangi.nexo.data.repository.McpServerRepository.enabledServers().size
                    }
                }.getOrDefault(0)
        } else 0
        val (imageModels, videoModels, musicModels) = if (ctx != null) resolveMediaSummaries()
            else Triple(emptyList(), emptyList(), emptyList())
        return PromptPlatformSummary(
            linuxReady = linuxReady,
            activeDevPortsCount = activePorts,
            installedMiniAppsCount = miniApps,
            mcpServersCount = mcpCount,
            imageModelsSummary = imageModels,
            videoModelsSummary = videoModels,
            musicModelsSummary = musicModels,
        )
    }

    private inline fun <T> catchingCancellation(block: () -> T): Result<T> = try {
        Result.success(block())
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (failure: Exception) {
        if (failure is io.github.zhh_lgtm.nexo.run.RunStopSignal || failure is InterruptedException) throw failure
        AndroidAgentLogger.warn("运行能力清单读取失败，请检查模型和连接器配置后重试（${failure.javaClass.simpleName}）")
        Result.failure(failure)
    }

}
