package io.github.mangi.nexo.agent.web

import io.github.zhh_lgtm.nexo.run.RunExecutionScope
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.IOException
import java.io.InterruptedIOException
import java.net.ProtocolException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import okhttp3.Call
import okhttp3.CookieJar
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.util.Locale

class WebRequestException(val code: String, message: String, val status: Int? = null) : IOException(message)

data class WebHttpResponse(
    val requestedUrl: String,
    val finalUrl: String,
    val status: Int,
    val contentType: String?,
    val bytes: ByteArray,
    val truncated: Boolean,
    val headers: Map<String, String> = emptyMap(),
    internal val publicOrigin: Boolean = false,
)

/** 独立匿名 GET 请求，不继承 WebView 登录状态；关闭只取消本次运行拥有的请求。 */
class WebHttpTransport(baseClient: OkHttpClient) : Closeable {
    private class OriginCheck(var isPublic: Boolean = false)
    private val client = baseClient.newBuilder()
        .addNetworkInterceptor { chain ->
            val route = chain.connection()?.route()
            val address = route?.socketAddress?.address
            val request = chain.request()
            request.tag(OriginCheck::class.java)?.isPublic = request.url.isHttps &&
                route?.proxy?.type() == java.net.Proxy.Type.DIRECT && address != null &&
                isPublicWebAddress(address) && request.header("Authorization") == null && request.header("Cookie") == null
            chain.proceed(request)
        }
        .cookieJar(CookieJar.NO_COOKIES)
        .cache(null)
        .authenticator(okhttp3.Authenticator.NONE)
        .followRedirects(false)
        .followSslRedirects(false)
        .retryOnConnectionFailure(false)
        .callTimeout(30, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .build()
    private val closed = AtomicBoolean(false)
    private val activeCalls = ConcurrentHashMap.newKeySet<Call>()

    fun ensureActive() {
        if (closed.get() || Thread.currentThread().isInterrupted) throw WebRequestException("WEB_CANCELLED", "网页请求已取消")
    }

    fun get(rawUrl: String, maxBytes: Int = MAX_RESPONSE_BYTES): WebHttpResponse =
        request(rawUrl = rawUrl, method = "GET", maxBytes = maxBytes)

    fun request(
        rawUrl: String,
        method: String = "GET",
        headers: Map<String, String> = emptyMap(),
        body: ByteArray? = null,
        contentType: String? = null,
        maxBytes: Int = MAX_RESPONSE_BYTES,
        followRedirects: Boolean = true,
        includeErrorBody: Boolean = false,
        timeoutMillis: Long = 30_000,
    ): WebHttpResponse {
        require(maxBytes in 1..MAX_RESPONSE_BYTES)
        val normalizedMethod = method.trim().uppercase(Locale.ROOT)
        if (normalizedMethod !in setOf("GET", "HEAD", "POST", "PUT", "PATCH", "DELETE", "OPTIONS")) {
            throw WebRequestException("INVALID_ARGUMENT", "不支持的 HTTP 请求方式")
        }
        val initial = validateUrl(rawUrl)
        var url = initial
        var currentMethod = normalizedMethod
        var currentBody = if (normalizedMethod in setOf("POST", "PUT", "PATCH")) body ?: byteArrayOf() else body
        val visited = hashSetOf<String>()
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMillis.coerceIn(1, 30_000))
        repeat(MAX_REDIRECTS + 1) { redirectCount ->
            ensureActive()
            val scope = RunExecutionScope.current()
            scope?.throwIfCancelled()
            if (!visited.add("$currentMethod:${url}")) throw WebRequestException("WEB_REDIRECT_LOOP", "网页重定向形成循环")
            val remaining = deadline - System.nanoTime()
            if (remaining <= 0) throw WebRequestException("WEB_TIMEOUT", "网页请求超时")
            val sameOrigin = url.scheme == initial.scheme && url.host == initial.host && url.port == initial.port
            val requestBuilder = Request.Builder().url(url)
                .header("User-Agent", DEFAULT_USER_AGENT)
                .header("Accept", DEFAULT_ACCEPT)
            headers.forEach { (rawName, rawValue) ->
                val name = rawName.trim()
                val value = rawValue.trim()
                if (name.isEmpty()) return@forEach
                validateHeader(name, value)
                if (!sameOrigin && isSensitiveHeader(name)) return@forEach
                requestBuilder.header(name, value)
            }
            if (currentBody != null && currentMethod !in setOf("GET", "HEAD")) {
                val mediaType = (contentType ?: "application/json; charset=utf-8").toMediaTypeOrNull()
                requestBuilder.method(currentMethod, currentBody!!.toRequestBody(mediaType))
            } else {
                requestBuilder.method(currentMethod, null)
            }
            val check = OriginCheck()
            val request = requestBuilder.tag(OriginCheck::class.java, check).build()
            val call = client.newCall(request)
            call.timeout().timeout(remaining, TimeUnit.NANOSECONDS)
            val cancellation = scope?.registerCancel(call::cancel)
            activeCalls += call
            try {
                if (closed.get()) call.cancel()
                call.execute().use { response ->
                    ensureActive()
                    scope?.throwIfCancelled()
                    if (followRedirects && response.code in REDIRECT_STATUS) {
                        if (redirectCount == MAX_REDIRECTS) throw WebRequestException("WEB_REDIRECT_LIMIT", "网页重定向次数超过限制")
                        val location = response.header("Location")
                            ?: throw WebRequestException("WEB_REDIRECT_INVALID", "网页重定向缺少目标地址")
                        val resolved = url.resolve(location)
                            ?: throw WebRequestException("WEB_REDIRECT_INVALID", "网页重定向地址无效")
                        url = validateUrl(resolved.toString())
                        if (response.code == 303 && currentMethod != "HEAD" || response.code in setOf(301, 302) && currentMethod == "POST") {
                            currentMethod = "GET"
                            currentBody = null
                        }
                    } else {
                        val status = response.code
                        // 错误响应不读取正文，避免认证信息和服务器回显进入日志或错误说明。
                        if (!response.isSuccessful && !includeErrorBody) return WebHttpResponse(initial.toString(), url.toString(), status, response.header("Content-Type"), byteArrayOf(), false)
                        val responseBody = response.body
                        val output = ByteArrayOutputStream(minOf(maxBytes, 16_384))
                        var truncated = false
                        responseBody.byteStream().use { input ->
                            val buffer = ByteArray(8192)
                            while (true) {
                                ensureActive()
                                val capacity = maxBytes - output.size()
                                val count = input.read(buffer, 0, minOf(buffer.size, capacity + 1))
                                if (count < 0) break
                                if (count > capacity) {
                                    output.write(buffer, 0, capacity)
                                    truncated = true
                                    break
                                }
                                output.write(buffer, 0, count)
                            }
                        }
                        ensureActive()
                        scope?.throwIfCancelled()
                        val safeHeaders = response.headers.names().filterNot { isSensitiveHeader(it) || it.equals("Set-Cookie", true) }
                            .associateWith { response.header(it).orEmpty().take(4096) }
                        return WebHttpResponse(initial.toString(), url.toString(), status, response.header("Content-Type"), output.toByteArray(), truncated, safeHeaders,
                            check.isPublic && sameOrigin && initial.query == null && url.query == null &&
                                response.header("Set-Cookie") == null && !response.cacheControl.isPrivate && !response.cacheControl.noStore)
                    }
                }
            } catch (failure: WebRequestException) {
                throw failure
            } catch (_: InterruptedIOException) {
                scope?.throwIfCancelled()
                ensureActive()
                throw WebRequestException("WEB_TIMEOUT", "网页连接或读取超时")
            } catch (_: ProtocolException) {
                scope?.throwIfCancelled()
                ensureActive()
                throw WebRequestException("WEB_PROTOCOL_ERROR", "服务器返回了无法处理的 HTTP 响应")
            } catch (_: IOException) {
                scope?.throwIfCancelled()
                ensureActive()
                throw WebRequestException("WEB_NETWORK_ERROR", "无法完成网页请求，请检查网络、证书及相关网络授权")
            } finally {
                activeCalls -= call
                cancellation?.close()
            }
        }
        throw WebRequestException("WEB_REDIRECT_LIMIT", "网页重定向次数超过限制")
    }

