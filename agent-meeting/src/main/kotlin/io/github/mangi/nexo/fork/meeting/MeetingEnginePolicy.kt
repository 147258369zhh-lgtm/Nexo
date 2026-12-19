package io.github.mangi.nexo.fork.meeting

import io.github.mangi.nexo.agent.model.AgentFileReferenceKind
import io.github.mangi.nexo.agent.model.ModelConfig
import io.github.mangi.nexo.agent.subagent.SubagentPermissionCatalog
import io.github.mangi.nexo.agent.subagent.SubagentProfile
import io.github.mangi.nexo.data.repository.ConversationAttachments
import io.github.zhh_lgtm.nexo.toolpermissions.AgentToolPolicy
import org.json.JSONObject

enum class MeetingExecutionPhase { PLANNING, WORK, SUMMARY, FACILITATION, INTERVIEW }

data class MeetingVerificationVerdict(
    val status: String,
    val evidence: List<String>,
    val issues: List<String>,
)

object MeetingEnginePolicy {
    /**
     * Safe read-only, search, inspection, and clarification tools granted to the Host
     * during PLANNING, SUMMARY, and FACILITATION phases whenever the Host model supports tools.
     */
    val HOST_SAFE_READ_ONLY_TOOLS: List<String> = listOf(
        "fetch_url",
        "glob_files",
        "grep_files",
        "hosted_web_search",
        "list_directory",
        "memory_get",
        "read_file",
        "request_user_input",
        "web_search",
    )

    private val REVIEWER_PROFILE_NAMES = setOf("reviewer", "fact-check", "qa", "auditor", "verifier")
    private val REVIEWER_KEYWORDS = listOf("reviewer", "fact-check", "fact_check", "verify", "audit", "qa", "审查", "验证", "核验", "审校", "质检", "测试")

    private val BUILDER_PROFILE_NAMES = setOf("coder", "document-maker", "writer", "data-analyst", "device-diagnostics")
    private val BUILDER_KEYWORDS = listOf("coder", "dev", "engineer", "builder", "implement", "document-maker", "writer", "data-analyst", "编码", "开发", "实施", "工程", "文档制作", "写作", "数据分析")

    private val WRITER_PROFILE_NAMES = setOf("writer", "document-maker")
    private val WRITER_KEYWORDS = listOf("writer", "author", "document-maker", "写作", "作者", "撰稿", "文档制作")

    private val EDITOR_PROFILE_NAMES = setOf("editor", "plan")
    private val EDITOR_KEYWORDS = listOf("editor", "edit", "structure", "编辑", "润色", "结构")

    private val DIAGNOSTICS_PROFILE_NAMES = setOf("device-diagnostics", "coder", "explore", "data-analyst")
    private val DIAGNOSTICS_KEYWORDS = listOf("device-diagnostics", "diagnostic", "debug", "coder", "explore", "诊断", "排查", "排障", "复现", "编码")

    private fun extractFirstJsonObject(raw: String): JSONObject? {
        val trimmed = raw.trim()
        val unfenced = trimmed.removePrefix("```json").removePrefix("```").removeSuffix("```").trim()
        runCatching { JSONObject(unfenced) }.getOrNull()?.let { return it }
        val bounded = trimmed.take(96_000)
        var start = -1
        var depth = 0
        var quoted = false
        var escaped = false
        bounded.forEachIndexed { index, ch ->
            if (depth == 0) {
                if (ch == '{') { start = index; depth = 1; quoted = false; escaped = false }
            } else if (quoted) {
                if (escaped) escaped = false
                else when (ch) { '\\' -> escaped = true; '"' -> quoted = false }
            } else when (ch) {
                '"' -> quoted = true
                '{' -> depth++
                '}' -> {
                    depth--
                    if (depth == 0) {
                        val candidate = runCatching { JSONObject(bounded.substring(start, index + 1)) }.getOrNull()
                        if (candidate != null && candidate.has("status")) return candidate
                    }
                }
            }
        }
        return null
    }

