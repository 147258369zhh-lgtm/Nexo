package io.github.mangi.nexo.agent.prompt

import io.github.mangi.nexo.agent.prompt.PromptArchiveImport.importZip
import io.github.mangi.nexo.agent.prompt.PromptTextImport.hasFrontMatter
import io.github.mangi.nexo.agent.prompt.PromptTextImport.importMarkdown
import io.github.mangi.nexo.agent.prompt.PromptTextImport.importPlainText
import io.github.mangi.nexo.agent.roleplay.CharacterCardException
import io.github.mangi.nexo.agent.roleplay.CharacterCardPng
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import java.security.MessageDigest
import java.util.UUID
import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener

/**
 * Converts prompt-oriented files into preview data. Nothing in this codec applies bindings,
 * creates tool permissions, or changes runtime behavior.
 */
object PromptImportCodec {
    const val MAX_TEXT_BYTES = 2 * 1024 * 1024
    const val MAX_ZIP_ARCHIVE_BYTES = 8 * 1024 * 1024
    const val MAX_PNG_BYTES = MAX_TEXT_BYTES
    const val MAX_ZIP_ENTRIES = 64
    const val MAX_ZIP_ENTRY_BYTES = 4 * 1024 * 1024
    const val MAX_ZIP_TOTAL_BYTES = 8 * 1024 * 1024
    const val MAX_BLOCKS = PromptTemplateStore.MAX_BLOCKS_PER_TEMPLATE
    const val MAX_BLOCK_CHARS = PromptTemplateStore.MAX_BLOCK_CHARS
    const val MAX_TEMPLATES = PromptTemplateStore.MAX_TEMPLATES
    private val retiredMarkdownMarker = Regex("(?is)<!--\\s*/?eta-(?:block|template)\\b")

    private val genericFields = listOf(
        "instructions" to "Instructions",
        "system_prompt" to "System Prompt",
        "developer_prompt" to "Developer Prompt",
        "prompt" to "Prompt",
        "system" to "System",
        "developer" to "Developer",
    )
    private val proBlockKeys = listOf("prompts", "prompt", "blocks", "sections", "presets", "items", "entries", "messages")
    private val toolDeclarationKeys = listOf(
        "tools",
        "functions",
        "tool_choice",
        "function_call",
        "parallel_tool_calls",
        "mcp",
        "mcp_servers",
        "tool_resources",
    )

    fun inspect(bytes: ByteArray, sourceName: String? = null): PromptImportResult = try {
        PromptImportResult.Success(inspectOrThrow(bytes, sourceName))
    } catch (failure: PromptImportException) {
        PromptImportResult.Failure(failure.code, failure.message.orEmpty())
    } catch (failure: Exception) {
        PromptImportResult.Failure(
            PromptImportErrorCode.UNSUPPORTED_FORMAT,
            failure.message ?: "无法识别提示词文件",
        )
    }

    fun exportNative(config: PromptInjectionConfig): String {
        require(config.templates.size <= MAX_TEMPLATES) { "模板数量超过上限" }
        val templates = JSONArray()
        config.templates.forEach { template ->
            require(template.name.length <= PromptTemplateStore.MAX_TEMPLATE_NAME_CHARS)
            require(template.description.length <= PromptTemplateStore.MAX_DESCRIPTION_CHARS)
            require(template.blocks.size <= MAX_BLOCKS)
            val blocks = JSONArray()
            template.blocks.forEach { block ->
                require(block.title.length <= PromptTemplateStore.MAX_BLOCK_TITLE_CHARS)
                require(block.content.length <= MAX_BLOCK_CHARS)
                blocks.put(
                    JSONObject().put("id", block.id).put("title", block.title).put("content", block.content)
                        .put("enabled", block.enabled).put("position", block.position.wireValue)
                        .put("stages", JSONArray(block.stages.map { it.wireValue }.sorted()))
                        .put("order", block.order)
                        .apply {
                            if (block.position == PromptBlockPosition.HISTORY_DEPTH || block.depth != PromptBlock.DEFAULT_DEPTH) put("depth", block.depth)
                            if (block.role != PromptBlockRole.AUTO) put("role", block.role.wireValue)
                            if (block.dialogueTurns.isNotEmpty()) put("dialogue_turns", JSONArray(block.dialogueTurns.map(PromptDialogueTurn::toJson)))
                            if (!block.trigger.isDefault) put("trigger", block.trigger.toJson())
                        },
                )
            }
            templates.put(
                JSONObject().put("id", template.id).put("name", template.name)
                    .put("description", template.description).put("enabled", template.enabled)
                    .put("blocks", blocks).put("created_at", template.createdAt)
                    .put("updated_at", template.updatedAt).put("source", template.source)
                    .put("source_version", template.sourceVersion).put("raw_mode", template.rawMode)
                    .apply {
                        if (!template.module.isDefault) put("module", template.module.toJson())
                        template.preset.portable().takeUnless { it.isEmpty }?.let { put("preset", it.json()) }
                        template.composition?.let { put("composition", it.json()) }
                    },
            )
        }
        val bindings = JSONArray()
        config.bindings.forEach { binding ->
            bindings.put(
                JSONObject()
                    .put("template_id", binding.templateId)
                    .put("target", binding.target.toJson())
                    .put("inheritance", binding.inheritance.name)
                    .put("enabled", binding.enabled),
            )
        }
        return JSONObject()
            .put("schema", PromptInjectionConfig.SCHEMA)
            .put("version", PromptInjectionConfig.VERSION)
            .put("templates", templates)
            .put("bindings", bindings)
            .toString(2)
    }

