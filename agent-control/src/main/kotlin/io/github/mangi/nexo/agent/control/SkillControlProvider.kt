package io.github.mangi.nexo.agent.control

import android.content.Context
import io.github.mangi.nexo.agent.skill.SkillIndexService
import org.json.JSONArray
import org.json.JSONObject

class SkillControlProvider(
    private val index: (Context) -> SkillIndexService,
) : NexoControlProvider {
    override val providerId = "installed_skills"

    override fun capabilities(): List<NexoControlRegistration> = buildList {
        registerReadOnly(
            id = "state.skills",
            title = "Skill 目录",
            category = "智能",
            summary = "读取已安装 Skill、启用状态、来源、能力目录和兼容信息",
        ) { context ->
            val entries = index(context)
                .listSkillsForManagement(forceRefresh = true)
                .filter { it.installed }
            JSONObject().put(
                "skills",
                JSONArray(entries.map { entry ->
                    JSONObject()
                        .put("id", entry.id)
                        .put("name", entry.name)
                        .put("description", entry.description)
                        .put("enabled", entry.enabled)
                        .put("source", entry.source)
                        .put("hasScripts", entry.hasScripts)
                        .put("hasReferences", entry.hasReferences)
                        .put("hasAssets", entry.hasAssets)
                        .put("hasEvals", entry.hasEvals)
                        .put("compatibility", entry.compatibility ?: JSONObject.NULL)
                }),
            )
        }
        add(
            NexoControlRegistration(
                info = NexoControlCapabilityInfo(
                    id = "settings.skill.enabled",
                    title = "启用或停用 Skill",
                    category = "智能",
                    summary = "切换已安装 Skill 是否可被 Agent 发现和加载",
                    danger = NexoControlDanger.WRITE,
                    parameters = JSONObject()
                        .put("type", "object")
                        .put(
                            "properties",
                            JSONObject()
                                .put("skillId", JSONObject().put("type", "string").put("minLength", 1))
                                .put("enabled", JSONObject().put("type", "boolean")),
                        )
                        .put("required", JSONArray(listOf("skillId", "enabled")))
                        .put("additionalProperties", false),
                    canRead = false,
                ),
                snapshot = { context, parameters ->
                    val skillId = parameters.optString("skillId")
                    val entry = index(context)
                        .listSkillsForManagement(forceRefresh = true)
                        .firstOrNull { it.installed && it.id == skillId }
                        ?: throw NexoControlException("SKILL_NOT_FOUND", "Skill 未安装或不存在")
                    JSONObject().put("skillId", entry.id).put("enabled", entry.enabled)
                },
                rollback = { context, before ->
                    val skillId = before.getString("skillId")
                    val enabled = before.getBoolean("enabled")
                    val entry = index(context).setSkillEnabled(skillId, enabled)
                    JSONObject().put("skillId", entry.id).put("enabled", entry.enabled).put("rolledBack", true)
                },
                execute = { context, parameters ->
                    val skillId = parameters.getString("skillId")
                    val enabled = parameters.getBoolean("enabled")
                    val entry = index(context).setSkillEnabled(skillId, enabled)
                    JSONObject().put("skillId", entry.id).put("enabled", entry.enabled)
                },
            ),
        )
        add(
            NexoControlRegistration(
                info = NexoControlCapabilityInfo(
                    id = "skill.read_document",
                    title = "读取 Skill 正文",
                    category = "智能",
                    summary = "读取已安装 Skill 的名称、正文和修订标识，供软件管家编辑前核对",
                    danger = NexoControlDanger.SAFE,
                    parameters = JSONObject().put("type", "object")
                        .put("properties", JSONObject().put("skillId", JSONObject().put("type", "string").put("minLength", 1).put("maxLength", 256)))
                        .put("required", JSONArray().put("skillId")).put("additionalProperties", false),
                    canRead = false,
                ),
                execute = { context, parameters ->
                    val skillId = parameters.getString("skillId")
                    val document = index(context).readForEdit(skillId)
                    JSONObject().put("skillId", skillId).put("name", document.name)
                        .put("body", document.body).put("revision", document.revision)
                },
            ),
        )
        add(
            NexoControlRegistration(
                info = NexoControlCapabilityInfo(
                    id = "settings.skill.document",
                    title = "编辑 Skill 名称与正文",
                    category = "智能",
                    summary = "保存已安装 Skill 的显示名称和正文，保留其他元数据和资源；修改前必须读取当前修订",
                    danger = NexoControlDanger.WRITE,
                    parameters = JSONObject().put("type", "object").put("properties", JSONObject()
                        .put("skillId", JSONObject().put("type", "string").put("minLength", 1).put("maxLength", 256))
                        .put("name", JSONObject().put("type", "string").put("minLength", 1).put("maxLength", 100))
                        .put("body", JSONObject().put("type", "string").put("maxLength", 524288))
                        .put("revision", JSONObject().put("type", "string").put("minLength", 64).put("maxLength", 64)))
                        .put("required", JSONArray(listOf("skillId", "name", "body", "revision")))
                        .put("additionalProperties", false),
                    canRead = false,
                ),
                execute = { context, parameters ->
                    val skillId = parameters.getString("skillId")
                    val service = index(context)
                    service.saveEdit(skillId, parameters.getString("name"), parameters.getString("body"), parameters.getString("revision"))
                    val saved = service.readForEdit(skillId)
                    JSONObject().put("skillId", skillId).put("name", saved.name).put("revision", saved.revision)
                },
            ),
        )
        add(
            NexoControlRegistration(
                info = NexoControlCapabilityInfo(
                    id = "skill.delete",
                    title = "删除 Skill",
                    category = "智能",
                    summary = "删除已安装 Skill 及其本地文件；内置 Skill 会恢复为卸载状态，不删除内置资产",
                    danger = NexoControlDanger.CONFIRM,
                    parameters = JSONObject()
                        .put("type", "object")
                        .put(
                            "properties",
                            JSONObject().put("skillId", JSONObject().put("type", "string").put("minLength", 1)),
                        )
                        .put("required", JSONArray().put("skillId"))
                        .put("additionalProperties", false),
                    canRead = false,
                ),
                execute = { context, parameters ->
                    val skillId = parameters.getString("skillId")
                    if (!index(context).deleteSkill(skillId)) {
                        throw NexoControlException("SKILL_NOT_FOUND", "Skill 不存在或无法安全删除")
                    }
                    JSONObject().put("skillId", skillId).put("deleted", true)
                },
            ),
        )
    }
}
