package io.github.mangi.nexo.agent.prompt

import java.util.UUID
import org.json.JSONArray
import org.json.JSONObject

/** Marks a transient user-role reminder that must never become durable conversation history. */
const val PROMPT_INJECTION_MARKER = "_nexo_prompt_injection"
const val PROMPT_INJECTION_KIND = "_nexo_injection_kind"
const val PROMPT_KIND_PREFILL = "prefill"
const val PROMPT_KIND_DIALOGUE = "dialogue_turn"
const val PROMPT_KIND_DEPTH = "depth_block"
const val PROMPT_KIND_POST_HISTORY = "post_history"
const val PROMPT_KIND_LOOP_ROUND = "loop_round"
const val PROMPT_PRESERVE_MID_SYSTEM = "_nexo_preserve_mid_system"
const val PROMPT_DEEPSEEK_PREFIX = "_nexo_deepseek_prefix"

/** Where a fixed prompt may be applied. One template can target several independent scopes. */
enum class PromptScopeType(val wireValue: String) {
    GLOBAL("global"),
    PROVIDER("provider"),
    MODEL("model"),
    PROJECT("project"),
    CONVERSATION("conversation"),
    SUBAGENT("subagent"),
    MEETING("meeting"),
    MEETING_PARTICIPANT("meeting_participant"),
    CHARACTER("character"),
    AUTOMATION("automation");

    companion object {
        fun fromWire(value: String?): PromptScopeType? =
            entries.firstOrNull { it.wireValue == value }
    }
}

/** Stable identity of one selectable injection target. */
data class PromptTarget(
    val type: PromptScopeType,
    val primaryId: String = "",
    val secondaryId: String = "",
) {
    init {
        require(type != PromptScopeType.GLOBAL || (primaryId.isBlank() && secondaryId.isBlank()))
        require(type == PromptScopeType.GLOBAL || primaryId.isNotBlank())
        require(type != PromptScopeType.MODEL || secondaryId.isNotBlank())
        require(type != PromptScopeType.MEETING_PARTICIPANT || secondaryId.isNotBlank())
    }

    val key: String get() = listOf(type.wireValue, primaryId, secondaryId).joinToString("\u001f")

    fun toJson(): JSONObject = JSONObject()
        .put("type", type.wireValue)
        .put("primary", primaryId)
        .put("secondary", secondaryId)

    companion object {
        val GLOBAL = PromptTarget(PromptScopeType.GLOBAL)
        val NEW_CONVERSATION = PromptTarget(PromptScopeType.CONVERSATION, "__nexo_new_conversation_default__")

        fun provider(providerId: String) = PromptTarget(PromptScopeType.PROVIDER, providerId.trim())

        fun model(providerId: String, modelId: String) = PromptTarget(
            PromptScopeType.MODEL,
            providerId.trim(),
            modelId.trim(),
        )

        fun conversation(id: String) = PromptTarget(PromptScopeType.CONVERSATION, id.trim())
        fun project(id: String) = PromptTarget(PromptScopeType.PROJECT, id.trim())
        fun subagent(name: String) = PromptTarget(PromptScopeType.SUBAGENT, name.trim())
        fun meeting(roomId: String) = PromptTarget(PromptScopeType.MEETING, roomId.trim())
        fun meetingParticipant(roomId: String, profileName: String) = PromptTarget(
            PromptScopeType.MEETING_PARTICIPANT,
            roomId.trim(),
            profileName.trim(),
        )

        fun character(id: String) = PromptTarget(PromptScopeType.CHARACTER, id.trim())
        fun automation(id: String) = PromptTarget(PromptScopeType.AUTOMATION, id.trim())

        fun fromJson(json: JSONObject): PromptTarget? = runCatching {
            val type = PromptScopeType.fromWire(json.optString("type")) ?: return@runCatching null
            PromptTarget(
                type = type,
                primaryId = json.optString("primary").trim(),
                secondaryId = json.optString("secondary").trim(),
            )
        }.getOrNull()
    }
}