    fun exportNative(template: PromptTemplate): String = exportNative(
        PromptInjectionConfig(templates = listOf(template)),
    )

    fun exportMarkdownTemplate(template: PromptTemplate): String = buildString {
        append("# ").append(singleLine(template.name)).append('\n')
        if (template.description.isNotBlank()) {
            append("> ").append(singleLine(template.description)).append('\n')
        }
        append("<!-- nexo-template enabled:").append(template.enabled).append(" raw_mode:").append(template.rawMode).append(" -->\n")
        template.blocks.sortedWith(PromptTemplate.BLOCK_ORDER).forEachIndexed { index, block ->
            append('\n')
            append("<!-- nexo-block enabled:").append(block.enabled)
                .append(" position:").append(block.position.wireValue)
                .append(" stages:").append(block.stages.joinToString(",") { it.wireValue }.ifBlank { "all" })
                .append(" order:").append(block.order.takeIf { it != 0 } ?: index)
                .apply { if (block.position == PromptBlockPosition.HISTORY_DEPTH) append(" depth:").append(block.depth) }
                .append(" -->\n")
            append("## ").append(singleLine(block.title.ifBlank { "Block ${index + 1}" })).append('\n')
            append(block.content.trimEnd()).append('\n')
            append("<!-- /nexo-block -->\n")
        }
    }

    fun exportPlainTextTemplate(template: PromptTemplate): String = buildString {
        append("Template: ").append(singleLine(template.name)).append('\n')
        append("Description: ").append(singleLine(template.description)).append('\n')
        append("Enabled: ").append(template.enabled).append('\n')
        append("RawMode: ").append(template.rawMode).append('\n')
        template.blocks.sortedWith(PromptTemplate.BLOCK_ORDER).forEachIndexed { index, block ->
            append('\n')
            append("[Block ").append(index + 1).append(']')
                .append(" enabled=").append(block.enabled)
                .append(" position=").append(block.position.wireValue)
                .append(" stages=").append(block.stages.joinToString(",") { it.wireValue }.ifBlank { "all" })
                .append(" order=").append(block.order.takeIf { it != 0 } ?: index)
                .apply { if (block.position == PromptBlockPosition.HISTORY_DEPTH) append(" depth=").append(block.depth) }
                .append('\n')
            append("Title: ").append(singleLine(block.title)).append('\n')
            append("---\n")
            append(block.content.trimEnd()).append('\n')
        }
    }

    internal fun inputLimitFor(header: ByteArray): Int = when {
        CharacterCardPng.isPng(header) -> MAX_PNG_BYTES
        looksLikeZip(header) -> MAX_ZIP_ARCHIVE_BYTES
        else -> MAX_TEXT_BYTES
    }

    private fun inspectOrThrow(bytes: ByteArray, sourceName: String?): PromptImportPreview {
        val sourceHash = sha256(bytes)
        val baseName = fileStem(sourceName)
        if (bytes.isEmpty()) fail(PromptImportErrorCode.NO_PROMPT_CONTENT, "提示词文件为空")
        val isPng = CharacterCardPng.isPng(bytes)
        val isZip = looksLikeZip(bytes)
        val limit = when {
            isPng -> MAX_PNG_BYTES
            isZip -> MAX_ZIP_ARCHIVE_BYTES
            else -> MAX_TEXT_BYTES
        }
        if (bytes.size > limit) {
            fail(
                PromptImportErrorCode.INPUT_TOO_LARGE,
                if (isPng) "角色卡 PNG 超过 2 MiB 限制"
                else if (isZip) "ZIP 文件超过 8 MiB 限制"
                else "提示词文件超过 2 MiB 限制",
            )
        }
        return when {
            isZip -> importZip(bytes, baseName, sourceHash)
            isPng -> importCharacterCard(bytes, baseName, sourceHash)
            else -> importText(bytes, baseName, sourceName, sourceHash)
        }
    }

    private fun importText(
        bytes: ByteArray,
        baseName: String?,
        sourceName: String?,
        sourceHash: String,
    ): PromptImportPreview {
        val source = decodeUtf8(bytes).removePrefix("\uFEFF")
        val trimmed = source.trim()
        if (trimmed.isEmpty()) fail(PromptImportErrorCode.NO_PROMPT_CONTENT, "提示词文件没有正文")
        if (retiredMarkdownMarker.containsMatchIn(trimmed)) {
            fail(PromptImportErrorCode.UNSUPPORTED_FORMAT, "不支持旧版提示词标记；请使用 Nexo 导出的当前格式。")
        }
        val extension = extension(sourceName)
        if (extension == "json" || trimmed.startsWith("{") || trimmed.startsWith("[")) {
            try {
                return importJson(trimmed, baseName, sourceHash, bytes.size)
            } catch (failure: PromptImportException) {
                if (extension == "json" || failure.code != PromptImportErrorCode.INVALID_JSON) throw failure
            }
        }
        if (extension in setOf("md", "markdown", "mdown") || hasFrontMatter(trimmed)) {
            return importMarkdown(source, baseName, sourceHash, bytes.size)
        }
        return importPlainText(source, baseName, sourceHash, bytes.size)
    }

