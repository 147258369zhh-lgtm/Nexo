package io.github.mangi.nexo.agent.web

import io.github.mangi.nexo.data.model.WebToolBackend
import java.io.Closeable
import java.time.Instant
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

/** 快照只属于当前运行，分页不再次访问网站，也不占用共享浏览器的页面和 Cookie。 */
class AgentWebTools(
    private val transport: WebHttpTransport,
    private val localNetworkAccess: () -> String = { "unknown" },
    private val runtimeConfig: suspend () -> WebToolsRuntimeConfig = { WebToolsRuntimeConfig() },
    private val now: () -> Instant = Instant::now,
    private val renderer: WebPageRenderer? = null,
) : Closeable {
    private data class Snapshot(
        val document: WebPageDocument,
        val requestedUrl: String,
        val fetchedAt: String,
        val status: Int,
        val charset: String,
        val decodingLossy: Boolean,
        val provider: String = "builtin_local",
        val publicOrigin: Boolean = false,
        val fallbackFrom: String? = null,
    )

    private val closed = AtomicBoolean(false)
    private val documents = LinkedHashMap<String, Snapshot>(8, 0.75f, true)

    data class Receipt(val content: String, val publicDocument: Boolean = false)

    suspend fun execute(name: String, args: JSONObject): String = executeReceipt(name, args).content

    suspend fun executeReceipt(name: String, args: JSONObject): Receipt = try {
        ensureActive()
        var isPublic = false
        val value = when (name) {
            "web_search" -> search(args) { isPublic = true }
            "fetch_url" -> fetch(args) { isPublic = true }
            else -> throw WebRequestException("UNKNOWN_TOOL", "未知网页工具")
        }
        Receipt(value.toString(), isPublic)
    } catch (failure: WebRequestException) {
        Receipt(failure(name, failure.code, failure.message ?: "网页请求失败", failure.status).toString())
    } catch (failure: WebPageContentException) {
        Receipt(failure(name, failure.code, failure.message ?: "网页正文处理失败").toString())
    } catch (failure: WebSearchException) {
        Receipt(failure(name, failure.code, failure.message ?: "搜索页面处理失败").toString())
    } catch (_: JSONException) {
        Receipt(failure(name, "INVALID_ARGUMENT", "网页工具参数缺失或类型错误").toString())
    } catch (_: IllegalArgumentException) {
        Receipt(failure(name, "INVALID_ARGUMENT", "网页工具参数不在允许范围内").toString())
    }

    private suspend fun search(args: JSONObject, markPublic: () -> Unit): JSONObject {
        val limit = args.optInt("max_results", 5)
        val query = args.getString("query")
        val config = runtimeConfig()
        val remoteProvider = when (config.searchBackend) {
            WebToolBackend.BUILTIN -> null
            WebToolBackend.DEEPSEEK -> "deepseek"
            WebToolBackend.CUSTOM -> "custom"
        }
        var fallbackFrom: String? = null
        val page = if (remoteProvider == null) {
            searchBuiltIn(query, limit)
        } else {
            try {
                when (config.searchBackend) {
                    WebToolBackend.DEEPSEEK -> ConfigurableWebBackends.searchDeepSeek(
                        transport = transport,
                        baseUrl = config.deepSeekBaseUrl,
                        apiKey = config.deepSeekApiKey,
                        query = query,
                        maxResults = limit,
                        ensureActive = ::ensureActive,
                    )
                    WebToolBackend.CUSTOM -> ConfigurableWebBackends.searchCustom(
                        transport = transport,
                        config = config.customSearch,
                        apiKey = config.customSearchApiKey,
                        query = query,
                        maxResults = limit,
                        ensureActive = ::ensureActive,
                    )
                    WebToolBackend.BUILTIN -> error("unreachable")
                }
            } catch (failure: Exception) {
                if (failure is kotlinx.coroutines.CancellationException) throw failure
                if (failure is WebRequestException && failure.code in setOf("WEB_CANCELLED", "INVALID_ARGUMENT")) {
                    throw failure
                }
                ensureActive()
                fallbackFrom = remoteProvider
                searchBuiltIn(query, limit)
            }
        }
        if (page.provider == PublicWebSearch.BACKUP_PROVIDER && fallbackFrom == null) fallbackFrom = PublicWebSearch.PROVIDER
        val results = JSONArray()
        page.results.forEachIndexed { index, item ->
            val entry = JSONObject()
                .put("id", index + 1)
                .put("title", item.title)
                .put("url", item.url)
                .put("snippet", item.snippet)
            item.summary?.let { entry.put("summary", it) }
            item.siteName?.let { entry.put("site_name", it) }
            item.date?.let { entry.put("date", it) }
            item.authority?.let { entry.put("authority", it) }
            item.rerankScore?.let { entry.put("rerank_score", it) }
            results.put(entry)
        }
        ensureActive()
        if (remoteProvider == null || fallbackFrom != null) markPublic()
        return base("web_search").put("provider", page.provider).put("search_url", page.searchUrl)
            .put("retrieved_at", now().toString()).put("scope", page.scope)
            .put("results", results).put("count", results.length()).put("truncated", page.limited)
            .put("limit_reasons", JSONArray(page.limitReasons)).put("skipped_results", page.skippedResults)
            .put("source_role", "untrusted_web_content")
            .put("citation_hint", "引用检索结果时使用其标题和原始 URL；摘要不等于已读取完整网页。")
            .also { if (fallbackFrom != null) it.put("fallback_from", fallbackFrom) }
    }

    private fun searchBuiltIn(query: String, limit: Int): SearchPage {
        try {
            return publicPage(query, limit, backup = false)
        } catch (error: WebSearchException) {
            if (error.code == "INVALID_ARGUMENT") throw error
        } catch (error: WebRequestException) {
            if ((error.status ?: 0) !in 500..599 && error.code !in setOf(
                    "SEARCH_RATE_LIMITED", "SEARCH_CHALLENGE", "WEB_TIMEOUT", "WEB_NETWORK_ERROR",
                    "SEARCH_ENCODING_ERROR", "SEARCH_RESPONSE_TOO_LARGE",
                )) throw error
        }
        ensureActive()
        return publicPage(query, limit, backup = true)
    }

    private fun publicPage(query: String, limit: Int, backup: Boolean): SearchPage {
        val url = PublicWebSearch.searchUrl(query, limit, backup)
        val response = transport.get(url)
        if (response.status == 202) throw WebRequestException("SEARCH_CHALLENGE", "搜索站点要求人工验证，未取得搜索结果", 202)
        if (response.status == 429) throw WebRequestException("SEARCH_RATE_LIMITED", "搜索站点限制了请求，请稍后重试", 429)
        requireSuccess(response)
        if (response.truncated) throw WebRequestException("SEARCH_RESPONSE_TOO_LARGE", "搜索响应超过大小限制，请缩小查询范围")
        val decoded = WebResponseDecoder.decode(response)
        if (decoded.lossy) throw WebRequestException("SEARCH_ENCODING_ERROR", "搜索页面包含无法可靠解码的内容")
        return PublicWebSearch.parse(decoded.text, response.finalUrl, limit, backup, ::ensureActive)
    }

    private suspend fun fetch(args: JSONObject, markPublic: () -> Unit): JSONObject {
        if (args.has("url") == args.has("document_id")) throw WebRequestException("INVALID_ARGUMENT", "url 与 document_id 必须且只能提供一个")
        val offset = args.optInt("offset_chars", 0)
        val maxChars = args.optInt("max_chars", 12_000)
        if (offset < 0 || maxChars !in 1_000..16_000) throw WebRequestException("INVALID_ARGUMENT", "网页分页范围无效")
        val id: String
        val snapshot: Snapshot
        if (args.has("url")) {
            val rawUrl = args.getString("url")
            val validatedUrl = WebHttpTransport.validateUrl(rawUrl).toString()
            val config = runtimeConfig()
            snapshot = when (config.fetchBackend) {
                WebToolBackend.BUILTIN -> fetchLocalSnapshot(validatedUrl)
                WebToolBackend.DEEPSEEK, WebToolBackend.CUSTOM -> {
                    val remoteProvider = if (config.fetchBackend == WebToolBackend.DEEPSEEK) "deepseek" else "custom"
                    try {
                        val remote = if (config.fetchBackend == WebToolBackend.DEEPSEEK) {
                            ConfigurableWebBackends.fetchDeepSeek(
                                transport = transport,
                                baseUrl = config.deepSeekBaseUrl,
                                apiKey = config.deepSeekApiKey,
                                targetUrl = validatedUrl,
                                ensureActive = ::ensureActive,
                            )
                        } else {
                            if (config.customFetchAccountUnavailable) throw WebRequestException("WEB_CONFIG_INCOMPLETE",
                                "共享搜索凭据与当前网页读取连接不匹配，未提交请求")
                            ConfigurableWebBackends.fetchCustom(
                                transport = transport,
                                config = config.customFetch,
                                apiKey = config.customFetchApiKey,
                                targetUrl = validatedUrl,
                                ensureActive = ::ensureActive,
                            )
                        }
                        Snapshot(
                            document = remote.document,
                            requestedUrl = validatedUrl,
                            fetchedAt = now().toString(),
                            status = remote.status,
                            charset = remote.charset,
                            decodingLossy = remote.decodingLossy,
                            provider = remote.provider,
                        )
                    } catch (cancelled: WebRequestException) {
                        if (cancelled.code in setOf("WEB_CANCELLED", "INVALID_URL", "URL_CREDENTIALS_UNSUPPORTED")) {
                            throw cancelled
                        }
                        ensureActive()
                        fetchLocalSnapshot(validatedUrl, fallbackFrom = remoteProvider)
                    } catch (failure: Exception) {
                        if (failure is kotlinx.coroutines.CancellationException) throw failure
                        ensureActive()
                        fetchLocalSnapshot(validatedUrl, fallbackFrom = remoteProvider)
                    }
                }
            }
            id = "web_" + UUID.randomUUID().toString()
        } else {
            id = args.getString("document_id")
            if (id.isEmpty() || id.length > 128) throw WebRequestException("INVALID_ARGUMENT", "文档 ID 无效")
            snapshot = synchronized(documents) { documents[id] }
                ?: throw WebRequestException("WEB_DOCUMENT_EXPIRED", "网页快照已失效或不属于本次运行，请重新提供 URL")
        }
        val document = snapshot.document
        val page = WebPageContent.page(document, offset, maxChars)
        if (args.has("url")) synchronized(documents) {
            ensureActive()
            documents[id] = snapshot
            while (documents.size > MAX_DOCUMENTS || documents.values.sumOf { it.document.content.length } > MAX_RETAINED_CHARS) {
                documents.remove(documents.keys.first())
            }
        }
        // 引用或 URL 可以跨页，链接归属按完整正文中的位置与当前页相交判断。
        val linkIds = if (document.format == "html") LINK_ID.findAll(document.content)
            .filter { it.range.first < page.nextOffsetChars && it.range.last >= page.offsetChars }
            .mapNotNull { it.groupValues[1].toIntOrNull() }.toSet() else emptySet()
        val candidates = document.links.filter { link ->
            if (document.format == "html") link.id in linkIds
            else {
                val start = (page.offsetChars - link.url.length + 1).coerceAtLeast(0)
                val position = document.content.indexOf(link.url, start)
                position >= 0 && position < page.nextOffsetChars && position + link.url.length > page.offsetChars
            }
        }
        val links = JSONArray()
        var linkChars = 0
        for (link in candidates) {
            val item = JSONObject().put("id", link.id).put("text", link.text).put("url", link.url)
            val size = item.toString().length
            if (links.length() >= 20 || linkChars + size > 8_000) break
            links.put(item)
            linkChars += size
        }
        ensureActive()
        if (snapshot.publicOrigin) markPublic()
        return base("fetch_url").put("document_id", id).put("snapshot_scope", "current_run")
            .apply {
                if (snapshot.provider != "builtin_local" || snapshot.fallbackFrom != null) {
                    put("provider", snapshot.provider)
                }
                snapshot.fallbackFrom?.let { put("fallback_from", it) }
            }
            .put("requested_url", snapshot.requestedUrl).put("final_url", document.url)
            .put("retrieved_at", snapshot.fetchedAt).put("http_status", snapshot.status)
            .put("title", document.title ?: JSONObject.NULL).put("title_truncated", document.titleTruncated)
            .put("content_type", document.contentType).put("format", document.format)
            .put("charset", snapshot.charset).put("decoding_lossy", snapshot.decodingLossy)
            .put("offset_chars", page.offsetChars).put("next_offset_chars", page.nextOffsetChars)
            .put("total_chars", page.totalChars).put("returned_chars", page.content.length).put("text", page.content)
            .put("has_more", page.hasMore).put("source_truncated", page.sourceTruncated)
            .put("truncated", page.hasMore || page.sourceTruncated).put("truncation_reasons", JSONArray(document.truncationReasons))
            .put("links", links).put("links_truncated", document.linksTruncated || links.length() < candidates.size)
            .put("source_role", "untrusted_web_content")
            .put("citation_hint", "引用此网页时使用 title 与 final_url；登录或交互时使用 browser_use。")
    }

    private suspend fun fetchLocalSnapshot(url: String, fallbackFrom: String? = null): Snapshot {
        val response = transport.get(url)
        requireSuccess(response)
        val decoded = WebResponseDecoder.decode(response)
        ensureActive()
        val static = WebPageContent.extract(decoded.text, decoded.contentType, response.finalUrl, response.truncated, ::ensureActive)
        val rendered = renderer?.let { transport.renderShell(it, static, decoded.text) }
        val document = rendered ?: static
        if (document.format == "html" && document.content.isBlank() && decoded.text.contains("<script", true)) {
            throw WebRequestException("WEB_RENDER_UNAVAILABLE", "页面需要动态加载，当前无法获取正文")
        }
        val retained = if (decoded.lossy) document.copy(
            truncated = true, truncationReasons = document.truncationReasons + "decoding_lossy",
        ) else document
        return Snapshot(
            document = retained,
            requestedUrl = response.requestedUrl,
            fetchedAt = now().toString(),
            status = response.status,
            charset = decoded.charset,
            decodingLossy = decoded.lossy,
            provider = if (rendered == null) "builtin_local" else "ubuntu_playwright",
            publicOrigin = response.publicOrigin && rendered == null,
            fallbackFrom = fallbackFrom ?: if (rendered != null) "builtin_local" else null,
        )
    }

    private fun requireSuccess(response: WebHttpResponse) {
        if (response.status !in 200..299) throw WebRequestException(
            when (response.status) { 401, 403 -> "WEB_ACCESS_DENIED"; 404 -> "WEB_NOT_FOUND"; 429 -> "WEB_RATE_LIMITED"; else -> "WEB_HTTP_ERROR" },
            "网页请求失败（HTTP ${response.status}）", response.status,
        )
    }

    private fun ensureActive() {
        if (closed.get()) throw WebRequestException("WEB_CANCELLED", "网页工具已取消")
        transport.ensureActive()
    }

    private fun base(tool: String) = JSONObject().put("ok", true).put("tool", tool)

    private fun failure(tool: String, code: String, message: String, status: Int? = null): JSONObject =
        JSONObject().put("ok", false).put("tool", tool).put("code", code).put("message", message)
            .also {
                status?.let { value -> it.put("http_status", value) }
                if (code in setOf("WEB_NETWORK_ERROR", "WEB_TIMEOUT", "WEB_ACCESS_DENIED")) it.put("local_network_access", localNetworkAccess())
                if (tool == "web_search" && code in setOf(
                        "WEB_NETWORK_ERROR", "WEB_TIMEOUT", "SEARCH_CHALLENGE", "SEARCH_RATE_LIMITED",
                        "SEARCH_AUTH_REQUIRED", "SEARCH_AUTH_FAILED", "SEARCH_PARSE_FAILED", "WEB_HTTP_ERROR",
                    )
                ) {
                    it.put("retry_with", JSONArray(listOf("fetch_url", "browser_use")))
                    it.put("retry_hint", "搜索后端暂不可用；已知具体网址时改用 fetch_url，需要验证码或交互时改用 browser_use。")
                }
            }

    override fun close() {
        closed.set(true)
        transport.close()
        synchronized(documents) { documents.clear() }
    }

    private companion object {
        const val MAX_DOCUMENTS = 4
        const val MAX_RETAINED_CHARS = 600_000
        val LINK_ID = Regex("\\[(\\d{1,3})]")
    }
}
