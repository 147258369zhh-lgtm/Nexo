package io.github.mangi.nexo.agent.subagent

import java.io.File
import java.nio.file.Files

/**
 * 管理内置与自定义 Subagent Profile（默认工作区 `agents/<name>.md`，YAML frontmatter + Markdown 正文）。
 */
object SubagentProfileCatalog {
    private val NAME_REGEX = Regex("^[a-z0-9]+(?:-[a-z0-9]+)*$")
    private const val MAX_PROFILE_FILE_BYTES = 64 * 1024L

    @Volatile
    var defaultAgentsDirProvider: () -> File = {
        File(File(System.getProperty("java.io.tmpdir"), "nexo-terminal-workspace"), "agents")
    }

    fun defaultAgentsDir(): File = defaultAgentsDirProvider()

    fun isValidName(name: String): Boolean =
        name.length in 2..48 && NAME_REGEX.matches(name)

    fun listAll(agentsDir: File = defaultAgentsDir()): List<SubagentProfile> {
        val merged = linkedMapOf<String, SubagentProfile>()
        SubagentProfile.BUILTIN_PROFILES.forEach { profile ->
            merged[profile.name] = profile
        }
        discoverCustomProfiles(agentsDir).forEach { custom ->
            val existing = merged[custom.name]
            // New presets must not hide a user's previously saved specialist with the same ID.
            if (existing != null && existing.builtin && existing.name in SubagentProfile.LEGACY_BUILTIN_NAMES && !custom.override) {
                return@forEach
            }
            merged[custom.name] = custom
        }
        return merged.values.toList()
    }

    fun listCustom(agentsDir: File = defaultAgentsDir()): List<SubagentProfile> =
        discoverCustomProfiles(agentsDir)

    fun get(name: String, agentsDir: File = defaultAgentsDir()): SubagentProfile? {
        val normalized = name.trim().lowercase()
        if (normalized.isEmpty()) return null
        return listAll(agentsDir).firstOrNull { it.name == normalized }
    }

    fun saveCustomProfile(
        name: String,
        description: String,
        prompt: String,
        whenToUse: String = "",
        tools: List<String> = emptyList(),
        disallowedTools: List<String> = emptyList(),
        overrideBuiltin: Boolean = false,
        agentsDir: File = defaultAgentsDir(),
    ): SubagentProfile {
        val normalizedName = name.trim().lowercase()
        require(isValidName(normalizedName)) {
            "子 Agent 名称必须为 2~48 位小写字母、数字与连字符（kebab-case，例如 bill-analyzer）"
        }
        val previousFile = File(agentsDir, "$normalizedName.md")
        val preservesExistingSpecialist = normalizedName !in SubagentProfile.LEGACY_BUILTIN_NAMES &&
            previousFile.isFile && !Files.isSymbolicLink(previousFile.toPath()) && parseProfileFile(previousFile) != null
        if (normalizedName in SubagentProfile.BUILTIN_NAMES && !overrideBuiltin && !preservesExistingSpecialist) {
            throw IllegalArgumentException(
                "不能覆盖内置子 Agent \"$normalizedName\"；请换用其他名称（例如 custom-$normalizedName）或显式开启 override",
            )
        }
        val cleanDescription = description.trim().replace(Regex("\\s+"), " ")
        require(cleanDescription.isNotEmpty()) { "description 不能为空" }
        val cleanPrompt = prompt.trim()
        require(cleanPrompt.isNotEmpty()) { "prompt 不能为空" }

        val cleanWhenToUse = whenToUse.trim().replace(Regex("\\s+"), " ")
        val cleanTools = tools.map { it.trim() }
            .filter { it.isNotEmpty() && it !in SubagentProfile.FORBIDDEN_TOOLS }
            .distinct()
        val cleanDisallowed = disallowedTools.map { it.trim() }
            .filter { it.isNotEmpty() }
            .distinct()

        if (!agentsDir.exists() && !agentsDir.mkdirs()) {
            error("无法创建 agents 目录：${agentsDir.absolutePath}")
        }
        val canonicalRoot = agentsDir.canonicalFile.toPath()
        val targetFile = File(agentsDir, "$normalizedName.md")
        val canonicalTarget = targetFile.canonicalFile.toPath()
        require(canonicalTarget.startsWith(canonicalRoot) && canonicalTarget != canonicalRoot) {
            "非法的子 Agent 文件路径"
        }
        require(!Files.isSymbolicLink(targetFile.toPath())) {
            "拒绝写入符号链接文件"
        }

        val markdown = renderProfileMarkdown(
            name = normalizedName,
            description = cleanDescription,
            whenToUse = cleanWhenToUse,
            tools = cleanTools,
            disallowedTools = cleanDisallowed,
            overrideBuiltin = overrideBuiltin,
            prompt = cleanPrompt,
        )
        targetFile.writeText(markdown, Charsets.UTF_8)
        return parseProfileFile(targetFile)
            ?: error("保存子 Agent 文件后解析失败：$normalizedName")
    }