    internal fun importJson(
        source: String,
        baseName: String?,
        sourceHash: String,
        sourceBytes: Int,
    ): PromptImportPreview {
        val text = source.removePrefix("\uFEFF")
        val tokener = JSONTokener(text)
        val value = try {
            tokener.nextValue()
        } catch (failure: Exception) {
            fail(PromptImportErrorCode.INVALID_JSON, "提示词 JSON 格式无效", failure)
        }
        if (tokener.nextClean() != '\u0000') {
            fail(PromptImportErrorCode.INVALID_JSON, "JSON 之后存在多余内容")
        }
        return when (value) {
            is JSONObject -> importJsonObject(value, baseName, sourceHash, sourceBytes)
            is JSONArray -> importGenericArray(value, baseName, sourceHash, sourceBytes)
            else -> fail(PromptImportErrorCode.INVALID_JSON, "JSON 根节点必须是对象或数组")
        }
    }

    private fun importJsonObject(
        root: JSONObject,
        baseName: String?,
        sourceHash: String,
        sourceBytes: Int,
    ): PromptImportPreview {
        if (root.stringOrNull("schema")?.trim().equals("eta.prompt-injection", ignoreCase = true)) {
            fail(PromptImportErrorCode.UNSUPPORTED_FORMAT, "不支持旧版提示词配置格式；请使用 Nexo 导出的当前格式。")
        }
        if (PromptInjectionConfig.acceptsSchema(root.stringOrNull("schema"))) {
            val version = root.optInt("version", -1)
            if (version !in 1..PromptInjectionConfig.VERSION) {
                fail(PromptImportErrorCode.UNSUPPORTED_FORMAT, "不支持的 Nexo 提示词版本：" + version)
            }
            return importNative(root, sourceHash, sourceBytes)
        }
        if (PromptModulePackCodec.isNexoModuleJson(root)) {
            return PromptModulePackCodec.importNexoModule(root, baseName, sourceHash, sourceBytes)
        }
        if (PromptModulePackCodec.looksLikeStandaloneRegex(root)) {
            return ignoreExternalBindings(
                PromptModulePackCodec.importStandaloneRegex(root, baseName, sourceHash, sourceBytes),
                root,
            )
        }
        if (schemaNumber(root) == 2) {
            return ignoreExternalBindings(importPro(root, baseName, sourceHash, sourceBytes), root)
        }
        val prompts = root.optJSONArray("prompts")
        if (prompts != null && looksLikeSillyTavern(root, prompts)) {
            return ignoreExternalBindings(
                PromptModulePackCodec.importSillyTavernPreset(root, prompts, baseName, sourceHash, sourceBytes),
                root,
            ).let { preview ->
                toolDeclarationNotice(root)?.let { notice -> preview.copy(notices = listOf(notice) + preview.notices) } ?: preview
            }
        }
        return ignoreExternalBindings(importGeneric(root, baseName, sourceHash, sourceBytes), root)
    }

    private fun ignoreExternalBindings(
        preview: PromptImportPreview,
        root: JSONObject,
    ): PromptImportPreview {
        val declared = listOf("bindings", "scope_bindings", "scopeBindings").sumOf { key ->
            root.optJSONArray(key)?.length() ?: 0
        }
        if (declared == 0) return preview.copy(bindings = emptyList())
        return preview.copy(
            bindings = emptyList(),
            notices = preview.notices + PromptImportNotice(
                PromptImportNoticeKind.IGNORED,
                "外部格式中的 " + declared + " 个作用域绑定未导入；请导入后手动配置。",
            ),
        )
    }

