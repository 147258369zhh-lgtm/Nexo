package io.github.mangi.nexo.agent.prompt

import java.io.ByteArrayOutputStream
import java.util.UUID
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream
import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener

/**
 * Per-model prompt module pack codec supporting:
 * - Single-module export/import (`nexo.prompt-module` JSON)
 * - Multi-model GitHub-style `.zip` pack export/import (`nexo.prompt-module-pack` & community repo ZIPs)
 * - Full-fidelity SillyTavern preset parsing (`prompt_order`, `chatHistory` boundary, `injection_depth`,
 *   true `role`, `regex_scripts`, `squash_system_messages`, `continue_prefill`, model family inference)
 * - Standalone SillyTavern regex script JSON import
 */
object PromptModulePackCodec {
    const val MODULE_SCHEMA = "nexo.prompt-module"
    const val MODULE_VERSION = 1
    const val PACK_SCHEMA = "nexo.prompt-module-pack"
    const val PACK_VERSION = 1

    private val ignoredRepoJsonNames = setOf(
        "package.json",
        "package-lock.json",
        "tsconfig.json",
        "jsconfig.json",
        "composer.json",
        "renovate.json",
        ".eslintrc.json",
    )

    fun exportModuleJson(template: PromptTemplate): String = JSONObject()
        .put("schema", MODULE_SCHEMA)
        .put("version", MODULE_VERSION)
        .put("template", template.portable().toJson())
        .toString(2)

    fun exportModulePackZip(templates: List<PromptTemplate>, packName: String = "nexo-prompt-modules"): ByteArray {
        val output = ByteArrayOutputStream()
        ZipOutputStream(output).use { zip ->
            val manifestModules = JSONArray()
            val usedPaths = hashSetOf<String>()
            val readmeLines = mutableListOf(
                "# $packName",
                "",
                "由 Nexo 导出的按模型指令模组包（支持直接重新导入 Nexo 或托管在 GitHub 仓库）。",
                "",
                "| 模组名称 | 模型家族 | 匹配规则 | 指令块 | 正则 |",
                "| :--- | :--- | :--- | :---: | :---: |",
            )
            templates.forEachIndexed { index, template ->
                val family = template.module.family.ifBlank { "universal" }
                    .replace(Regex("[^a-zA-Z0-9_-]"), "-")
                val base = template.name.trim()
                    .ifBlank { "module-${index + 1}" }
                    .replace(Regex("[\\\\/:*?\"<>|\\s]+"), "-")
                    .trim('-')
                    .take(48)
                    .ifBlank { "module-${index + 1}" }
                var path = "modules/$family/$base.json"
                var suffix = 2
                while (!usedPaths.add(path.lowercase())) {
                    path = "modules/$family/$base-$suffix.json"
                    suffix += 1
                }
                val bytes = exportModuleJson(template).toByteArray(Charsets.UTF_8)
                zip.putNextEntry(ZipEntry(path))
                zip.write(bytes)
                zip.closeEntry()

                manifestModules.put(
                    JSONObject()
                        .put("path", path)
                        .put("name", template.name)
                        .put("family", template.module.family)
                        .put("patterns", JSONArray(template.module.targetModelPatterns))
                        .put("auto_match", template.module.autoMatchModel),
                )
                readmeLines += "| ${template.name.replace("|", "\\|")} | ${ModelPatternMatcher.familyLabel(template.module.family)} | `${template.module.targetModelPatterns.joinToString(", ").ifBlank { "手动绑定" }}` | ${template.blocks.size} | ${template.module.regexRules.size} |"
            }

            val manifest = JSONObject()
                .put("schema", PACK_SCHEMA)
                .put("version", PACK_VERSION)
                .put("name", packName)
                .put("exported_at", System.currentTimeMillis())
                .put("modules", manifestModules)
                .toString(2)
                .toByteArray(Charsets.UTF_8)
            zip.putNextEntry(ZipEntry("manifest.json"))
            zip.write(manifest)
            zip.closeEntry()

            zip.putNextEntry(ZipEntry("README.md"))
            zip.write(readmeLines.joinToString("\n").toByteArray(Charsets.UTF_8))
            zip.closeEntry()
        }
        return output.toByteArray()
    }

