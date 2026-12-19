package io.github.mangi.nexo.fork.meeting

import android.content.Context
import io.github.mangi.nexo.agent.model.ConversationMessage
import java.util.UUID
import org.json.JSONObject
import io.github.mangi.nexo.data.repository.RuntimeLimitsProvider

internal class MeetingHostPlanner(
    private val store: MeetingStore<*>,
    private val creation: MeetingRoomCreation,
    private val calls: MeetingParticipantCalls,
) {
    suspend fun resolveTargets(
        context: Context,
        roomId: String,
        text: String,
        routing: MeetingRoutingDecision,
        host: MeetingParticipantEntity,
        participants: List<MeetingParticipantEntity>,
        maxParticipants: Int,
        history: List<ConversationMessage>,
    ): MeetingPlannedDispatch {
        val enabledParticipants = participants.filter(MeetingParticipantEntity::enabled)
        val byProfile = enabledParticipants.associateBy { it.profileName }
        return when (routing) {
            is MeetingRoutingDecision.Direct -> MeetingPlannedDispatch(listOfNotNull(
                byProfile[routing.participant]?.let {
                    MeetingTarget(it, MeetingMentionRouter.stripLeadingMentions(text))
                },
            ))
            is MeetingRoutingDecision.Parallel -> MeetingPlannedDispatch(routing.participants.mapNotNull { name ->
                byProfile[name]?.let { MeetingTarget(it, MeetingMentionRouter.stripLeadingMentions(text)) }
            })
            is MeetingRoutingDecision.HostDispatch -> {
                val plan = askHostToPlan(
                    context = context,
                    roomId = roomId,
                    host = host,
                    participants = participants,
                    userText = routing.text,
                    maxParticipants = maxParticipants,
                    history = history,
                    minimumParticipants = 0,
                )
                if (plan.solo) return MeetingPlannedDispatch(emptyList(), solo = true)
                if (plan.assignments.isEmpty()) {
                    // A malformed plan is not permission for the host to perform everybody's work.
                    return MeetingPlannedDispatch(emptyList())
                }
                val candidates = (enabledParticipants + plan.recruits.map { recruit -> MeetingParticipantEntity(
                    roomId = roomId, profileName = recruit.profileName, displayName = recruit.displayName,
                    profileSummary = recruit.summary, providerId = recruit.providerId, modelId = recruit.modelId,
                    isHost = false, sortOrder = 0, enabled = true) }).distinctBy { it.profileName }
                val byName = candidates.associateBy { it.profileName }
                val targets = plan.assignments.mapNotNull { assignment ->
                        val name = MeetingMentionRouter.resolveProfile(assignment.participant, byName.keys)
                        byName[name]?.takeUnless { it.isHost || it.profileName == host.profileName }
                            ?.let { MeetingTarget(it, assignment.instruction, assignment.dependsOn) }
                    }
                    .distinctBy { it.participant.profileName }
                    .take(maxParticipants)
                MeetingPlannedDispatch(targets, plan.recruits)
            }
            is MeetingRoutingDecision.UnknownMentions -> MeetingPlannedDispatch(emptyList())
        }
    }

    suspend fun askHostToPlan(
        context: Context,
        roomId: String,
        host: MeetingParticipantEntity,
        participants: List<MeetingParticipantEntity>,
        userText: String,
        maxParticipants: Int,
        history: List<ConversationMessage>,
        minimumParticipants: Int = 1,
    ): MeetingHostPlan {
        val teammates = participants.filter { !it.isHost && it.enabled }
        // One quota snapshot governs the prompt, both attempts, validation and materialization.
        val recruitLimit = RuntimeLimitsProvider.current().meetingMaxDynamicRecruits.coerceIn(0, 8)
        val modelOptions = creation.loadOptions(context).models
        val modelRoster = modelOptions.joinToString("\n") { model ->
            "- provider_id=${model.providerId}; model_id=${model.modelId}; model=${model.modelName}; tools=${model.supportsTools}; vision=${model.supportsVision}; reasoning=${model.supportsReasoning}; context=${model.contextWindow ?: "unknown"}"
        }
        val usedModels = participants.mapNotNull { member -> modelOptions.firstOrNull {
            it.providerId == member.providerId && it.modelId == member.modelId
        } }.toMutableList()
        val roster = teammates.joinToString("\n") { "- ${it.profileName}（${it.displayName}）: ${it.profileSummary}" }
        val prompt = """
            你是受控会议室主持人，负责理解目标、拆解工作、分派任务并汇总结果。
            原始用户请求只交给你。参与者只能看到你写出的具体任务，不能看到完整原始请求。
            ${if (minimumParticipants == 0) "根据任务决定自己独立完成还是招募协作者。简单任务可独立完成；需要独立视角或专业分工时选择 1 至 $maxParticipants 位参与者。" else "本次必须为会议流程招募并安排至少 $minimumParticipants 位非主持成员，不可选择独立完成。"}
            tasks.participant 必须使用名册中的 profile_name（每行开头的标识），不要使用显示名；主持人不能接收任务。
            如果名册缺少关键角色，可创建最多 $recruitLimit 位临时专家。profile_name 只能使用小写字母、数字、下划线或连字符。
            创建临时专家时综合任务、工具/视觉/推理能力与上下文，从可用模型名册选择 provider_id 和 model_id 并填写选型理由。
            优先用户明确选择；在能力满足时选择与现有成员不同的真实模型。同一模型的不同别名不算多模型，候选不足必须如实说明。
            分派说明不能要求参与者向用户反问，也不要复制完整原始问题。
            每份instruction必须写明目标、必要材料、负责文件或输出目录、依赖、验收、工具/时间预算与停止条件；同一文件仅分配一个写入者。交接须返回成果、证据、实际验证、阻塞与未完成事项。
            只输出 JSON：
            ${if (minimumParticipants == 0) "独立完成时输出 {\"mode\":\"solo\",\"create_agents\":[],\"tasks\":[]}；否则输出：" else "输出："}
            {"mode":"delegate","create_agents":[{"profile_name":"visual-expert","display_name":"视觉专家","summary":"负责图像理解","provider_id":"实际可用ID","model_id":"实际可用ID","model_reason":"与任务匹配的理由"}],
             "tasks":[{"participant":"profile-name","instruction":"独立任务说明","depends_on":["前置成员profile-name"]}],"reason":"一句话"}
            depends_on 只包含本计划中必须先完成的成员标识；无依赖时使用空数组。不得循环依赖。前置失败时依赖任务不会执行。

            <roster>
            $roster
            </roster>

            <available_models>
            $modelRoster
            </available_models>

            <user_request>
            ${userText.take(24_000)}
            </user_request>
        """.trimIndent()
        suspend fun recordedPlan(prompt: String): MeetingHostPlan {
            var stage = "request"
            try {
                val completion = calls.completeAsParticipant(context, host, prompt, history,
                    exposeStreams = false, thinkingOnlyStreams = true, phase = MeetingExecutionPhase.PLANNING)
                stage = "persist"
                // Planning has no visible assistant message; its durable receipt owns the result.
                store.appendEvent(context, roomId, null,
                    "planning_result:${completion.runtimeRunId ?: UUID.randomUUID()}",
                    JSONObject().put("profile", host.profileName).put("content", completion.content))
                calls.acknowledgeSavedCompletion(context, completion)
                return parseHostPlan(completion.content, recruitLimit)
            } catch (error: Throwable) {
                error.rethrowMeetingControl()
                if (error !is Exception) throw error
                val failure = hostPlanningRequestFailure(stage, error)
                // Persist only a category and exception type: provider errors may contain secrets or prompts.
                runCatching { store.appendEvent(context, roomId, null, "planning_failed",
                    JSONObject().put("stage", stage).put("code", failure.code)
                        .put("error_type", error.javaClass.simpleName)) }
                    .onFailure { it.rethrowMeetingControl(); error.addSuppressed(it) }
                throw failure
            }
        }
        val eligible = teammates.map { it.profileName }
        val existing = participants.mapTo(hashSetOf()) { it.profileName.lowercase() }
        fun allowedNames(plan: MeetingHostPlan): List<String> = (eligible + plan.createAgents
            .filter { it.profileName !in existing }.map { it.profileName }).distinct()
        fun validationProblem(plan: MeetingHostPlan): String? = when {
            plan.solo && minimumParticipants == 0 -> null
            plan.assignments.isEmpty() -> "主持人未返回包含有效 participant 和 instruction 的非空 tasks JSON。"
            plan.createAgents.any { it.profileName in existing } ->
                "部分分工未指向已启用的非主持参与者，或临时专家名称与已有成员冲突。"
            plan.createAgents.any { draft -> (draft.providerId != null || draft.modelId != null) && modelOptions.none {
                it.providerId == draft.providerId && it.modelId == draft.modelId
            } } -> "临时专家选用了未启用、无连接配置或不在名册中的模型。"
            plan.assignments.any { resolvePlannedProfile(it.participant, allowedNames(plan)) == null } ->
                "部分分工未指向已启用的非主持参与者，或临时专家名称与已有成员冲突。"
            plan.assignments.mapNotNull { resolvePlannedProfile(it.participant, allowedNames(plan)) }.distinct().size != plan.assignments.size ->
                "同一参与者出现了多条分工，请合并为一条，避免任务被忽略。"
            plan.assignments.size > maxParticipants ->
                "分工超过本轮允许的参与者数量 $maxParticipants。"
            !validPlanDependencies(plan.assignments, allowedNames(plan)) ->
                "任务依赖包含未知成员、自依赖或循环依赖。"
            (eligible + plan.createAgents.filter { draft ->
                draft.profileName !in existing && plan.assignments.any {
                    resolvePlannedProfile(it.participant, listOf(draft.profileName)) != null
                }
            }.map { it.profileName }).distinct().size < minimumParticipants ->
                "此用途需要至少 $minimumParticipants 位非主持成员，请在 create_agents 中补足并为新增成员列出 tasks。"
            else -> null
        }
        val first = recordedPlan(prompt)
        val firstProblem = validationProblem(first)
        val plan = if (firstProblem == null) first else {
            // One bounded repair, with the failed validation. Never repeat an executed task.
            recordedPlan(prompt + "\n上次未得到可用分工：$firstProblem" +
                "\n已启用的非主持 profile_name：${eligible.joinToString().ifBlank { "（无，请创建临时专家并向其派发任务）" }}。" +
                "\n请返回有效的分工 JSON${if (minimumParticipants == 0) "，或选择 mode 为 solo 并返回空 tasks" else "，包含非空 tasks"}；不要回答原问题、不要把任务派给主持人。")
        }
        validationProblem(plan)?.let { problem ->
            throw MeetingHostPlanningFailure("invalid_plan",
                "本轮未生成有效分工，没有启动执行。$problem 请检查参与者设置后重试，或直接 @ 已启用的参与者。",
                requestFailed = false)
        }
        return plan.let {
            val referenced = plan.assignments.mapNotNull { resolvePlannedProfile(it.participant, allowedNames(plan)) }.toSet()
            val requestedRecruits = plan.createAgents.filter { it.profileName in referenced && it.profileName !in existing }
                .distinctBy { it.profileName }
            val prospective = teammates.map { it.profileName } + requestedRecruits.map { it.profileName }
            val normalized = plan.assignments.map { assignment ->
                val name = requireNotNull(resolvePlannedProfile(assignment.participant, prospective))
                assignment.copy(participant = name, dependsOn = assignment.dependsOn.map { requireNotNull(resolvePlannedProfile(it, prospective)) })
            }
            val recruits = requestedRecruits.map { draft ->
                    val binding = modelOptions.firstOrNull { it.providerId == draft.providerId && it.modelId == draft.modelId }
                        ?: creation.chooseModel(modelOptions, draft.summary, false, usedModels)
                        ?: throw MeetingHostPlanningFailure("no_usable_model", "没有可用模型，未创建临时参与者。", requestFailed = false)
                    usedModels.add(binding)
                    PlannedMeetingParticipant(draft.profileName, draft.displayName, draft.summary, binding.providerId,
                        binding.modelId, binding.diversityIdentity,
                        draft.modelReason ?: "按已启用连接、任务能力、上下文与不同模型优先选择")
                }
            plan.copy(
                assignments = normalized,
                recruits = recruits,
            )
        }
    }

    private fun hostPlanningRequestFailure(stage: String, error: Throwable): MeetingHostPlanningFailure {
        val detail = generateSequence<Throwable>(error) { it.cause }.take(4)
            .joinToString(" ") { it.message.orEmpty() }.lowercase()
        val (code, guidance) = when {
            stage == "persist" -> "result_save_failed" to "分工结果保存失败，请检查本机存储后重试。"
            Regex("\\b(401|403)\\b|unauthori[sz]ed|authentication|invalid.?api.?key|鉴权|认证失败").containsMatchIn(detail) ->
                "authentication_failed" to "模型鉴权或访问权限未通过，请检查主持人的 API 密钥、模型权限和提供商设置后重试。"
            Regex("\\b429\\b|rate.?limit|quota|额度|配额").containsMatchIn(detail) ->
                "provider_limited" to "模型服务限流或额度不足，请检查提供商额度，或稍后重试。"
            detail.contains("尚未配置") || detail.contains("模型不可用") || detail.contains("模型提供商") ->
                "configuration_failed" to "主持人模型配置不可用，请检查模型提供商及所选模型后重试。"
            else -> "request_failed" to "模型请求或运行失败，请检查主持人的模型提供商、网络连接和模型设置后重试。"
        }
        // Never interpolate provider error text: it can contain credentials, URLs, or request bodies.
        return MeetingHostPlanningFailure(code, "主持人分工失败：$guidance 没有启动参与者执行。", requestFailed = true, cause = error)
    }
}