    private fun importNative(
        root: JSONObject,
        sourceHash: String,
        sourceBytes: Int,
    ): PromptImportPreview {
        val templateArray = root.optJSONArray("templates")
            ?: fail(PromptImportErrorCode.INVALID_JSON, "Nexo 提示词缺少 templates 数组")
        if (templateArray.length() > MAX_TEMPLATES) {
            fail(PromptImportErrorCode.TOO_MANY_TEMPLATES, "Nexo 提示词模板超过 200 个")
        }
        val notices = mutableListOf<PromptImportNotice>()
        val parsedTemplates = (0 until templateArray.length()).map { index ->
            val template = templateArray.optJSONObject(index)
                ?: fail(PromptImportErrorCode.INVALID_JSON, "Nexo templates 第 " + (index + 1) + " 项不是对象")
            val name = template.stringOrNull("name").orEmpty()
            val description = template.stringOrNull("description").orEmpty()
            if (name.length > PromptTemplateStore.MAX_TEMPLATE_NAME_CHARS) {
                fail(PromptImportErrorCode.INVALID_JSON, "原生模板名称超过 200 个字符")
            }
            if (description.length > PromptTemplateStore.MAX_DESCRIPTION_CHARS) {
                fail(PromptImportErrorCode.INVALID_JSON, "原生模板说明超过 4000 个字符")
            }
            val blockArray = template.optJSONArray("blocks") ?: JSONArray()
            if (blockArray.length() > MAX_BLOCKS) {
                fail(PromptImportErrorCode.TOO_MANY_BLOCKS, "原生模板超过 100 个块")
            }
            val blocks = (0 until blockArray.length()).map { blockIndex ->
                val block = blockArray.optJSONObject(blockIndex)
                    ?: fail(PromptImportErrorCode.INVALID_JSON, "Nexo blocks 第 " + (blockIndex + 1) + " 项不是对象")
                val title = block.stringOrNull("title").orEmpty()
                val content = block.stringOrNull("content").orEmpty()
                if (title.length > PromptTemplateStore.MAX_BLOCK_TITLE_CHARS) {
                    fail(PromptImportErrorCode.INVALID_JSON, "原生提示块标题超过 200 个字符")
                }
                if (content.length > MAX_BLOCK_CHARS) {
                    fail(PromptImportErrorCode.BLOCK_TOO_LARGE, "原生提示块超过 200000 个字符")
                }
                PromptBlock(
                    id = block.stringOrNull("id").orEmpty().ifBlank { UUID.randomUUID().toString() },
                    title = title, content = content, enabled = block.optBoolean("enabled", true),
                    position = PromptBlockPosition.fromWire(block.stringOrNull("position")),
                    stages = block.optJSONArray("stages")?.let { values ->
                        (0 until values.length()).map { PromptStage.fromWire(values.optString(it)) }
                            .filter { it != PromptStage.AUTO }.toSet()
                    }.orEmpty(),
                    order = block.optInt("order", 0),
                    depth = block.optInt("depth", PromptBlock.DEFAULT_DEPTH).coerceIn(0, PromptBlock.MAX_DEPTH),
                    role = PromptBlockRole.fromWire(block.stringOrNull("role")),
                    dialogueTurns = block.optJSONArray("dialogue_turns")?.let { arr ->
                        (0 until arr.length()).mapNotNull { arr.optJSONObject(it)?.let(PromptDialogueTurn::fromJson) }
                            .take(PromptDialogueTurn.MAX_TURNS_PER_BLOCK)
                    }.orEmpty(),
                    trigger = PromptBlockTrigger.fromJson(block.optJSONObject("trigger")),
                )
            }
            PromptTemplate(
                id = template.stringOrNull("id").orEmpty().ifBlank { UUID.randomUUID().toString() },
                name = name, description = description, enabled = template.optBoolean("enabled", true),
                blocks = blocks, createdAt = template.longOr("created_at", System.currentTimeMillis()),
                updatedAt = template.longOr("updated_at", System.currentTimeMillis()),
                source = template.stringOrNull("source").orEmpty(),
                sourceVersion = template.optInt("source_version", 1),
                rawMode = template.optBoolean("raw_mode", false),
                module = PromptModuleMeta.fromJson(template.optJSONObject("module")),
                preset = PromptPresetResources.fromJson(template.optJSONObject("preset")).portable(),
                composition = PromptComposition.fromJson(template.optJSONObject("composition"))?.normalized(blocks),
            )
        }
        val duplicateIds = parsedTemplates.groupingBy(PromptTemplate::id)
            .eachCount()
            .filterValues { count -> count > 1 }
            .keys
        if (duplicateIds.isNotEmpty()) {
            notices += PromptImportNotice(
                PromptImportNoticeKind.CONVERSION,
                "检测到重复模板 ID，已保留首次出现的模板并按 ID 去重：" + duplicateIds.joinToString(", "),
            )
        }
        val templates = parsedTemplates.distinctBy(PromptTemplate::id)
        val templateIds = templates.mapTo(hashSetOf()) { it.id }
        val bindingArray = root.optJSONArray("bindings") ?: JSONArray()
        if (bindingArray.length() > PromptTemplateStore.MAX_BINDINGS) {
            fail(PromptImportErrorCode.TOO_MANY_BINDINGS, "Nexo 提示词绑定超过 1000 个")
        }
        val bindings = (0 until bindingArray.length()).mapNotNull { index ->
            val binding = bindingArray.optJSONObject(index) ?: return@mapNotNull null
            val templateId = binding.stringOrNull("template_id").orEmpty()
            if (templateId !in templateIds) {
                notices += PromptImportNotice(PromptImportNoticeKind.IGNORED, "忽略引用不存在模板的绑定：" + templateId)
                return@mapNotNull null
            }
            val targetJson = binding.optJSONObject("target") ?: run {
                notices += PromptImportNotice(PromptImportNoticeKind.IGNORED, "忽略缺少目标的作用域绑定：" + templateId)
                return@mapNotNull null
            }
            val type = PromptScopeType.fromWire(targetJson.stringOrNull("type")) ?: run {
                notices += PromptImportNotice(PromptImportNoticeKind.IGNORED, "忽略未知作用域绑定：" + templateId)
                return@mapNotNull null
            }
            val target = try {
                PromptTarget(
                    type = type,
                    primaryId = targetJson.stringOrNull("primary").orEmpty(),
                    secondaryId = targetJson.stringOrNull("secondary").orEmpty(),
                )
            } catch (failure: IllegalArgumentException) {
                notices += PromptImportNotice(PromptImportNoticeKind.IGNORED, "忽略无效的作用域绑定：" + failure.message)
                return@mapNotNull null
            }
            PromptScopeBinding(
                templateId = templateId,
                target = target,
                enabled = binding.optBoolean("enabled", true),
                inheritance = PromptInheritance.fromWire(binding.optString("inheritance")),
            )
        }
        if (bindings.isNotEmpty()) {
            notices += PromptImportNotice(
                PromptImportNoticeKind.CONVERSION,
                "包含 " + bindings.size + " 个作用域绑定；仅在用户确认整库恢复后生效。",
            )
        }
        val name = if (templates.size == 1) templates.first().name else templates.size.toString() + " 个 Nexo 提示词模板"
        val description = if (templates.size == 1) templates.first().description else "包含多个模板，请在导入前逐项检查。"
        return PromptImportPreview(
            format = PromptImportFormat.NEXO_NATIVE,
            name = name,
            description = description.take(PromptTemplateStore.MAX_DESCRIPTION_CHARS),
            templates = templates,
            bindings = bindings,
            notices = notices,
            sourceSha256 = sourceHash,
            sourceBytes = sourceBytes,
        )
    }