    fun parseVerificationVerdict(content: String): MeetingVerificationVerdict? {
        val obj = extractFirstJsonObject(content) ?: return null
        val status = obj.optString("status").trim().lowercase()
        if (status !in setOf("pass", "fail", "blocked")) return null
        fun stringList(key: String): List<String> {
            val arr = obj.optJSONArray(key) ?: return emptyList()
            return (0 until arr.length()).mapNotNull { idx ->
                arr.optString(idx)?.trim()?.takeIf(String::isNotBlank)
            }
        }
        return MeetingVerificationVerdict(
            status = status,
            evidence = stringList("evidence"),
            issues = stringList("issues"),
        )
    }

    fun verificationPassed(content: String): Boolean {
        val verdict = parseVerificationVerdict(content) ?: return false
        return verdict.status == "pass" && verdict.evidence.isNotEmpty()
    }

    fun verificationReportsFailure(content: String): Boolean =
        parseVerificationVerdict(content)?.status == "fail"

    private fun participantText(p: MeetingParticipantEntity): String =
        "${p.profileName} ${p.displayName} ${p.profileSummary}".lowercase()

    private fun reviewerScore(p: MeetingParticipantEntity, templateId: String): Int {
        val name = p.profileName.trim().lowercase()
        val text = participantText(p)
        var score = 0
        if (templateId == "M07") {
            if (name == "fact-check") score += 40
            if (name == "reviewer" || name == "research") score += 25
        } else {
            if (name == "reviewer") score += 40
            if (name == "fact-check") score += 32
        }
        if (name in REVIEWER_PROFILE_NAMES) score += 20
        if (REVIEWER_KEYWORDS.any { it in text }) score += 10
        return score
    }

    private fun primaryBuilderScore(p: MeetingParticipantEntity, templateId: String): Int {
        val name = p.profileName.trim().lowercase()
        val text = participantText(p)
        var score = 0
        when (templateId) {
            "M07" -> {
                if (name in WRITER_PROFILE_NAMES) score += 40
                if (WRITER_KEYWORDS.any { it in text }) score += 15
            }
            "M06" -> {
                if (name in DIAGNOSTICS_PROFILE_NAMES) score += 35
                if (DIAGNOSTICS_KEYWORDS.any { it in text }) score += 15
            }
            else -> {
                if (name == "coder") score += 45
                else if (name in BUILDER_PROFILE_NAMES) score += 35
                if (BUILDER_KEYWORDS.any { it in text }) score += 12
            }
        }
        // Penalize pure reviewers from taking the primary author/builder slot when other members exist.
        if (reviewerScore(p, templateId) > 0 && score == 0) score -= 20
        return score
    }

    private fun secondaryEditorScore(p: MeetingParticipantEntity, templateId: String): Int {
        if (templateId != "M07") return 0
        val name = p.profileName.trim().lowercase()
        val text = participantText(p)
        var score = 0
        if (name in EDITOR_PROFILE_NAMES) score += 35
        if (EDITOR_KEYWORDS.any { it in text }) score += 15
        if (reviewerScore(p, templateId) > 0 && score == 0) score -= 10
        return score
    }

    /**
     * Deterministically assigns role-matched participants to workflow slots, falling back to
     * [MeetingParticipantEntity.sortOrder] when profiles are generic.
     */
    fun assignStageActors(
        templateId: String,
        stage: MeetingWorkflowStage,
        host: MeetingParticipantEntity,
        members: List<MeetingParticipantEntity>,
    ): List<MeetingParticipantEntity> {
        val ordered = members.sortedBy { it.sortOrder }
        if (ordered.isEmpty()) return if (stage.actors == MeetingStageActors.HOST) listOf(host) else emptyList()
        if (templateId == "M08") {
            // Debate explicitly binds member #1 to affirmative/blue and #2 to negative/red.
            return when (stage.actors) {
                MeetingStageActors.HOST -> listOf(host)
                MeetingStageActors.MEMBERS -> ordered
                MeetingStageActors.FIRST -> ordered.take(1)
                MeetingStageActors.SECOND -> ordered.drop(1).take(1)
                MeetingStageActors.REVIEWERS -> ordered.drop(1)
            }
        }
        val primary = ordered.maxWithOrNull(
            compareBy<MeetingParticipantEntity> { primaryBuilderScore(it, templateId) }
                .thenBy { -it.sortOrder },
        ) ?: ordered.first()
        val remaining = ordered.filterNot { it.profileName == primary.profileName }
        return when (stage.actors) {
            MeetingStageActors.HOST -> listOf(host)
            MeetingStageActors.MEMBERS -> ordered
            MeetingStageActors.FIRST -> listOf(primary)
            MeetingStageActors.SECOND -> {
                val chosen = remaining.maxWithOrNull(
                    compareBy<MeetingParticipantEntity> { secondaryEditorScore(it, templateId) }
                        .thenBy { -it.sortOrder },
                )
                listOfNotNull(chosen)
            }
            MeetingStageActors.REVIEWERS -> {
                if (templateId == "M11") {
                    listOfNotNull(selectM11Acceptor(ordered))
                } else {
                    remaining.sortedWith(
                        compareByDescending<MeetingParticipantEntity> { reviewerScore(it, templateId) }
                            .thenBy { it.sortOrder },
                    )
                }
            }
        }
    }

