package io.github.zhh_lgtm.nexo.ui.chat

import java.net.URI
import org.jsoup.Jsoup

private val inlineCitation = Regex("""\[\[(\d+)]]\(<(https?://[^>\s]+)>\)""")
private val listedCitation = Regex("""(?m)^- \[(\d+)] \[([^\]]*)]\(<(https?://[^>\s]+)>\)$""")

fun searchReferences(content: String, searchSuggestionsHtml: List<String> = emptyList()): List<ChatReference> {
    val found = mutableListOf<ChatReference>()
    val prose = if ("[[" in content || "- [" in content) citationProse(content) else ""
    inlineCitation.findAll(prose).forEach { match ->
        found += ChatReference("来源 ${match.groupValues[1]}", match.groupValues[2])
    }
    listedCitation.findAll(prose).forEach { match ->
        found += ChatReference(match.groupValues[2].ifBlank { "来源 ${match.groupValues[1]}" }, match.groupValues[3])
    }
    searchSuggestionsHtml.forEach { html ->
        Jsoup.parseBodyFragment(html).select("a[href]").forEach { link ->
            val href = link.attr("href").trim()
            found += ChatReference(link.text().ifBlank { href }, href)
        }
    }
    return found.filter { reference ->
        val uri = try {
            URI(reference.url)
        } catch (_: java.net.URISyntaxException) {
            return@filter false
        }
        (uri.scheme.equals("http", true) || uri.scheme.equals("https", true)) &&
            !uri.host.isNullOrBlank() && uri.userInfo == null && uri.port <= 65535
    }.distinctBy { it.url }
}

private val codeFence = Regex("""^ {0,3}(`{3,}|~{3,})(.*)$""")
private val codeSpan = Regex("""(`+)[^`]*?\1""")

private fun citationProse(content: String): String = buildString {
    var fence: String? = null
    for (line in content.lineSequence()) {
        val marker = codeFence.matchEntire(line)
        val active = fence
        if (active != null) {
            if (marker != null && marker.groupValues[1].startsWith(active) &&
                marker.groupValues[2].isBlank()) fence = null
        } else if (marker != null) {
            fence = marker.groupValues[1]
        } else if (!line.startsWith("    ") && !line.startsWith('\t')) {
            appendLine(line.replace(codeSpan, ""))
        }
    }
}
