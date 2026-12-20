package io.github.mangi.nexo.agent.prompt

import org.json.JSONArray
import org.json.JSONObject

enum class PromptPriority(val label: String) {
    REQUIRED("必保"), FLEXIBLE("弹性"), OPTIONAL("可裁")
}

enum class PromptSource(
    val label: String,
    val dynamic: Boolean = false,
    val priority: PromptPriority = PromptPriority.REQUIRED,
) {
    BASE("系统基础能力"),
    TOOLS("工具集说明", priority = PromptPriority.FLEXIBLE),
    MODE("工作模式规则"),
    PERSONA("角色卡与人设"),
    SKILLS("已激活的 Skill", true, PromptPriority.FLEXIBLE),
    LONG_TERM("长期记忆", true, PromptPriority.OPTIONAL),
    PROJECT("项目记忆", true, PromptPriority.OPTIONAL),
    RECENT("近期情景", true, PromptPriority.OPTIONAL),
    KNOWLEDGE("知识库片段", true, PromptPriority.OPTIONAL),
    WORLDBOOK("世界书片段", true, PromptPriority.OPTIONAL),
    HISTORY("历史对话流", true, PromptPriority.FLEXIBLE),
    INPUT("本轮用户输入", true);

    val anchor: Boolean get() = this == HISTORY || this == INPUT
}

data class PromptSlot(
    val key: String,
    val enabled: Boolean,
    val priority: PromptPriority,
) {
    val source: PromptSource? get() = PromptSource.entries.firstOrNull { it.name == key }
    val blockId: String? get() = key.takeIf { it.startsWith(CUSTOM) }?.removePrefix(CUSTOM)
    fun json(): JSONObject = JSONObject().put("key", key).put("enabled", enabled).put("priority", priority.name)

    companion object {
        private const val CUSTOM = "block:"
        fun builtin(source: PromptSource) = PromptSlot(source.name, true, source.priority)
        fun block(block: PromptBlock) = PromptSlot(CUSTOM + block.id, block.enabled, PromptPriority.REQUIRED)
    }
}

/** Stable IDs keep the same order across edits, deletions and import. Hooks stay at their runtime event. */
data class PromptComposition(val slots: List<PromptSlot> = emptyList()) {
    fun json(): JSONObject = JSONObject().put("slots", JSONArray(slots.map(PromptSlot::json)))

    fun normalized(blocks: List<PromptBlock>): PromptComposition {
        val custom = blocks.filter(::supports).associateBy { PromptSlot.block(it).key }
        val existing = slots.distinctBy { it.key }.mapNotNull { slot ->
            val source = slot.source
            when {
                source?.anchor == true -> PromptSlot.builtin(source)
                source != null -> slot
                slot.key in custom -> slot.copy(enabled = custom.getValue(slot.key).enabled)
                else -> null
            }
        }.toMutableList()
        fun insert(slot: PromptSlot, at: PromptSource?) {
            if (existing.any { it.key == slot.key }) return
            val index = existing.indexOfFirst { it.source == at && at != null }
            if (index < 0) existing.add(slot) else existing.add(index, slot)
        }
        PromptSource.entries.forEach { insert(PromptSlot.builtin(it), if (it.anchor) null else PromptSource.HISTORY) }
        custom.values.forEach {
            insert(PromptSlot.block(it), when (it.position) {
                PromptBlockPosition.SYSTEM_TOP -> PromptSource.BASE
                PromptBlockPosition.USER_PREFIX -> PromptSource.INPUT
                PromptBlockPosition.USER_SUFFIX, PromptBlockPosition.POST_HISTORY -> null
                else -> PromptSource.HISTORY
            })
        }
        return PromptComposition(existing)
    }

    fun move(key: String, target: Int): PromptComposition {
        val index = slots.indexOfFirst { it.key == key }
        if (index < 0 || target !in slots.indices || index == target) return this
        return copy(slots = slots.toMutableList().apply { add(target, removeAt(index)) })
    }

    companion object {
        fun supports(block: PromptBlock): Boolean = when (block.position) {
            PromptBlockPosition.SYSTEM_TOP, PromptBlockPosition.SYSTEM_PREFIX, PromptBlockPosition.DEVELOPER,
            PromptBlockPosition.DIALOGUE_PAIR, PromptBlockPosition.USER_PREFIX, PromptBlockPosition.USER_SUFFIX,
            PromptBlockPosition.POST_HISTORY -> true
            else -> false
        }

        fun fromJson(json: JSONObject?): PromptComposition? {
            val array = json?.optJSONArray("slots") ?: return null
            return PromptComposition((0 until minOf(array.length(), PromptTemplateStore.MAX_BLOCKS_PER_TEMPLATE + PromptSource.entries.size))
                .mapNotNull { index ->
                    val slot = array.optJSONObject(index) ?: return@mapNotNull null
                    PromptSlot(
                        key = slot.optString("key"),
                        enabled = slot.optBoolean("enabled", true),
                        priority = PromptPriority.entries.firstOrNull { it.name == slot.optString("priority") }
                            ?: PromptPriority.REQUIRED,
                    )
                })
        }
    }
}

data class ComposedDirective(val slot: PromptSlot, val title: String, val messages: List<JSONObject>, val frozenPrefix: Boolean = false)
