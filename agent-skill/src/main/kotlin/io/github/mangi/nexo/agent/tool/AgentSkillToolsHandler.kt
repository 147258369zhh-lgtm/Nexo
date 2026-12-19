package io.github.mangi.nexo.agent.tool

import android.content.Context
import io.github.mangi.nexo.agent.skill.GitHubSkillInspection
import io.github.mangi.nexo.agent.skill.GitHubSkillRepository
import io.github.mangi.nexo.agent.skill.PublicGitHubSkillSource
import io.github.mangi.nexo.agent.skill.SkillCompatibilityChecker
import io.github.mangi.nexo.agent.skill.SkillDiffEngine
import io.github.mangi.nexo.agent.skill.SkillEvolutionHistoryStore
import io.github.mangi.nexo.agent.skill.SkillIndexService
import io.github.mangi.nexo.agent.skill.SkillLoader
import io.github.mangi.nexo.agent.skill.SkillPackageInstaller
import io.github.mangi.nexo.agent.skill.SkillParser
import io.github.mangi.nexo.agent.skill.SkillResourceReadResult
import io.github.mangi.nexo.agent.skill.SkillResourceReader
import io.github.mangi.nexo.agent.skill.SkillTextPage
import io.github.mangi.nexo.agent.terminal.TerminalExecutionContext
import io.github.mangi.nexo.agent.terminal.TerminalRuntime
import io.github.zhh_lgtm.nexo.kernel.api.SkillEvolutionDraftStatus
import io.github.zhh_lgtm.nexo.run.RunStopSignal
import io.github.zhh_lgtm.nexo.toolpermissions.AgentToolPolicy
import java.io.File
import java.util.concurrent.CancellationException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import org.json.JSONArray
import org.json.JSONObject

