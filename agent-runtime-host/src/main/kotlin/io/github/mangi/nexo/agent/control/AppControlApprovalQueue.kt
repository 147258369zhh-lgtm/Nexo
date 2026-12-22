package io.github.mangi.nexo.agent.control

import android.content.Context
import io.github.zhh_lgtm.nexo.approval.ApprovalActionScope
import io.github.mangi.nexo.agent.approval.PendingApprovalInboxRepository
import io.github.mangi.nexo.agent.approval.PendingApprovalNotifications
import io.github.zhh_lgtm.nexo.approval.RunSessionApprovalGrants
import io.github.mangi.nexo.agent.capability.A2AToolCallIdentity
import io.github.mangi.nexo.agent.runtime.AgentAppContext
import io.github.mangi.nexo.agent.runtime.AgentRunCancelledException
import io.github.mangi.nexo.agent.runtime.AgentRunController
import io.github.mangi.nexo.agent.runtime.RuntimeInvocationScope
import io.github.mangi.nexo.agent.runtime.RunApprovalPhase
import io.github.zhh_lgtm.nexo.metrics.RuntimePhase
import io.github.mangi.nexo.agent.runtime.RuntimePhaseMetrics
import io.github.zhh_lgtm.nexo.metrics.RuntimePhaseOutcome
import io.github.zhh_lgtm.nexo.approval.AgentPermissionMode
import io.github.zhh_lgtm.nexo.approval.ApprovalReviewCause
import io.github.zhh_lgtm.nexo.kernel.api.ApprovalGrantScope
import io.github.zhh_lgtm.nexo.kernel.api.ApprovalSuspensionCallback
import io.github.zhh_lgtm.nexo.kernel.api.EffectClass
import io.github.zhh_lgtm.nexo.kernel.api.HardRedLine
import io.github.zhh_lgtm.nexo.kernel.api.PendingApprovalItem
import io.github.zhh_lgtm.nexo.kernel.api.PendingApprovalStatus
import io.github.zhh_lgtm.nexo.kernel.api.PolicyDecision
import io.github.zhh_lgtm.nexo.kernel.api.PolicyOrigin
import io.github.zhh_lgtm.nexo.kernel.api.PolicyRisk
import io.github.zhh_lgtm.nexo.kernel.api.RunSuspendedForApprovalException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import java.util.ArrayDeque
import java.util.UUID

/** Live continuations for direct plugin calls. Persisted entries cannot replay after process death. */
internal object DirectPluginApprovalWaiters {
    const val RUN_PREFIX = "direct-plugin:"
    const val INLINE_REASON = "inline_waiter"
    private val waiters = mutableMapOf<String, CompletableDeferred<Boolean>>()

    fun register(id: String): CompletableDeferred<Boolean> = synchronized(waiters) {
        check(id !in waiters)
        CompletableDeferred<Boolean>().also { waiters[id] = it }
    }

    fun resolve(id: String, approved: Boolean): Boolean = synchronized(waiters) {
        waiters[id]?.complete(approved) == true
    }

    fun remove(id: String, waiter: CompletableDeferred<Boolean>) = synchronized(waiters) {
        if (waiters[id] === waiter) waiters.remove(id)
        waiter.cancel()
    }
}

data class NexoAppControlConfirmationRequest(
    val id: String,
    val capabilityId: String,
    val title: String,
    val summary: String,
    val parameters: List<Pair<String, String>>,
    val who: String = "本地对话任务",
    val what: String = title,
    val target: String = capabilityId,
    val reason: String = summary,
    val redLine: HardRedLine? = null,
    val allowForThisRunOption: Boolean = false,
    val learnable: Boolean = false,
    val runId: String = "",
    val conversationId: String? = null,
)

/**
 * Process-local confirmation host unified under [io.github.zhh_lgtm.nexo.approval.PolicyEngine].
 *
 * - Zero LLM reviewer calls: Smart mode uses deterministic real-user click preference evidence only.
 * - Option B 4 Hard Red Lines always prompt locally and never enter preference learning.
 * - On timeout, user clicking "稍后处理", or backgrounding, persists to `pending_approvals` (24h TTL),
 *   posts high-priority notification, releases all threads/coroutines, and throws [RunSuspendedForApprovalException].
 */
