package io.github.mangi.nexo.agent.memory.kb

import io.github.mangi.nexo.agent.capability.CapabilityHttpSession
import io.github.mangi.nexo.agent.model.AgentHttpClient
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.Request

internal const val MAX_WEB_CHARS = 1_500_000

private class ClipFailure(val code: Int) : IOException()

internal suspend fun clipWebUrl(url: String): KnowledgeConversionOutcome = withContext(Dispatchers.IO) {
    val trimmed = url.trim()
    if (!trimmed.startsWith("http://", ignoreCase = true) && !trimmed.startsWith("https://", ignoreCase = true)) {
        return@withContext KnowledgeConversionOutcome.Failed("请输入以 http:// 或 https:// 开头的网页链接")
    }
    val client = AgentHttpClient.client.newBuilder()
        .followRedirects(true)
        .callTimeout(15, TimeUnit.SECONDS)
        .build()
    val request = try {
        Request.Builder()
            .url(trimmed)
            .header("User-Agent", "Mozilla/5.0 (Linux; Android 15) AppleWebKit/537.36 Chrome/130.0 Mobile Safari/537.36")
            .header("Accept", "text/html,application/xhtml+xml,text/plain;q=0.9,*/*;q=0.8")
            .get()
            .build()
    } catch (_: IllegalArgumentException) {
        return@withContext KnowledgeConversionOutcome.Failed("请输入以 http:// 或 https:// 开头的网页链接")
    }
    val (contentType, bodyText) = try {
        CapabilityHttpSession(client).use { session ->
            session.executeSuspending(request) { resp ->
                if (!resp.isSuccessful) throw ClipFailure(resp.code)
                val ct = resp.header("Content-Type").orEmpty()
                ct to resp.body.charStream().use { it.readPrefix(MAX_WEB_CHARS) }
            }
        }
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (failure: ClipFailure) {
        return@withContext KnowledgeConversionOutcome.Failed("网页请求失败（HTTP ${failure.code}）")
    } catch (err: Exception) {
        return@withContext KnowledgeConversionOutcome.Failed("无法抓取网页：${err.message ?: err.javaClass.simpleName}")
    }

    if (contentType.contains("text/plain", ignoreCase = true) || contentType.contains("markdown", ignoreCase = true)) {
        val title = trimmed.substringAfter("://").substringBefore('/').ifBlank { "网页剪藏" }
        val md = "# $title\n\n> 来源：$trimmed\n\n${bodyText.take(KnowledgeDocumentConverter.LOCAL_MAX_OUTPUT_CHARS).trim()}"
        return@withContext KnowledgeConversionOutcome.Ready(title, md, "web_clip", "text/markdown")
    }

    val (title, md) = KnowledgeDocumentConverter.htmlToCleanMarkdown(bodyText, baseUrl = trimmed)
    if (md.isBlank()) {
        return@withContext KnowledgeConversionOutcome.Failed("未能在网页中提取到有效正文（可能是需要登录或纯 JS 渲染页面，建议在内置浏览器打开后点「剪藏」）")
    }
    val fullMd = "# $title\n\n> 来源：$trimmed\n\n$md".take(KnowledgeDocumentConverter.LOCAL_MAX_OUTPUT_CHARS)
    KnowledgeConversionOutcome.Ready(title, fullMd, "web_clip", "text/markdown")
}