    fun isNexoModuleJson(root: JSONObject): Boolean =
        root.optString("schema").trim().equals(MODULE_SCHEMA, ignoreCase = true)

    fun importNexoModule(
        root: JSONObject,
        baseName: String?,
        sourceHash: String,
        sourceBytes: Int,
    ): PromptImportPreview {
        val version = root.optInt("version", -1)
        if (version !in 1..MODULE_VERSION) {
            throw PromptImportException(PromptImportErrorCode.UNSUPPORTED_FORMAT, "不支持的 Nexo 模组版本：$version")
        }
        val templateObj = root.optJSONObject("template")
            ?: throw PromptImportException(PromptImportErrorCode.INVALID_JSON, "Nexo 模组缺少 template 对象")
        val template = PromptTemplate.fromJson(templateObj).portable().let { parsed ->
            parsed.copy(
                name = parsed.name.ifBlank { baseName?.takeIf(String::isNotBlank) ?: "导入模组" },
                source = parsed.source.ifBlank { "nexo-module" },
            )
        }
        if (template.blocks.isEmpty() && template.module.regexRules.isEmpty() &&
            template.preset.isEmpty && template.composition == null
        ) {
            throw PromptImportException(PromptImportErrorCode.NO_PROMPT_CONTENT, "Nexo 模组没有可导入的指令块或正则")
        }
        val notices = mutableListOf(
            PromptImportNotice(
                PromptImportNoticeKind.MAPPING,
                buildString {
                    append("已读取 Nexo 模型模组")
                    if (template.module.targetModelPatterns.isNotEmpty()) {
                        append("，匹配模型：").append(template.module.targetModelPatterns.joinToString(", "))
                    }
                    if (template.module.regexRules.isNotEmpty()) {
                        append("，含 ").append(template.module.regexRules.size).append(" 条正则规则")
                    }
                },
            ),
        )
        return PromptImportPreview(
            format = PromptImportFormat.NEXO_MODULE,
            name = template.name,
            description = template.description,
            templates = listOf(template),
            notices = notices,
            sourceSha256 = sourceHash,
            sourceBytes = sourceBytes,
        )
    }

    fun looksLikeStandaloneRegex(root: JSONObject): Boolean =
        (root.has("findRegex") || root.has("find_regex")) &&
            (root.has("replaceString") || root.has("replace_string"))

    fun importStandaloneRegex(
        root: JSONObject,
        baseName: String?,
        sourceHash: String,
        sourceBytes: Int,
    ): PromptImportPreview {
        val rule = PromptRegexRule.fromJson(root)
            ?: throw PromptImportException(PromptImportErrorCode.NO_PROMPT_CONTENT, "正则脚本缺少有效的 findRegex")
        val hint = listOfNotNull(baseName, rule.name).joinToString(" ")
        val (family, patterns) = ModelPatternMatcher.inferFromPathOrName(hint)
        val template = PromptTemplate(
            name = rule.name.ifBlank { baseName?.takeIf(String::isNotBlank) ?: "正则模组" },
            description = "从 SillyTavern 正则脚本导入",
            rawMode = true,
            source = "sillytavern-regex",
            module = PromptModuleMeta(
                family = family,
                targetModelPatterns = patterns,
                autoMatchModel = patterns.isNotEmpty(),
                regexRules = listOf(rule),
            ),
        )
        return PromptImportPreview(
            format = PromptImportFormat.SILLYTAVERN_PRESET,
            name = template.name,
            description = template.description,
            templates = listOf(template),
            notices = listOf(
                PromptImportNotice(PromptImportNoticeKind.MAPPING, "已导入 SillyTavern 正则脚本：${rule.name.ifBlank { rule.findRegex }}"),
            ),
            sourceSha256 = sourceHash,
            sourceBytes = sourceBytes,
        )
    }