/** The object identifiers resolved for one concrete model request. */
enum class PromptStage(val wireValue: String, val title: String) {
    AUTO("auto", "随运行确定"),
    UNSUPPORTED("unsupported", "未知阶段（不生效）"),
    NORMAL("normal", "普通对话"),
    MEETING_PLANNING("meeting_planning", "会议规划"),
    MEETING_WORK("meeting_work", "会议工作"),
    MEETING_COORDINATION("meeting_coordination", "会议协调"),
    MEETING_SUMMARY("meeting_summary", "会议汇总"),
    MEETING_INTERVIEW("meeting_interview", "会议访谈"),
    SUBAGENT("subagent", "子 Agent"),
    AUTOMATION("automation", "自动任务");

    companion object {
        fun fromWire(value: String?): PromptStage = entries.firstOrNull { it.wireValue == value }
            ?: if (value.isNullOrBlank()) AUTO else UNSUPPORTED
    }
}

data class PromptRunScope(
    val conversationId: String = "",
    val subagentName: String = "",
    val meetingRoomId: String = "",
    val meetingParticipant: String = "",
    val characterId: String = "",
    val automationId: String = "",
    val projectId: String = "",
    val stage: PromptStage = PromptStage.AUTO,
    val meetingHost: Boolean = false,
    val explicitFilePaths: List<String> = emptyList(),
) {
    val effectiveStage: PromptStage get() = when {
        stage != PromptStage.AUTO -> stage
        subagentName.isNotBlank() -> PromptStage.SUBAGENT
        meetingRoomId.isNotBlank() -> PromptStage.MEETING_WORK
        automationId.isNotBlank() -> PromptStage.AUTOMATION
        else -> PromptStage.NORMAL
    }

    fun withDefaults(
        conversationId: String? = null,
        characterId: String? = null,
        meetingRoomId: String? = null,
        automationId: String? = null,
        projectId: String? = null,
    ): PromptRunScope = copy(
        conversationId = this.conversationId.ifBlank { conversationId.orEmpty().trim() },
        characterId = this.characterId.ifBlank { characterId.orEmpty().trim() },
        meetingRoomId = this.meetingRoomId.ifBlank { meetingRoomId.orEmpty().trim() },
        automationId = this.automationId.ifBlank { automationId.orEmpty().trim() },
        projectId = this.projectId.ifBlank { projectId.orEmpty().trim() },
    )

    fun forSubagent(name: String): PromptRunScope = copy(subagentName = name.trim(), stage = PromptStage.SUBAGENT)

    fun toJson(): JSONObject = JSONObject()
        .put("conversation_id", conversationId)
        .put("subagent_name", subagentName)
        .put("meeting_room_id", meetingRoomId)
        .put("meeting_participant", meetingParticipant)
        .put("character_id", characterId)
        .put("automation_id", automationId)
        .put("project_id", projectId)
        .put("stage", stage.wireValue)
        .put("meeting_host", meetingHost)
        .put("explicit_file_paths", JSONArray(explicitFilePaths))

    companion object {
        fun fromJson(raw: String?): PromptRunScope = runCatching {
            val json = JSONObject(raw.orEmpty())
            PromptRunScope(
                conversationId = json.optString("conversation_id").take(256),
                subagentName = json.optString("subagent_name").take(256),
                meetingRoomId = json.optString("meeting_room_id").take(256),
                meetingParticipant = json.optString("meeting_participant").take(256),
                characterId = json.optString("character_id").take(256),
                automationId = json.optString("automation_id").take(256),
                projectId = json.optString("project_id").take(256),
                stage = PromptStage.fromWire(json.optString("stage")),
                meetingHost = json.optBoolean("meeting_host", false),
                explicitFilePaths = json.optJSONArray("explicit_file_paths")?.let { paths ->
                    (0 until paths.length()).mapNotNull { paths.opt(it) as? String }
                }.orEmpty(),
            )
        }.getOrDefault(PromptRunScope())
    }
}

