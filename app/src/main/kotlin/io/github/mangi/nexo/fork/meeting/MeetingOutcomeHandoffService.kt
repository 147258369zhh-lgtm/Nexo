package io.github.mangi.nexo.fork.meeting

import android.content.Context
import io.github.mangi.nexo.agent.artifact.NexoArtifactBus
import io.github.mangi.nexo.agent.terminal.TerminalPrivateStorage
import io.github.mangi.nexo.fork.tasks.AgentScheduleKind
import io.github.mangi.nexo.fork.tasks.AgentScheduleRule
import io.github.mangi.nexo.fork.tasks.AgentTaskDatabase
import io.github.mangi.nexo.fork.tasks.AgentTaskRunKind
import io.github.mangi.nexo.fork.tasks.AgentTaskWorkScheduler
import io.github.mangi.nexo.fork.tasks.AutomationRepository
import io.github.mangi.nexo.fork.tasks.AutomationSpec
import io.github.mangi.nexo.fork.tasks.MeetingTaskHandoff
import io.github.mangi.nexo.fork.tasks.MeetingTaskSource
import io.github.mangi.nexo.fork.tasks.WorkflowStep
import io.github.zhh_lgtm.nexo.kernel.api.ArtifactBus
import io.github.zhh_lgtm.nexo.kernel.api.ArtifactHandle
import io.github.zhh_lgtm.nexo.kernel.api.ArtifactHandleIds
import io.github.zhh_lgtm.nexo.kernel.api.ArtifactHandleKind
import io.github.zhh_lgtm.nexo.kernel.api.ArtifactInspectionMethod
import io.github.zhh_lgtm.nexo.kernel.api.MeetingHandoffTarget
import io.github.zhh_lgtm.nexo.kernel.api.MeetingOutcomeHandoffRequest
import io.github.zhh_lgtm.nexo.kernel.api.MeetingOutcomeHandoffResult
import java.io.File
import java.time.ZoneId
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

/**
 * One-tap Meeting Room outcome handoff service:
 * 1. **Scheduled Task** (`MeetingHandoffTarget.SCHEDULED_TASK`): persists an [AutomationSpec]
 *    linked via `memorySubject = "meeting:<roomId>"`, refreshes [AgentTaskWorkScheduler], and
 *    journals `meeting_handoff_task`.
 * 2. **`/workspace` Deliverable** (`MeetingHandoffTarget.WORKSPACE_DELIVERABLE`): writes a Markdown
 *    deliverable inside `/workspace` with strict canonical path-traversal enforcement, registers
 *    a verified handle on [ArtifactBus], and journals `meeting_handoff_workspace`.
 */