    /** Full-fidelity SillyTavern preset importer preserving @Depth, role, chatHistory anchor, and regex_scripts. */
    fun importSillyTavernPreset(
        root: JSONObject,
        prompts: JSONArray,
        baseName: String?,
        sourceHash: String,
        sourceBytes: Int,
        pathHint: String = "",
    ): PromptImportPreview {
        val notices = mutableListOf<PromptImportNotice>()
        val order = mutableMapOf<String, Pair<Boolean, Int>>()
        var chatHistoryOrderIndex: Int? = null
        val orderGroups = root.optJSONArray("prompt_order")
        val chosenOrder = choosePromptOrder(orderGroups)
        if (chosenOrder != null) {
            for (index in 0 until chosenOrder.length()) {
                val item = chosenOrder.optJSONObject(index) ?: continue
                val identifier = item.optString("identifier").trim().takeIf(String::isNotEmpty) ?: continue
                val enabled = item.optBoolean("enabled", true)
                order[identifier] = enabled to index
                if (identifier.equals("chatHistory", ignoreCase = true)) {
                    chatHistoryOrderIndex = index
                }
            }
            notices += PromptImportNotice(PromptImportNoticeKind.MAPPING, "已读取 prompt_order 的顺序、启用状态与历史锚点。")
        }

        val blocks = mutableListOf<PromptBlock>()
        for (index in 0 until prompts.length()) {
            val item = prompts.optJSONObject(index)
            if (item == null) {
                notices += PromptImportNotice(PromptImportNoticeKind.IGNORED, "SillyTavern 第 ${index + 1} 项不是对象，已忽略。")
                continue
            }
            val identifier = item.optString("identifier").trim().ifBlank { item.optString("name").trim() }.takeIf(String::isNotEmpty)
            val name = item.optString("name").trim().ifBlank { identifier ?: "提示 ${index + 1}" }
            val content = item.optString("content").ifBlank {
                item.optString("prompt").ifBlank { item.optString("text") }
            }
            if (item.optBoolean("marker", false) || content.isBlank()) {
                notices += PromptImportNotice(
                    PromptImportNoticeKind.IGNORED,
                    if (item.optBoolean("marker", false)) "SillyTavern 标记 $name 不含正文，已忽略。"
                    else "SillyTavern 提示 $name 没有正文，已忽略。",
                )
                continue
            }
            val orderEntry = identifier?.let(order::get)
            val enabled = orderEntry?.first ?: item.optBoolean("enabled", true)
            val orderIdx = orderEntry?.second ?: index
            val afterChatHistory = chatHistoryOrderIndex != null && orderEntry != null && orderEntry.second > chatHistoryOrderIndex
            val rawRole = item.optString("role").trim().lowercase()
            val mappedRole = when (rawRole) {
                "system" -> PromptBlockRole.SYSTEM
                "developer" -> PromptBlockRole.DEVELOPER
                "user" -> PromptBlockRole.USER
                "assistant" -> PromptBlockRole.ASSISTANT
                else -> PromptBlockRole.AUTO
            }
            val injectionPos = item.optInt("injection_position", 0)
            val hasDepth = item.has("injection_depth") && !item.isNull("injection_depth")
            val depth = item.optInt("injection_depth", 0).coerceIn(0, PromptBlock.MAX_DEPTH)

            val position = when {
                injectionPos == 1 && hasDepth && depth > 0 -> PromptBlockPosition.HISTORY_DEPTH
                injectionPos == 1 -> PromptBlockPosition.POST_HISTORY
                rawRole == "assistant" && (afterChatHistory || orderEntry == null) -> PromptBlockPosition.ASSISTANT_PREFILL
                afterChatHistory -> PromptBlockPosition.POST_HISTORY
                rawRole == "developer" -> PromptBlockPosition.DEVELOPER
                identifier == "main" || item.optBoolean("system_prompt", false) -> PromptBlockPosition.SYSTEM_TOP
                else -> PromptBlockPosition.SYSTEM_PREFIX
            }
            val blockRole = when (position) {
                PromptBlockPosition.HISTORY_DEPTH,
                PromptBlockPosition.POST_HISTORY,
                -> if (mappedRole == PromptBlockRole.AUTO) PromptBlockRole.AUTO else mappedRole
                PromptBlockPosition.SYSTEM_TOP,
                PromptBlockPosition.SYSTEM_PREFIX,
                -> if (mappedRole in setOf(PromptBlockRole.USER, PromptBlockRole.ASSISTANT, PromptBlockRole.DEVELOPER)) mappedRole else PromptBlockRole.AUTO
                else -> PromptBlockRole.AUTO
            }
            if (!enabled) {
                notices += PromptImportNotice(PromptImportNoticeKind.IGNORED, "SillyTavern 提示 $name 已禁用，将作为禁用块导入。")
            }
            blocks += PromptBlock(
                id = UUID.randomUUID().toString(),
                title = name.take(PromptTemplateStore.MAX_BLOCK_TITLE_CHARS),
                content = content.trim().take(PromptTemplateStore.MAX_BLOCK_CHARS),
                enabled = enabled,
                position = position,
                order = orderIdx * 10,
                depth = if (position == PromptBlockPosition.HISTORY_DEPTH) depth else PromptBlock.DEFAULT_DEPTH,
                role = blockRole,
            )
        }

        val regexRules = extractEmbeddedRegexRules(root)
        if (blocks.isEmpty() && regexRules.isEmpty()) {
            throw PromptImportException(PromptImportErrorCode.NO_PROMPT_CONTENT, "SillyTavern 预设没有可导入的提示词正文")
        }
        if (blocks.size > PromptImportCodec.MAX_BLOCKS) {
            throw PromptImportException(PromptImportErrorCode.TOO_MANY_BLOCKS, "SillyTavern 预设超过 ${PromptImportCodec.MAX_BLOCKS} 个块")
        }
        if (regexRules.isNotEmpty()) {
            notices += PromptImportNotice(PromptImportNoticeKind.MAPPING, "已同步导入 ${regexRules.size} 条内置正则规则（regex_scripts）。")
        }

        val presetName = root.optString("name").trim()
            .ifBlank { root.optString("preset_name").trim() }
            .ifBlank { baseName?.trim().orEmpty() }
            .ifBlank { "SillyTavern 预设" }
            .take(PromptTemplateStore.MAX_TEMPLATE_NAME_CHARS)
        val inferHint = listOf(pathHint, baseName.orEmpty(), presetName).joinToString("/")
        val (family, patterns) = ModelPatternMatcher.inferFromPathOrName(inferHint)
        val preserveMidSystem = root.has("squash_system_messages") && !root.optBoolean("squash_system_messages", true)
        val mergePrefill = root.optBoolean("continue_prefill", false)
        if (family.isNotBlank()) {
            notices += PromptImportNotice(
                PromptImportNoticeKind.MAPPING,
                "根据路径/文件名自动识别为 ${ModelPatternMatcher.familyLabel(family)} 模组（${patterns.joinToString(", ")}）。",
            )
        }
        notices += PromptImportNotice(
            PromptImportNoticeKind.CONVERSION,
            "已保留 SillyTavern 位置、角色、@Depth 与正则；采样温度参数需在模型设置中单独调整。",
        )

        val template = PromptTemplate(
            name = presetName,
            description = root.optString("description").trim().take(PromptTemplateStore.MAX_DESCRIPTION_CHARS),
            blocks = blocks.sortedWith(PromptTemplate.BLOCK_ORDER),
            source = "sillytavern-prompt-preset",
            rawMode = true,
            module = PromptModuleMeta(
                family = family,
                targetModelPatterns = patterns,
                autoMatchModel = patterns.isNotEmpty(),
                basePromptPolicy = PromptBasePolicy.TOOLS_ONLY,
                protocolCompat = PromptProtocolCompat(
                    preserveMidChatSystem = preserveMidSystem,
                    deepSeekPrefixMode = true,
                    mergePrefillIntoReply = mergePrefill,
                ),
                regexRules = regexRules,
            ),
        )
        return PromptImportPreview(
            format = PromptImportFormat.SILLYTAVERN_PRESET,
            name = template.name,
            description = template.description,
            templates = listOf(template),
            notices = notices,
            sourceSha256 = sourceHash,
            sourceBytes = sourceBytes,
        )
    }