    override fun close() {
        closed.set(true)
        activeCalls.forEach(Call::cancel)
    }

    companion object {
        const val MAX_RESPONSE_BYTES = 2 * 1024 * 1024
        private const val MAX_REDIRECTS = 5
        private const val DEFAULT_USER_AGENT =
            "Mozilla/5.0 (Linux; Android) AppleWebKit/537.36 (KHTML, like Gecko) Nexo/1.0 Mobile Safari/537.36"
        private const val DEFAULT_ACCEPT =
            "text/html,application/xhtml+xml,text/plain,text/markdown,application/json;q=0.9,*/*;q=0.1"
        private val REDIRECT_STATUS = setOf(301, 302, 303, 307, 308)

        fun validateUrl(raw: String): HttpUrl {
            if (raw.isBlank() || raw.length > 8192 || raw.any { it.isISOControl() }) {
                throw WebRequestException("INVALID_URL", "网址为空、过长或包含无效字符")
            }
            val url = raw.toHttpUrlOrNull() ?: throw WebRequestException("INVALID_URL", "只支持完整的 HTTP(S) 网址")
            if (url.username.isNotEmpty() || url.password.isNotEmpty()) {
                throw WebRequestException("URL_CREDENTIALS_UNSUPPORTED", "此工具不接受包含用户名或密码的网址")
            }
            return url.newBuilder().fragment(null).build().also {
                if (it.toString().length > 8192) throw WebRequestException("INVALID_URL", "编码后的网址超过长度限制")
            }
        }

        private fun validateHeader(name: String, value: String) {
            if (name.length > 128 || value.length > 4096 ||
                name.any { it.isISOControl() || it == ':' || it.isWhitespace() } ||
                value.any { it == '\r' || it == '\n' || it == '\u0000' }
            ) {
                throw WebRequestException("INVALID_ARGUMENT", "请求头名称或值包含无效字符")
            }
        }

        private fun isSensitiveHeader(name: String): Boolean {
            val lower = name.lowercase(Locale.ROOT)
            return lower == "authorization" || lower == "proxy-authorization" ||
                lower == "cookie" || lower == "x-api-key" || lower == "api-key" ||
                lower.contains("token") || lower.contains("secret") || lower.contains("key")
        }
    }
}