    fun deleteCustomProfile(
        name: String,
        agentsDir: File = defaultAgentsDir(),
    ): Boolean {
        val normalizedName = name.trim().lowercase()
        if (!isValidName(normalizedName) || !agentsDir.exists()) return false
        val canonicalRoot = agentsDir.canonicalFile.toPath()
        val targetFile = File(agentsDir, "$normalizedName.md")
        if (!targetFile.exists() || Files.isSymbolicLink(targetFile.toPath())) return false
        val canonicalTarget = targetFile.canonicalFile.toPath()
        if (!canonicalTarget.startsWith(canonicalRoot) || canonicalTarget == canonicalRoot) return false
        return targetFile.delete()
    }

    private fun discoverCustomProfiles(agentsDir: File): List<SubagentProfile> {
        if (!agentsDir.exists() || !agentsDir.isDirectory) return emptyList()
        if (Files.isSymbolicLink(agentsDir.toPath())) return emptyList()
        val canonicalRoot = runCatching { agentsDir.canonicalFile.toPath() }.getOrNull() ?: return emptyList()
        return agentsDir.listFiles()
            .orEmpty()
            .asSequence()
            .filter { file ->
                file.isFile &&
                    !file.name.startsWith(".") &&
                    file.name.endsWith(".md") &&
                    file.length() in 1..MAX_PROFILE_FILE_BYTES &&
                    !Files.isSymbolicLink(file.toPath()) &&
                    runCatching { file.canonicalFile.toPath().startsWith(canonicalRoot) }.getOrDefault(false)
            }
            .mapNotNull(::parseProfileFile)
            .distinctBy { it.name }
            .sortedBy { it.name }
            .toList()
    }

    fun parseProfileFile(file: File): SubagentProfile? {
        val (frontmatter, body) = parseMarkdownFrontmatter(file) ?: return null
        val rawName = frontmatter["name"]?.trim()?.lowercase()
            .takeUnless { it.isNullOrBlank() }
            ?: file.nameWithoutExtension.trim().lowercase()
        if (!isValidName(rawName)) return null

        val description = frontmatter["description"]?.trim().orEmpty()
        if (description.isEmpty()) return null
        val cleanBody = body.trim()
        if (cleanBody.isEmpty()) return null

        val whenToUse = (frontmatter["whenToUse"] ?: frontmatter["when_to_use"])?.trim()
            .takeUnless { it.isNullOrBlank() }
            ?: description
        val override = frontmatter["override"]?.trim()?.equals("true", ignoreCase = true) == true
        val rawTools = parseListField(frontmatter["tools"])
        val rawDisallowed = parseListField(frontmatter["disallowedTools"] ?: frontmatter["disallowed_tools"])
        val explicitTools = when {
            rawTools == null -> setOf("*")
            rawTools.isEmpty() -> emptySet()
            else -> rawTools.filterNot { it in SubagentProfile.FORBIDDEN_TOOLS }.toSet()
        }
        val highlights = when {
            rawTools == null || rawTools.isEmpty() || "*" in rawTools ->
                listOf("read_file", "glob_files", "grep_files", "web_search", "personal_data", "terminal")
            else -> rawTools.filterNot { it in SubagentProfile.FORBIDDEN_TOOLS }.take(8)
        }

        return SubagentProfile(
            name = rawName,
            summary = description,
            whenToUse = whenToUse,
            toolHighlights = highlights,
            roleInstruction = cleanBody,
            allowWriteFilesAndTerminal = true,
            builtin = false,
            override = override,
            explicitTools = explicitTools,
            disallowedTools = rawDisallowed.orEmpty().toSet(),
            filePath = file.absolutePath,
        )
    }