enum class PromptBlockPosition(val wireValue: String, val label: String) {
    SYSTEM_TOP("system_top", "系统最顶"),
    SYSTEM_PREFIX("system_prefix", "系统末尾"),
    DEVELOPER("developer", "Developer 指令"),
    DIALOGUE_PAIR("dialogue_pair", "多轮示例 Few-Shot"),
    HISTORY_DEPTH("history_depth", "历史深度 @Depth"),
    USER_PREFIX("user_prefix", "用户消息前置"),
    USER_SUFFIX("user_suffix", "用户消息后置"),
    POST_HISTORY("post_history", "末尾独立消息"),
    ASSISTANT_PREFILL("assistant_prefill", "助手预填 Prefill"),
    LOOP_ROUND("loop_round", "Agent 回环强化"),
    TOOL_RESULT_WRAPPER("tool_result_wrapper", "工具结果包裹"),
    COMPACTION_HOOK("compaction_hook", "上下文压缩约束"),
    MEMORY_GATEWAY("memory_gateway", "记忆注入网关"),
    AGENT_HANDOFF_GATEWAY("agent_handoff_gateway", "跨 Agent 交接网关");

    /** Only identity and fixed instructions precede live state. Other hooks keep their turn semantics. */
    val frozenPrefix: Boolean get() = this == SYSTEM_TOP || this == SYSTEM_PREFIX

    companion object {
        fun fromWire(value: String?): PromptBlockPosition =
            entries.firstOrNull { it.wireValue == value } ?: SYSTEM_PREFIX
    }
}

data class PromptBlock(
    val id: String = UUID.randomUUID().toString(),
    val title: String,
    val content: String,
    val enabled: Boolean = true,
    val position: PromptBlockPosition = PromptBlockPosition.SYSTEM_PREFIX,
    val order: Int = 0,
    /** Empty means every stage, preserving all legacy templates. */
    val stages: Set<PromptStage> = emptySet(),
    /** Depth from the tail of conversation history for HISTORY_DEPTH / DIALOGUE_PAIR blocks. */
    val depth: Int = DEFAULT_DEPTH,
    /** Optional role override for depth, post-history, and loop blocks. */
    val role: PromptBlockRole = PromptBlockRole.AUTO,
    /** Alternating user/assistant turns for DIALOGUE_PAIR blocks. */
    val dialogueTurns: List<PromptDialogueTurn> = emptyList(),
    /** Optional deterministic activation trigger (keywords, turn range, round interval). */
    val trigger: PromptBlockTrigger = PromptBlockTrigger(),
) {
    val effectiveCharacterCount: Int
        get() = if (position == PromptBlockPosition.DIALOGUE_PAIR && dialogueTurns.isNotEmpty()) {
            dialogueTurns.sumOf { it.content.length }
        } else {
            content.length
        }

    val hasEffectiveBody: Boolean
        get() = if (position == PromptBlockPosition.DIALOGUE_PAIR) {
            dialogueTurns.any { it.content.isNotBlank() } || content.isNotBlank()
        } else {
            content.isNotBlank()
        }

    fun toJson(): JSONObject = JSONObject()
        .put("id", id)
        .put("title", title)
        .put("content", content)
        .put("enabled", enabled)
        .put("position", position.wireValue)
        .put("order", order)
        .put("stages", JSONArray(stages.map { it.wireValue }.sorted()))
        .apply {
            if (position == PromptBlockPosition.HISTORY_DEPTH || depth != DEFAULT_DEPTH) {
                put("depth", depth.coerceIn(0, MAX_DEPTH))
            }
            if (role != PromptBlockRole.AUTO) put("role", role.wireValue)
            if (dialogueTurns.isNotEmpty()) {
                put("dialogue_turns", JSONArray(dialogueTurns.map(PromptDialogueTurn::toJson)))
            }
            if (!trigger.isDefault) put("trigger", trigger.toJson())
        }

    companion object {
        const val DEFAULT_DEPTH = 2
        const val MAX_DEPTH = 64

        fun fromJson(json: JSONObject) = PromptBlock(
            id = json.optString("id").ifBlank { UUID.randomUUID().toString() },
            title = json.optString("title").trim().take(PromptTemplateStore.MAX_BLOCK_TITLE_CHARS),
            content = json.optString("content").trim().take(PromptTemplateStore.MAX_BLOCK_CHARS),
            enabled = json.optBoolean("enabled", true),
            position = PromptBlockPosition.fromWire(json.optString("position")),
            order = json.optInt("order", 0),
            stages = json.optJSONArray("stages")?.let { values ->
                (0 until values.length()).map { PromptStage.fromWire(values.optString(it)) }
                    .filter { it != PromptStage.AUTO }.toSet()
            }.orEmpty(),
            depth = json.optInt("depth", DEFAULT_DEPTH).coerceIn(0, MAX_DEPTH),
            role = PromptBlockRole.fromWire(json.optString("role")),
            dialogueTurns = json.optJSONArray("dialogue_turns")?.let { arr ->
                (0 until arr.length()).mapNotNull { arr.optJSONObject(it)?.let(PromptDialogueTurn::fromJson) }
                    .take(PromptDialogueTurn.MAX_TURNS_PER_BLOCK)
            }.orEmpty(),
            trigger = PromptBlockTrigger.fromJson(json.optJSONObject("trigger")),
        )
    }
}