    private fun importPro(
        root: JSONObject,
        baseName: String?,
        sourceHash: String,
        sourceBytes: Int,
    ): PromptImportPreview {
        val data = root.optJSONObject("data") ?: root
        val notices = mutableListOf<PromptImportNotice>()
        toolDeclarationNotice(root)?.let(notices::add)
        val containers = listOfNotNull(
            root,
            root.optJSONObject("data"),
            root.optJSONObject("preset"),
            root.optJSONObject("data")?.optJSONObject("preset"),
        )
        val selected = containers.asSequence().flatMap { container ->
            proBlockKeys.asSequence().mapNotNull { key ->
                container.optJSONArray(key)?.takeIf { it.length() > 0 }?.let { JSONItem(key, it) }
            }
        }.firstOrNull()
        val pending = mutableListOf<PendingBlock>()
        if (selected != null) {
            val items = selected.array
            for (index in 0 until items.length()) {
                val item = items.opt(index)
                val objectItem = item as? JSONObject
                val content = when (item) {
                    is String -> item
                    is JSONObject -> objectItem?.stringOrNull("content")
                        ?: objectItem?.stringOrNull("text")
                        ?: objectItem?.stringOrNull("prompt")
                        ?: objectItem?.stringOrNull("instruction")
                        ?: objectItem?.stringOrNull("body")
                        ?: objectItem?.stringOrNull("value")
                        ?: ""
                    else -> ""
                }
                if (content.isBlank()) {
                    notices += PromptImportNotice(PromptImportNoticeKind.IGNORED, "小 PRO 第 " + (index + 1) + " 项没有正文，已忽略。")
                    continue
                }
                val title = objectItem?.stringOrNull("title")
                    ?: objectItem?.stringOrNull("name")
                    ?: objectItem?.stringOrNull("label")
                    ?: objectItem?.stringOrNull("identifier")
                    ?: (selected.key + " " + (index + 1))
                val enabled = when {
                    objectItem?.has("enabled") == true -> objectItem.optBoolean("enabled", true)
                    objectItem?.has("disabled") == true -> !objectItem.optBoolean("disabled", false)
                    else -> true
                }
                val order = objectItem?.optInt("order", index * 10) ?: index * 10
                pending += PendingBlock(
                    order = order,
                    index = index,
                    block = newBlock(title, content, enabled, proPosition(objectItem, notices), order, notices),
                )
            }
            notices += PromptImportNotice(
                PromptImportNoticeKind.CONVERSION,
                "小 PRO schema=2 的 " + selected.key + " 已映射为 Nexo 提示块；采样与运行参数未导入。",
            )
        } else {
            val direct = listOf("system_prompt", "instructions", "prompt", "content")
                .firstNotNullOfOrNull { key -> data.stringOrNull(key)?.takeIf { it.isNotBlank() }?.let { key to it } }
            if (direct != null) {
                pending += PendingBlock(
                    order = 0,
                    index = 0,
                    block = newBlock(direct.first, direct.second, true, PromptBlockPosition.SYSTEM_PREFIX, 0, notices),
                )
                notices += PromptImportNotice(PromptImportNoticeKind.MAPPING, "小 PRO 字段 " + direct.first + " 已映射为提示块。")
            }
        }
        val blocks = pending.sortedWith(compareBy<PendingBlock> { it.order }.thenBy { it.index })
            .mapNotNull { it.block }
        if (blocks.isEmpty()) fail(PromptImportErrorCode.NO_PROMPT_CONTENT, "小 PRO 预设没有可导入的提示词正文")
        enforceBlocks(blocks)
        val template = PromptTemplate(
            name = displayName(data.stringOrNull("name") ?: data.stringOrNull("title"), baseName, "小 PRO 预设"),
            description = (data.stringOrNull("description") ?: "").take(PromptTemplateStore.MAX_DESCRIPTION_CHARS),
            blocks = blocks,
            source = "pro-schema-2",
        )
        return PromptImportPreview(
            format = PromptImportFormat.PRO_PRESET,
            name = template.name,
            description = template.description,
            templates = listOf(template),
            notices = notices,
            sourceSha256 = sourceHash,
            sourceBytes = sourceBytes,
        )
    }

        // Delegated to PromptModulePackCodec.importSillyTavernPreset for full @Depth, role, and regex support.

    private fun importGeneric(
        root: JSONObject,
        baseName: String?,
        sourceHash: String,
        sourceBytes: Int,
    ): PromptImportPreview {
        val notices = mutableListOf<PromptImportNotice>()
        toolDeclarationNotice(root)?.let(notices::add)
        val blocks = mutableListOf<PromptBlock>()
        var order = 0
        genericFields.forEach { (key, title) ->
            val value = root.stringOrNull(key)?.takeIf { it.isNotBlank() } ?: return@forEach
            newBlock(title, value, true, PromptBlockPosition.SYSTEM_PREFIX, order, notices)?.let(blocks::add)
            notices += PromptImportNotice(PromptImportNoticeKind.MAPPING, "字段 " + key + " 已映射为系统前置块。")
            order += 10
        }
        val messages = root.optJSONArray("messages")
        if (messages != null) {
            val ignored = messagesToBlocks(messages, order, notices, blocks)
            if (ignored > 0) {
                notices += PromptImportNotice(
                    PromptImportNoticeKind.IGNORED,
                    "忽略 " + ignored + " 条非 system/developer 消息。",
                )
            }
        }
        if (blocks.isEmpty()) {
            fail(PromptImportErrorCode.UNSUPPORTED_FORMAT, "没有找到 instructions、system_prompt、prompt 或 system/developer 消息")
        }
        enforceBlocks(blocks)
        val template = PromptTemplate(
            name = displayName(root.stringOrNull("name") ?: root.stringOrNull("title"), baseName, "通用提示词"),
            description = (root.stringOrNull("description") ?: "").take(PromptTemplateStore.MAX_DESCRIPTION_CHARS),
            blocks = blocks,
            source = "generic-json",
        )
        return PromptImportPreview(
            format = PromptImportFormat.GENERIC_JSON,
            name = template.name,
            description = template.description,
            templates = listOf(template),
            notices = notices,
            sourceSha256 = sourceHash,
            sourceBytes = sourceBytes,
        )
    }

