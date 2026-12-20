package io.github.mangi.nexo.agent.model

import io.github.mangi.nexo.agent.network.GoProcessEnvironment
import io.github.mangi.nexo.data.model.EmbeddedMagpieConnection
import io.github.mangi.nexo.data.model.ProviderAuthModes
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.security.SecureRandom
import java.util.concurrent.ExecutionException
import java.util.concurrent.FutureTask
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import okhttp3.Dns
import okhttp3.OkHttpClient
import org.json.JSONArray
import org.json.JSONObject

/** One short-lived native worker per active model request, never a persisted endpoint. */
object EmbeddedMagpieProcess {
    private val slots = Semaphore(2, true)
    private val random = SecureRandom()
    // Android system DNS (including Private DNS/VPN). Pure-Go Android workers
    // cannot assume resolv.conf or libc, and never resolve a second time.
    private val dns = java.util.concurrent.ThreadPoolExecutor(
        0, 2, 30, TimeUnit.SECONDS, java.util.concurrent.SynchronousQueue(),
    ) { task -> Thread(task, "nexo-magpie-dns").apply { isDaemon = true } }
    private val digits = "0123456789abcdef"

    class Session internal constructor(val port: Int, val capability: String) {
        val chatUrl: String get() = "http://127.0.0.1:$port/v1/chat/completions"
    }

    fun client(purpose: ProviderRequestPurpose, session: Session): OkHttpClient = ModelHttpTransport.loopback(
        AgentHttpClient.modelClient(purpose).newBuilder(), "127.0.0.1", session.port,
    )
        .retryOnConnectionFailure(false)
        .addInterceptor(MagpiePrivacy.interceptor)
        // Don't keep idle sockets (or reuse a stale pooled socket after a port is recycled).
        .addInterceptor { chain ->
            chain.proceed(chain.request().newBuilder().header("Connection", "close").build())
        }
        .build()

