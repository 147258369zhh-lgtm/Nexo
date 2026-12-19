package io.github.mangi.nexo.agent.control

import android.content.Context
import io.github.mangi.nexo.fork.learning.LearningSettingsStore
import io.github.mangi.nexo.fork.learning.LearningStore
import org.json.JSONArray
import org.json.JSONObject

class LearningControlProvider(
    private val learning: (Context) -> LearningStore,
) : NexoControlProvider {
    override val providerId = "learning"

    override fun capabilities(): List<NexoControlRegistration> = buildList {
        registerReadOnly(
            id = "state.learning",
            title = "自学习状态",
            category = "智能",
            summary = "读取自学习开关、候选规则、生效规则和冲突状态",
        ) { context ->
            val snapshot = learning(context).snapshot()
            JSONObject()
                .put("enabled", LearningSettingsStore.isEnabled(context))
                .put("automaticCaptureEnabled", LearningSettingsStore.automaticCaptureEnabled(context))
                .put("automaticPromotionEnabled", LearningSettingsStore.automaticPromotionEnabled(context))
                .put("candidateCount", snapshot.candidates.size)
                .put("ruleCount", snapshot.rules.size)
                .put(
                    "candidates",
                    JSONArray(snapshot.candidates.take(100).map { candidate ->
                        JSONObject()
                            .put("id", candidate.id)
                            .put("kind", candidate.kind.name)
                            .put("title", candidate.title)
                            .put("status", candidate.status.name)
                            .put("confidence", candidate.confidence)
                            .put("conflictCount", candidate.conflicts.size)
                            .put("butlerReview", candidate.reviewSummary)
                    }),
                )
                .put(
                    "rules",
                    JSONArray(snapshot.rules.take(100).map { rule ->
                        JSONObject()
                            .put("id", rule.id)
                            .put("kind", rule.kind.name)
                            .put("title", rule.title)
                            .put("active", rule.active)
                            .put("pinned", rule.pinned)
                            .put("version", rule.currentVersion)
                            .put(
                                "versions",
                                JSONArray(rule.versions.takeLast(20).map { version ->
                                    JSONObject()
                                        .put("id", version.id)
                                        .put("version", version.version)
                                        .put("reason", version.reason)
                                        .put("createdAt", version.createdAt)
                                }),
                            )
                    }),
                )
        }
        add(
            NexoControlRegistration(
                info = NexoControlCapabilityInfo(
                    id = "settings.learning",
                    title = "自学习设置",
                    category = "智能",
                    summary = "启用或停用自学习与自动经验采集",
                    danger = NexoControlDanger.WRITE,
                    parameters = JSONObject()
                        .put("type", "object")
                        .put(
                            "properties",
                            JSONObject()
                                .put("enabled", JSONObject().put("type", "boolean"))
                                .put("automaticCaptureEnabled", JSONObject().put("type", "boolean"))
                                .put("automaticPromotionEnabled", JSONObject().put("type", "boolean")),
                        )
                        .put("additionalProperties", false),
                    canRead = true,
                ),
                read = { context -> learningSettingsJson(context) },
                rollback = { context, before ->
                    if (before.has("enabled")) {
                        LearningSettingsStore.setEnabled(context, before.getBoolean("enabled"))
                    }
                    if (before.has("automaticCaptureEnabled")) {
                        LearningSettingsStore.setAutomaticCaptureEnabled(
                            context,
                            before.getBoolean("automaticCaptureEnabled"),
                        )
                    }
                    if (before.has("automaticPromotionEnabled")) {
                        LearningSettingsStore.setAutomaticPromotionEnabled(
                            context,
                            before.getBoolean("automaticPromotionEnabled"),
                        )
                    }
                    learningSettingsJson(context).put("rolledBack", true)
                },
                execute = { context, parameters ->
                    if (!parameters.has("enabled") && !parameters.has("automaticCaptureEnabled") &&
                        !parameters.has("automaticPromotionEnabled")) {
                        throw NexoControlException("INVALID_PARAMETERS", "至少指定一个自学习开关")
                    }
                    parameters.optBooleanOrNull("enabled")?.let { LearningSettingsStore.setEnabled(context, it) }
                    parameters.optBooleanOrNull("automaticCaptureEnabled")?.let {
                        LearningSettingsStore.setAutomaticCaptureEnabled(context, it)
                    }
                    parameters.optBooleanOrNull("automaticPromotionEnabled")?.let {
                        LearningSettingsStore.setAutomaticPromotionEnabled(context, it)
                    }
                    learningSettingsJson(context)
                },
            ),
        )
        registerLearningMutation(
            id = "learning.candidate.review",
            title = "审核学习候选",
            summary = "由软件管家复核证据、具体性和可执行性；通过的候选才允许进入人工批准",
            danger = NexoControlDanger.WRITE,
        ) { context, candidateId ->
            learning(context).reviewCandidate(candidateId)
        }
        registerLearningMutation(
            id = "learning.candidate.promote",
            title = "晋升学习候选",
            summary = "把已审核的学习候选写入稳定规则；操作可在学习页回滚",
        ) { context, candidateId ->
            learning(context).promote(candidateId)
        }
        registerLearningMutation(
            id = "learning.candidate.reject",
            title = "拒绝学习候选",
            summary = "拒绝候选规则，后续自动学习不会再次直接采用相同候选",
        ) { context, candidateId ->
            learning(context).reject(candidateId)
        }
        add(
            NexoControlRegistration(
                info = NexoControlCapabilityInfo(
                    id = "learning.rule.rollback",
                    title = "回滚学习规则",
                    category = "智能",
                    summary = "把自学习规则恢复到指定历史版本；回滚本身会生成新的版本",
                    danger = NexoControlDanger.CONFIRM,
                    parameters = JSONObject()
                        .put("type", "object")
                        .put(
                            "properties",
                            JSONObject()
                                .put("ruleId", JSONObject().put("type", "string").put("minLength", 1))
                                .put("versionId", JSONObject().put("type", "string").put("minLength", 1)),
                        )
                        .put("required", JSONArray(listOf("ruleId", "versionId")))
                        .put("additionalProperties", false),
                    canRead = false,
                ),
                execute = { context, parameters ->
                    learningMutationResultJson(
                        learning(context).rollback(
                            parameters.getString("ruleId"),
                            parameters.getString("versionId"),
                        ),
                    )
                },
            ),
        )
    }

    private fun learningSettingsJson(context: Context): JSONObject = JSONObject()
        .put("enabled", LearningSettingsStore.isEnabled(context))
        .put("automaticCaptureEnabled", LearningSettingsStore.automaticCaptureEnabled(context))
        .put("automaticPromotionEnabled", LearningSettingsStore.automaticPromotionEnabled(context))

    private fun MutableList<NexoControlRegistration>.registerLearningMutation(
        id: String,
        title: String,
        summary: String,
        danger: NexoControlDanger = NexoControlDanger.CONFIRM,
        execute: suspend (Context, String) -> io.github.mangi.nexo.fork.learning.LearningMutationResult,
    ) {
        add(
            NexoControlRegistration(
                info = NexoControlCapabilityInfo(
                    id = id,
                    title = title,
                    category = "智能",
                    summary = summary,
                    danger = danger,
                    parameters = JSONObject()
                        .put("type", "object")
                        .put(
                            "properties",
                            JSONObject().put("candidateId", JSONObject().put("type", "string").put("minLength", 1)),
                        )
                        .put("required", JSONArray().put("candidateId"))
                        .put("additionalProperties", false),
                    canRead = false,
                ),
                execute = { context, parameters ->
                    learningMutationResultJson(execute(context, parameters.getString("candidateId")))
                },
            ),
        )
    }

    private fun learningMutationResultJson(
        result: io.github.mangi.nexo.fork.learning.LearningMutationResult,
    ): JSONObject = when (result) {
        is io.github.mangi.nexo.fork.learning.LearningMutationResult.Success -> JSONObject()
            .put("candidateCount", result.snapshot.candidates.size)
            .put("ruleCount", result.snapshot.rules.size)
        is io.github.mangi.nexo.fork.learning.LearningMutationResult.Rejected -> throw NexoControlException(
            "LEARNING_MUTATION_REJECTED",
            result.reason,
        )
    }
}
