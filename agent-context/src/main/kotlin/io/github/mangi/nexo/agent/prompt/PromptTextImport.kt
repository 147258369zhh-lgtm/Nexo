package io.github.mangi.nexo.agent.prompt

import io.github.mangi.nexo.agent.prompt.PromptImportCodec.MAX_BLOCK_CHARS
import io.github.mangi.nexo.agent.prompt.PromptImportCodec.displayName
import io.github.mangi.nexo.agent.prompt.PromptImportCodec.enforceBlocks
import io.github.mangi.nexo.agent.prompt.PromptImportCodec.exportMarkdownTemplate
import io.github.mangi.nexo.agent.prompt.PromptImportCodec.exportPlainTextTemplate
import io.github.mangi.nexo.agent.prompt.PromptImportCodec.fail
import io.github.mangi.nexo.agent.prompt.PromptImportCodec.newBlocks
import org.json.JSONObject

internal object PromptTextImport {
    private val roundTripAttributePattern = Regex("([a-zA-Z_]+)\\s*[:=]\\s*([^\\s]+)")
    private val roundTripBlockPattern = Regex(
        "<!--\\s*nexo-block([^>]*)-->([\\s\\S]*?)<!--\\s*/nexo-block\\s*-->",
    )
    private val roundTripTemplatePattern = Regex("<!--\\s*nexo-template([^>]*)-->")
    private val flatPurgeSceneMetaPattern = Regex("(?is)<!--\\s*scene-meta([\\s\\S]*?)-->")
    internal fun importMarkdown(
        source: String,
        baseName: String?,
        sourceHash: String,
        sourceBytes: Int,
    ): PromptImportPreview {
        val notices = mutableListOf<PromptImportNotice>()
        val normalized = source.replace("\r\n", "\n").replace('\r', '\n')
        parseRoundTripMarkdown(normalized, baseName, notices)?.let { template ->
            return PromptImportPreview(
                format = PromptImportFormat.MARKDOWN,
                name = template.name,
                description = template.description,
                templates = listOf(template),
                notices = notices,
                sourceSha256 = sourceHash,
                sourceBytes = sourceBytes,
            )
        }
        parseFlatPurgeSceneMarkdown(normalized, baseName, notices)?.let { template ->
            return PromptImportPreview(
                format = PromptImportFormat.MARKDOWN,
                name = template.name,
                description = template.description,
                templates = listOf(template),
                notices = notices,
                sourceSha256 = sourceHash,
                sourceBytes = sourceBytes,
            )
        }
        val front = parseFrontMatter(normalized)
        if (front == null && normalized.startsWith("---\n")) {
            notices += PromptImportNotice(PromptImportNoticeKind.CONVERSION, "YAML front matter 未闭合，已按普通 Markdown 正文处理。")
        }
        val body = front?.body ?: normalized
        val metadata = front?.values.orEmpty()
        val heading = firstMarkdownHeading(body)
        val title = metadata["name"] ?: metadata["title"] ?: heading ?: baseName ?: "Markdown 提示词"
        val description = metadata["description"].orEmpty()
        val ignoredKeys = metadata.keys - setOf("name", "title", "description", "enabled")
        if (ignoredKeys.isNotEmpty()) {
            notices += PromptImportNotice(PromptImportNoticeKind.IGNORED, "忽略 front matter 字段：" + ignoredKeys.sorted().joinToString(", "))
        }
        val enabled = metadata["enabled"]?.equals("false", ignoreCase = true)?.not() ?: true
        val parts = splitMarkdown(body, title)
        val blocks = parts.flatMapIndexed { index, part ->
            newBlocks(part.first, part.second, enabled, PromptBlockPosition.SYSTEM_PREFIX, index * 1_000, notices)
        }
        if (blocks.isEmpty()) fail(PromptImportErrorCode.NO_PROMPT_CONTENT, "Markdown 没有可导入正文")
        enforceBlocks(blocks)
        notices += PromptImportNotice(
            PromptImportNoticeKind.CONVERSION,
            if (parts.size > 1) "Markdown 已按标题拆分为 " + parts.size + " 个提示块。"
            else "Markdown 正文已导入为单个提示块。",
        )
        val template = PromptTemplate(
            name = displayName(title, baseName, "Markdown 提示词"),
            description = description.take(PromptTemplateStore.MAX_DESCRIPTION_CHARS),
            blocks = blocks,
            source = "markdown",
        )
        return PromptImportPreview(
            format = PromptImportFormat.MARKDOWN,
            name = template.name,
            description = template.description,
            templates = listOf(template),
            notices = notices,
            sourceSha256 = sourceHash,
            sourceBytes = sourceBytes,
        )
    }