data class PromptTemplate(
    val id: String = UUID.randomUUID().toString(),
    val name: String,
    val description: String = "",
    val enabled: Boolean = true,
    val blocks: List<PromptBlock> = emptyList(),
    val createdAt: Long = System.currentTimeMillis(),
    val updatedAt: Long = System.currentTimeMillis(),
    val source: String = "manual",
    val sourceVersion: Int = 1,
    val rawMode: Boolean = false,
    val module: PromptModuleMeta = PromptModuleMeta(),
    val preset: PromptPresetResources = PromptPresetResources(),
    val composition: PromptComposition? = null,
) {
    fun portable(): PromptTemplate = copy(preset = preset.portable())
    val characterCount: Int get() = blocks.filter { it.enabled }.sumOf { it.effectiveCharacterCount }

    fun toJson(): JSONObject = JSONObject()
        .put("id", id)
        .put("name", name)
        .put("description", description)
        .put("enabled", enabled)
        .put("blocks", JSONArray(blocks.sortedWith(BLOCK_ORDER).map(PromptBlock::toJson)))
        .put("created_at", createdAt)
        .put("updated_at", updatedAt)
        .put("source", source)
        .put("source_version", sourceVersion)
        .put("raw_mode", rawMode)
        .apply {
            if (!module.isDefault) put("module", module.toJson())
            if (!preset.isEmpty) put("preset", preset.json())
            composition?.let { put("composition", it.json()) }
        }

    companion object {
        val BLOCK_ORDER = compareBy<PromptBlock>(PromptBlock::order).thenBy(PromptBlock::id)

        fun fromJson(json: JSONObject): PromptTemplate {
            val blocks = json.optJSONArray("blocks") ?: JSONArray()
            return PromptTemplate(
                id = json.optString("id").ifBlank { UUID.randomUUID().toString() },
                name = json.optString("name").trim().take(PromptTemplateStore.MAX_TEMPLATE_NAME_CHARS),
                description = json.optString("description").trim().take(PromptTemplateStore.MAX_DESCRIPTION_CHARS),
                enabled = json.optBoolean("enabled", true),
                blocks = (0 until blocks.length()).mapNotNull { index ->
                    blocks.optJSONObject(index)?.let(PromptBlock::fromJson)
                }.take(PromptTemplateStore.MAX_BLOCKS_PER_TEMPLATE),
                createdAt = json.optLong("created_at", System.currentTimeMillis()),
                updatedAt = json.optLong("updated_at", System.currentTimeMillis()),
                source = json.optString("source").take(80),
                sourceVersion = json.optInt("source_version", 1),
                rawMode = json.optBoolean("raw_mode", false),
                module = PromptModuleMeta.fromJson(json.optJSONObject("module")),
                preset = PromptPresetResources.fromJson(json.optJSONObject("preset")),
                composition = PromptComposition.fromJson(json.optJSONObject("composition")),
            )
        }
    }
}