    fun <T> withSession(config: ModelConfig, controller: ModelCallControl, consume: (Session) -> T): T {
        val base = ProviderUrls.normalizeBaseUrl(config.baseUrl)
        if (config.authMode != ProviderAuthModes.API_KEY ||
            !EmbeddedMagpieConnection.validEndpoint(base) || !EmbeddedMagpieConnection.validKey(config.apiKey) ||
            !EmbeddedMagpieConnection.validModel(config.model) || config.customHeaders.isNotEmpty() ||
            config.customBody.isNotEmpty() || config.extraBodyJson.isNotBlank()
        ) throw unavailable("网关内核需要 HTTPS API 地址、API Key 和有效模型；不支持自定义请求头或请求体。")
        val context = EmbeddedMagpieDaemon.applicationContext()
        val binary = File(context.applicationInfo.nativeLibraryDir, "libnexo_magpie_exec.so")
        if (!binary.isFile || !binary.canExecute()) throw unavailable("当前安装包缺少可执行的网关内核。")
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(12)
        while (!slots.tryAcquire(100, TimeUnit.MILLISECONDS)) {
            controller.throwIfCancelled()
            if (System.nanoTime() >= deadline) throw unavailable("网关内核正在处理其他请求，请稍后重试。")
        }
        try {
            controller.throwIfCancelled()
            val host = java.net.URI(base).host.removeSurrounding("[", "]")
            val ips = resolve(host, controller)
            val dir = try {
                java.nio.file.Files.createTempDirectory(context.cacheDir.toPath(), "magpie-").toFile()
            } catch (_: IOException) {
                throw unavailable("无法初始化网关内核的私有工作目录。")
            }
            val capability = randomCapability()
            val process: Process = try {
                ProcessBuilder(binary.absolutePath)
                    .directory(dir)
                    .redirectError(File("/dev/null"))
                    .apply {
                        environment().apply {
                            clear()
                            GoProcessEnvironment.applyTo(this)
                            put("HOME", dir.absolutePath)
                            put("XDG_CONFIG_HOME", dir.absolutePath)
                            put("XDG_CACHE_HOME", dir.absolutePath)
                            put("TMPDIR", dir.absolutePath)
                            put("NEXO_EMBEDDED_MAGPIE", "1")
                        }
                    }.start()
            } catch (_: IOException) {
                dir.deleteRecursively()
                throw unavailable("无法启动网关内核，请检查安装包与设备架构。")
            }
            var binding: AutoCloseable? = null
            try {
                binding = controller.registerCancel { process.destroyForcibly() }
                controller.throwIfCancelled()
                val hello = FutureTask {
                    val payload = JSONObject().put("capability", capability)
                        .apply { if (MagpiePrivacy.enabled(context)) put("redactionKey", MagpiePrivacy.startupKey(context)) }
                        .put("base", base)
                        .put("key", config.apiKey).put("models", JSONArray(listOf(config.model)))
                        .put("ips", JSONArray(ips))
                    process.outputStream.write((payload.toString() + "\n").toByteArray(Charsets.UTF_8))
                    process.outputStream.flush()
                    readHandshake(process.inputStream)
                }
                Thread(hello, "nexo-magpie-start").apply { isDaemon = true }.start()
                val line = try {
                    hello.get(8, TimeUnit.SECONDS)
                } catch (_: TimeoutException) {
                    throw unavailable("网关内核启动超时。")
                } catch (_: ExecutionException) {
                    throw unavailable("网关内核在启动时退出或未完成握手。")
                } finally {
                    hello.cancel(true)
                }
                controller.throwIfCancelled()
                val port = EmbeddedMagpieConnection.portFromHandshake(line)
                    ?: throw unavailable("网关内核握手失败或版本不匹配。")
                return consume(Session(port, capability))
            } catch (failure: Exception) {
                controller.throwIfCancelled()
                throw failure
            } finally {
                try {
                    binding?.close()
                } finally {
                    terminateGateway(process)
                    dir.deleteRecursively()
                }
            }
        } finally {
            slots.release()
        }
    }

    private fun resolve(host: String, controller: ModelCallControl): List<String> {
        val lookup = try {
            dns.submit<List<String>> { Dns.SYSTEM.lookup(host).mapNotNull { it.hostAddress }.distinct().take(32) }
        } catch (_: java.util.concurrent.RejectedExecutionException) {
            throw unavailable("网关内核正在解析其他服务商地址，请稍后重试。")
        }
        var binding: AutoCloseable? = null
        try {
            binding = controller.registerCancel { lookup.cancel(true) }
            return lookup.get(8, TimeUnit.SECONDS).takeIf { it.isNotEmpty() }
                ?: throw unavailable("网关内核无法解析服务商地址。")
        } catch (_: ExecutionException) {
            throw unavailable("网关内核无法解析服务商地址。")
        } catch (_: TimeoutException) {
            throw unavailable("网关内核解析服务商地址超时。")
        } catch (cancelled: java.util.concurrent.CancellationException) {
            controller.throwIfCancelled()
            throw cancelled
        } finally {
            lookup.cancel(true)
            binding?.close()
        }
    }

    fun readHandshake(stream: InputStream): String {
        val line = StringBuilder()
        repeat(96) {
            val byte = stream.read()
            if (byte == 10) return line.toString()
            if (byte !in 32..126) throw IOException("Invalid embedded relay handshake")
            line.append(byte.toChar())
        }
        throw IOException("Oversized embedded relay handshake")
    }

    private fun randomCapability(): String = buildString(64) {
        for (byte in ByteArray(32).also(random::nextBytes)) {
            append(digits[(byte.toInt() ushr 4) and 15])
            append(digits[byte.toInt() and 15])
        }
    }

    private fun unavailable(message: String) = AgentModelFailure("EMBEDDED_MAGPIE_UNAVAILABLE", false, message)
}