    private fun parseFlatPurgeSceneMarkdown(
        normalized: String,
        baseName: String?,
        notices: MutableList<PromptImportNotice>,
    ): PromptTemplate? {
        val matches = flatPurgeSceneMetaPattern.findAll(normalized).toList()
        if (matches.isEmpty()) return null
        val blocks = mutableListOf<PromptBlock>()
        matches.forEachIndexed { idx, match ->
            val rawMeta = match.groupValues[1].trim()
            val bodyStart = match.range.last + 1
            val bodyEnd = matches.getOrNull(idx + 1)?.range?.first ?: normalized.length
            val body = normalized.substring(bodyStart, bodyEnd).trim()
            if (body.isEmpty()) return@forEachIndexed
            val metaObj = runCatching {
                if (rawMeta.startsWith("{")) JSONObject(rawMeta) else null
            }.getOrNull()
            var blockTitle = metaObj?.optString("name")?.takeIf(String::isNotBlank)
                ?: metaObj?.optString("title")?.takeIf(String::isNotBlank)
                ?: ""
            var priority = metaObj?.optInt("priority", 60) ?: 60
            var positionWire = metaObj?.optString("position").orEmpty()
            val sceneKeywords = mutableListOf<String>()
            metaObj?.optJSONArray("keywords")?.let { arr ->
                for (i in 0 until arr.length()) {
                    arr.optString(i).trim().takeIf(String::isNotEmpty)?.let(sceneKeywords::add)
                }
            }
            metaObj?.optJSONArray("tags")?.let { arr ->
                for (i in 0 until arr.length()) {
                    arr.optString(i).trim().takeIf(String::isNotEmpty)?.let(sceneKeywords::add)
                }
            }
            if (metaObj == null) {
                rawMeta.lines().forEach { line ->
                    val colon = line.indexOf(':')
                    if (colon > 0) {
                        val k = line.substring(0, colon).trim().lowercase()
                        val v = line.substring(colon + 1).trim().trim('"', '\'')
                        when (k) {
                            "name", "title" -> if (v.isNotBlank()) blockTitle = v
                            "priority" -> v.toIntOrNull()?.let { priority = it }
                            "position" -> positionWire = v
                            "keywords", "tags", "triggers" -> {
                                v.trim('[', ']').split(',', '，', ';').map { it.trim().trim('"', '\'') }
                                    .filter(String::isNotEmpty).forEach(sceneKeywords::add)
                            }
                        }
                    }
                }
            }
            val pos = if (positionWire.isNotBlank()) PromptBlockPosition.fromWire(positionWire) else PromptBlockPosition.SYSTEM_PREFIX
            val effectiveTitle = blockTitle.ifBlank { firstMarkdownHeading(body) ?: baseName ?: "场景块 ${idx + 1}" }
            blocks += PromptBlock(
                title = effectiveTitle.take(PromptTemplateStore.MAX_BLOCK_TITLE_CHARS),
                content = body.take(MAX_BLOCK_CHARS),
                enabled = true,
                position = pos,
                order = idx * 10,
                trigger = PromptBlockTrigger(
                    sceneKeywords = sceneKeywords.distinct().take(32),
                    scenePriority = priority.coerceIn(0, 1_000),
                ).normalized(),
            )
        }
        if (blocks.isEmpty()) return null
        enforceBlocks(blocks)
        notices += PromptImportNotice(
            PromptImportNoticeKind.MAPPING,
            "已识别 scene-meta 场景元信息并导入 ${blocks.size} 个按需场景块（默认启用智能按需路由）。",
        )
        val templateName = displayName(
            if (blocks.size == 1) blocks.first().title else null,
            baseName,
            "导入的场景模组",
        )
        return PromptTemplate(
            name = templateName,
            description = "从 scene-meta Markdown 场景文件导入（支持按需关键词路由）。",
            blocks = blocks,
            source = "flat-purge-scene-md",
            rawMode = true,
            module = PromptModuleMeta(
                protocolCompat = PromptProtocolCompat(sceneRoutingMode = PromptSceneRoutingMode.AUTO),
            ),
        )
    }

