package io.github.mangi.nexo.agent.prompt

enum class PromptImportFormat(val wireValue: String, val label: String) {
    NEXO_NATIVE("nexo", "Nexo 原生"),
    NEXO_MODULE("nexo-module", "Nexo 模型模组"),
    PRO_PRESET("pro", "小 PRO 预设"),
    SILLYTAVERN_PRESET("sillytavern", "SillyTavern 预设"),
    GENERIC_JSON("json", "通用 JSON"),
    MARKDOWN("markdown", "Markdown"),
    PLAIN_TEXT("text", "纯文本"),
    CHARACTER_CARD_PNG("character-card", "角色卡 PNG"),
}

enum class PromptImportNoticeKind(val wireValue: String) {
    MAPPING("mapping"),
    CONVERSION("conversion"),
    IGNORED("ignored"),
    UNTRUSTED_TOOL_DECLARATION("untrusted-tool-declaration"),
}

data class PromptImportNotice(
    val kind: PromptImportNoticeKind,
    val message: String,
)

enum class PromptImportErrorCode {
    INPUT_TOO_LARGE,
    INVALID_UTF8,
    INVALID_JSON,
    UNSUPPORTED_FORMAT,
    NO_PROMPT_CONTENT,
    TOO_MANY_BLOCKS,
    TOO_MANY_TEMPLATES,
    TOO_MANY_BINDINGS,
    BLOCK_TOO_LARGE,
    ZIP_INVALID,
    ZIP_TOO_MANY_ENTRIES,
    ZIP_ENTRY_TOO_LARGE,
    ZIP_TOTAL_TOO_LARGE,
    ZIP_UNSAFE_PATH,
    ZIP_DUPLICATE_ENTRY,
    ZIP_COMPRESSION_RATIO,
    ZIP_PRESET_MISSING,
    ZIP_PRESET_MULTIPLE,
    CHARACTER_CARD_INVALID,
    READ_FAILED,
}

class PromptImportException(
    val code: PromptImportErrorCode,
    message: String,
) : Exception(message)

sealed interface PromptImportResult {
    data class Success(val preview: PromptImportPreview) : PromptImportResult

    data class Failure(
        val code: PromptImportErrorCode,
        val message: String,
    ) : PromptImportResult
}

data class PromptImportPreview(
    val format: PromptImportFormat,
    val name: String,
    val description: String,
    val templates: List<PromptTemplate>,
    val bindings: List<PromptScopeBinding> = emptyList(),
    val notices: List<PromptImportNotice> = emptyList(),
    val sourceSha256: String,
    val sourceBytes: Int,
) {
    val blockCount: Int get() = templates.sumOf { it.blocks.size }
    val enabledBlockCount: Int get() = templates.sumOf { template -> template.blocks.count { it.enabled } }
    val characterCount: Int get() = templates.sumOf { it.characterCount }
    val template: PromptTemplate? get() = templates.singleOrNull()
}
