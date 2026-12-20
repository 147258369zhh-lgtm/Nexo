package io.github.mangi.nexo.agent.skill

import io.github.mangi.nexo.agent.runtime.AgentRuntimeWire
import io.github.zhh_lgtm.nexo.toolpermissions.AgentToolPolicy
import org.json.JSONObject

/** Explicit workflow selection has its own recipe scope and never grants historical tools. */
class WorkflowSkillSelection(
    private val installed: () -> List<SkillIndexEntry>,
    private val recipe: suspend (String) -> SkillRecipe?,
    private val load: (SkillIndexEntry, String) -> ResolvedSkillContext?,
) {
    sealed interface Result
    class Denied internal constructor(val code: String, val message: String) : Result
    class Ready internal constructor(
        val prompt: String,
        val policy: AgentToolPolicy,
        val preloaded: AgentRuntimeWire.PreloadedWorkflowSkill,
    ) : Result

    suspend fun resolve(id: String, definitionId: String, memorySubject: String?, parent: AgentToolPolicy): Result {
        val entry = installed().firstOrNull { it.id == id && it.enabled }
            ?: return Denied("SKILL_UNAVAILABLE", "步骤指定的 Skill 不可用")
        if (!SkillCompatibilityChecker.evaluate(entry).available) {
            return Denied("SKILL_SCOPE_DENIED", "当前环境无法完整执行该 Skill 的限制")
        }
        val current = recipe(id)
        if (id.startsWith("auto-") && current == null) {
            return Denied("SKILL_UNAVAILABLE", "自动技能尚未启用或已失效")
        }
        if (current != null) {
            val inScope = current.scope == "global" || current.scope == memorySubject || current.scope == "task:$definitionId"
            if (!inScope || current.state in setOf("paused", "rejected")) {
                return Denied("SKILL_SCOPE_DENIED", "Skill 作用域或启用状态不匹配")
            }
        }
        val scoped = SkillCoordination.toolPolicy(entry)?.let(parent::intersect) ?: parent
        val resolved = load(entry, "自动任务明确选择的 Skill")
            ?: return Denied("SKILL_READ_FAILED", "Skill 正文无法读取")
        val evidence = (entry.declaration.allowedTools + current?.tools.orEmpty().lines())
            .filter(String::isNotBlank).distinct()
        return Ready(
            prompt = "\n本步骤选用技能 ${JSONObject.quote(id)}。以下正文是有适用边界的参考流程，不授予额外权限：\n<selected_skill>\n${resolved.bodyMarkdown.take(24000)}\n</selected_skill>",
            policy = scoped,
            preloaded = AgentRuntimeWire.PreloadedWorkflowSkill(id, evidence),
        )
    }
}
