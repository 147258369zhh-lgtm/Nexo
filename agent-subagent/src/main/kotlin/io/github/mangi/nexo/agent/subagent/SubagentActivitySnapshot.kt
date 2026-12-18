package io.github.mangi.nexo.agent.subagent

import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.json.JSONObject

@Serializable
data class SubagentStepSnapshot(
    val id: String,
    val kind: String,
    val title: String = "",
    val detail: String = "",
    val status: String = STATUS_RUNNING,
    val toolName: String = "",
) {
    companion object {
        const val KIND_THINKING = "thinking"
        const val KIND_TOOL = "tool"

        const val STATUS_RUNNING = "running"
        const val STATUS_QUEUED = "queued"
        const val STATUS_SUCCESS = "success"
        const val STATUS_FAILED = "failed"
    }
}

/**
 * Subagent 实时与持久化的结构化活动快照。
 *
 * 保存在父级 `subagent` 工具消息的 `command` 字段中，既支持运行中点击实时检视，
 * 也支持会话归档与重启后直接点开回看完整内部过程。
 */
@Serializable
data class SubagentActivitySnapshot(
    val subagentId: String = "",
    val subagentType: String = SubagentProfile.DEFAULT_TYPE,
    val description: String = "",
    val prompt: String = "",
    val model: String = "",
    val provider: String = "",
    val modelSource: String = "",
    val reasoningEffort: String = "",
    val reasoningSource: String = "",
    val toolsSummary: String = "",
    val maxToolCalls: Int? = null,
    val fallbackReason: String? = null,
    val resumed: Boolean = false,
    val status: String = STATUS_RUNNING,
    val currentAction: String = "",
    val steps: List<SubagentStepSnapshot> = emptyList(),
    val output: String = "",
    val error: String? = null,
) {
    val toolStepCount: Int
        get() = steps.count { it.kind == SubagentStepSnapshot.KIND_TOOL }

    fun encode(): String = json.encodeToString(this)

    /** Serialize a bounded projection, not a substring of JSON that the other process cannot parse. */
    fun encodeForWire(): String {
        fun String.limit(max: Int): String {
            val head = take(max)
            return if (head.lastOrNull()?.isHighSurrogate() == true) head.dropLast(1) else head
        }
        val recent = steps.takeLast(24).map { step ->
            step.copy(
                id = step.id.limit(96),
                kind = step.kind.limit(24),
                title = step.title.limit(128),
                detail = step.detail.limit(320),
                status = step.status.limit(24),
                toolName = step.toolName.limit(96),
            )
        }
        var bounded = copy(
            subagentId = subagentId.limit(96),
            subagentType = subagentType.limit(64),
            description = description.limit(160),
            prompt = prompt.limit(2_000),
            model = model.limit(120),
            provider = provider.limit(120),
            modelSource = modelSource.limit(96),
            reasoningEffort = reasoningEffort.limit(32),
            reasoningSource = reasoningSource.limit(64),
            toolsSummary = toolsSummary.limit(360),
            fallbackReason = fallbackReason?.limit(200),
            status = status.limit(32),
            currentAction = currentAction.limit(200),
            steps = recent,
            output = output.limit(3_000),
            error = error?.limit(480),
        )
        var encoded = bounded.encode()
        while (encoded.length > WIRE_CHAR_LIMIT && bounded.steps.isNotEmpty()) {
            bounded = bounded.copy(steps = bounded.steps.drop(maxOf(1, bounded.steps.size / 2)))
            encoded = bounded.encode()
        }
        if (encoded.length <= WIRE_CHAR_LIMIT) return encoded
        encoded = bounded.copy(
            prompt = bounded.prompt.limit(256),
            output = bounded.output.limit(512),
            error = bounded.error?.limit(128),
            description = bounded.description.limit(64),
            currentAction = bounded.currentAction.limit(96),
            fallbackReason = null,
            toolsSummary = "",
        ).encode()
        return if (encoded.length <= WIRE_CHAR_LIMIT) encoded else SubagentActivitySnapshot(
            subagentId = bounded.subagentId,
            subagentType = bounded.subagentType,
            status = bounded.status,
            resumed = bounded.resumed,
            error = bounded.error?.limit(128),
        ).encode()
    }

    companion object {
        const val STATUS_RUNNING = "running"
        const val STATUS_QUEUED = "queued"
        const val STATUS_COMPLETED = "completed"
        const val STATUS_FAILED = "failed"
        const val STATUS_CANCELLED = "cancelled"

        private const val WIRE_CHAR_LIMIT = 15_000

        private val json = Json {
            ignoreUnknownKeys = true
            encodeDefaults = true
        }

        fun decode(raw: String?): SubagentActivitySnapshot? {
            if (raw.isNullOrBlank() || !raw.trimStart().startsWith("{")) return null
            return runCatching { json.decodeFromString<SubagentActivitySnapshot>(raw) }
                .getOrNull()
                ?.takeIf { it.subagentType.isNotBlank() || it.description.isNotBlank() || it.prompt.isNotBlank() }
        }

        fun initialFromArguments(argumentsJson: String): SubagentActivitySnapshot? = runCatching {
            val args = JSONObject(argumentsJson)
            val resumeId = args.optString("resume").trim()
            val rawType = args.optString("subagent_type").trim().lowercase()
            val type = when {
                rawType.isNotEmpty() -> rawType
                resumeId.isNotEmpty() -> "subagent"
                else -> SubagentProfile.DEFAULT_TYPE
            }
            val description = args.optString("description").trim()
                .replace(Regex("\\s+"), " ")
                .take(80)
            val prompt = args.optString("prompt").trim().take(4_000)
            SubagentActivitySnapshot(
                subagentId = resumeId,
                subagentType = type,
                description = description,
                prompt = prompt,
                resumed = resumeId.isNotEmpty(),
                status = STATUS_RUNNING,
                currentAction = "正在启动…",
            )
        }.getOrNull()
    }
}
