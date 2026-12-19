package io.github.mangi.nexo.agent.control

import io.github.zhh_lgtm.nexo.approval.AgentPermissionMode
import io.github.zhh_lgtm.nexo.approval.PolicyEngine
import io.github.zhh_lgtm.nexo.kernel.api.DataSensitivity
import io.github.zhh_lgtm.nexo.kernel.api.EffectClass
import io.github.zhh_lgtm.nexo.kernel.api.PolicyDecision
import io.github.zhh_lgtm.nexo.kernel.api.PolicyOrigin
import io.github.zhh_lgtm.nexo.kernel.api.PolicyRequest
import io.github.zhh_lgtm.nexo.kernel.api.PolicyRisk
import io.github.zhh_lgtm.nexo.application.api.SettingsActorKind
import org.json.JSONObject

/**
 * Unifies `nexo_control` (`NexoAppControlRegistry`) and `connector_call` (`ConnectorTool`)
 * under the single [PolicyEngine] while preserving `PERMISSION_MODE_LOCAL_USER_ONLY`.
 */
object NexoControlPolicy {

    fun evaluateAppControl(
        info: NexoControlCapabilityInfo,
        parameters: JSONObject,
        permissionMode: AgentPermissionMode,
        settingsOrigin: SettingsControlOrigin? = null,
        hasActiveAgentController: Boolean,
        dataSensitivity: DataSensitivity = DataSensitivity.NORMAL,
        explicitUserIntentText: String = "",
        runSessionGranted: Boolean = false,
        protectedPackages: Set<String> = emptySet(),
    ): PolicyDecision {
        val isSelfPermissionElevation = info.id == "settings.agent_permission" &&
            (settingsOrigin?.actor != SettingsActorKind.LOCAL_USER || hasActiveAgentController)
        val policyOrigin = when (settingsOrigin?.actor) {
            SettingsActorKind.REMOTE_AGENT -> PolicyOrigin.A2A_REMOTE
            else -> PolicyOrigin.LOCAL_USER
        }
        val risk = when (info.danger) {
            NexoControlDanger.SAFE -> PolicyRisk.READ_ONLY
            NexoControlDanger.WRITE -> PolicyRisk.STANDARD_WRITE
            NexoControlDanger.CONFIRM -> PolicyRisk.HIGH_RISK_IRREVERSIBLE
        }
        val effect = when (info.danger) {
            NexoControlDanger.SAFE -> EffectClass.READ
            NexoControlDanger.WRITE -> EffectClass.REVERSIBLE_WRITE
            NexoControlDanger.CONFIRM -> EffectClass.HIGH_RISK
        }
        val request = PolicyRequest(
            origin = policyOrigin,
            actionName = info.id,
            risk = risk,
            effectClass = effect,
            dataSensitivity = dataSensitivity,
            actorLabel = if (policyOrigin == PolicyOrigin.A2A_REMOTE) "远端 A2A 对等体" else "本地应用控制",
            target = info.id,
            summary = info.title.ifBlank { info.id },
            argumentsSummary = parameters.toString(),
            targetPackage = extractPackage(parameters),
            buttonOrControlLabel = extractButtonLabel(parameters),
            protectedPackages = protectedPackages,
            explicitUserIntentText = explicitUserIntentText,
            isSelfPermissionElevation = isSelfPermissionElevation,
            a2aPeerAllowed = !(info.id.startsWith("settings.") &&
                settingsOrigin?.actor == SettingsActorKind.REMOTE_AGENT &&
                settingsOrigin.grantId == null),
            runSessionGranted = runSessionGranted,
            learnableScope = false,
        )
        return PolicyEngine.evaluate(request, permissionMode)
    }

    fun evaluateConnector(
        protocol: String,
        capabilityId: String,
        rawArguments: JSONObject,
        permissionMode: AgentPermissionMode,
        origin: PolicyOrigin = PolicyOrigin.LOCAL_USER,
        dataSensitivity: DataSensitivity = DataSensitivity.NORMAL,
        explicitUserIntentText: String = "",
        runSessionGranted: Boolean = false,
        a2aPeerAllowed: Boolean = true,
        protectedPackages: Set<String> = emptySet(),
    ): PolicyDecision {
        val isReadOnly = protocol in READ_ONLY_CONNECTOR_PROTOCOLS || capabilityId in READ_ONLY_CONNECTOR_CAPABILITIES
        val risk = when {
            isReadOnly -> PolicyRisk.READ_ONLY
            protocol in EXTERNAL_CONNECTOR_PROTOCOLS -> PolicyRisk.EXTERNAL_EGRESS
            else -> PolicyRisk.HIGH_RISK_IRREVERSIBLE
        }
        val effect = when (risk) {
            PolicyRisk.READ_ONLY -> EffectClass.READ
            PolicyRisk.EXTERNAL_EGRESS -> EffectClass.EXTERNAL_SIDE_EFFECT
            else -> EffectClass.HIGH_RISK
        }
        val endpoint = rawArguments.optString("endpoint").ifBlank { rawArguments.optString("socket_path") }
        val request = PolicyRequest(
            origin = origin,
            actionName = "connector_call",
            risk = risk,
            effectClass = effect,
            dataSensitivity = dataSensitivity,
            actorLabel = if (origin == PolicyOrigin.A2A_REMOTE) "远端 A2A 对等体" else "连接器调用（$protocol）",
            target = endpoint.ifBlank { "$protocol:$capabilityId" },
            summary = "通过 $protocol 执行 $capabilityId",
            argumentsSummary = rawArguments.toString(),
            targetPackage = extractPackage(rawArguments),
            buttonOrControlLabel = extractButtonLabel(rawArguments),
            urlOrRecipient = endpoint.takeIf(String::isNotBlank),
            protectedPackages = protectedPackages,
            explicitUserIntentText = explicitUserIntentText,
            a2aPeerAllowed = a2aPeerAllowed,
            runSessionGranted = runSessionGranted,
            learnableScope = false,
        )
        return PolicyEngine.evaluate(request, permissionMode)
    }

    private fun extractPackage(parameters: JSONObject): String? =
        listOf("package", "packageName", "package_name", "app_package")
            .firstNotNullOfOrNull { key -> parameters.optString(key).trim().takeIf { it.isNotEmpty() } }

    private fun extractButtonLabel(parameters: JSONObject): String? =
        listOf("button", "button_label", "label", "control_label")
            .firstNotNullOfOrNull { key -> parameters.optString(key).trim().takeIf { it.isNotEmpty() } }

    private val READ_ONLY_CONNECTOR_PROTOCOLS = setOf("mediastore", "sqlite", "package", "content_provider", "saf", "sse")
    private val READ_ONLY_CONNECTOR_CAPABILITIES = setOf("package_info", "query_uri", "read_uri", "query", "listen")
    fun isExternalConnector(protocol: String): Boolean = protocol in EXTERNAL_CONNECTOR_PROTOCOLS

    private val EXTERNAL_CONNECTOR_PROTOCOLS = setOf("rest", "websocket", "jsonrpc", "graphql")
}
