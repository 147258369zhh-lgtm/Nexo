package io.github.mangi.nexo.agent.terminal

import io.github.mangi.nexo.agent.network.NexoHttpClient
import android.os.Build
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.OkHttpClient
import okhttp3.Request

data class UbuntuAptMirror(
    val id: String,
    val label: String,
    val portsBaseUrl: String,
    val archiveBaseUrl: String,
    val rootfsReleaseBaseUrl: String,
) {
    fun aptBaseUrlForAbis(abis: List<String>): String =
        if (isX86Only(abis)) archiveBaseUrl else portsBaseUrl

    companion object {
        fun isX86Only(abis: List<String>): Boolean {
            val primary = abis.firstOrNull { it == "arm64-v8a" || it == "x86_64" }
            return primary == "x86_64"
        }
    }
}

data class UbuntuMirrorProbeResult(
    val mirror: UbuntuAptMirror,
    val reachable: Boolean,
    val latencyMs: Long,
    val statusCode: Int? = null,
)

/**
 * 并行 3 秒 HTTPS HEAD 测速器，自动在国内镜像（TUNA / USTC / Aliyun / BFSU）与官方源间优选最快可达源。
 */
object UbuntuMirrorProber {
    const val DEFAULT_PROBE_TIMEOUT_MS: Long = 3_000L
    const val UBUNTU_SUITE: String = "noble"

    val BUILTIN_MIRRORS: List<UbuntuAptMirror> = listOf(
        UbuntuAptMirror(
            id = "tuna",
            label = "清华大学 TUNA",
            portsBaseUrl = "https://mirrors.tuna.tsinghua.edu.cn/ubuntu-ports",
            archiveBaseUrl = "https://mirrors.tuna.tsinghua.edu.cn/ubuntu",
            rootfsReleaseBaseUrl = "https://mirrors.tuna.tsinghua.edu.cn/ubuntu-cdimage/ubuntu-base/releases/24.04/release",
        ),
        UbuntuAptMirror(
            id = "ustc",
            label = "中科大 USTC",
            portsBaseUrl = "https://mirrors.ustc.edu.cn/ubuntu-ports",
            archiveBaseUrl = "https://mirrors.ustc.edu.cn/ubuntu",
            rootfsReleaseBaseUrl = "https://mirrors.ustc.edu.cn/ubuntu-cdimage/ubuntu-base/releases/24.04/release",
        ),
        UbuntuAptMirror(
            id = "aliyun",
            label = "阿里云镜像",
            portsBaseUrl = "https://mirrors.aliyun.com/ubuntu-ports",
            archiveBaseUrl = "https://mirrors.aliyun.com/ubuntu",
            rootfsReleaseBaseUrl = "https://mirrors.aliyun.com/ubuntu-cdimage/ubuntu-base/releases/24.04/release",
        ),
        UbuntuAptMirror(
            id = "bfsu",
            label = "北外 BFSU",
            portsBaseUrl = "https://mirrors.bfsu.edu.cn/ubuntu-ports",
            archiveBaseUrl = "https://mirrors.bfsu.edu.cn/ubuntu",
            rootfsReleaseBaseUrl = "https://mirrors.bfsu.edu.cn/ubuntu-cdimage/ubuntu-base/releases/24.04/release",
        ),
        UbuntuAptMirror(
            id = "official",
            label = "Ubuntu 官方源",
            portsBaseUrl = "https://ports.ubuntu.com/ubuntu-ports",
            archiveBaseUrl = "https://archive.ubuntu.com/ubuntu",
            rootfsReleaseBaseUrl = "https://cdimage.ubuntu.com/ubuntu-base/releases/24.04/release",
        ),
    )

    private val defaultClient: OkHttpClient by lazy {
        NexoHttpClient.base.newBuilder()
            .connectTimeout(DEFAULT_PROBE_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            .readTimeout(DEFAULT_PROBE_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            .callTimeout(DEFAULT_PROBE_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            .followRedirects(true)
            .build()
    }

    fun probeUrlFor(mirror: UbuntuAptMirror, abis: List<String> = Build.SUPPORTED_ABIS.toList()): String =
        "${mirror.aptBaseUrlForAbis(abis).trimEnd('/')}/dists/$UBUNTU_SUITE/InRelease"

    /**
     * 并行探测所有候选镜像，返回按实测延迟升序排列的可达镜像，后接不可达镜像作为兜底（官方源始终保留在队列中）。
     */
    suspend fun rankMirrors(
        candidates: List<UbuntuAptMirror> = BUILTIN_MIRRORS,
        abis: List<String> = Build.SUPPORTED_ABIS.toList(),
        probeTimeoutMs: Long = DEFAULT_PROBE_TIMEOUT_MS,
        probeFn: suspend (UbuntuAptMirror, String) -> UbuntuMirrorProbeResult = { mirror, url ->
            httpHeadProbe(defaultClient, mirror, url)
        },
    ): List<UbuntuAptMirror> = coroutineScope {
        val unique = candidates.distinctBy { it.id }
        if (unique.size <= 1) return@coroutineScope unique
        val indexedResults = unique.mapIndexed { index, mirror ->
            async(Dispatchers.IO) {
                val url = probeUrlFor(mirror, abis)
                val measured = withTimeoutOrNull(probeTimeoutMs.coerceAtLeast(50L)) {
                    runCatching { probeFn(mirror, url) }.getOrNull()
                } ?: UbuntuMirrorProbeResult(
                    mirror = mirror,
                    reachable = false,
                    latencyMs = Long.MAX_VALUE,
                )
                index to measured
            }
        }.awaitAll()

        val reachable = indexedResults
            .filter { it.second.reachable }
            .sortedWith(compareBy<Pair<Int, UbuntuMirrorProbeResult>> { it.second.latencyMs }.thenBy { it.first })
            .map { it.second.mirror }

        val unreachable = indexedResults
            .filterNot { it.second.reachable }
            .sortedBy { it.first }
            .map { it.second.mirror }

        reachable + unreachable
    }

    suspend fun httpHeadProbe(
        client: OkHttpClient,
        mirror: UbuntuAptMirror,
        url: String,
    ): UbuntuMirrorProbeResult = withContext(Dispatchers.IO) {
        val startedNs = System.nanoTime()
        runCatching {
            val request = Request.Builder()
                .url(url)
                .head()
                .header("User-Agent", "Nexo-Ubuntu-MirrorProber/1.0")
                .build()
            client.newCall(request).execute().use { response ->
                val elapsedMs = TimeUnit.NANOSECONDS.toMillis((System.nanoTime() - startedNs).coerceAtLeast(0L))
                UbuntuMirrorProbeResult(
                    mirror = mirror,
                    reachable = response.isSuccessful,
                    latencyMs = elapsedMs,
                    statusCode = response.code,
                )
            }
        }.getOrElse {
            UbuntuMirrorProbeResult(
                mirror = mirror,
                reachable = false,
                latencyMs = Long.MAX_VALUE,
            )
        }
    }
}