    internal fun importPlainText(
        source: String,
        baseName: String?,
        sourceHash: String,
        sourceBytes: Int,
    ): PromptImportPreview {
        val notices = mutableListOf<PromptImportNotice>()
        val normalized = source.replace("\r\n", "\n").replace('\r', '\n')
        parseRoundTripPlainText(normalized, baseName, notices)?.let { template ->
            return PromptImportPreview(
                format = PromptImportFormat.PLAIN_TEXT,
                name = template.name,
                description = template.description,
                templates = listOf(template),
                notices = notices,
                sourceSha256 = sourceHash,
                sourceBytes = sourceBytes,
            )
        }
        val content = source.trim()
        if (content.isEmpty()) fail(PromptImportErrorCode.NO_PROMPT_CONTENT, "文本没有正文")
        val blocks = newBlocks("正文", content, true, PromptBlockPosition.SYSTEM_PREFIX, 0, notices)
        if (blocks.isEmpty()) fail(PromptImportErrorCode.NO_PROMPT_CONTENT, "文本没有正文")
        enforceBlocks(blocks)
        val template = PromptTemplate(
            name = displayName(null, baseName, "纯文本提示词"),
            blocks = blocks,
            source = "text",
        )
        if (blocks.size == 1) {
            notices += PromptImportNotice(PromptImportNoticeKind.CONVERSION, "纯文本已导入为单个系统前置块。")
        } else {
            notices += PromptImportNotice(PromptImportNoticeKind.CONVERSION, "纯文本已按段落拆分为 " + blocks.size + " 个系统前置块。")
        }
        return PromptImportPreview(
            format = PromptImportFormat.PLAIN_TEXT,
            name = template.name,
            description = "",
            templates = listOf(template),
            notices = notices,
            sourceSha256 = sourceHash,
            sourceBytes = sourceBytes,
        )
    }

    /**
     * Recognizes the marked Markdown produced by [exportMarkdownTemplate]. These files are complete
     * transfer artifacts, so block state must survive a round trip instead of being treated as
     * ordinary headings.
     */
    private fun parseRoundTripMarkdown(
        source: String,
        baseName: String?,
        notices: MutableList<PromptImportNotice>,
    ): PromptTemplate? {
        val templateAttributes = roundTripTemplatePattern.find(source)?.groupValues?.get(1)
        val matches = roundTripBlockPattern.findAll(source).toList()
        if (templateAttributes == null && matches.isEmpty()) return null
        val lines = source.lines()
        val name = lines.firstOrNull { it.startsWith("# ") }
            ?.removePrefix("# ")?.trim()
            ?.takeIf(String::isNotBlank)
            ?: baseName
            ?: "Markdown 提示词"
        val description = lines.firstOrNull { it.startsWith("> ") }
            ?.removePrefix("> ")?.trim().orEmpty()
        val templateAttrs = roundTripAttributes(templateAttributes)
        val templateEnabled = templateAttrs.boolean("enabled", true)
        val templateRawMode = templateAttrs.boolean("raw_mode", false)
        val blocks = matches.flatMapIndexed { index, match ->
            val attributes = roundTripAttributes(match.groupValues[1])
            val bodyLines = match.groupValues[2].trim('\n').lines()
            val titleIndex = bodyLines.indexOfFirst { it.startsWith("## ") }
            val title = if (titleIndex >= 0) bodyLines[titleIndex].removePrefix("## ").trim() else ""
            val content = if (titleIndex >= 0) bodyLines.drop(titleIndex + 1).joinToString("\n").trim() else bodyLines.joinToString("\n").trim()
            val depth = attributes["depth"]?.toIntOrNull()?.coerceIn(0, PromptBlock.MAX_DEPTH) ?: PromptBlock.DEFAULT_DEPTH
            newBlocks(
                title = title, content = content, enabled = attributes.boolean("enabled", true),
                position = PromptBlockPosition.fromWire(attributes["position"]),
                order = attributes["order"]?.toIntOrNull() ?: index * 10, notices = notices,
            ).map { it.copy(stages = roundTripStages(attributes["stages"]), depth = depth) }
        }
        if (blocks.isEmpty()) return null
        enforceBlocks(blocks)
        notices += PromptImportNotice(
            PromptImportNoticeKind.MAPPING,
            "已识别 Nexo Markdown 往返标记，恢复模板说明、原生模式、块顺序、插入位置与启用状态。",
        )
        return PromptTemplate(
            name = displayName(name, baseName, "Markdown 提示词"),
            description = description.take(PromptTemplateStore.MAX_DESCRIPTION_CHARS),
            enabled = templateEnabled, blocks = blocks, source = "markdown-roundtrip", rawMode = templateRawMode,
        )
    }

