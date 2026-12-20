package io.github.mangi.nexo.agent.cli

import android.content.Context
import io.github.mangi.nexo.agent.approval.ApprovalLearningStore
import io.github.mangi.nexo.agent.approval.PendingApprovalInboxRepository
import io.github.mangi.nexo.agent.approval.PendingApprovalNotifier
import io.github.mangi.nexo.agent.capability.A2AToolCallIdentity
import io.github.mangi.nexo.agent.permission.AgentPermissionPolicy
import io.github.mangi.nexo.fork.a2a.A2AAccessRuntimeGuard
import io.github.mangi.nexo.fork.a2a.A2ADatabase
import io.github.zhh_lgtm.nexo.approval.AgentPermissionMode
import io.github.zhh_lgtm.nexo.approval.ApprovalActionScope
import io.github.zhh_lgtm.nexo.kernel.api.CliBridgeRegistry
import io.github.zhh_lgtm.nexo.kernel.api.CliBridgeRequest
import io.github.zhh_lgtm.nexo.kernel.api.PendingApprovalItem
import io.github.zhh_lgtm.nexo.kernel.api.PolicyDecision
import io.github.zhh_lgtm.nexo.kernel.api.PolicyOrigin

internal class NexoCliBridgeServer(
    registry: CliBridgeRegistry = NexoCliBridgeRegistryImpl.shared,
    permissionModeProvider: suspend () -> AgentPermissionMode = { AgentPermissionPolicy.effectiveMode() },
    approvalRecorder: ((CliBridgeRequest, PolicyDecision.AskUser) -> String)? = null,
    protectedPackagesProvider: suspend () -> Set<String> = { AgentPermissionPolicy.protectedPackages() },
    private val pendingApprovalPersister: (suspend (PendingApprovalItem) -> Unit)? = null,
    private val a2aGrantResolver: (suspend (runId: String, toolName: String) -> Boolean)? = null,
    private val openAiProxy: NexoCliOpenAiProxy? = null,
    openAiProxyEnabled: Boolean = true,
    private val boundaryProvider: () -> io.github.zhh_lgtm.nexo.toolpermissions.AgentToolPolicy =
        io.github.mangi.nexo.agent.runtime.AgentBoundaryStore::load,
    private val learnedPreferenceResolver: ((ApprovalActionScope) -> Boolean)? = null,
) : CliBridgeRuntime(
    registry = registry,
    openAiProxyEnabled = openAiProxyEnabled,
    permissionModeProvider = permissionModeProvider,
    loadProtectedPackages = { AgentPermissionPolicy.loadProtectedPackages(protectedPackagesProvider) },
    protectedPackagesUnavailable = AgentPermissionPolicy.protectedPackagesUnavailable,
    canonicalDigest = A2AToolCallIdentity::canonicalArgumentsDigest,
    approvalRecorder = approvalRecorder,
    approvalTtlMs = PendingApprovalInboxRepository.DEFAULT_TTL_MS,
) {
    @Volatile private var appContext: Context? = null
    private val defaultOpenAiProxy: NexoCliOpenAiProxy by lazy {
        NexoCliOpenAiProxy.default { appContext }
    }

    override val proxy: NexoCliOpenAiProxy get() = openAiProxy ?: defaultOpenAiProxy

    internal fun attachContext(context: Context) {
        appContext = context.applicationContext ?: context
    }

    override fun toolsAllowed(tools: Set<String>): Boolean = tools.all(boundaryProvider()::isAllowed)

    override fun learnedPreference(scope: ApprovalActionScope): Boolean =
        learnedPreferenceResolver?.invoke(scope) ?: appContext?.let { ctx ->
            cliResult { ApprovalLearningStore(ctx).matching(scope)?.isCandidate == true }.getOrDefault(false)
        } ?: false

    override suspend fun persistApproval(item: PendingApprovalItem) {
        pendingApprovalPersister?.let { return it(item) }
        val ctx = checkNotNull(appContext) { "CLI approval inbox unavailable" }
        PendingApprovalInboxRepository(ctx).enqueue(item)
        // A notification failure cannot invalidate an already persisted approval.
        cliResult { PendingApprovalNotifier.notifyPending(ctx, item) }.onFailure {
            io.github.mangi.nexo.core.AndroidAgentLogger.warn("CLI approval notification failed: ${it.javaClass.simpleName}")
        }
    }

    override suspend fun resolveLiveA2aGrant(runId: String?, toolName: String): Boolean? {
        if (runId.isNullOrBlank()) return null
        a2aGrantResolver?.let { return it(runId, toolName) }
        val ctx = appContext ?: return null
        return A2AAccessRuntimeGuard.resolveGrant(ctx, A2ADatabase.get(ctx).dao(), runId, toolName).allowed
    }

    companion object {
        val shared: NexoCliBridgeServer by lazy { NexoCliBridgeServer() }

        internal fun resolveCommandTimeoutMs(
            namespace: String,
            action: String,
            requestedTimeoutSec: Int? = null,
        ): Int = CliProtocol.resolveCommandTimeoutMs(namespace, action, requestedTimeoutSec)

        fun ensureStartedForContext(context: Context): NexoCliBridgeServer {
            val app = context.applicationContext ?: context
            shared.attachContext(app)
            NexoCliBuiltInHandlers.registerDefaults(app, NexoCliBridgeRegistryImpl.shared)
            shared.start()
            return shared
        }

        fun envForCurrentProcess(
            context: Context? = null,
            origin: PolicyOrigin = PolicyOrigin.PLUGIN_RUNTIME,
            runId: String? = null,
            sessionKey: String? = null,
        ): Map<String, String> {
            val ctx = context?.applicationContext ?: shared.appContext
            val server = if (ctx != null) ensureStartedForContext(ctx) else shared.also { it.start() }
            return server.envForShell(origin = origin, runId = runId, sessionKey = sessionKey)
        }
    }
}
