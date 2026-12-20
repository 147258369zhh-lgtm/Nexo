package io.github.mangi.nexo.agent.cli

import io.github.zhh_lgtm.nexo.kernel.api.CliBridgeCommand
import io.github.zhh_lgtm.nexo.kernel.api.CliBridgeRequest
import io.github.zhh_lgtm.nexo.kernel.api.DataSensitivity
import io.github.zhh_lgtm.nexo.kernel.api.EffectClass
import io.github.zhh_lgtm.nexo.kernel.api.HardRedLine
import io.github.zhh_lgtm.nexo.kernel.api.PolicyOrigin
import io.github.zhh_lgtm.nexo.kernel.api.PolicyRequest
import io.github.zhh_lgtm.nexo.kernel.api.PolicyRisk
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.ConcurrentHashMap

internal data class CliTokenBinding(
    val token: String,
    val origin: PolicyOrigin,
    val runId: String? = null,
    val sessionKey: String? = null,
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

    fun issueScopedToken(
        origin: PolicyOrigin,
        runId: String? = null,
        sessionKey: String? = null,
        a2aPeerId: String? = null,
        a2aPeerAllowedTools: Set<String>? = null,
    ): String {
        val token = generateToken()
        tokenBindings[token] = CliTokenBinding(
            token = token,
            origin = origin,
            runId = runId,
            sessionKey = sessionKey,
            a2aPeerId = a2aPeerId,
            a2aPeerAllowedTools = a2aPeerAllowedTools,
        )
        return token
    }

    fun revokeToken(token: String) {
        if (token != defaultToken) {
            tokenBindings.remove(token)
        }
        privateDataTaintedTokens.remove(token)
    }

    fun authenticate(header: String?): CliTokenBinding? =
        verifyTokenConstantTime(extractBearerToken(header))

    fun recordSuccess(binding: CliTokenBinding, request: CliBridgeRequest, command: CliBridgeCommand) {
        if (!isPrivateReadCommand(request, command)) return
        privateDataTaintedTokens.add(binding.token)
        binding.runId?.takeIf(String::isNotBlank)?.let(privateDataTaintedRuns::add)
    }

    private suspend fun isA2aPeerAllowed(
        binding: CliTokenBinding,
        request: CliBridgeRequest,
        command: CliBridgeCommand,
    ): Boolean {
        if (request.origin != PolicyOrigin.A2A_REMOTE) return true
        if (command.effectClass == EffectClass.HIGH_RISK || command.effectClass == EffectClass.DESTRUCTIVE) {
            return false
        }
        val candidates = requiredA2aToolNames(request.namespace, request.action)
        val allowlist = binding.a2aPeerAllowedTools
        if (allowlist != null) {
            val matched = candidates.firstOrNull { it in allowlist } ?: return false
            val liveCheck = resolveLiveA2aGrant(binding.runId, matched)
            return liveCheck ?: true
        }
        val runId = binding.runId?.takeIf(String::isNotBlank) ?: return false
        for (candidate in candidates) {
            if (resolveLiveA2aGrant(runId, candidate) == true) return true
        }
        return false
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
        val isTainted = binding.token in privateDataTaintedTokens ||
            (binding.runId != null && binding.runId in privateDataTaintedRuns)
        val requestedSensitivity = request.args["sensitivity"]?.let(DataSensitivity::fromWireValue)
        val baseSensitivity = if (command.dataSensitivity == DataSensitivity.PRIVATE_READ_ONLY ||
            requestedSensitivity == DataSensitivity.PRIVATE_READ_ONLY
        ) DataSensitivity.PRIVATE_READ_ONLY else DataSensitivity.NORMAL
        val effectiveSensitivity = if (
            isTainted &&
            (command.effectClass == EffectClass.EXTERNAL_SIDE_EFFECT || command.policyRisk == PolicyRisk.EXTERNAL_EGRESS)
        ) {
            DataSensitivity.PRIVATE_READ_ONLY
        } else {
            baseSensitivity
        }
        val calledBusTool = if (request.namespace in setOf("bus", "mcp") && request.action == "call") {
            (request.args["tool"] ?: request.positional.getOrNull(1)).orEmpty().trim().lowercase()
        } else ""
        val explicitRedLine = if (calledBusTool in SOCIAL_SEND_BUS_TOOLS) {
            HardRedLine.UNSOLICITED_SOCIAL_MESSAGE
        } else {
            null
        }
        val peerAllowed = isA2aPeerAllowed(binding, request, command)
        return PolicyRequest(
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
            isUserSelectedLlmProvider = request.namespace in setOf("llm", "embed", "vision") && request.action in setOf("complete", "models", "text", "compute", "ocr", "ask"),
            explicitRedLine = explicitRedLine,
            extraTags = setOf("nexo_cli", request.namespace),
        )
    }

    private fun isPrivateReadCommand(request: CliBridgeRequest, command: CliBridgeCommand): Boolean {
        if (command.dataSensitivity == DataSensitivity.PRIVATE_READ_ONLY) return true
        if (request.namespace == "bus" && request.action == "call") {
            val tool = (request.args["tool"] ?: request.positional.getOrNull(1)).orEmpty().trim().lowercase()
            if (tool == "mail_check_inbox") return true
        }
        return false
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

        private fun requiredA2aToolNames(namespace: String, action: String): Set<String> {
            val ns = namespace.trim().lowercase()
            val act = action.trim().lowercase()
            val fullCli = "nexo_cli.$ns.$act"
            val mapped = when (ns) {
                "memory" -> setOf("memory_get", "memory_search")
                "browser" -> setOf("browser_use")
                "artifact" -> setOf("read_file", "list_directory")
                "capabilities" -> setOf("get_current_context", "device_status")
                "plugin" -> setOf("plugin")
                "notify" -> setOf("notify")
                "llm" -> setOf("llm", "llm_complete")
                "embed" -> setOf("embed", "local_embed")
                "speech" -> setOf("speech", "voice_synthesize", "speech_asr")
                "vision" -> setOf("vision", "vision_ocr", "vision_ask")
                "bus" -> setOf("bus", "connector_call")
                "mcp" -> setOf("mcp", "mcp_call")
                "device" -> setOf("device_status", "network_info")
                "clipboard" -> setOf("clipboard", "clipboard_get", "clipboard_set")
                "share" -> setOf("deliver_file", "share")
                "schedule" -> setOf("schedule_list", "list_schedules")
                "app" -> setOf("launch_app", "search_apps")
                "intent" -> setOf("open_uri")
                "web" -> setOf("web_search", "fetch_url")
                "note" -> setOf("search_notes", "read_note", "create_note")
                "calendar" -> setOf("list_calendars", "search_calendar", "read_calendar_event", "create_calendar_event")
                "knowledge" -> setOf("knowledge_search", "knowledge_read_section", "knowledge_table_query")
                "control" -> setOf("nexo_control")
                "workflow" -> setOf("plan_manage", "goal_manage")
                "automation" -> setOf("automation_manage")
                "personal" -> setOf("search_notification_history", "app_usage_summary", "search_contacts", "search_messages")
                "mail" -> setOf("mail_list_accounts", "mail_check_inbox")
                "drive" -> setOf("drive_status", "drive_list_folder")
                else -> setOf(ns, "${ns}_$act")
            }
            return mapped + fullCli
        }
    }
}