    /** Recognizes the block headers emitted by [exportPlainTextTemplate]. */
    private fun parseRoundTripPlainText(
        source: String,
        baseName: String?,
        notices: MutableList<PromptImportNotice>,
    ): PromptTemplate? {
        val lines = source.lines()
        val starts = lines.indices.filter { index ->
            lines[index].startsWith("[Block ") || lines[index].startsWith("[块 ")
        }
        if (starts.isEmpty()) return null
        var name = baseName.orEmpty()
        var description = ""
        var templateEnabled = true
        var templateRawMode = false
        lines.take(starts.first()).forEach { line ->
            when {
                line.startsWith("Template:", ignoreCase = true) || line.startsWith("名称:") ->
                    name = line.substringAfter(':').trim().ifBlank { name }
                line.startsWith("Description:", ignoreCase = true) || line.startsWith("描述:") ->
                    description = line.substringAfter(':').trim()
                line.startsWith("Enabled:", ignoreCase = true) || line.startsWith("状态:") ->
                    templateEnabled = line.substringAfter(':').trim().toBooleanLenient()
                line.startsWith("RawMode:", ignoreCase = true) || line.startsWith("Raw-Mode:", ignoreCase = true) ->
                    templateRawMode = line.substringAfter(':').trim().toBooleanLenient()
            }
        }
        val blocks = starts.flatMapIndexed { index, start ->
            val end = starts.getOrNull(index + 1) ?: lines.size
            val attributes = roundTripAttributes(lines[start].substringAfter(']', ""))
            val segment = lines.subList(start + 1, end)
            val title = segment.firstOrNull { it.startsWith("Title:", true) || it.startsWith("标题:") }
                ?.substringAfter(':')?.trim().orEmpty()
            val divider = segment.indexOfFirst { it.trim() == "---" }
            val content = if (divider >= 0) {
                segment.drop(divider + 1).joinToString("\n").trim()
            } else {
                segment.dropWhile { it.startsWith("Title:", true) || it.startsWith("标题:") }
                    .joinToString("\n").trim()
            }
            val depth = attributes["depth"]?.toIntOrNull()?.coerceIn(0, PromptBlock.MAX_DEPTH) ?: PromptBlock.DEFAULT_DEPTH
            newBlocks(
                title = title, content = content, enabled = attributes.boolean("enabled", true),
                position = PromptBlockPosition.fromWire(attributes["position"]),
                order = attributes["order"]?.toIntOrNull() ?: index * 10, notices = notices,
            ).map { it.copy(stages = roundTripStages(attributes["stages"]), depth = depth) }
        }
        if (blocks.isEmpty()) return null
        enforceBlocks(blocks)
        notices += PromptImportNotice(
            PromptImportNoticeKind.MAPPING,
            "已识别 Nexo TXT 往返标记，恢复模板说明、原生模式、块顺序、插入位置与启用状态。",
        )
        return PromptTemplate(
            name = displayName(name, baseName, "纯文本提示词"),
            description = description.take(PromptTemplateStore.MAX_DESCRIPTION_CHARS),
            enabled = templateEnabled, blocks = blocks, source = "text-roundtrip", rawMode = templateRawMode,
        )
    }