    private fun importGenericArray(
        root: JSONArray,
        baseName: String?,
        sourceHash: String,
        sourceBytes: Int,
    ): PromptImportPreview {
        val notices = mutableListOf<PromptImportNotice>()
        val blocks = mutableListOf<PromptBlock>()
        var order = 0
        for (index in 0 until root.length()) {
            when (val item = root.opt(index)) {
                is String -> if (item.isNotBlank()) {
                    newBlock("Text " + (index + 1), item, true, PromptBlockPosition.SYSTEM_PREFIX, order, notices)?.let(blocks::add)
                    order += 10
                }
                is JSONObject -> {
                    val role = item.stringOrNull("role").orEmpty().lowercase()
                    if (role == "system" || role == "developer") {
                        val content = messageText(item)
                        if (!content.isNullOrBlank()) {
                            val pos = if (role == "developer") PromptBlockPosition.DEVELOPER else PromptBlockPosition.SYSTEM_PREFIX
                            newBlock(role.replaceFirstChar { it.uppercase() }, content, true, pos, order, notices)?.let(blocks::add)
                            order += 10
                        }
                    } else {
                        notices += PromptImportNotice(PromptImportNoticeKind.IGNORED, "数组第 " + (index + 1) + " 条消息不是 system/developer，已忽略。")
                    }
                }
                else -> notices += PromptImportNotice(PromptImportNoticeKind.IGNORED, "数组第 " + (index + 1) + " 项格式未知，已忽略。")
            }
        }
        if (blocks.isEmpty()) fail(PromptImportErrorCode.NO_PROMPT_CONTENT, "通用提示词数组没有可导入正文")
        enforceBlocks(blocks)
        val template = PromptTemplate(
            name = displayName(null, baseName, "通用提示词"),
            blocks = blocks,
            source = "generic-json-array",
        )
        return PromptImportPreview(
            format = PromptImportFormat.GENERIC_JSON,
            name = template.name,
            description = "",
            templates = listOf(template),
            notices = notices,
            sourceSha256 = sourceHash,
            sourceBytes = sourceBytes,
        )
    }

    private fun importCharacterCard(
        bytes: ByteArray,
        baseName: String?,
        sourceHash: String,
    ): PromptImportPreview {
        val card = try {
            CharacterCardPng.read(bytes)
        } catch (failure: CharacterCardException) {
            fail(PromptImportErrorCode.CHARACTER_CARD_INVALID, failure.message ?: "角色卡数据无效", failure)
        } catch (failure: IllegalArgumentException) {
            fail(PromptImportErrorCode.CHARACTER_CARD_INVALID, failure.message ?: "角色卡 PNG 无效", failure)
        }
        val notices = mutableListOf<PromptImportNotice>()
        val blocks = mutableListOf<PromptBlock>()
        card.systemPrompt.takeIf { it.isNotBlank() }?.let { content ->
            newBlock("角色系统提示词", content, true, PromptBlockPosition.SYSTEM_PREFIX, 0, notices)?.let(blocks::add)
            notices += PromptImportNotice(PromptImportNoticeKind.MAPPING, "角色卡 system_prompt 已映射为系统前置块。")
        }
        card.postHistoryInstructions.takeIf { it.isNotBlank() }?.let { content ->
            newBlock("角色后置提示词", content, true, PromptBlockPosition.POST_HISTORY, 10, notices)?.let(blocks::add)
            notices += PromptImportNotice(PromptImportNoticeKind.MAPPING, "角色卡 post_history_instructions 已映射为后置块。")
        }
        if (blocks.isEmpty()) {
            fail(PromptImportErrorCode.NO_PROMPT_CONTENT, "角色卡没有 system_prompt 或 post_history_instructions")
        }
        val ignored = listOfNotNull(
            card.description.takeIf { it.isNotBlank() }?.let { "description" },
            card.personality.takeIf { it.isNotBlank() }?.let { "personality" },
            card.scenario.takeIf { it.isNotBlank() }?.let { "scenario" },
            card.depthPrompt?.let { "depth_prompt" },
        )
        if (ignored.isNotEmpty()) {
            notices += PromptImportNotice(
                PromptImportNoticeKind.IGNORED,
                "角色卡字段未作为提示词导入：" + ignored.joinToString(", "),
            )
        }
        enforceBlocks(blocks)
        val template = PromptTemplate(
            name = displayName(card.name, baseName, "角色卡提示词"),
            description = card.creatorNotes.take(PromptTemplateStore.MAX_DESCRIPTION_CHARS),
            blocks = blocks,
            source = "character-card-png",
        )
        return PromptImportPreview(
            format = PromptImportFormat.CHARACTER_CARD_PNG,
            name = template.name,
            description = template.description,
            templates = listOf(template),
            notices = notices,
            sourceSha256 = sourceHash,
            sourceBytes = bytes.size,
        )
    }