internal class MeetingOutcomeHandoffService(
    private val context: Context,
    private val artifactBus: ArtifactBus = NexoArtifactBus.shared,
    private val workspaceRootProvider: () -> File = {
        TerminalPrivateStorage.workspace(context.applicationContext.filesDir)
    },
    private val scheduleRefresher: suspend (Context) -> Unit = { ctx ->
        runCatching { AgentTaskWorkScheduler.refreshNextDeadline(ctx) }
    },
    private val clock: () -> Long = System::currentTimeMillis,
) {
    private val appContext = context.applicationContext

    suspend fun handoff(request: MeetingOutcomeHandoffRequest): MeetingOutcomeHandoffResult = when (request.target) {
        MeetingHandoffTarget.SCHEDULED_TASK -> handoffToScheduledTask(request)
        MeetingHandoffTarget.WORKSPACE_DELIVERABLE -> handoffToWorkspaceDeliverable(request)
    }

    suspend fun handoffToScheduledTask(
        request: MeetingOutcomeHandoffRequest,
    ): MeetingOutcomeHandoffResult = withContext(Dispatchers.IO) {
        val meetingDao = MeetingDatabase.get(appContext).meetingDao()
        val room = requireNotNull(meetingDao.room(request.roomId)) { "MEETING_NOT_FOUND" }
        val now = clock()
        val steps = parseSteps(request.deterministicStepsJson)
        val handoff = MeetingTaskHandoff(MeetingTaskSource(room.id, request.sourceMessageIds), room.title, request.summaryMarkdown)
        val spec = AutomationSpec(
            steps = steps,
            memorySubject = handoff.memorySubject,
            meetingSource = handoff.source,
        )
        val intervalMinutes = request.scheduleIntervalMinutes
        val onceAtMs = request.scheduleOnceAtMs
        val schedule = when {
            intervalMinutes != null -> AgentScheduleRule(
                kind = AgentScheduleKind.INTERVAL,
                startAt = now,
                intervalMinutes = intervalMinutes,
                timeZoneId = ZoneId.systemDefault().id,
            )
            onceAtMs != null -> AgentScheduleRule(
                kind = AgentScheduleKind.ONCE,
                startAt = onceAtMs,
                timeZoneId = ZoneId.systemDefault().id,
            )
            else -> null
        }
        val taskId = AutomationRepository(AgentTaskDatabase.get(appContext)).save(
            existing = null,
            title = request.title.trim().take(100),
            prompt = handoff.taskPrompt(),
            spec = spec,
            trigger = null,
            schedule = schedule,
            kind = AgentTaskRunKind.CHAT,
            target = "default",
        )
        scheduleRefresher(appContext)
        MeetingRepository.appendEvent(
            context = appContext,
            roomId = room.id,
            taskId = null,
            type = EVENT_HANDOFF_TASK,
            payload = JSONObject()
                .put("taskDefinitionId", taskId)
                .put("title", request.title.trim())
                .put("memorySubject", "meeting:${room.id}")
                .put("sourceMessageIds", JSONArray(request.sourceMessageIds)),
            now = now,
        )
        MeetingOutcomeHandoffResult(
            target = MeetingHandoffTarget.SCHEDULED_TASK,
            roomId = room.id,
            taskDefinitionId = taskId,
            createdAtMs = now,
        )
    }

    suspend fun handoffToWorkspaceDeliverable(
        request: MeetingOutcomeHandoffRequest,
    ): MeetingOutcomeHandoffResult = withContext(Dispatchers.IO) {
        val meetingDao = MeetingDatabase.get(appContext).meetingDao()
        val room = requireNotNull(meetingDao.room(request.roomId)) { "MEETING_NOT_FOUND" }
        val now = clock()
        val workspaceRoot = workspaceRootProvider().apply { mkdirs() }.canonicalFile
        val relativePath = normalizeAndValidateRelativePath(
            raw = request.relativeWorkspacePath,
            fallbackBaseName = "meetings/${sanitizeFileSegment(room.id)}-${now}.md",
        )
        val targetFile = File(workspaceRoot, relativePath)
        val canonicalTarget = targetFile.canonicalFile
        val rootPath = workspaceRoot.toPath()
        val targetPath = canonicalTarget.toPath()
        require(targetPath.startsWith(rootPath) && targetPath != rootPath) {
            "PATH_TRAVERSAL_REJECTED: deliverable path escapes workspace root"
        }

        val markdown = buildString {
            append("# ").append(request.title.trim()).append("\n\n")
            append("- Meeting Room: ").append(room.title).append(" (`").append(room.id).append("`)\n")
            append("- Generated At: ").append(now).append("\n\n")
            append(request.summaryMarkdown.trim()).append('\n')
        }
        canonicalTarget.parentFile?.mkdirs()
        val tmpFile = File(canonicalTarget.parentFile, ".${canonicalTarget.name}.${UUID.randomUUID()}.tmp")
        try {
            tmpFile.writeText(markdown, Charsets.UTF_8)
            if (canonicalTarget.exists() && !canonicalTarget.delete()) {
                canonicalTarget.writeText(markdown, Charsets.UTF_8)
                tmpFile.delete()
            } else if (!tmpFile.renameTo(canonicalTarget)) {
                canonicalTarget.writeText(markdown, Charsets.UTF_8)
                tmpFile.delete()
            }
        } catch (failure: Throwable) {
            tmpFile.delete()
            throw failure
        }

        val handleId = ArtifactHandleIds.format(
            ArtifactHandleKind.WORKSPACE_FILE,
            "meeting-${room.id}-${UUID.randomUUID().toString().take(8)}",
        )
        val guestPath = "/workspace/$relativePath"
        val handle = artifactBus.register(
            ArtifactHandle(
                id = handleId,
                kind = ArtifactHandleKind.WORKSPACE_FILE,
                label = request.title.trim(),
                subjectType = "meeting",
                subjectId = room.id,
                uriOrPath = guestPath,
                hostPath = canonicalTarget.absolutePath,
                guestPath = guestPath,
                mimeType = "text/markdown",
                sizeBytes = canonicalTarget.length(),
                preferredInspection = ArtifactInspectionMethod.STRUCTURED_TEXT,
                metadata = mapOf(
                    "room_id" to room.id,
                    "room_title" to room.title,
                    "relative_path" to relativePath,
                ),
                createdAtMs = now,
            ),
        )

        MeetingRepository.appendEvent(
            context = appContext,
            roomId = room.id,
            taskId = null,
            type = EVENT_HANDOFF_WORKSPACE,
            payload = JSONObject()
                .put("relativePath", relativePath)
                .put("hostPath", canonicalTarget.absolutePath)
                .put("guestPath", guestPath)
                .put("artifactHandleId", handle.id)
                .put("sourceMessageIds", JSONArray(request.sourceMessageIds)),
            now = now,
        )
        MeetingOutcomeHandoffResult(
            target = MeetingHandoffTarget.WORKSPACE_DELIVERABLE,
            roomId = room.id,
            workspaceRelativePath = relativePath,
            workspaceHostPath = canonicalTarget.absolutePath,
            artifactHandleId = handle.id,
            createdAtMs = now,
        )
    }

    private fun parseSteps(stepsJson: String?): List<WorkflowStep> {
        if (stepsJson.isNullOrBlank()) return emptyList()
        val array = JSONArray(stepsJson)
        return (0 until array.length()).map { idx -> WorkflowStep.parse(array.getJSONObject(idx)) }
    }

    internal companion object {
        const val EVENT_HANDOFF_TASK = "meeting_handoff_task"
        const val EVENT_HANDOFF_WORKSPACE = "meeting_handoff_workspace"
        private val WINDOWS_DRIVE_PREFIX = Regex("^[A-Za-z]:")

        fun normalizeAndValidateRelativePath(raw: String?, fallbackBaseName: String): String {
            val candidate = raw?.trim().orEmpty().ifEmpty { fallbackBaseName }
            require('\u0000' !in candidate) { "PATH_TRAVERSAL_REJECTED: null byte in path" }
            require('\\' !in candidate) { "PATH_TRAVERSAL_REJECTED: backslash not allowed" }
            require(!candidate.startsWith('/')) { "PATH_TRAVERSAL_REJECTED: absolute path not allowed" }
            require(!WINDOWS_DRIVE_PREFIX.containsMatchIn(candidate)) { "PATH_TRAVERSAL_REJECTED: drive path not allowed" }
            val segments = candidate.split('/')
            require(segments.isNotEmpty() && segments.none { it.isEmpty() || it == "." || it == ".." }) {
                "PATH_TRAVERSAL_REJECTED: invalid path segment in $candidate"
            }
            require(candidate.length <= 240) { "PATH_TRAVERSAL_REJECTED: path too long" }
            return segments.joinToString("/")
        }

        private fun sanitizeFileSegment(raw: String): String =
            raw.trim().replace(Regex("[^A-Za-z0-9._-]+"), "-").trim('-').ifEmpty { "room" }.take(64)
    }
}
