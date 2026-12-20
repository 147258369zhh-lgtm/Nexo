package io.github.mangi.nexo.fork.tasks

import java.io.Closeable
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject

/** One shared client per batch, closed only when every topic has finished. */
class WebDigestTopicBriefingProvider<T : Closeable>(
    private val openClient: suspend () -> T,
    private val execute: suspend T.(String, JSONObject) -> String,
) : DigestTopicBriefingProvider {
    override suspend fun fetchBriefings(topics: List<String>, nowMs: Long): List<DigestTopicBriefing> =
        withContext(Dispatchers.IO) {
            val cleanTopics = ProactiveGovernanceSettings.sanitizeCustomTopics(topics)
            if (cleanTopics.isEmpty()) return@withContext emptyList()
            openClient().use { webTools ->
                coroutineScope {
                    cleanTopics.map { topic ->
                        async { fetchSingleTopic(webTools, topic) }
                    }.awaitAll()
                }
            }
        }

    private suspend fun fetchSingleTopic(webTools: T, topic: String): DigestTopicBriefing {
        val raw = tryProactiveSource {
            withTimeoutOrNull(PER_TOPIC_TIMEOUT_MS) {
                webTools.execute(
                    "web_search",
                    JSONObject().put("query", topic).put("max_results", 3),
                )
            }
        }.getOrNull() ?: return DigestTopicBriefing.offlineFallback(topic)

        val highlights = tryProactiveSource {
            val root = JSONObject(raw)
            if (!root.optBoolean("ok", false)) return@tryProactiveSource emptyList()
            val arr = root.optJSONArray("results") ?: return@tryProactiveSource emptyList()
            buildList {
                for (i in 0 until arr.length()) {
                    val item = arr.optJSONObject(i) ?: continue
                    val title = item.optString("title").trim().take(80)
                    if (title.isBlank()) continue
                    val snippet = item.optString("snippet").trim().take(120)
                    val rawUrl = item.optString("url").trim()
                    val url = rawUrl.take(240)
                    val media = if (rawUrl == url) reportLink(url) else emptyList()
                    add(DigestTopicHighlight(title = title, snippet = snippet, url = url, media = media))
                    if (size >= 3) break
                }
            }
        }.getOrDefault(emptyList())

        return if (highlights.isNotEmpty()) {
            DigestTopicBriefing(topic = topic, highlights = highlights)
        } else {
            DigestTopicBriefing.offlineFallback(topic)
        }
    }

    private fun reportLink(url: String): List<DigestMediaReference> {
        val uri = try { java.net.URI(url) } catch (_: java.net.URISyntaxException) { return emptyList() }
        if (uri.scheme?.lowercase() !in setOf("http", "https") || uri.host.isNullOrBlank() || uri.userInfo != null) {
            return emptyList()
        }
        val format = uri.path.orEmpty().substringAfterLast('.', "").lowercase()
        if (format !in setOf("pdf", "doc", "docx", "xls", "xlsx", "csv", "ppt", "pptx")) return emptyList()
        return listOf(DigestMediaReference(DigestMediaType.ATTACHMENT, url, "查看报告 · " + format.uppercase()))
    }

    companion object {
        private const val PER_TOPIC_TIMEOUT_MS = 6_500L
    }
}