/** Skill 查询、历史与本轮可见性。GitHub 的检查和安装共享同一轮状态。 */
class AgentSkillToolsHandler(
    context: Context,
    private val skillIndexService: SkillIndexService?,
    private val skillLoader: SkillLoader?,
    private val skillResourceReader: SkillResourceReader?,
    githubSkillSource: PublicGitHubSkillSource?,
    skillPackageInstaller: SkillPackageInstaller?,
    runAvailableSkillIds: Set<String>,
    pendingSkillConflict: PendingSkillConflictCapability?,
    private val terminalExecutionContext: TerminalExecutionContext,
    private val prepareWorkspace: () -> Unit,
    isClosed: () -> Boolean,
    inspectPlugins: (PublicGitHubSkillSource, GitHubSkillRepository, GitHubSkillInspection, Boolean) -> JSONArray,
) {
    private val runAvailableSkillIds = runAvailableSkillIds
        .mapTo(mutableSetOf(), SkillParser::normalizeSkillLookup)
    private val mutatedSkillIds = ConcurrentHashMap.newKeySet<String>()
    private val skillTreeMutationUncertain = AtomicBoolean(false)
    private val history by lazy { SkillEvolutionHistoryStore(context) }
    private val github = GitHubSkillTools(
        skillIndexService, githubSkillSource, skillPackageInstaller, pendingSkillConflict,
        mutatedSkillIds, skillTreeMutationUncertain, isClosed, inspectPlugins,
    )

    fun close() = github.close()

    fun skillsList(args: JSONObject): String {
        if (skillTreeMutationUncertain.get()) return skillNextTurnRequired("Skill 树")
        val indexService = skillIndexService
            ?: return skillErrorResult("SKILLS_UNAVAILABLE", "技能服务未初始化")
        val query = args.optString("query").trim().lowercase()
        val limit = args.optInt("limit", 50).coerceIn(1, 200)
        val entries = indexService.listInstalledSkills()
            .filter { entry -> SkillCompatibilityChecker.evaluate(entry).available }
            .filter { entry -> isVisibleInCurrentRun(entry.id) }
            .filter { entry ->
                if (query.isBlank()) true
                else listOf(entry.id, entry.name, entry.description, entry.skillFilePath, entry.rootPath)
                    .any { it.lowercase().contains(query) }
            }
            .take(limit)
        val items = JSONArray()
        entries.forEach { entry ->
            val capabilities = JSONArray()
            if (entry.hasScripts) capabilities.put("scripts")
            if (entry.hasReferences) capabilities.put("references")
            if (entry.hasAssets) capabilities.put("assets")
            if (entry.hasEvals) capabilities.put("evals")
            items.put(
                JSONObject()
                    .put("id", entry.id)
                    .put("name", entry.name)
                    .put("description", entry.description)
                    .put("enabled", entry.enabled)
                    .put("source", entry.source)
                    .put("version", entry.provenance?.version ?: entry.declaration.version ?: JSONObject.NULL)
                    .put("priority", entry.declaration.priority)
                    .put("declaredTools", JSONArray(entry.declaration.allowedTools))
                    .put("rootPath", entry.rootPath)
                    .put("skillFilePath", entry.skillFilePath)
                    .put("capabilities", capabilities)
            )
        }
        return JSONObject()
            .put("ok", true)
            .put("query", query)
            .put("count", entries.size)
            .put("items", items)
            .toString()
    }

    fun skillsRead(args: JSONObject): String {
        if (skillTreeMutationUncertain.get()) return skillNextTurnRequired("Skill 树")
        val indexService = skillIndexService
            ?: return skillErrorResult("SKILLS_UNAVAILABLE", "技能服务未初始化")
        val loader = skillLoader
            ?: return skillErrorResult("SKILLS_UNAVAILABLE", "技能加载器未初始化")
        val skillId = args.optString("skillId").trim()
        if (skillId.isBlank()) return skillErrorResult("MISSING_PARAM", "缺少 skillId")
        val maxChars = args.optInt("maxChars", 16_000).coerceIn(512, 64_000)
        val entry = indexService.findInstalledSkill(skillId)
            ?: return skillErrorResult("NOT_FOUND", "未找到 skill：$skillId")
        if (!isVisibleInCurrentRun(entry.id)) return skillNextTurnRequired(entry.id)
        val compat = SkillCompatibilityChecker.evaluate(entry)
        if (!compat.available) return skillErrorResult("INCOMPATIBLE", compat.reason ?: "当前环境不可用")
        val resolved = loader.load(entry, "agent 主动读取 skill")
            ?: return skillErrorResult("READ_FAILED", "读取 SKILL.md 失败：${entry.skillFilePath}")
        val page = try { SkillTextPage.read(resolved.bodyMarkdown, skillTextOffset(args), maxChars) }
            catch (error: IllegalArgumentException) { return skillErrorResult("INVALID_OFFSET", error.message ?: "offset 无效") }
        val references = JSONArray()
        resolved.loadedReferences.forEach { references.put(it) }
        val frontmatter = JSONObject()
        resolved.frontmatter.forEach { (k, v) -> frontmatter.put(k, v) }
        val pendingDraftCount = history.listDrafts(entry.id, SkillEvolutionDraftStatus.PENDING).size
        val immutableVersionCount = history.listVersions(entry.id).size
        return JSONObject()
            .put("ok", true)
            .put("id", entry.id)
            .put("name", entry.name)
            .put("description", entry.description)
            .put("source", entry.source)
            .put("version", entry.provenance?.version ?: entry.declaration.version ?: JSONObject.NULL)
            .put("priority", entry.declaration.priority)
            .put("declaredTools", JSONArray(entry.declaration.allowedTools))
            .put("rootPath", entry.rootPath)
            .put("skillFilePath", entry.skillFilePath)
            .put("scriptsDir", resolved.scriptsDir ?: JSONObject.NULL)
            .put("runtimePreparationTool", "skills_prepare_runtime")
            .put("runtimePreparationRequired", entry.hasScripts || entry.hasAssets)
            .put("assetsDir", resolved.assetsDir ?: JSONObject.NULL)
            .put("references", references)
            .put("frontmatter", frontmatter)
            .put("bodyMarkdown", page.text)
            .put("offset", page.offset).put("next_offset", page.nextOffset ?: JSONObject.NULL)
            .put("offsetUnit", "utf16-code-unit").put("totalChars", page.totalChars).put("truncated", page.truncated)
            .put("pendingEvolutionDraftCount", pendingDraftCount)
            .put("immutableVersionCount", immutableVersionCount)
            .toString()
    }

    /** Read-only inspection of evidence-gated Skill evolution Diff drafts. */
    fun skillsListEvolutionDrafts(args: JSONObject): String {
        if (skillTreeMutationUncertain.get()) return skillNextTurnRequired("Skill 树")
        val skillId = args.optString("skillId").trim().takeIf(String::isNotBlank)
        if (skillId != null && runAvailableSkillIds.isNotEmpty() && !isVisibleInCurrentRun(skillId)) {
            return skillNextTurnRequired(skillId)
        }
        val statusArg = args.optString("status").trim().lowercase()
        val statusFilter = when (statusArg) {
            "", "pending" -> SkillEvolutionDraftStatus.PENDING
            "all" -> null
            else -> SkillEvolutionDraftStatus.fromWireValue(statusArg)
        }
        val limit = args.optInt("limit", 20).coerceIn(1, 100)
        val drafts = history.listDrafts(skillId = skillId, status = statusFilter)
            .filter { runAvailableSkillIds.isEmpty() || isVisibleInCurrentRun(it.skillId) }
            .take(limit)
        val items = JSONArray()
        drafts.forEach { draft ->
            items.put(
                JSONObject()
                    .put("draftId", draft.draftId)
                    .put("skillId", draft.skillId)
                    .put("baseVersion", draft.baseVersion)
                    .put("title", draft.title)
                    .put("status", draft.status.wireValue)
                    .put("triggerKind", draft.evidence.triggerKind.wireValue)
                    .put("evidenceRunId", draft.evidence.runId)
                    .put("errorCodes", JSONArray(draft.evidence.errorCodes))
                    .put("correctionExcerpt", draft.evidence.correctionExcerpt)
                    .put("addedLines", draft.addedLines)
                    .put("removedLines", draft.removedLines)
                    .put("summary", draft.summary)
                    .put("unifiedDiff", SkillDiffEngine.formatUnifiedDiff(draft.hunks))
                    .put("createdAtMs", draft.createdAtMs),
            )
        }
        return JSONObject()
            .put("ok", true)
            .put("count", drafts.size)
            .put("drafts", items)
            .toString()
    }

    /** Read-only inspection of SHA-256 verified immutable Skill versions. */
    fun skillsListVersions(args: JSONObject): String {
        if (skillTreeMutationUncertain.get()) return skillNextTurnRequired("Skill 树")
        val skillId = args.optString("skillId").trim()
        if (skillId.isBlank()) return skillErrorResult("MISSING_PARAM", "缺少 skillId")
        if (runAvailableSkillIds.isNotEmpty() && !isVisibleInCurrentRun(skillId)) {
            return skillNextTurnRequired(skillId)
        }
        val limit = args.optInt("limit", 30).coerceIn(1, 200)
        val versions = history.listVersions(skillId).take(limit)
        val items = JSONArray()
        versions.forEach { version ->
            items.put(
                JSONObject()
                    .put("version", version.version)
                    .put("title", version.title)
                    .put("description", version.description)
                    .put("contentSha256", version.contentSha256)
                    .put("parentVersion", version.parentVersion ?: JSONObject.NULL)
                    .put("triggerKind", version.triggerKind.wireValue)
                    .put("evidenceRunId", version.evidenceRunId ?: JSONObject.NULL)
                    .put("createdAtMs", version.createdAtMs),
            )
        }
        return JSONObject()
            .put("ok", true)
            .put("skillId", skillId)
            .put("count", versions.size)
            .put("versions", items)
            .toString()
    }

    fun skillsReadResource(args: JSONObject): String {
        if (skillTreeMutationUncertain.get()) return skillNextTurnRequired("Skill 树")
        val indexService = skillIndexService
            ?: return skillErrorResult("SKILLS_UNAVAILABLE", "技能服务未初始化")
        val reader = skillResourceReader
            ?: return skillErrorResult("SKILLS_UNAVAILABLE", "Skill 资源读取器未初始化")
        val skillId = args.getString("skillId").trim()
        val relativePath = args.getString("relativePath").trim()
        val maxChars = args.optInt("maxChars", 16_000).coerceIn(512, 64_000)
        val entry = indexService.findInstalledSkill(skillId)
            ?: return skillErrorResult("NOT_FOUND", "未找到已启用 Skill：$skillId")
        if (!isVisibleInCurrentRun(entry.id)) return skillNextTurnRequired(entry.id)
        val compatibility = SkillCompatibilityChecker.evaluate(entry)
        if (!compatibility.available) {
            return skillErrorResult(
                "INCOMPATIBLE",
                compatibility.reason ?: "当前环境不可用",
            )
        }
        return when (val result = reader.readText(entry, relativePath)) {
            is SkillResourceReadResult.Success -> {
                val page = try { SkillTextPage.read(result.text, skillTextOffset(args), maxChars) }
                    catch (error: IllegalArgumentException) { return skillErrorResult("INVALID_OFFSET", error.message ?: "offset 无效") }
                JSONObject()
                    .put("ok", true)
                    .put("skillId", entry.id)
                    .put("relativePath", result.relativePath)
                    .put("text", page.text)
                    .put("truncated", page.truncated)
                    .put("totalChars", page.totalChars)
                    .put("offset", page.offset).put("next_offset", page.nextOffset ?: JSONObject.NULL)
                    .put("offsetUnit", "utf16-code-unit")
                    .toString()
            }
            is SkillResourceReadResult.Failure -> skillErrorResult(
                code = result.error.code.name,
                message = result.error.message,
            )
        }
    }

    fun skillsPrepareRuntime(args: JSONObject): String {
        if (skillTreeMutationUncertain.get()) return skillNextTurnRequired("Skill 树")
        val index = skillIndexService ?: return skillErrorResult("SKILLS_UNAVAILABLE", "技能服务未初始化")
        val skillId = args.optString("skillId").trim()
        if (skillId.isBlank()) return skillErrorResult("MISSING_PARAM", "缺少 skillId")
        val selected = index.findInstalledSkill(skillId) ?: return skillErrorResult("NOT_FOUND", "未找到已启用 Skill")
        if (!isVisibleInCurrentRun(selected.id)) return skillNextTurnRequired(selected.id)
        return try {
            index.withMutationLock {
                val entry = index.listSkillsForManagement(forceRefresh = true)
                    .firstOrNull { it.id == selected.id && it.installed && it.enabled }
                    ?: return@withMutationLock skillErrorResult("NOT_FOUND", "Skill 已移除或停用")
                val compatibility = SkillCompatibilityChecker.evaluate(entry)
                if (!compatibility.available) return@withMutationLock skillErrorResult("INCOMPATIBLE", compatibility.reason ?: "Skill 当前不可用")
                if (entry.declaration.allowedTools.isNotEmpty() && !AgentToolPolicy(
                        entry.declaration.allowedTools
                    ).isAllowed("skills_prepare_runtime")
                ) {
                    return@withMutationLock skillErrorResult("SKILL_TOOL_NOT_ALLOWED", "该 Skill 未声明文件写入或终端权限")
                }
                prepareWorkspace()
                val workspace = File(terminalExecutionContext.userWorkspacePath)
                val linuxWorkspace = if (terminalExecutionContext.linuxHostWorkspacePath == workspace.absolutePath) {
                    terminalExecutionContext.linuxWorkspacePath
                } else {
                    TerminalRuntime.LINUX_INPUTS_PATH
                }
                val result = index.prepareRuntime(entry, workspace, linuxWorkspace)
                JSONObject().put("ok", true).put("skillId", entry.id)
                    .put("androidPath", result.androidPath).put("linuxPath", result.linuxPath)
                    .put("contentSha256", result.contentSha256).put("version", result.version ?: JSONObject.NULL)
                    .put("fileCount", result.files).put("totalBytes", result.bytes)
                    .put("linuxEnvironmentReady", terminalExecutionContext.linuxReady)
                    .put("scriptsExecuted", false).put("dependenciesInstalled", false)
                    .put("note", "仅准备静态文件；执行时使用已授权的终端与解释器，依赖和厂商占位符须另行处理。")
                    .toString()
            }
        } catch (error: Exception) {
            if (error is RunStopSignal || error is CancellationException) throw error
            skillErrorResult("SKILL_RUNTIME_PREPARATION_FAILED", error.message?.take(300) ?: "Skill 运行资源准备失败")
        }
    }

    fun skillsListCurated() = github.skillsListCurated()
    fun skillsInspectGitHub(args: JSONObject) = github.skillsInspectGitHub(args)
    fun skillsInstallFromGitHub(args: JSONObject) = github.skillsInstallFromGitHub(args)

    private fun skillTextOffset(args: JSONObject): Int {
        if (!args.has("offset")) return 0
        val raw = args.opt("offset")
        val value = (raw as? Number)?.toString()?.toLongOrNull()
        require(value != null && value in 0L..Int.MAX_VALUE.toLong()) { "offset 必须是文本范围内的非负整数" }
        return value.toInt()
    }

    private fun isVisibleInCurrentRun(skillId: String): Boolean {
        val normalized = SkillParser.normalizeSkillLookup(skillId)
        return normalized in runAvailableSkillIds && normalized !in mutatedSkillIds
    }
}