    fun selectM11Acceptor(members: List<MeetingParticipantEntity>): MeetingParticipantEntity? {
        val ordered = members.sortedBy { it.sortOrder }
        if (ordered.isEmpty()) return null
        val scored = ordered.map { it to reviewerScore(it, "M11") }
        val maxScore = scored.maxOf { it.second }
        return if (maxScore > 0) {
            scored.filter { it.second == maxScore }.minByOrNull { it.first.sortOrder }?.first
        } else {
            ordered.last()
        }
    }

    fun selectM11Executors(members: List<MeetingParticipantEntity>): List<MeetingParticipantEntity> {
        val ordered = members.sortedBy { it.sortOrder }
        val acceptor = selectM11Acceptor(ordered) ?: return ordered
        return ordered.filterNot { it.profileName == acceptor.profileName }
    }

    data class PhaseToolResolution(
        val config: ModelConfig,
        val toolPolicy: AgentToolPolicy,
    )

    fun runtimeAllowedTools(profile: SubagentProfile): List<String> =
        if (profile.explicitTools?.contains("*") == true) {
            listOf("*")
        } else {
            buildSet {
                addAll(SubagentPermissionCatalog.defaultTools(profile))
                if (profile.isToolAllowed("mcp_")) add("mcp_*")
            }.sorted()
        }

    fun resolvePhaseTools(
        phase: MeetingExecutionPhase,
        participantConfig: ModelConfig,
        runtimeProfile: SubagentProfile,
        attachments: ConversationAttachments,
        boundaryPolicy: AgentToolPolicy,
    ): PhaseToolResolution {
        val hostSupportsTools = participantConfig.supportsTools
        val config = when (phase) {
            MeetingExecutionPhase.WORK -> participantConfig
            MeetingExecutionPhase.INTERVIEW -> participantConfig.copy(
                supportsTools = hostSupportsTools,
                terminalTools = false,
                browserTools = false,
                deviceDirectTools = false,
                deviceSensitiveReadTools = false,
                deviceSensitiveActionTools = false,
                subagentTools = false,
                hostedWebSearchEnabled = false,
                extraBodyJson = "",
                customBody = emptyList(),
            )
            MeetingExecutionPhase.PLANNING,
            MeetingExecutionPhase.SUMMARY,
            MeetingExecutionPhase.FACILITATION,
            -> participantConfig.copy(
                supportsTools = hostSupportsTools,
                terminalTools = false,
                browserTools = false,
                deviceDirectTools = false,
                deviceSensitiveReadTools = false,
                deviceSensitiveActionTools = false,
                subagentTools = false,
                hostedWebSearchEnabled = hostSupportsTools && participantConfig.hostedWebSearchEnabled,
                extraBodyJson = "",
                customBody = emptyList(),
            )
        }

        val workerAllowedTools = runtimeAllowedTools(runtimeProfile).toMutableSet().apply {
            if ("*" !in this) {
                if (attachments.files.any { it.reference.kind == AgentFileReferenceKind.File }) {
                    add("read_file")
                    add("stat_file")
                }
                if (attachments.files.any { it.reference.kind == AgentFileReferenceKind.Directory }) {
                    add("list_directory")
                    add("glob_files")
                }
                if (participantConfig.hostedWebSearchEnabled && "web_search" in this) {
                    add("hosted_web_search")
                }
            }
        }.sorted()

        val allowedTools = when (phase) {
            MeetingExecutionPhase.WORK -> workerAllowedTools
            MeetingExecutionPhase.INTERVIEW -> if (hostSupportsTools) listOf("request_user_input") else emptyList()
            MeetingExecutionPhase.PLANNING,
            MeetingExecutionPhase.SUMMARY,
            MeetingExecutionPhase.FACILITATION,
            -> if (hostSupportsTools) {
                HOST_SAFE_READ_ONLY_TOOLS.filterNot { it in runtimeProfile.disallowedTools }
            } else {
                emptyList()
            }
        }

        val forbidden = if (phase == MeetingExecutionPhase.WORK) {
            SubagentProfile.FORBIDDEN_TOOLS
        } else {
            SubagentProfile.FORBIDDEN_TOOLS - "request_user_input"
        }

        val toolPolicy = AgentToolPolicy(
            allowedTools = allowedTools,
            disallowedTools = (runtimeProfile.disallowedTools + forbidden).sorted(),
        ).intersect(boundaryPolicy)

        return PhaseToolResolution(config = config, toolPolicy = toolPolicy)
    }