class AppControlApprovalQueue(
    private val effectiveMode: suspend (AgentRunController?) -> AgentPermissionMode,
    private val notifications: PendingApprovalNotifications,
) {
    private companion object {
        private const val DEFAULT_FOREGROUND_TIMEOUT_MILLIS = 60_000L
        private const val MAX_APPROVAL_TIMEOUT_MILLIS = 120_000L
        private const val MAX_QUEUED_APPROVALS = 32
        private const val RUNTIME_TOOL_CAPABILITY_PREFIX = "runtime_tool:"
    }

    private val lock = Any()
    private var active: Pending? = null
    private val queue = ArrayDeque<Pending>()
    private val mutablePending = MutableStateFlow<NexoAppControlConfirmationRequest?>(null)
    private val mutablePendingCount = MutableStateFlow(0)

    val pending: StateFlow<NexoAppControlConfirmationRequest?> = mutablePending.asStateFlow()
    val pendingCount: StateFlow<Int> = mutablePendingCount.asStateFlow()

    suspend fun awaitApproval(
        info: NexoControlCapabilityInfo,
        parameters: JSONObject,
        requestId: String? = null,
        timeoutMillis: Long = DEFAULT_FOREGROUND_TIMEOUT_MILLIS,
        effect: EffectClass? = null,
        argumentsDigest: String? = null,
        controller: AgentRunController? = RuntimeInvocationScope.controller,
        actionScope: ApprovalActionScope? = null,
        ownerDecisionOnly: Boolean = false,
        toolCallId: String? = RuntimeInvocationScope.toolInvocation?.callId,
        policyDecision: PolicyDecision.AskUser? = null,
        redLine: HardRedLine? = policyDecision?.redLine,
        origin: PolicyOrigin = PolicyOrigin.LOCAL_USER,
        risk: PolicyRisk = effect?.let(PolicyRisk::fromEffectClass) ?: PolicyRisk.HIGH_RISK_IRREVERSIBLE,
        suspendToInboxOnDefer: Boolean = true,
        approvalContext: Context? = null,
        suspensionCallback: ApprovalSuspensionCallback? = null,
    ): Boolean {
        require(requestId == null || requestId.matches(Regex("[A-Za-z0-9._:-]{1,128}")))
        require(timeoutMillis in 1..MAX_APPROVAL_TIMEOUT_MILLIS)
        controller?.throwIfStopped()
        if (controller?.instructionsPending == true) throw taskUpdated()
        if (ownerDecisionOnly && controller?.isRemoteA2AInbound == true) return false

        val mode = effectiveMode(controller)
        val session = controller?.approvalSession
        val scope = session?.scope(info, parameters, effect, argumentsDigest, actionScope)
        val runId = controller?.executionIdentity?.runId?.value ?: controller?.approvalPolicy?.runId.orEmpty()
        val parentRunId = controller?.executionIdentity?.parentRunId?.value?.takeIf(String::isNotBlank)
        val directPlugin = controller == null && runId.isBlank() && origin == PolicyOrigin.PLUGIN_RUNTIME
        val inline = directPlugin || !suspendToInboxOnDefer || runId.isBlank()
        val effectiveInboxRunId = parentRunId ?: runId.ifBlank {
            DirectPluginApprovalWaiters.RUN_PREFIX + UUID.randomUUID()
        }
        val toolId = runToolId(info.id)
        val canonicalDigest = argumentsDigest?.takeIf { it.length == A2AToolCallIdentity.DIGEST_CHARS }
            ?: A2AToolCallIdentity.canonicalArgumentsDigest(parameters)

        // 1. Honor one-shot approval resumed from Pending Approval Inbox (works for red lines too,
        // including parent-run grants inherited by a resumed subagent execution).
        val consumedOnceRunId = when {
            runId.isNotBlank() && RunSessionApprovalGrants.consumeOnce(runId, toolId, canonicalDigest) -> runId
            parentRunId != null && RunSessionApprovalGrants.consumeOnce(parentRunId, toolId, canonicalDigest) -> parentRunId
            else -> null
        }
        if (consumedOnceRunId != null) {
            if (session != null && scope != null) {
                session.store.auditDecision(scope, consumedOnceRunId, "allow", "inbox_once_grant", callId = toolCallId, redLine = redLine)
            }
            controller?.recordPolicyApproval(toolId)
            return true
        }

        // 2. Honor FOR_THIS_RUN session grant (NEVER applies to the 4 hard red lines).
        if (policyDecision == null && redLine == null && !ownerDecisionOnly && (runId.isNotBlank() || parentRunId != null) &&
            (session?.isGrantedForThisRun(runId, toolId, scope?.key) == true ||
                (runId.isNotBlank() && RunSessionApprovalGrants.isGrantedForRun(runId, toolId, scope?.key)) ||
                (parentRunId != null && (session?.isGrantedForThisRun(parentRunId, toolId, scope?.key) == true ||
                    RunSessionApprovalGrants.isGrantedForRun(parentRunId, toolId, scope?.key))))
        ) {
            if (session != null && scope != null) {
                session.store.auditDecision(scope, effectiveInboxRunId, "allow", "run_session_grant", callId = toolCallId)
            }
            controller?.recordPolicyApproval(toolId)
            return true
        }

        // 3. FULL_ACCESS fast path (outside 4 hard red lines and owner-decision-only checks).
        if (policyDecision == null && !ownerDecisionOnly && redLine == null && mode == AgentPermissionMode.FULL_ACCESS) {
            if (session != null && scope != null) {
                session.store.auditDecision(scope, runId, "allow", "run_full_access", callId = toolCallId)
            }
            controller?.recordPolicyApproval(toolId)
            return true
        }

        // 4. Deterministic Smart-mode preference check (0 LLM calls; red lines NEVER auto-allow).
        var approvalCause: ApprovalReviewCause? = if (redLine != null) ApprovalReviewCause.HARD_RED_LINE else null
        if (policyDecision == null && !ownerDecisionOnly && redLine == null && session != null && scope != null) {
            val review = session.review(mode, scope, redLine = null)
            controller.throwIfStopped()
            val latestMode = effectiveMode(controller)
            if (latestMode == AgentPermissionMode.SMART_APPROVAL &&
                review.decision == "allow" &&
                review.usesLearnedPreference
            ) {
                session.store.auditDecision(scope, runId, "allow", review.reason, callId = toolCallId)
                controller.recordPolicyApproval(toolId)
                return true
            }
            approvalCause = when {
                latestMode == AgentPermissionMode.MANUAL_APPROVAL -> ApprovalReviewCause.MANUAL_MODE
                else -> review.cause
            }
            session.store.auditDecision(scope, runId, "ask_user", approvalCause.message, callId = toolCallId)
        } else if (redLine != null && session != null && scope != null) {
            session.store.auditDecision(scope, runId, "ask_user", "hard_red_line:${redLine.wireValue}", callId = toolCallId, redLine = redLine)
        }

        val wait = controller?.beginApproval(toolId, effect, canonicalDigest)
        if (wait?.isPreapproved == true) return true
        val completion = CompletableDeferred<LocalDecision>()
        val cancellation = controller?.register { completion.cancel() }
        val instructionChange = controller?.onInstructionChange {
            completion.complete(LocalDecision(approved = false, recordEvidence = false, superseded = true))
        }
        var pendingItem: Pending? = null
        var timing: RuntimePhaseMetrics.Timer? = null
        var outcome = RuntimePhaseOutcome.FAILURE
        return try {
            controller?.throwIfStopped()
            val canGrantForRun = !directPlugin && redLine == null && !ownerDecisionOnly &&
                (policyDecision?.allowForThisRunOption ?: true)
            val isLearnable = !directPlugin && redLine == null && !ownerDecisionOnly &&
                (policyDecision?.learnable ?: (scope?.learnable == true))
            val whoText = policyDecision?.who?.takeIf(String::isNotBlank) ?: defaultWho(origin)
            val whatText = policyDecision?.what?.takeIf(String::isNotBlank) ?: info.title
            val targetText = policyDecision?.target?.takeIf(String::isNotBlank) ?: toolId
            val reasonText = policyDecision?.reason?.takeIf(String::isNotBlank)
                ?: approvalCause?.message
                ?: info.summary.ifBlank { "此操作需要你确认" }
            val request = NexoAppControlConfirmationRequest(
                id = wait?.id ?: requestId ?: UUID.randomUUID().toString(),
                capabilityId = info.id,
                title = policyDecision?.title?.takeIf(String::isNotBlank) ?: info.title,
                summary = listOfNotNull(info.summary.takeIf(String::isNotBlank), approvalCause?.message)
                    .distinct()
                    .joinToString("\n"),
                parameters = parameters.confirmationDetails(),
                who = whoText,
                what = whatText,
                target = targetText,
                reason = reasonText,
                redLine = redLine,
                allowForThisRunOption = canGrantForRun,
                learnable = isLearnable,
                runId = runId,
                conversationId = controller?.conversationId?.takeIf(String::isNotBlank)
                    ?: controller?.executionIdentity?.sessionId?.value,
            )
            pendingItem = Pending(request, completion, System.currentTimeMillis() + timeoutMillis)
            synchronized(lock) {
                if (active == null) {
                    active = pendingItem
                } else {
                    if (queue.size >= MAX_QUEUED_APPROVALS) {
                        throw NexoControlException("CONFIRMATION_QUEUE_FULL", "待审批操作过多，请先处理现有请求")
                    }
                    queue.addLast(pendingItem)
                }
                val appCtx = approvalContext ?: runCatching { AgentAppContext.resolve() }.getOrNull()
                if (appCtx != null) {
                    timing = RuntimePhaseMetrics.Timer(appCtx, RuntimePhase.APPROVAL_WAIT, runId)
                }
                publishLocked()
            }
            val decision = withTimeoutOrNull(timeoutMillis) { completion.await() }
            if (decision == null || decision.deferredToInbox) {
                outcome = RuntimePhaseOutcome.TIMED_OUT
                if (!inline) wait?.resolve(RunApprovalPhase.TIMED_OUT)
                val ctx = approvalContext ?: runCatching { AgentAppContext.resolve() }.getOrNull()
                if (effectiveInboxRunId.isNotBlank() && ctx != null) {
                    val now = System.currentTimeMillis()
                    val inboxItem = PendingApprovalItem(
                        approvalId = request.id,
                        runId = effectiveInboxRunId,
                        toolName = toolId,
                        origin = origin,
                        risk = risk,
                        status = PendingApprovalStatus.PENDING,
                        title = request.title,
                        who = request.who,
                        what = request.what,
                        target = request.target,
                        reason = request.reason,
                        redLine = redLine,
                        allowForThisRunOption = canGrantForRun,
                        learnable = isLearnable,
                        reasonCode = if (inline) DirectPluginApprovalWaiters.INLINE_REASON else policyDecision?.reasonCode ?: approvalCause?.name.orEmpty(),
                        toolCallId = toolCallId,
                        argumentsDigest = canonicalDigest,
                        scopeKey = scope?.key,
                        createdAtMs = now,
                        expiresAtMs = now + PendingApprovalInboxRepository.DEFAULT_TTL_MS,
                        learningScopeJson = if (isLearnable && scope != null) scope.json().toString() else null,
                    )
                    if (inline) {
                        val waiter = DirectPluginApprovalWaiters.register(request.id)
                        val waiterCancellation = controller?.register { waiter.cancel() }
                        val waiterInstructionChange = controller?.onInstructionChange {
                            waiter.completeExceptionally(taskUpdated())
                        }
                        val repository = PendingApprovalInboxRepository(ctx)
                        var linked: io.github.zhh_lgtm.nexo.kernel.api.PendingApprovalRequest? = null
                        try {
                            linked = repository.enqueue(inboxItem.copy(allowForThisRunOption = false, learnable = false))
                            synchronized(lock) {
                                if (active === pendingItem) active = null else queue.remove(pendingItem)
                                if (active == null && queue.isNotEmpty()) active = queue.removeFirst()
                                publishLocked()
                            }
                            try {
                                notifications.notifyPending(ctx, inboxItem)
                            } catch (cancelled: CancellationException) {
                                throw cancelled
                            } catch (failure: Exception) {
                                io.github.mangi.nexo.core.AndroidAgentLogger.warn(
                                    "Approval notification unavailable: " + failure.javaClass.simpleName,
                                )
                            }
                            val remaining = (inboxItem.expiresAtMs - System.currentTimeMillis()).coerceAtLeast(0L)
                            val approved = withTimeoutOrNull(remaining) { waiter.await() } ?: false
                            outcome = if (approved) RuntimePhaseOutcome.SUCCESS else RuntimePhaseOutcome.REJECTED
                            controller?.throwIfStopped()
                            if (controller?.instructionsPending == true) throw taskUpdated()
                            wait?.resolve(if (approved) RunApprovalPhase.APPROVED else RunApprovalPhase.REJECTED)
                            return approved
                        } finally {
                            waiterCancellation?.close()
                            waiterInstructionChange?.close()
                            DirectPluginApprovalWaiters.remove(request.id, waiter)
                            withContext(NonCancellable) {
                                linked?.let { repository.cancelLinked(it) }
                                notifications.cancel(ctx, request.id)
                            }
                        }
                    }
                    val pendingRequest = PendingApprovalInboxRepository(ctx).enqueue(inboxItem)
                    try {
                        notifications.notifyPending(ctx, inboxItem)
                    } catch (cancelled: kotlinx.coroutines.CancellationException) {
                        throw cancelled
                    } catch (failure: Exception) {
                        io.github.mangi.nexo.core.AndroidAgentLogger.warn(
                            "Approval notification unavailable: " + failure.javaClass.simpleName,
                        )
                    }
                    suspensionCallback?.onSuspendForApproval(pendingRequest)
                    throw RunSuspendedForApprovalException(pendingRequest)
                }
                throw NexoControlException("CONFIRMATION_TIMEOUT", "操作确认已超时，未修改任何数据")
            }
            controller?.throwIfStopped()
            if (decision.superseded || controller?.instructionsPending == true) {
                outcome = RuntimePhaseOutcome.CANCELLED
                wait?.resolve(RunApprovalPhase.CANCELLED)
                throw taskUpdated()
            }
            val approved = decision.approved
            if (approved && decision.grantScope == ApprovalGrantScope.FOR_THIS_RUN && redLine == null) {
                session?.grantForThisRun(runId, toolId, scope?.key)
                if (runId.isNotBlank()) RunSessionApprovalGrants.grantForRun(runId, toolId, scope?.key)
            }
            if (decision.recordEvidence && session != null && scope != null) withContext(Dispatchers.IO) {
                session.store.recordLocalUserDecision(
                    scope = if (isLearnable) scope else scope.copy(learnable = false),
                    approved = approved,
                    runId = runId,
                    requestId = request.id,
                    callId = toolCallId,
                    redLine = redLine,
                )
            }
            controller?.throwIfStopped()
            wait?.resolve(if (approved) RunApprovalPhase.APPROVED else RunApprovalPhase.REJECTED)
            controller?.throwIfCancelled()
            if (approved && session != null && scope != null) {
                session.store.consumeSingleActionGrant(
                    scope, runId, "local_user", System.currentTimeMillis() + timeoutMillis, toolCallId,
                )
            }
            outcome = if (approved) RuntimePhaseOutcome.SUCCESS else RuntimePhaseOutcome.REJECTED
            approved
        } catch (suspended: RunSuspendedForApprovalException) {
            throw suspended
        } catch (failure: CancellationException) {
            outcome = RuntimePhaseOutcome.CANCELLED
            wait?.resolve(RunApprovalPhase.CANCELLED)
            throw failure
        } catch (failure: AgentRunCancelledException) {
            outcome = RuntimePhaseOutcome.CANCELLED
            wait?.resolve(RunApprovalPhase.CANCELLED)
            throw failure
        } catch (failure: Exception) {
            wait?.resolve(RunApprovalPhase.FAILED)
            throw failure
        } finally {
            timing?.finish(outcome)
            synchronized(lock) {
                if (active === pendingItem) {
                    active = null
                } else {
                    queue.remove(pendingItem)
                }
                if (active == null && queue.isNotEmpty()) active = queue.removeFirst()
                publishLocked()
            }
            cancellation?.close()
            instructionChange?.close()
            wait?.close()
        }
    }

    fun approve(requestId: String): Boolean =
        resolve(requestId, approved = true, recordEvidence = true, grantScope = ApprovalGrantScope.ONCE)

    fun approveForRun(requestId: String): Boolean {
        val current = synchronized(lock) { active?.takeIf { it.request.id == requestId }?.request } ?: return false
        val scope = if (current.allowForThisRunOption && current.redLine == null) {
            ApprovalGrantScope.FOR_THIS_RUN
        } else {
            ApprovalGrantScope.ONCE
        }
        return resolve(requestId, approved = true, recordEvidence = true, grantScope = scope)
    }

    /** Defer foreground confirmation to durable 0-thread Pending Approval Inbox ("稍后处理（挂起）"). */
    fun deferToInbox(requestId: String): Boolean =
        resolve(requestId, approved = false, recordEvidence = false, deferredToInbox = true)

    /** Dismissing a confirmation preserves the decision through the inbox suspension path. */
    fun dismiss(requestId: String): Boolean = deferToInbox(requestId)

    /** Called when app moves to background so all active and queued foreground prompts immediately suspend to inbox. */
    fun deferActiveOnBackground(): Boolean {
        val toDefer = synchronized(lock) {
            val all = mutableListOf<Pending>()
            active?.let { all += it }
            active = null
            while (queue.isNotEmpty()) {
                all += queue.removeFirst()
            }
            if (all.isNotEmpty()) publishLocked()
            all
        }
        var deferredAny = false
        toDefer.forEach { item ->
            if (item.completion.complete(
                    LocalDecision(
                        approved = false,
                        recordEvidence = false,
                        grantScope = ApprovalGrantScope.ONCE,
                        deferredToInbox = true,
                    ),
                )
            ) {
                deferredAny = true
            }
        }
        return deferredAny
    }

    /** Explicit cancellation does not record a negative preference. */
    fun cancel(requestId: String): Boolean =
        resolve(requestId, approved = false, recordEvidence = false)

    fun reject(requestId: String): Boolean =
        resolve(requestId, approved = false, recordEvidence = true)

    private fun runToolId(capabilityId: String): String =
        if (capabilityId.startsWith(RUNTIME_TOOL_CAPABILITY_PREFIX)) {
            capabilityId.removePrefix(RUNTIME_TOOL_CAPABILITY_PREFIX)
        } else {
            capabilityId
        }

    private fun defaultWho(origin: PolicyOrigin): String = when (origin) {
        PolicyOrigin.LOCAL_USER -> "本地对话任务"
        PolicyOrigin.PLUGIN_DRAFT_CONFIRMED -> "已确认的插件草稿任务"
        PolicyOrigin.PLUGIN_RUNTIME -> "MiniApp 插件运行时"
        PolicyOrigin.AUTOMATION_TASK -> "后台自动化任务"
        PolicyOrigin.A2A_REMOTE -> "远端 A2A 对等体"
        PolicyOrigin.MCP_REMOTE -> "本地 MCP 客户端"
    }

    private fun resolve(
        requestId: String,
        approved: Boolean,
        recordEvidence: Boolean,
        grantScope: ApprovalGrantScope = ApprovalGrantScope.ONCE,
        deferredToInbox: Boolean = false,
    ): Boolean {
        val pendingItem = synchronized(lock) {
            active?.takeIf { it.request.id == requestId }?.also {
                active = null
                if (queue.isNotEmpty()) active = queue.removeFirst()
                publishLocked()
            }
        } ?: return false
        if (!pendingItem.completion.isActive || (!deferredToInbox && System.currentTimeMillis() >= pendingItem.expiresAt)) return false
        return pendingItem.completion.complete(
            LocalDecision(
                approved = approved,
                recordEvidence = recordEvidence,
                grantScope = grantScope,
                deferredToInbox = deferredToInbox,
            ),
        )
    }

    private fun publishLocked() {
        mutablePending.value = active?.request
        mutablePendingCount.value = (if (active == null) 0 else 1) + queue.size
    }

    private fun JSONObject.confirmationDetails(): List<Pair<String, String>> {
        if (length() == 0) return emptyList()
        val details = linkedMapOf<String, String>()
        keys().asSequence().sorted().forEach { key ->
            if (key == "parameters") {
                optJSONObject("parameters")?.let { nested ->
                    nested.keys().asSequence().sorted().take(12).forEach { nestedKey ->
                        details[nestedKey] = detailValue(nestedKey, nested.opt(nestedKey))
                    }
                } ?: run { details[key] = detailValue(key, opt(key)) }
            } else {
                details[key] = detailValue(key, opt(key))
            }
        }
        return details.entries.take(16).map { it.key to it.value }
    }

    private fun detailValue(key: String, value: Any?): String {
        val sensitive = listOf("password", "token", "secret", "api_key", "authorization", "credential")
            .any { key.contains(it, ignoreCase = true) }
        return if (sensitive) {
            "已设置"
        } else {
            value?.toString()?.replace(Regex("\\s+"), " ")?.trim()?.take(240).orEmpty()
        }
    }

    private fun taskUpdated() = NexoControlException("USER_UPDATED_TASK", "用户已补充要求，原操作未执行。")

    private data class LocalDecision(
        val approved: Boolean,
        val recordEvidence: Boolean,
        val superseded: Boolean = false,
        val grantScope: ApprovalGrantScope = ApprovalGrantScope.ONCE,
        val deferredToInbox: Boolean = false,
    )

    private data class Pending(
        val request: NexoAppControlConfirmationRequest,
        val completion: CompletableDeferred<LocalDecision>,
        val expiresAt: Long,
    )
}