    private fun messagesToBlocks(
        messages: JSONArray,
        startOrder: Int,
        notices: MutableList<PromptImportNotice>,
        blocks: MutableList<PromptBlock>,
    ): Int {
        var ignored = 0
        var order = startOrder
        for (index in 0 until messages.length()) {
            val message = messages.optJSONObject(index)
            if (message == null) {
                ignored += 1
                continue
            }
            val role = message.stringOrNull("role").orEmpty().lowercase()
            val content = messageText(message)
            if ((role == "system" || role == "developer") && !content.isNullOrBlank()) {
                val pos = if (role == "developer") PromptBlockPosition.DEVELOPER else PromptBlockPosition.SYSTEM_PREFIX
                newBlock(role.replaceFirstChar { it.uppercase() }, content, true, pos, order, notices)?.let(blocks::add)
                notices += PromptImportNotice(
                    PromptImportNoticeKind.MAPPING,
                    "messages[" + index + "]（" + role + "）已映射为" + pos.label + "块。",
                )
                order += 10
            } else {
                ignored += 1
            }
        }
        return ignored
    }

    private fun messageText(message: JSONObject): String? {
        val content = message.opt("content")
        return when {
            content is String -> content
            content is JSONArray -> (0 until content.length()).mapNotNull { index ->
                val part = content.opt(index)
                when {
                    part is String -> part
                    part is JSONObject && part.stringOrNull("type") in setOf("text", "input_text") ->
                        part.stringOrNull("text")
                    else -> null
                }
            }.joinToString("\n\n").takeIf { it.isNotBlank() }
            else -> null
        }
    }

    private fun toolDeclarationNotice(root: JSONObject): PromptImportNotice? {
        val present = toolDeclarationKeys.filter { key ->
            val value = root.opt(key) ?: return@filter false
            if (value === JSONObject.NULL) return@filter false
            when (value) {
                is String -> value.isNotBlank()
                is JSONArray -> value.length() > 0
                is JSONObject -> value.length() > 0
                else -> true
            }
        }
        if (present.isEmpty()) return null
        return PromptImportNotice(
            PromptImportNoticeKind.UNTRUSTED_TOOL_DECLARATION,
            "检测到外部工具声明（" + present.joinToString(", ") + "）。它们只是未授权提示，不会创建工具权限或改变运行策略。",
        )
    }

    private fun looksLikeSillyTavern(root: JSONObject, prompts: JSONArray): Boolean {
        if (prompts.length() == 0) return false
        if (root.has("prompt_order")) return true
        for (index in 0 until prompts.length()) {
            val item = prompts.optJSONObject(index) ?: continue
            if (item.has("identifier") || item.has("system_prompt") || item.has("injection_position") || item.has("marker")) {
                return true
            }
        }
        return false
    }

    private fun proPosition(item: JSONObject?, notices: MutableList<PromptImportNotice>): PromptBlockPosition {
        if (item == null) return PromptBlockPosition.SYSTEM_PREFIX
        val position = item.stringOrNull("position")?.lowercase()
        if (position in setOf("post_history", "post-history", "after_history", "post")) {
            return PromptBlockPosition.POST_HISTORY
        }
        val numeric = item.opt("position").takeUnless { it === JSONObject.NULL } ?: item.opt("injection_position")
        if (numeric is Number && numeric.toInt() == 1) return PromptBlockPosition.POST_HISTORY
        val role = item.stringOrNull("role").orEmpty()
        if (role.isNotBlank() && role != "system") {
            notices += PromptImportNotice(
                PromptImportNoticeKind.CONVERSION,
                "小 PRO 块的 role=" + role + " 仅保留正文，按系统前置块导入。",
            )
        }
        return PromptBlockPosition.SYSTEM_PREFIX
    }

    internal fun newBlocks(
        title: String?,
        content: String,
        enabled: Boolean,
        position: PromptBlockPosition,
        order: Int,
        notices: MutableList<PromptImportNotice>,
    ): List<PromptBlock> {
        val body = content.trim()
        if (body.isBlank()) return emptyList()
        val chunks = splitPromptContent(body)
        if (chunks.size > 1) {
            notices += PromptImportNotice(
                PromptImportNoticeKind.CONVERSION,
                (title?.trim().orEmpty().ifBlank { "提示块" }) + " 超过单块上限，已按段落拆分为 " + chunks.size + " 块。",
            )
        }
        val rawTitle = title.orEmpty().trim().ifBlank { "提示" }
        if (rawTitle.length > PromptTemplateStore.MAX_BLOCK_TITLE_CHARS) {
            notices += PromptImportNotice(PromptImportNoticeKind.CONVERSION, "提示块标题过长，已截断到 200 个字符。")
        }
        return chunks.mapIndexed { index, chunk ->
            val suffix = if (chunks.size == 1) "" else " (" + (index + 1) + "/" + chunks.size + ")"
            val titleLimit = (PromptTemplateStore.MAX_BLOCK_TITLE_CHARS - suffix.length).coerceAtLeast(1)
            PromptBlock(
                title = rawTitle.take(titleLimit) + suffix,
                content = chunk,
                enabled = enabled,
                position = position,
                order = order + index,
            )
        }
    }