    private fun roundTripStages(raw: String?): Set<PromptStage> =
        if (raw.isNullOrBlank() || raw == "all") emptySet()
        else raw.split(',').map(PromptStage::fromWire).filter { it != PromptStage.AUTO }.toSet()

    private fun roundTripAttributes(raw: String?): Map<String, String> = raw
        ?.let { attributes ->
            roundTripAttributePattern.findAll(attributes).associate { match ->
                match.groupValues[1] to match.groupValues[2]
            }
        }
        .orEmpty()

    private fun Map<String, String>.boolean(key: String, fallback: Boolean): Boolean =
        this[key]?.equals("true", ignoreCase = true) ?: fallback

    private fun String.toBooleanLenient(): Boolean =
        equals("true", ignoreCase = true) || contains("启用") || contains("enabled", ignoreCase = true)

    private data class FrontMatter(val values: Map<String, String>, val body: String)

    internal fun hasFrontMatter(source: String): Boolean = source.startsWith("---\n")

    private fun parseFrontMatter(source: String): FrontMatter? {
        if (!source.startsWith("---\n")) return null
        val lines = source.split('\n')
        val values = linkedMapOf<String, String>()
        var closing = -1
        for (index in 1 until lines.size) {
            val line = lines[index].trim()
            if (line == "---") {
                closing = index
                break
            }
            if (line.isBlank() || line.startsWith("#")) continue
            val separator = line.indexOf(':')
            if (separator <= 0) continue
            val key = line.substring(0, separator).trim().lowercase()
            val value = line.substring(separator + 1).trim().removeSurrounding("\"").removeSurrounding("'")
            values[key] = value
        }
        if (closing < 0) return null
        return FrontMatter(values, lines.drop(closing + 1).joinToString("\n"))
    }

    private fun firstMarkdownHeading(source: String): String? {
        var inFence = false
        source.split('\n').forEach { line ->
            val trimmed = line.trimStart()
            if (trimmed.startsWith("~~~") || trimmed.startsWith("\u0060\u0060\u0060")) {
                inFence = !inFence
                return@forEach
            }
            if (inFence) return@forEach
            val match = MARKDOWN_HEADING.matchEntire(line)
            if (match != null && match.groupValues[1].length == 1) {
                return match.groupValues[2].trim().removeSuffix("#").trim()
            }
        }
        return null
    }

    private fun splitMarkdown(source: String, defaultTitle: String): List<Pair<String, String>> {
        val result = mutableListOf<Pair<String, String>>()
        val buffer = StringBuilder()
        var title = defaultTitle
        var inFence = false
        fun flush() {
            val text = buffer.toString().trim()
            if (text.isNotEmpty()) result += title to text
            buffer.setLength(0)
        }
        source.split('\n').forEach { line ->
            val trimmed = line.trimStart()
            if (trimmed.startsWith("~~~") || trimmed.startsWith("\u0060\u0060\u0060")) {
                inFence = !inFence
            }
            val match = if (inFence) null else MARKDOWN_HEADING.matchEntire(line)
            if (match != null) {
                flush()
                title = match.groupValues[2].trim().removeSuffix("#").trim().ifBlank { defaultTitle }
            } else {
                buffer.append(line).append('\n')
            }
        }
        flush()
        if (result.isEmpty()) {
            val text = source.trim()
            if (text.isNotEmpty()) result += defaultTitle to text
        }
        return result
    }

    private val MARKDOWN_HEADING = Regex("^\\s{0,3}(#{1,6})\\s+(.+?)\\s*$")
}
