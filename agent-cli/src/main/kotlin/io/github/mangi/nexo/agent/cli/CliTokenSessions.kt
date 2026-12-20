package io.github.mangi.nexo.agent.cli

import io.github.zhh_lgtm.nexo.kernel.api.CliBridgeCommand
import io.github.zhh_lgtm.nexo.kernel.api.CliBridgeRequest
import io.github.zhh_lgtm.nexo.kernel.api.DataSensitivity
import io.github.zhh_lgtm.nexo.kernel.api.EffectClass
import io.github.zhh_lgtm.nexo.kernel.api.HardRedLine
import io.github.zhh_lgtm.nexo.kernel.api.PolicyOrigin
import io.github.zhh_lgtm.nexo.kernel.api.PolicyRequest
import io.github.zhh_lgtm.nexo.kernel.api.PolicyRisk
import io.github.zhh_lgtm.nexo.approval.DataSensitivityClassifier
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.ConcurrentHashMap

internal data class CliTokenBinding(
    val token: String,
    val origin: PolicyOrigin,
    val runId: String? = null,
    val sessionKey: String? = null,
    val boundary: CliRunBoundary? = null,
    val a2aPeerId: String? = null,
    val a2aPeerAllowedTools: Set<String>? = null,
)

/** Credentials and private-read state are scoped to a single loopback listener. */
internal class CliTokenSessions(
    private val resolveLiveA2aGrant: suspend (runId: String?, toolName: String) -> Boolean?,
) {
    private val random = SecureRandom()
    private val tokenBindings = ConcurrentHashMap<String, CliTokenBinding>()
    private val privateDataTaintedTokens = ConcurrentHashMap.newKeySet<String>()
    private val privateDataTaintedRuns = ConcurrentHashMap.newKeySet<String>()

    val defaultToken: String = generateToken().also { token ->
        tokenBindings[token] = CliTokenBinding(token = token, origin = PolicyOrigin.LOCAL_USER)
    }

    @Synchronized fun issueScopedToken(
        origin: PolicyOrigin,
        runId: String? = null,
        sessionKey: String? = null,
        a2aPeerId: String? = null,
        a2aPeerAllowedTools: Set<String>? = null,
        boundary: CliRunBoundary? = null,
    ): String {
        val token = generateToken()
        tokenBindings[token] = CliTokenBinding(
            token = token,
            boundary = boundary,
            origin = origin,
            runId = runId,
            sessionKey = sessionKey,
            a2aPeerId = a2aPeerId,
            a2aPeerAllowedTools = a2aPeerAllowedTools,
        )
        return token
    }

    @Synchronized fun revokeToken(token: String) {
        if (token == defaultToken) return
        val removed = tokenBindings.remove(token) ?: return
        privateDataTaintedTokens.remove(token)
        removed.runId?.let { id ->
            if (tokenBindings.values.none { it.runId == id }) privateDataTaintedRuns.remove(id)
        }
    }

    @Synchronized fun revokeAllScoped() {
        tokenBindings.keys.toList().forEach(::revokeToken)
    }

    fun active(binding: CliTokenBinding) =
        tokenBindings[binding.token] === binding && binding.boundary?.active?.invoke() != false

    fun authenticate(header: String?): CliTokenBinding? =
        verifyTokenConstantTime(extractBearerToken(header))?.takeIf(::active)

    fun sensitive(binding: CliTokenBinding) = binding.boundary?.sensitive?.invoke() == true ||
        binding.token in privateDataTaintedTokens ||
        (binding.runId != null && binding.runId in privateDataTaintedRuns)

    @Synchronized fun recordSuccess(binding: CliTokenBinding, request: CliBridgeRequest, command: CliBridgeCommand) {
        if (!isPrivateReadCommand(request, command)) return
        binding.boundary?.recordPrivateRead?.invoke()
        if (!active(binding)) return
        privateDataTaintedTokens.add(binding.token)
        binding.runId?.takeIf(String::isNotBlank)?.let(privateDataTaintedRuns::add)
    }

    suspend fun isA2aPeerAllowed(
        binding: CliTokenBinding,
        request: CliBridgeRequest,
        command: CliBridgeCommand,
    ): Boolean {
        if (request.origin != PolicyOrigin.A2A_REMOTE) return true
        if (command.effectClass == EffectClass.HIGH_RISK || command.effectClass == EffectClass.DESTRUCTIVE) {
            return false
        }
        val tools = CliCommandBoundary.tools(request)
        val allowlist = binding.a2aPeerAllowedTools
        val alias = "nexo_cli.${request.namespace}.${request.action}"
        val primary = CliCommandBoundary.tool(request)
        for (tool in tools) {
            // A command alias covers its primary tool, but cannot grant additional tools.
            val candidates = if (tool == primary && !(request.namespace == "workflow" && request.action == "status")) setOf(tool, alias) else setOf(tool)
            if (allowlist != null) {
                val matched = candidates.firstOrNull { it in allowlist } ?: return false
                if (resolveLiveA2aGrant(binding.runId, matched) == false) return false
            } else {
                val runId = binding.runId?.takeIf(String::isNotBlank) ?: return false
                var granted = false
                for (candidate in candidates) {
                    if (resolveLiveA2aGrant(runId, candidate) == true) {
                        granted = true
                        break
                    }
                }
                if (!granted) return false
            }
        }
        return true
    }

    suspend fun buildPolicyRequest(
        binding: CliTokenBinding,
        request: CliBridgeRequest,
        command: CliBridgeCommand,
        protectedPackages: Set<String>,
    ): PolicyRequest {
        val target = request.args["url"]
            ?: request.args["target"]
            ?: request.args["path"]
            ?: request.positional.firstOrNull().orEmpty()
        val isTainted = sensitive(binding)
        val requestedSensitivity = request.args["sensitivity"]?.let(DataSensitivity::fromWireValue)
        val baseSensitivity = if (command.dataSensitivity == DataSensitivity.PRIVATE_READ_ONLY ||
            requestedSensitivity == DataSensitivity.PRIVATE_READ_ONLY
        ) DataSensitivity.PRIVATE_READ_ONLY else DataSensitivity.NORMAL
        val egress = command.effectClass == EffectClass.EXTERNAL_SIDE_EFFECT ||
            command.policyRisk == PolicyRisk.EXTERNAL_EGRESS || CliCommandBoundary.canExport(request)
        // A network-capable shell can forward a private response directly, without a second CLI call.
        val releaseToShell = binding.boundary != null && isPrivateReadCommand(request, command)
        val effectiveSensitivity = if (isTainted && egress || releaseToShell) {
            DataSensitivity.PRIVATE_READ_ONLY
        } else baseSensitivity
        val nested = CliCommandBoundary.nested(request)
        val explicitRedLine = when {
            nested in SOCIAL_SEND_BUS_TOOLS -> HardRedLine.UNSOLICITED_SOCIAL_MESSAGE
            releaseToShell || (egress && effectiveSensitivity == DataSensitivity.PRIVATE_READ_ONLY) ->
                HardRedLine.SENSITIVE_DATA_EXTERNAL_EGRESS
            else -> null
        }
        val peerAllowed = isA2aPeerAllowed(binding, request, command)
        val policy = PolicyRequest(
            origin = request.origin,
            actionName = "nexo_cli.${request.namespace}.${request.action}",
            risk = command.policyRisk,
            effectClass = command.effectClass,
            dataSensitivity = effectiveSensitivity,
            runId = request.runId,
            actorLabel = binding.a2aPeerId?.takeIf(String::isNotBlank)?.let {
                "nexo CLI (${request.origin.wireValue}:$it)"
            } ?: "nexo CLI (${request.origin.wireValue})",
            target = target,
            summary = command.summary,
            argumentsSummary = request.args.entries.joinToString(",") { "${it.key}=${it.value.take(64)}" },
            targetPackage = request.args["package"]
                ?: request.args["packageName"]
                ?: request.args["package_name"]
                ?: if (request.namespace == "app" && request.action == "launch") request.positional.firstOrNull() else null,
            urlOrRecipient = request.args["url"]
                ?: request.args["uri"]
                ?: request.args["recipient"]
                ?: if (request.namespace == "intent" && request.action == "open") request.positional.firstOrNull() else null,
            protectedPackages = protectedPackages,
            a2aPeerAllowed = peerAllowed,
            a2aPeerId = binding.a2aPeerId,
            explicitRedLine = explicitRedLine,
            extraTags = setOf("nexo_cli", request.namespace),
        )
        if (nested == null) return policy
        val args = request.args["args"] ?: request.args["params"] ?: request.args["parameters"]
            ?: request.positional.getOrNull(if (request.namespace == "control") 1 else 2).orEmpty()
        val details = cliResult { org.json.JSONObject(args) }.getOrNull()
        val nestedLine = io.github.zhh_lgtm.nexo.approval.HardRedLineDetector.detect(policy.copy(
            // A read-only transport descriptor says nothing about its nested action.
            risk = if (policy.risk == PolicyRisk.READ_ONLY) PolicyRisk.STANDARD_WRITE else policy.risk,
            actionName = nested, explicitRedLine = null, argumentsSummary = args,
            targetPackage = details?.optString("package")?.ifBlank { null } ?: policy.targetPackage,
            target = details?.optString("path")?.ifBlank { null } ?: policy.target,
            buttonOrControlLabel = details?.optString("label"),
        ))
        return policy.copy(explicitRedLine = nestedLine ?: explicitRedLine)
    }

    private fun isPrivateReadCommand(request: CliBridgeRequest, command: CliBridgeCommand): Boolean {
        if (command.dataSensitivity == DataSensitivity.PRIVATE_READ_ONLY) return true
        val tool = CliCommandBoundary.nested(request) ?: CliCommandBoundary.tool(request)
        val args = request.args["args"] ?: request.args["params"] ?: request.args["parameters"]
            ?: request.positional.getOrNull(if (request.namespace == "control") 1 else 2).orEmpty()
        return tool in privateTools || DataSensitivityClassifier.isPrivateReadOnly(tool, args)
    }

    private fun verifyTokenConstantTime(candidate: String?): CliTokenBinding? {
        if (candidate.isNullOrBlank()) return null
        val candidateBytes = candidate.toByteArray(Charsets.UTF_8)
        var matched: CliTokenBinding? = null
        tokenBindings.values.forEach { binding ->
            val expectedBytes = binding.token.toByteArray(Charsets.UTF_8)
            if (MessageDigest.isEqual(expectedBytes, candidateBytes)) {
                matched = binding
            }
        }
        return matched
    }

    private fun generateToken(): String {
        val bytes = ByteArray(32)
        random.nextBytes(bytes)
        return bytes.joinToString("") { "%02x".format(it.toInt() and 0xff) }
    }

    private fun extractBearerToken(header: String?): String? {
        if (header.isNullOrBlank()) return null
        if (!header.startsWith("Bearer ", ignoreCase = true)) return null
        return header.substring(7).trim().takeIf(String::isNotEmpty)
    }

    companion object {
        private val SOCIAL_SEND_BUS_TOOLS = setOf(
            "mail_send", "send_mail", "send_email", "send_message", "send_sms",
            "send_wechat", "send_qq", "send_telegram", "send_discord", "send_slack",
            "post_social", "publish_post", "reply_message", "post_comment",
        )

        private val privateTools = setOf(
            "mail_check_inbox", "search_contacts", "search_messages", "search_call_history",
            "search_notification_history", "read_notifications", "clipboard_get", "get_clipboard", "get_current_location",
        )
    }
}
