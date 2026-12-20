package io.github.zhh_lgtm.nexo.ui.chat

import android.net.Uri

private val inlineCitation = Regex("""\[\[(\d+)]]\(<(https?://[^>\s]+)>\)""")
private val listedCitation = Regex("""(?m)^- \[(\d+)] \[([^\]]*)]\(<(https?://[^>\s]+)>\)$""")

fun searchReferences(content: String): List<ChatReference> {
    val found = mutableListOf<ChatReference>()
    if ("[[" !in content && "- [" !in content) return emptyList()
    val prose = citationProse(content)
    inlineCitation.findAll(prose).forEach { match ->
        found += ChatReference("来源 ${match.groupValues[1]}", match.groupValues[2])
    }
    listedCitation.findAll(prose).forEach { match ->
        found += ChatReference(match.groupValues[2].ifBlank { "来源 ${match.groupValues[1]}" }, match.groupValues[3])
    }
    return found.filter { reference ->
        val uri = Uri.parse(reference.url)
        (uri.scheme.equals("http", true) || uri.scheme.equals("https", true)) && !uri.host.isNullOrBlank()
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
