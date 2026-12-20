package io.github.mangi.nexo.agent.runtime

import android.content.Context
import io.github.mangi.nexo.agent.approval.ApprovalLearningStore
import io.github.mangi.nexo.agent.approval.RunApprovalSession
import io.github.zhh_lgtm.nexo.approval.RunSessionApprovalGrants
import io.github.mangi.nexo.agent.capability.A2AToolCallIdentity
import io.github.mangi.nexo.agent.capability.NexoExecutionGate
import io.github.mangi.nexo.agent.model.AgentModelClient
import io.github.mangi.nexo.agent.model.AgentToolProtocol
import io.github.mangi.nexo.agent.model.AgentModelFailure
import io.github.mangi.nexo.agent.model.AgentRunBudgetGuard
import io.github.mangi.nexo.agent.permission.AgentPermissionPolicy
import io.github.mangi.nexo.agent.tool.AgentCloudTools
import io.github.mangi.nexo.agent.tool.VoiceSynthesisTool
import io.github.mangi.nexo.core.AndroidAgentLogger
import io.github.mangi.nexo.core.safeLogType
import io.github.mangi.nexo.data.datastore.SettingsDataStore
import io.github.mangi.nexo.data.db.NexoDatabase
import io.github.mangi.nexo.data.model.ConversationSubject
import io.github.mangi.nexo.data.repository.ConversationBranchSetupCoordinator
import io.github.mangi.nexo.fork.meeting.MeetingRepository
import io.github.zhh_lgtm.nexo.application.api.CapabilityAuthorization
import io.github.zhh_lgtm.nexo.approval.AgentPermissionMode
import io.github.zhh_lgtm.nexo.approval.OtpPlaceholderVault
import io.github.zhh_lgtm.nexo.kernel.api.HostId
import io.github.zhh_lgtm.nexo.kernel.api.RunEventType
import io.github.zhh_lgtm.nexo.kernel.api.RunState
import io.github.zhh_lgtm.nexo.kernel.api.RunSuspendedForApprovalException
import io.github.zhh_lgtm.nexo.run.RunSettlement
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import org.json.JSONObject

