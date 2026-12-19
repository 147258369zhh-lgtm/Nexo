package io.github.mangi.nexo.agent.model

import android.content.Context
import io.github.mangi.nexo.agent.device.LocalNetworkFailureInterceptor
import io.github.mangi.nexo.agent.device.LocalNetworkPermission
import io.github.mangi.nexo.agent.network.NexoGlobalTailscaleManager
import io.github.mangi.nexo.agent.network.NexoNetworkProxyProvider
import io.github.mangi.nexo.agent.network.TailscaleTrafficScope
import io.github.mangi.nexo.data.repository.RuntimeLimitsProvider
import okhttp3.OkHttpClient
import java.util.concurrent.TimeUnit

/**
 * 模块全局 OkHttp 客户端。
 *
 * 模型流与普通 HTTP 请求共享连接池，但独立设置读取等待与重试策略。
 */
object AgentHttpClient {

    private data class NetworkContext(val app: Context, val permissionMessage: Int)

    @Volatile private var networkContext: NetworkContext? = null

    fun initialize(context: Context, permissionMessage: Int) {
        val app = context.applicationContext
        networkContext = NetworkContext(app, permissionMessage)
        runCatching { NexoGlobalTailscaleManager.initializeAsync(app) }
    }

    const val TITLE_TIMEOUT_MS = 8_000L
    private const val CONNECT_TIMEOUT_MS = 15_000L
    private const val READ_TIMEOUT_MS = 60_000L
    private const val WRITE_TIMEOUT_MS = 30_000L

    const val MODEL_READ_TIMEOUT_MS = AgentModelFailure.MODEL_READ_TIMEOUT_MS

    // A streaming response resets this idle timeout on every chunk. Two minutes is long
    // enough for reasoning models to start producing data, without leaving a dead provider
    // socket stalled for five minutes on every attempt.

    private val baseModelClient: OkHttpClient by lazy {
        ModelHttpTransport.httpsOnly(client.newBuilder())
            .proxySelector(NexoNetworkProxyProvider.proxySelector(TailscaleTrafficScope.MODELS))
            .readTimeout(AgentModelFailure.MODEL_READ_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            .retryOnConnectionFailure(false)
            .build()
    }

    @Volatile private var cachedModelClientPair: Pair<Int, OkHttpClient>? = null

    val modelClient: OkHttpClient
        get() {
            val timeoutSec = RuntimeLimitsProvider.current().modelReadTimeoutSeconds
            val existing = cachedModelClientPair
            if (existing != null && existing.first == timeoutSec) return existing.second
            val built = if (timeoutSec.toLong() * 1_000L == AgentModelFailure.MODEL_READ_TIMEOUT_MS) {
                baseModelClient.newBuilder()
                    .callTimeout(maxOf(timeoutSec.toLong() * 3L, 360L), TimeUnit.SECONDS)
                    .build()
            } else {
                baseModelClient.newBuilder()
                    .readTimeout(timeoutSec.toLong(), TimeUnit.SECONDS)
                    .callTimeout(maxOf(timeoutSec.toLong() * 3L, 360L), TimeUnit.SECONDS)
                    .build()
            }
            cachedModelClientPair = timeoutSec to built
            return built
        }

    private fun compactionClient(): OkHttpClient {
        val timeoutSec = RuntimeLimitsProvider.current().modelReadTimeoutSeconds
        return modelClient.newBuilder()
            .callTimeout(timeoutSec.toLong(), TimeUnit.SECONDS)
            .build()
    }

    private val memoryClient: OkHttpClient by lazy {
        baseModelClient.newBuilder().callTimeout(90, TimeUnit.SECONDS).build()
    }

    private val approvalClient: OkHttpClient by lazy {
        baseModelClient.newBuilder().callTimeout(30, TimeUnit.SECONDS).build()
    }

    private val titleClient: OkHttpClient by lazy {
        baseModelClient.newBuilder().callTimeout(TITLE_TIMEOUT_MS, TimeUnit.MILLISECONDS).build()
    }

    fun modelClient(purpose: ProviderRequestPurpose): OkHttpClient =
        when (purpose) {
            ProviderRequestPurpose.COMPACTION -> compactionClient()
            ProviderRequestPurpose.MEMORY_EXTRACTION, ProviderRequestPurpose.SKILL_REVIEW -> memoryClient
            ProviderRequestPurpose.APPROVAL_REVIEW -> approvalClient
            ProviderRequestPurpose.TITLE_GENERATION -> titleClient
            ProviderRequestPurpose.CHAT, ProviderRequestPurpose.REPLY_REWRITE,
            ProviderRequestPurpose.TRANSCRIPT_REFINE, ProviderRequestPurpose.PROMPT_OPTIMIZATION,
            ProviderRequestPurpose.FALLBACK -> modelClient
        }

    val client: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .proxySelector(NexoNetworkProxyProvider.proxySelector(TailscaleTrafficScope.GENERAL))
            .addInterceptor(LocalNetworkFailureInterceptor(
                accessDenied = { networkContext?.app?.let(LocalNetworkPermission::accessState) == LocalNetworkPermission.AccessState.DENIED },
                permissionMessage = { checkNotNull(networkContext).let { it.app.getString(it.permissionMessage) } },
            ))
            .connectTimeout(CONNECT_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            .readTimeout(READ_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            .writeTimeout(WRITE_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            .followSslRedirects(false)
            .build()
    }
}