    private fun parseMarkdownFrontmatter(file: File): Pair<Map<String, String>, String>? {
        if (!file.exists() || !file.isFile) return null
        val raw = file.readText(Charsets.UTF_8).removePrefix("\uFEFF")
        val firstLineEnd = raw.indexOf('\n')
        if (firstLineEnd < 0 || raw.substring(0, firstLineEnd).trimEnd('\r') != "---") {
            return emptyMap<String, String>() to raw.trim()
        }
        val marker = Regex("(?m)^---\\r?$").find(raw, firstLineEnd + 1)
            ?: return emptyMap<String, String>() to raw.trim()
        val frontmatterText = raw.substring(firstLineEnd + 1, marker.range.first).trim('\n', '\r')
        val body = raw.substring(marker.range.last + 1).trim()
        return parseSimpleFrontmatter(frontmatterText) to body
    }

    private fun parseSimpleFrontmatter(text: String): Map<String, String> {
        val result = linkedMapOf<String, String>()
        var currentKey: String? = null
        val multiline = StringBuilder()
        fun flush() {
            val key = currentKey ?: return
            result[key] = multiline.toString().trim()
            currentKey = null
            multiline.clear()
        }
        for (rawLine in text.lines()) {
            val line = rawLine.trimEnd('\r')
            val isIndented = line.startsWith(" ") || line.startsWith("\t")
            if (currentKey != null && (isIndented || line.trimStart().startsWith("- "))) {
                if (multiline.isNotEmpty()) multiline.append('\n')
                multiline.append(line.trim())
                continue
            }
            if (line.isBlank() || line.trimStart().startsWith("#")) continue
            val colon = line.indexOf(':')
            if (colon <= 0) continue
            flush()
            val key = line.substring(0, colon).trim()
            val rawValue = line.substring(colon + 1).trim()
            if (rawValue.isEmpty() || rawValue == "|" || rawValue == ">") {
                currentKey = key
            } else {
                result[key] = unquoteYaml(rawValue)
            }
        }
        flush()
        return result
    }

    private fun unquoteYaml(value: String): String {
        if (value.length >= 2 && value.startsWith("\"") && value.endsWith("\"")) {
            return value.substring(1, value.length - 1)
                .replace("\\\"", "\"")
                .replace("\\\\", "\\")
        }
        if (value.length >= 2 && value.startsWith("'") && value.endsWith("'")) {
            return value.substring(1, value.length - 1).replace("''", "'")
        }
        return value
    }

    private fun parseListField(raw: String?): List<String>? {
        if (raw == null) return null
        val trimmed = raw.trim().removeSurrounding("[", "]")
        if (trimmed.isEmpty()) return emptyList()
        return trimmed.lines()
            .flatMap { line ->
                val cleaned = line.trim().removePrefix("-").trim()
                cleaned.split(",")
            }
            .map { it.trim().trim('"', '\'') }
            .filter { it.isNotEmpty() }
    }

    private fun renderProfileMarkdown(
        name: String,
        description: String,
        whenToUse: String,
        tools: List<String>,
        disallowedTools: List<String>,
        overrideBuiltin: Boolean,
        prompt: String,
    ): String = buildString {
        appendLine("---")
        appendLine("name: $name")
        appendLine("description: ${quoteYamlIfNeeded(description)}")
        if (whenToUse.isNotEmpty() && whenToUse != description) {
            appendLine("whenToUse: ${quoteYamlIfNeeded(whenToUse)}")
        }
        if (overrideBuiltin) {
            appendLine("override: true")
        }
        appendLine(if (tools.isEmpty()) "tools: []" else "tools: ${tools.joinToString(", ")}")
        if (disallowedTools.isNotEmpty()) {
            appendLine("disallowedTools: ${disallowedTools.joinToString(", ")}")
        }
        appendLine("---")
        appendLine()
        appendLine(prompt)
    }

    private fun quoteYamlIfNeeded(value: String): String {
        val singleLine = value.replace("\n", " ").trim()
        return if (singleLine.any { it in ":[]{},#&*!|>'\"%@`" }) {
            "\"${singleLine.replace("\\", "\\\\").replace("\"", "\\\"")}\""
        } else {
            singleLine
        }
    }
}