enum class PromptInheritance(val title: String) {
    APPEND("追加并继承"), REPLACE("替换继承的模板"), DISABLE("停用此范围及继承模板");
    companion object {
        fun fromWire(value: String?): PromptInheritance = entries.firstOrNull { it.name == value }
            ?: if (value.isNullOrBlank()) APPEND else DISABLE
    }
}

data class PromptScopeBinding(
    val templateId: String,
    val target: PromptTarget,
    val enabled: Boolean = true,
    val inheritance: PromptInheritance = PromptInheritance.APPEND,
) {
    fun toJson(): JSONObject = JSONObject()
        .put("template_id", templateId)
        .put("target", target.toJson())
        .put("enabled", enabled)
        .put("inheritance", inheritance.name)

    companion object {
        fun fromJson(json: JSONObject): PromptScopeBinding? = runCatching {
            val templateId = json.optString("template_id").trim()
            val target = json.optJSONObject("target")?.let(PromptTarget::fromJson)
            if (templateId.isBlank() || target == null) null else PromptScopeBinding(
                templateId = templateId,
                target = target,
                enabled = json.optBoolean("enabled", true),
                inheritance = PromptInheritance.fromWire(json.optString("inheritance")),
            )
        }.getOrNull()
    }
}

data class PromptInjectionConfig(
    val templates: List<PromptTemplate> = emptyList(),
    val bindings: List<PromptScopeBinding> = emptyList(),
) {
    fun portable() = copy(templates = templates.map(PromptTemplate::portable))
    fun toJson(): JSONObject = JSONObject()
        .put("schema", SCHEMA)
        .put("version", VERSION)
        .put("templates", JSONArray(templates.map(PromptTemplate::toJson)))
        .put("bindings", JSONArray(bindings.map(PromptScopeBinding::toJson)))

    companion object {
        const val SCHEMA = "nexo.prompt-injection"
        private const val LEGACY_STORED_SCHEMA = "eta.prompt-injection"
        fun acceptsSchema(value: String?): Boolean = value == SCHEMA
        const val VERSION = 3

        fun fromJson(raw: String): PromptInjectionConfig? = decode(raw, acceptedSchemas = setOf(SCHEMA))

        /** One-time, local settings migration only; external imports cannot call this path. */
        internal fun migrateLegacyStoredJson(raw: String): PromptInjectionConfig? =
            decode(raw, acceptedSchemas = setOf(LEGACY_STORED_SCHEMA))

        private fun decode(raw: String, acceptedSchemas: Set<String>): PromptInjectionConfig? = runCatching {
            val json = JSONObject(raw)
            if (json.optString("schema") !in acceptedSchemas || json.optInt("version") !in 1..VERSION) null else {
                val templateJson = json.optJSONArray("templates") ?: JSONArray()
                val bindingJson = json.optJSONArray("bindings") ?: JSONArray()
                val templates = (0 until templateJson.length()).mapNotNull { index ->
                    templateJson.optJSONObject(index)?.let(PromptTemplate::fromJson)
                }.distinctBy(PromptTemplate::id).take(PromptTemplateStore.MAX_TEMPLATES)
                val ids = templates.mapTo(hashSetOf(), PromptTemplate::id)
                PromptInjectionConfig(
                    templates = templates,
                    bindings = (0 until bindingJson.length()).mapNotNull { index ->
                        bindingJson.optJSONObject(index)?.let(PromptScopeBinding::fromJson)
                    }.filter { it.templateId in ids }
                        .distinctBy { it.target.key }
                        .take(PromptTemplateStore.MAX_BINDINGS),
                )
            }
        }.getOrNull()
    }
}