    /**
     * Imports either a Nexo multi-model `.zip` pack (`manifest.json`) or a GitHub community
     * preset repository `.zip` containing multiple model preset JSONs + regex scripts.
     * Returns null when the ZIP has no recognizable multi-module/preset JSONs (caller falls back).
     */
    fun tryImportMultiPresetZip(
        zip: ZipFile,
        entries: List<ZipEntry>,
        baseName: String?,
        sourceHash: String,
        sourceBytes: Int,
        readEntry: (ZipFile, ZipEntry, Long) -> ByteArray,
    ): PromptImportPreview? {
        val jsonEntries = entries.filter { entry ->
            !entry.isDirectory &&
                entry.name.endsWith(".json", ignoreCase = true) &&
                entry.name.substringAfterLast('/').lowercase() !in ignoredRepoJsonNames &&
                !entry.name.startsWith("__MACOSX/", ignoreCase = true)
        }
        if (jsonEntries.isEmpty()) return null

        val manifestEntry = jsonEntries.firstOrNull {
            it.name.substringAfterLast('/').equals("manifest.json", ignoreCase = true)
        }
        val isNexoPack = manifestEntry?.let { entry ->
            runCatching {
                val text = String(readEntry(zip, entry, entry.size), Charsets.UTF_8).removePrefix("\uFEFF")
                JSONObject(text).optString("schema").equals(PACK_SCHEMA, ignoreCase = true)
            }.getOrDefault(false)
        } == true

        // Legacy single Pro schema=2 preset.json ZIP is handled by PromptImportCodec directly.
        if (!isNexoPack && jsonEntries.size == 1 &&
            jsonEntries.single().name.substringAfterLast('/').equals("preset.json", ignoreCase = true)
        ) {
            return null
        }

        val templates = mutableListOf<PromptTemplate>()
        val standaloneRegexByFamily = mutableMapOf<String, MutableList<PromptRegexRule>>()
        val notices = mutableListOf<PromptImportNotice>()
        var importedCount = 0

        jsonEntries.forEach { entry ->
            if (entry === manifestEntry && isNexoPack) return@forEach
            val bytes = readEntry(zip, entry, entry.size)
            val text = runCatching { String(bytes, Charsets.UTF_8).removePrefix("\uFEFF").trim() }.getOrNull()
                ?: return@forEach
            if (!text.startsWith("{") && !text.startsWith("[")) return@forEach
            val parsedValue = runCatching { JSONTokener(text).nextValue() }.getOrNull() ?: return@forEach
            val stem = entry.name.substringAfterLast('/').substringBeforeLast('.')
            val (pathFamily, pathPatterns) = ModelPatternMatcher.inferFromPathOrName(entry.name)

            when (parsedValue) {
                is JSONObject -> {
                    when {
                        isNexoModuleJson(parsedValue) -> {
                            runCatching { importNexoModule(parsedValue, stem, sourceHash, bytes.size) }
                                .getOrNull()?.templates?.let { list ->
                                    templates += list
                                    importedCount += list.size
                                }
                        }
                        looksLikeStandaloneRegex(parsedValue) -> {
                            PromptRegexRule.fromJson(parsedValue)?.let { rule ->
                                standaloneRegexByFamily.getOrPut(pathFamily) { mutableListOf() } += rule
                            }
                        }
                        parsedValue.optJSONArray("prompts") != null -> {
                            runCatching {
                                importSillyTavernPreset(
                                    root = parsedValue,
                                    prompts = parsedValue.getJSONArray("prompts"),
                                    baseName = stem,
                                    sourceHash = sourceHash,
                                    sourceBytes = bytes.size,
                                    pathHint = entry.name,
                                )
                            }.getOrNull()?.templates?.let { list ->
                                templates += list
                                importedCount += list.size
                            }
                        }
                        else -> {
                            // Try standard codec (generic JSON / native / pro) for nested preset files.
                            val res = PromptImportCodec.inspect(bytes, entry.name.substringAfterLast('/'))
                            if (res is PromptImportResult.Success) {
                                res.preview.templates.forEach { tpl ->
                                    val enriched = if (tpl.module.family.isBlank() && pathFamily.isNotBlank()) {
                                        tpl.copy(
                                            module = tpl.module.copy(
                                                family = pathFamily,
                                                targetModelPatterns = pathPatterns,
                                                autoMatchModel = true,
                                            ),
                                        )
                                    } else tpl
                                    templates += enriched
                                    importedCount += 1
                                }
                            }
                        }
                    }
                }
                is JSONArray -> {
                    // Array of SillyTavern regex scripts (e.g. extensions/regex/*.json)
                    val rules = (0 until parsedValue.length()).mapNotNull { idx ->
                        parsedValue.optJSONObject(idx)?.let(PromptRegexRule::fromJson)
                    }
                    if (rules.isNotEmpty()) {
                        standaloneRegexByFamily.getOrPut(pathFamily) { mutableListOf() }.addAll(rules)
                    }
                }
            }
        }

        // Attach folder-matched standalone regex scripts onto imported modules of the same family.
        if (standaloneRegexByFamily.isNotEmpty()) {
            val attachedFamilies = mutableSetOf<String>()
            for (idx in templates.indices) {
                val tpl = templates[idx]
                val extra = standaloneRegexByFamily[tpl.module.family].orEmpty()
                if (extra.isNotEmpty() && tpl.module.family.isNotBlank()) {
                    templates[idx] = tpl.copy(
                        module = tpl.module.copy(regexRules = (tpl.module.regexRules + extra).distinctBy(PromptRegexRule::id)),
                    )
                    attachedFamilies += tpl.module.family
                }
            }
            standaloneRegexByFamily.forEach { (family, rules) ->
                if (family !in attachedFamilies && rules.isNotEmpty()) {
                    val patterns = ModelPatternMatcher.defaultPatternsFor(family)
                    templates += PromptTemplate(
                        name = if (family.isBlank()) "导入正则模组" else "${ModelPatternMatcher.familyLabel(family)} 正则模组",
                        description = "从压缩包正则目录导入（${rules.size} 条规则）",
                        rawMode = true,
                        source = "github-zip-regex",
                        module = PromptModuleMeta(
                            family = family,
                            targetModelPatterns = patterns,
                            autoMatchModel = patterns.isNotEmpty(),
                            regexRules = rules,
                        ),
                    )
                    importedCount += 1
                }
            }
            notices += PromptImportNotice(
                PromptImportNoticeKind.MAPPING,
                "已合并压缩包内 ${standaloneRegexByFamily.values.sumOf { it.size }} 条正则脚本。",
            )
        }

        if (templates.isEmpty()) return null
        if (templates.size > PromptImportCodec.MAX_TEMPLATES) {
            throw PromptImportException(PromptImportErrorCode.TOO_MANY_TEMPLATES, "压缩包模组数量超过 ${PromptImportCodec.MAX_TEMPLATES} 个")
        }
        notices += PromptImportNotice(
            PromptImportNoticeKind.MAPPING,
            if (isNexoPack) "已解析 Nexo 模组包，共 ${templates.size} 个模型模组。"
            else "已按目录结构解析多模型预设包，共 ${templates.size} 个模组（已自动识别目录模型家族）。",
        )
        return PromptImportPreview(
            format = PromptImportFormat.NEXO_MODULE,
            name = baseName?.takeIf(String::isNotBlank) ?: "多模型模组包",
            description = "包含 ${templates.size} 个模组（" +
                templates.map { ModelPatternMatcher.familyLabel(it.module.family) }.distinct().joinToString(" / ") + "）",
            templates = templates,
            notices = notices,
            sourceSha256 = sourceHash,
            sourceBytes = sourceBytes,
        )
    }

    private fun choosePromptOrder(orderGroups: JSONArray?): JSONArray? {
        if (orderGroups == null || orderGroups.length() == 0) return null
        for (i in 0 until orderGroups.length()) {
            val group = orderGroups.optJSONObject(i) ?: continue
            if (group.optInt("character_id", -1) == 100_000) {
                group.optJSONArray("order")?.let { return it }
            }
        }
        return orderGroups.optJSONObject(0)?.optJSONArray("order")
    }

    private fun extractEmbeddedRegexRules(root: JSONObject): List<PromptRegexRule> {
        val out = mutableListOf<PromptRegexRule>()
        fun collect(arr: JSONArray?) {
            if (arr == null) return
            for (i in 0 until arr.length()) {
                arr.optJSONObject(i)?.let(PromptRegexRule::fromJson)?.let(out::add)
            }
        }
        collect(root.optJSONArray("regex_scripts"))
        collect(root.optJSONObject("extensions")?.optJSONArray("regex_scripts"))
        return out.distinctBy(PromptRegexRule::id).take(PromptRegexRule.MAX_RULES_PER_TEMPLATE)
    }
}