    /** Formats a concise, actionable, secret-safe diagnostic for workflow stage failures. */
    fun formatStageError(stageTitle: String, error: Throwable): String {
        val chainMessages = generateSequence<Throwable>(error) { it.cause }.take(4)
            .mapNotNull { it.message?.trim()?.takeIf(String::isNotBlank) }
            .toList()
        val combinedLower = chainMessages.joinToString(" ").lowercase()
        val reason = when {
            combinedLower.contains("empty_stage_output") -> "模型未返回有效文本内容"
            Regex("\\b(401|403)\\b|unauthori[sz]ed|forbidden|invalid.?api.?key|authentication|鉴权|认证失败").containsMatchIn(combinedLower) ->
                "模型鉴权或权限失败（HTTP 401/403），请检查 API 密钥与权限"
            Regex("\\b429\\b|rate.?limit|quota|too many requests|限流|额度|配额").containsMatchIn(combinedLower) ->
                "模型触发限流或额度不足（HTTP 429），请稍后重试"
            Regex("timeout|timed out|sockettimeout|超时").containsMatchIn(combinedLower) ->
                "请求响应超时，请稍后重试或适当调大超时时间"
            Regex("\\b50[0234]\\b|overloaded|bad gateway|service unavailable|server error").containsMatchIn(combinedLower) ->
                "模型服务端暂时不可用（5xx），请稍后重试"
            Regex("unknownhost|connectexception|network|socket|eofexception|ssl|unable to resolve|网络").containsMatchIn(combinedLower) ->
                "网络连接异常，请检查网络或提供商地址"
            Regex("context.?length|maximum context|too many tokens|token limit|上下文").containsMatchIn(combinedLower) ->
                "输入超出模型上下文长度限制"
            combinedLower.contains("尚未配置") || combinedLower.contains("模型不可用") || combinedLower.contains("模型提供商") ->
                "模型配置不可用，请检查提供商与模型设置"
            else -> sanitizeDiagnostic(chainMessages.firstOrNull()) ?: error.javaClass.simpleName
        }
        return "${stageTitle}未完成：$reason；其他已提交成果保留。"
    }

    private fun sanitizeDiagnostic(raw: String?): String? {
        if (raw.isNullOrBlank()) return null
        val cleaned = raw
            .replace(Regex("(?i)bearer\\s+[a-z0-9._\\-+/=]+"), "Bearer [redacted]")
            .replace(Regex("\\bsk-[a-zA-Z0-9_\\-]{8,}"), "[redacted]")
            .replace(Regex("https?://\\S+"), "[url]")
            .replace(Regex("(?i)request_body=\\S+"), "")
            .lineSequence().firstOrNull()?.trim().orEmpty()
        return cleaned.take(120).takeIf { it.isNotBlank() }
    }
}