/** Coroutine-native direct media executor extracted from [AgentRuntimeRunExecutor], zero `runBlocking`. */
internal class DirectMediaRunExecutor(
    private val appContext: Context,
    private val snapshotRequest: (AgentRuntimeWire.RunRequest) -> AgentRuntimeWire.RunRequest,
    private val acceptEvent: (AgentRuntimeSession, AgentEvent, AgentRunCheckpointRecorder?) -> Unit,
    private val persistArtifacts: suspend (AgentRuntimeWire.RunRequest, AgentRuntimeWire.RunResult, List<AgentEvent>) -> Unit,
) {
    suspend fun execute(
        session: AgentRuntimeSession,
        request: AgentRuntimeWire.RunRequest,
    ): RuntimeExecutionOutcome<EntrySurfaceGuard> {
        val controller = session.controller
        val canonical = session.executionRequest ?: NexoRunMapper.fromLegacy(request).request
        var link: DirectMediaApproval? = null
        var toolStarted = false
        var checkpoint: AgentRunCheckpointRecorder? = null
        fun event(value: AgentEvent) {
            acceptEvent(session, value, checkpoint)
            if (value is AgentEvent.ToolStarted) toolStarted = true
        }
        val result = try {
            link = DirectMediaApproval.verifyOwner(appContext, request, canonical.runId)
            val command = link?.command(request) ?: RuntimeDirectMediaActions.command(request)
            controller.throwIfCancelled()
            suspend fun subjectExists(): Boolean = withContext(Dispatchers.IO) {
                when (command.subject.kind) {
                    ConversationSubject.Kind.CHAT -> NexoDatabase.get(appContext).conversationDao().conversationExists(command.subject.id)
                    ConversationSubject.Kind.MEETING -> MeetingRepository.room(appContext, command.subject.id).first() != null
                    ConversationSubject.Kind.NEW_CHAT -> false
                }
            }
            if (!subjectExists() || command.subject.kind == ConversationSubject.Kind.CHAT &&
                !withContext(Dispatchers.IO) { ConversationBranchSetupCoordinator.ensure(appContext, command.subject.id) }
            ) throw AgentModelFailure("DIRECT_MEDIA_SUBJECT_UNAVAILABLE", false, "媒体请求所属会话不可用。")

            val subjectScope = AgentConversationIdentity.fromHandoff(request.handoff, request.runId)
            val approval = RunApprovalSession(ApprovalLearningStore(appContext), request.prompt, "conversation:$subjectScope")
            val policy = approval.store.activatePolicy(
                runId = canonical.runId.value,
                requested = request.toolPolicy,
                boundary = AgentBoundaryStore.load(),
                permissions = SettingsDataStore.agentPermissionState(),
                resumed = link != null,
            )
            controller.bindApprovalPolicy(policy, session = approval)

            val guard = AgentRunBudgetGuard(canonical.budget)
            val runDeadline = System.currentTimeMillis() + checkNotNull(canonical.budget.hardDurationMs)
            val grantExpiresAt = link?.deadline(runDeadline) ?: runDeadline
            guard.watch(controller).use {
                session.beginExecution()
                session.prepareInput(request)
                checkpoint = AgentRunCheckpointRecorder.create(appContext, request, io.github.mangi.nexo.NexoApp.scopeFor(appContext))
                event(AgentEvent.RunStarted(0, 0, 1, false))
                event(AgentEvent.RoundStarted(1, 0))
                RuntimeInvocationScope.withControllerSuspend(controller) {
                    var authorizedMode: AgentPermissionMode? = null
                    RuntimeDirectMediaActions.executeSuspend(
                        request = request,
                        command = command,
                        authorize = { call ->
                            guard.beforeToolCall()
                            val before = AgentPermissionPolicy.effectiveMode(controller)
                            val authorized = NexoExecutionGate.authorize(
                                context = appContext, request = request, toolName = call.name,
                                arguments = JSONObject(call.argumentsJson), controller = controller,
                                grantExpiresAt = grantExpiresAt, workflowScopeId = command.subject.id,
                                toolHostId = HostId("native-android"), toolCallId = call.id,
                            )
                            if (authorized is CapabilityAuthorization.Allowed && before != AgentPermissionPolicy.effectiveMode(controller)) {
                                CapabilityAuthorization.Denied("APPROVAL_POLICY_CHANGED", "等待期间工具授权已变化，本次未执行。")
                            } else authorized.also { if (it is CapabilityAuthorization.Allowed) authorizedMode = before }
                        },
                        dispatch = { pinned ->
                            val call = pinned.call
                            val denial = when {
                                !subjectExists() -> "DIRECT_MEDIA_SUBJECT_UNAVAILABLE"
                                System.currentTimeMillis().let { now ->
                                    now >= grantExpiresAt || link?.validAt(now) == false
                                } -> "GRANT_EXPIRED"
                                !policy.toolPolicy.isAllowed(call.name) || !AgentBoundaryStore.load().isAllowed(call.name) ->
                                    "TOOL_NOT_ALLOWED_BY_RUNTIME_POLICY"
                                authorizedMode != AgentPermissionPolicy.effectiveMode(controller) -> "APPROVAL_POLICY_CHANGED"
                                else -> null
                            }
                            if (denial != null) {
                                AgentToolProtocol.ToolResult(JSONObject().put("ok", false).put("code", denial).toString())
                            } else {
                                val digest = A2AToolCallIdentity.canonicalArgumentsDigest(call.argumentsJson)
                                try {
                                    RuntimeDirectMediaActions.dispatchOnce(appContext, pinned) {
                                        val subjectType = if (pinned.subject.kind == ConversationSubject.Kind.CHAT) "conversation" else "meeting"
                                        val speechProvider = pinned.speechProvider
                                        if (speechProvider != null) {
                                            VoiceSynthesisTool.executeDirect(
                                                appContext, call, speechProvider, subjectType, pinned.subject.id,
                                            )
                                        } else {
                                            AgentCloudTools.execute(
                                                appContext, call, JSONObject(call.argumentsJson),
                                                subjectType = subjectType, subjectId = pinned.subject.id, projectWorkspace = null,
                                                pinnedImageModel = pinned.selection,
                                                directVideo = pinned.operation == RuntimeDirectMediaActions.VIDEO,
                                            )
                                        }
                                    }.also { receipt ->
                                        val body = runCatching { JSONObject(receipt.content) }.getOrNull()
                                        runCatching {
                                            approval.store.executionResult(
                                                canonical.runId.value, call.name, digest,
                                                if (body?.optBoolean("ok") == true) "returned" else "tool_reported_failure",
                                                call.id, "native-android",
                                            )
                                        }.onFailure {
                                            AndroidAgentLogger.warn("Direct media approval audit failed: type=${it.safeLogType()}")
                                        }
                                    }
                                } catch (suspended: RunSuspendedForApprovalException) {
                                    throw suspended
                                } catch (failure: Exception) {
                                    runCatching {
                                        approval.store.executionResult(
                                            canonical.runId.value, call.name, digest,
                                            "uncertain_or_failed", call.id, "native-android",
                                        )
                                    }
                                    throw failure
                                }
                            }
                        },
                        checkActive = { controller.throwIfCancelled(); guard.checkDuration() },
                        event = ::event,
                    )
                }
            }
        } catch (suspended: RunSuspendedForApprovalException) {
            val suspendedResult = session.suspendForApproval(suspended.request) { checkpoint?.seal() }
            val gateway = runtimeGateway(appContext)
            gateway.onApprovalSuspended(canonical.runId, suspended.request)
            link?.suspendAgain(gateway, suspended.request)
            return RuntimeExecutionOutcome(
                result = suspendedResult, entrySurfaceGuard = null, shouldUpdateHost = false, suspendedForApproval = true,
            )
        } catch (failure: Exception) {
            val cancelled = controller.isUserCancelled || failure is AgentRunCancelledException
            val code = (controller.abortFailure as? AgentModelFailure)?.code ?: (failure as? AgentModelFailure)?.code ?: when {
                cancelled -> "DIRECT_MEDIA_CANCELLED"
                toolStarted -> "DIRECT_MEDIA_RECEIPT_MISSING"
                else -> "DIRECT_MEDIA_NOT_STARTED"
            }
            val safeError = when {
                toolStarted -> "媒体请求结果未确认；请先核对原请求，不要重新提交。"
                cancelled -> "已停止"
                code == "DIRECT_MEDIA_SUBJECT_UNAVAILABLE" -> "媒体请求所属会话不可用，未提交请求。"
                else -> "媒体请求未提交。"
            }
            if (!cancelled) AndroidAgentLogger.warnThrottled("direct_media_execution_failed") {
                "Direct media runtime failed: type=${failure.safeLogType()}"
            }
            AgentRuntimeWire.RunResult(request.runId, false, "", safeError, operation = request.operation, failureCode = code)
        }

        val terminalEvent = if (result.ok) AgentEvent.RunFinished(1, result.content.length) else AgentEvent.RunFailed(result.error.orEmpty())
        if (!controller.isUserCancelled) runCatching { event(terminalEvent) }
        val settlement = RunSettlement.settleSuspend<AgentRuntimeWire.RunResult, AgentRuntimeWire.RunRequest, io.github.mangi.nexo.agent.model.AgentModelResponse.Text>(
            surface = RunSettlement.Surface.AUXILIARY,
            result = result, response = null,
            isTerminal = { session.isTerminal }, terminalResult = { session.terminalResult },
            succeeded = AgentRuntimeWire.RunResult::ok, snapshotRequest = { snapshotRequest(request) },
            complete = { attempted, persist -> session.completeSuspend(attempted, persist) },
            persist = { completed, published -> persistArtifacts(completed, published, emptyList()) },
            onPersistFailure = { AndroidAgentLogger.error("Direct media result persistence failed: type=${it.safeLogType()}") },
            sealCheckpoint = { checkpoint?.seal() },
            onSealFailure = { AndroidAgentLogger.error("Direct media checkpoint seal failed: type=${it.safeLogType()}") },
        )
        OtpPlaceholderVault.Default.clearRun(request.runId)
        OtpPlaceholderVault.Default.clearRun(canonical.runId.value)
        RunSessionApprovalGrants.clearRun(request.runId)
        RunSessionApprovalGrants.clearRun(canonical.runId.value)
        val finalState = when {
            controller.isUserCancelled -> RunState.CANCELLED
            settlement.result.ok -> RunState.SUCCEEDED
            else -> RunState.FAILED
        }
        val finalType = when (finalState) {
            RunState.CANCELLED -> RunEventType.RUN_CANCELLED
            RunState.SUCCEEDED -> RunEventType.RUN_SUCCEEDED
            else -> RunEventType.RUN_FAILED
        }
        val gateway = runtimeGateway(appContext)
        gateway.onLiveEvent(canonical.runId, finalState, finalType)
        link?.finish(gateway, finalState, finalType, settlement.result.failureCode)
        return RuntimeExecutionOutcome(settlement.result, null, settlement.completedRequest, settlement.response, settlement.shouldUpdateHost)
    }
}