data class ResolvedDepthInjection(
    val depth: Int,
    val content: String,
    val role: PromptBlockRole = PromptBlockRole.AUTO,
)

data class ResolvedPostHistoryItem(
    val content: String,
    val role: PromptBlockRole = PromptBlockRole.AUTO,
)

data class ResolvedDialoguePair(
    val turns: List<PromptDialogueTurn>,
)

/** Frozen injection content used for one model request. */
data class ResolvedPromptInjection(
    val prefixText: String = "",
    val postHistoryText: String = "",
    val templateIds: List<String> = emptyList(),
    val templateNames: List<String> = emptyList(),
    val scopeLabels: List<String> = emptyList(),
    val skippedScopes: List<String> = emptyList(),
    val fragments: List<PromptFragmentTrace> = emptyList(),
    val stage: PromptStage = PromptStage.NORMAL,
    val systemTopText: String = "",
    val assistantPrefillText: String = "",
    val rawModeActive: Boolean = false,
    val developerText: String = "",
    val userPrefixText: String = "",
    val userSuffixText: String = "",
    val depthInjections: List<ResolvedDepthInjection> = emptyList(),
    val postHistoryItems: List<ResolvedPostHistoryItem> = emptyList(),
    val dialoguePairs: List<ResolvedDialoguePair> = emptyList(),
    val loopRoundText: String = "",
    val loopRoundRole: PromptBlockRole = PromptBlockRole.USER,
    val loopRoundInterval: Int = 1,
    val toolResultWrapperText: String = "",
    val compactionHookText: String = "",
    val memoryGatewayText: String = "",
    val agentHandoffText: String = "",
    val regexRules: List<PromptRegexRule> = emptyList(),
    val basePromptPolicy: PromptBasePolicy = PromptBasePolicy.FULL_AGENT,
    val protocolCompat: PromptProtocolCompat = PromptProtocolCompat(),
    val composition: PromptComposition? = null,
    val directives: List<ComposedDirective> = emptyList(),
    val recommendedTools: List<String> = emptyList(),
) {
    val characterCount: Int
        get() = systemTopText.length + prefixText.length + developerText.length +
            dialoguePairs.sumOf { pair -> pair.turns.sumOf { it.content.length } } +
            depthInjections.sumOf { it.content.length } +
            userPrefixText.length + userSuffixText.length + postHistoryText.length +
            assistantPrefillText.length + loopRoundText.length +
            toolResultWrapperText.length + compactionHookText.length +
            memoryGatewayText.length + agentHandoffText.length
    val isEmpty: Boolean
        get() = systemTopText.isBlank() && prefixText.isBlank() && developerText.isBlank() &&
            dialoguePairs.all { pair -> pair.turns.all { it.content.isBlank() } } &&
            depthInjections.all { it.content.isBlank() } &&
            userPrefixText.isBlank() && userSuffixText.isBlank() && postHistoryText.isBlank() &&
            assistantPrefillText.isBlank() && loopRoundText.isBlank() &&
            toolResultWrapperText.isBlank() && compactionHookText.isBlank() &&
            memoryGatewayText.isBlank() && agentHandoffText.isBlank() &&
            regexRules.none(PromptRegexRule::enabled) && composition == null && directives.isEmpty()
}

fun duplicateTemplate(template: PromptTemplate, existing: List<PromptTemplate>): PromptTemplate {
    val baseName = template.name.ifBlank { "Prompt template" }
    var index = 1
    var candidate = "$baseName (copy)"
    val names = existing.mapTo(hashSetOf(), PromptTemplate::name)
    while (candidate in names) {
        index += 1
        candidate = "$baseName (copy $index)"
    }
    val now = System.currentTimeMillis()
    return template.copy(
        id = UUID.randomUUID().toString(),
        name = candidate.take(PromptTemplateStore.MAX_TEMPLATE_NAME_CHARS),
        createdAt = now,
        updatedAt = now,
        source = "duplicate",
        blocks = template.blocks.map { block -> block.copy(id = UUID.randomUUID().toString()) },
    )
}
