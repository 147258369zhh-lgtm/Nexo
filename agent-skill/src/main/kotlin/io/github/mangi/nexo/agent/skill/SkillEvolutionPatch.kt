package io.github.mangi.nexo.agent.skill

import io.github.zhh_lgtm.nexo.memory.MemoryAutomationPolicy
import org.json.JSONArray

/** Builds a content-addressed proposal, not an authorization or a tool call. */
object SkillEvolutionPatch {
    private val idPattern = Regex("auto-[a-f0-9]{24}")
    private val toolPattern = Regex("[A-Za-z0-9_.:-]{1,200}")
    private val envelope = Regex("""(?i)</?(?:selected_skill|skill_instructions)(?:\s[^<>]*)?>|\[/?INST]|<\|[^\r\n]{1,64}\|>""")
    private val generatedSections = listOf("## 适用场景", "## 触发条件", "## 输入与前置条件", "## 执行步骤", "## 输出", "## 成功检查", "## 注意与适用边界")

    fun tools(value: String): Set<String> = value.lineSequence().filter(String::isNotBlank).toSet()

    internal fun validate(value: SkillRecipe, learned: Boolean) {
        require(idPattern.matches(value.id) && value.title.trim().length in 2..80 &&
            value.description.trim().length in 4..600 && value.body.trim().length in 20..24_000) { "Skill 补丁结构无效" }
        require(value.title.none { it == '\r' || it == '\n' }) { "Skill 标题只能有一行" }
        val text = "${value.title}\n${value.description}\n${value.body}"
        require(text.none { (it.isISOControl() && it !in "\t\r\n") || it in '\u202A'..'\u202E' || it in '\u2066'..'\u2069' } &&
            !envelope.containsMatchIn(text) && !MemoryAutomationPolicy.sensitive(text)) { "Skill 包含不安全的控制字符、上下文标记或敏感资料" }
        val declared = tools(value.tools)
        require(declared.all(toolPattern::matches) && (declared.isNotEmpty() == learned)) { "Skill 工具范围与证据不符" }
    }

    /** Automatic publication requires the extractor's complete guidance, not ad hoc edited Markdown. */
    internal fun validateAutomatic(value: SkillRecipe) {
        validate(value, learned = true)
        val headings = value.body.lineSequence().map(String::trim).filter { it in generatedSections }.toList()
        require(headings == generatedSections) { "Skill 缺少完整的步骤、验证或适用边界" }
    }

    fun contentKey(value: SkillRecipe): String = key(value.id, value.scope, value.title, value.description, value.body.trim(),
        JSONArray(tools(value.tools).sorted()).toString())

    internal fun proofKey(value: SkillRecipe): String = key(contentKey(value), value.version.toString(), value.revision)

    private fun key(vararg fields: String) = skillRevision(JSONArray(fields.toList()).toString().toByteArray(Charsets.UTF_8))
}

internal object SkillCanaryPolicy {
    const val SAMPLE_SIZE = 5
    // The caller supplies distinct, version-bound and settled runs in chronological order.
    fun regressed(successes: List<Boolean>): Boolean = successes.take(SAMPLE_SIZE).asSequence()
        .windowed(size = 3).any { streak -> streak.none { it } }
}