    private fun splitPromptContent(content: String): List<String> {
        if (content.length <= MAX_BLOCK_CHARS) return listOf(content)
        val chunks = mutableListOf<String>()
        var remaining = content
        while (remaining.length > MAX_BLOCK_CHARS) {
            val limit = MAX_BLOCK_CHARS
            val minimum = (limit * 3) / 5
            val paragraph = remaining.lastIndexOf("\n\n", limit).takeIf { it >= minimum }
            val line = remaining.lastIndexOf('\n', limit).takeIf { it >= minimum }
            val space = remaining.lastIndexOf(' ', limit).takeIf { it >= minimum }
            val cut = paragraph ?: line ?: space ?: limit
            val chunk = remaining.substring(0, cut).trim()
            if (chunk.isNotEmpty()) chunks += chunk
            remaining = remaining.substring(cut).trimStart()
        }
        if (remaining.isNotEmpty()) chunks += remaining
        return chunks
    }

    private fun singleLine(value: String): String = value.replace("\n", " ").trim()

    private fun newBlock(
        title: String?,
        content: String,
        enabled: Boolean,
        position: PromptBlockPosition,
        order: Int,
        notices: MutableList<PromptImportNotice>,
    ): PromptBlock? {
        val body = content.trim()
        if (body.isBlank()) return null
        if (body.length > MAX_BLOCK_CHARS) {
            fail(PromptImportErrorCode.BLOCK_TOO_LARGE, "单个提示块超过 200000 个字符")
        }
        val rawTitle = title.orEmpty().trim()
        if (rawTitle.length > PromptTemplateStore.MAX_BLOCK_TITLE_CHARS) {
            notices += PromptImportNotice(PromptImportNoticeKind.CONVERSION, "提示块标题过长，已截断到 200 个字符。")
        }
        return PromptBlock(
            title = rawTitle.take(PromptTemplateStore.MAX_BLOCK_TITLE_CHARS),
            content = body,
            enabled = enabled,
            position = position,
            order = order,
        )
    }

    internal fun enforceBlocks(blocks: List<PromptBlock>) {
        if (blocks.size > MAX_BLOCKS) {
            fail(PromptImportErrorCode.TOO_MANY_BLOCKS, "提示块超过 100 个")
        }
        blocks.forEach { block ->
            if (block.content.length > MAX_BLOCK_CHARS) {
                fail(PromptImportErrorCode.BLOCK_TOO_LARGE, "单个提示块超过 200000 个字符")
            }
        }
    }

    private data class JSONItem(val key: String, val array: JSONArray)
    private data class PendingBlock(val order: Int, val index: Int, val block: PromptBlock?)

    private fun schemaNumber(root: JSONObject): Int? {
        val raw = root.opt("schema")
        return when {
            raw is Number -> raw.toInt()
            raw is String -> raw.trim().toIntOrNull()
            else -> null
        }
    }

    private fun JSONObject.stringOrNull(key: String): String? {
        if (!has(key) || isNull(key)) return null
        val value = opt(key)
        return when {
            value is String -> value
            value is Number || value is Boolean -> value.toString()
            else -> null
        }
    }

    private fun JSONObject.longOr(key: String, fallback: Long): Long =
        if (!has(key) || isNull(key)) fallback else optLong(key, fallback)

    internal fun displayName(raw: String?, fallback: String?, default: String): String {
        val value = raw?.trim().orEmpty().ifBlank { fallback?.trim().orEmpty() }.ifBlank { default }
        return value.take(PromptTemplateStore.MAX_TEMPLATE_NAME_CHARS)
    }

    private fun fileStem(sourceName: String?): String? {
        val name = sourceName?.substringAfterLast('/')?.substringAfterLast('\\')?.trim().orEmpty()
        if (name.isBlank()) return null
        val dot = name.lastIndexOf('.')
        return (if (dot > 0) name.substring(0, dot) else name).ifBlank { null }
    }

    private fun extension(sourceName: String?): String {
        val name = sourceName?.substringAfterLast('/')?.substringAfterLast('\\') ?: return ""
        val dot = name.lastIndexOf('.')
        return if (dot >= 0 && dot + 1 < name.length) name.substring(dot + 1).lowercase() else ""
    }

    private fun looksLikeZip(bytes: ByteArray): Boolean =
        bytes.size >= 4 && bytes[0] == 'P'.code.toByte() && bytes[1] == 'K'.code.toByte() &&
            (bytes[2] == 3.toByte() || bytes[2] == 5.toByte() || bytes[2] == 7.toByte()) &&
            (bytes[3] == 4.toByte() || bytes[3] == 6.toByte() || bytes[3] == 8.toByte())

    internal fun decodeUtf8(bytes: ByteArray): String = try {
        Charsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
            .decode(ByteBuffer.wrap(bytes))
            .toString()
    } catch (failure: CharacterCodingException) {
        fail(PromptImportErrorCode.INVALID_UTF8, "提示词文件必须使用有效的 UTF-8 编码", failure)
    }

    private fun sha256(bytes: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
        val output = StringBuilder(digest.size * 2)
        digest.forEach { byte ->
            val value = byte.toInt() and 0xff
            if (value < 0x10) output.append('0')
            output.append(value.toString(16))
        }
        return output.toString()
    }

    internal fun fail(
        code: PromptImportErrorCode,
        message: String,
        cause: Throwable? = null,
    ): Nothing = throw PromptImportException(code, message).also { if (cause != null) it.initCause(cause) }
}
