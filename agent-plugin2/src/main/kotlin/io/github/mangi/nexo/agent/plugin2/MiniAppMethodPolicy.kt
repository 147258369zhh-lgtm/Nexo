package io.github.mangi.nexo.agent.plugin2

import io.github.zhh_lgtm.nexo.approval.AgentPermissionMode
import io.github.zhh_lgtm.nexo.approval.PolicyEngine
import io.github.zhh_lgtm.nexo.kernel.api.DataSensitivity
import io.github.zhh_lgtm.nexo.kernel.api.EffectClass
import io.github.zhh_lgtm.nexo.kernel.api.PluginTrustTier
import io.github.zhh_lgtm.nexo.kernel.api.PolicyDecision
import io.github.zhh_lgtm.nexo.kernel.api.PolicyOrigin
import io.github.zhh_lgtm.nexo.kernel.api.PolicyRequest
import io.github.zhh_lgtm.nexo.kernel.api.PolicyRisk
import org.json.JSONObject

/** Shared by the host dispatch paths and the plugin capability broker. */
object MiniAppMethodPolicy {
    private val FORBIDDEN_HOST_PREFIXES = setOf(
        "root", "shell", "adb", "accessibility", "device", "gui", "hostdb", "system",
    )

    private val READ_METHODS = setOf(
        "storage.get", "storage.keys", "db.query", "db.schemaVersion",
        "fs.read", "fs.exists", "fs.list", "files.readBase64",
        "workspace.list", "workspace.readText", "workspace.readBinary",
        "artifact.list", "artifact.resolve",
        "models.list", "models.embed", "tools.list", "permissions.list", "permissions.check",
        "location.get", "media.pickImage", "clipboard.read", "app.info", "host.info",
    )

    private val LOCAL_SANDBOX_WRITE_METHODS = setOf(
        "storage.set", "storage.remove", "storage.clear",
        "db.execute", "db.transaction", "db.migrate",
        "fs.write", "fs.delete", "files.writeBase64",
    )

    private val HIGH_SENSITIVITY_CAPTURE_METHODS = setOf(
        "media.readLatestScreenshot",
        "screen.capture",
    )

    /** Methods that enforce their own dedicated single-call approval callbacks in the broker. */
    private val DEDICATED_APPROVAL_METHODS = setOf("network.getResource", "tools.invoke")

    private val PLUGIN2_PRIVATE_FILE_METHODS = setOf("fs.read", "fs.write", "fs.exists", "fs.list", "fs.delete")

    private val EXTERNAL_EGRESS_METHODS = setOf("network.fetch", "network.getResource", "bus.call", "tools.invoke", "share.send")
    private val PLUGIN2_MODEL_METHODS = setOf("models.list", "models.generate", "models.stream")

    fun isPrivateFileMethod(method: String): Boolean = method in PLUGIN2_PRIVATE_FILE_METHODS
    fun isLocalWrite(method: String): Boolean = method in LOCAL_SANDBOX_WRITE_METHODS
    fun isModelMethod(method: String): Boolean = method in PLUGIN2_MODEL_METHODS
    fun isExternalEgress(method: String): Boolean = method in EXTERNAL_EGRESS_METHODS

    fun needsHostPrompt(method: String, decision: PolicyDecision.AskUser): Boolean =
        decision.redLine != null || method !in DEDICATED_APPROVAL_METHODS

    fun isBrokerMethod(method: String): Boolean =
        method.startsWith("storage.") ||
            method.startsWith("db.") ||
            method in MiniAppStorageCommands.binaryMethods ||
            method == "network.getResource" ||
            method == "network.fetch" ||
            method.startsWith("models.") ||
            method.startsWith("speech.") ||
            method == "bus.call" ||
            method.startsWith("tools.") ||
            method.startsWith("permissions.") ||
            method.startsWith("workspace.") ||
            method.startsWith("artifact.") ||
            method == "location.get" ||
            method == "maps.open" ||
            method.startsWith("media.") ||
            method.startsWith("screen.") ||
            method.startsWith("clipboard.") ||
            method.startsWith("notifications.") ||
            method == "share.send" ||
            method == "app.info" ||
            isForbiddenHostMethod(method)

    fun resolveEffectiveCapability(
        permissions: MiniAppPermissionStore,
        record: Plugin2Record,
        method: String,
        params: JSONObject,
    ): String? {
        if (method == "share.send" && params.optString("path").trim().isNotEmpty()) {
            return MiniAppPermissions.WORKSPACE_TOOLS
        }
        if (method == "media.pickImage" &&
            !permissions.isDeclared(record, MiniAppPermissions.MEDIA_READ) &&
            permissions.isDeclared(record, MiniAppPermissions.FILES_IMPORT)
        ) {
            return MiniAppPermissions.FILES_IMPORT
        }
        return requiredCapabilityFor(method)
    }

    fun requiredCapabilityFor(method: String): String? = when {
        method in MiniAppStorageCommands.databaseMethods -> MiniAppPermissions.STORAGE
        method in PLUGIN2_PRIVATE_FILE_METHODS || method in MiniAppStorageCommands.binaryMethods ->
            MiniAppPermissions.FILES_PRIVATE
        method == "models.embed" -> MiniAppPermissions.MODELS_EMBED
        method in PLUGIN2_MODEL_METHODS -> MiniAppPermissions.MODELS_GENERATE
        method == "speech.asr" -> MiniAppPermissions.SPEECH_ASR
        method == "speech.tts" -> MiniAppPermissions.SPEECH_TTS
        method == "bus.call" -> MiniAppPermissions.BUS_CALL
        method == "network.fetch" -> MiniAppPermissions.NETWORK_FETCH
        method == "location.get" -> MiniAppPermissions.LOCATION
        method == "media.pickImage" || method == "media.readLatestScreenshot" -> MiniAppPermissions.MEDIA_READ
        method == "screen.capture" -> MiniAppPermissions.SCREEN_CAPTURE
        method == "clipboard.read" || method == "clipboard.write" -> MiniAppPermissions.CLIPBOARD
        method == "notifications.notify" -> MiniAppPermissions.NOTIFY
        method == "tools.list" || method == "tools.invoke" -> MiniAppPermissions.TOOLS_INVOKE
        method in MiniAppWorkspaceTools.METHODS -> MiniAppPermissions.WORKSPACE_TOOLS
        else -> null
    }

    fun isForbiddenHostMethod(method: String): Boolean =
        method.substringBefore('.').trim().lowercase() in FORBIDDEN_HOST_PREFIXES

    fun evaluate(
        pluginId: String,
        appName: String,
        method: String,
        capability: String?,
        params: JSONObject,
        permissionGranted: Boolean,
        permissionDeclared: Boolean,
        permissionMode: AgentPermissionMode,
        dataSensitivity: DataSensitivity = DataSensitivity.NORMAL,
        trustTier: PluginTrustTier = PluginTrustTier.THIRD_PARTY_IMPORTED,
        protectedPackages: Set<String> = emptySet(),
        runSessionGranted: Boolean = false,
    ): PolicyDecision {
        val busTarget = if (method == "bus.call") {
            params.optString("target").ifBlank { params.optString("tool") }.trim().takeIf(String::isNotEmpty)
        } else null
        val forbiddenHost = isForbiddenHostMethod(method) || (busTarget != null && isForbiddenHostMethod(busTarget))
        val deniedReason: String? = when {
            forbiddenHost -> "安全策略拦截：Mini App 禁止调用宿主底层能力"
            capability != null && !permissionGranted -> {
                val label = MiniAppPermissions.labelFor(capability)
                "应用尚未获得「$label」权限（$capability），请在应用详情页开启授权"
            }
            else -> null
        }
        val risk = classifyRisk(method)
        val effect = effectFor(risk)
        val effectiveParams = if (busTarget != null) (params.optJSONObject("args") ?: params) else params
        val url = effectiveParams.optString("url").ifBlank { params.optString("url") }.takeIf(String::isNotBlank)
        val request = PolicyRequest(
            origin = PolicyOrigin.PLUGIN_RUNTIME,
            actionName = busTarget ?: method.ifBlank { "plugin2.unknown" },
            risk = risk,
            effectClass = effect,
            dataSensitivity = dataSensitivity,
            actorLabel = "MiniApp 插件：$appName ($pluginId)",
            target = url ?: busTarget ?: capability ?: method,
            summary = if (busTarget != null) "MiniApp $appName 请求通过总线调用 $busTarget" else "MiniApp $appName 请求调用 $method",
            argumentsSummary = effectiveParams.toString(),
            targetPackage = extractPackage(effectiveParams) ?: extractPackage(params),
            buttonOrControlLabel = extractButtonLabel(effectiveParams) ?: extractButtonLabel(params),
            urlOrRecipient = url,
            protectedPackages = protectedPackages,
            isForbiddenPluginHost = forbiddenHost,
            pluginDeniedReason = deniedReason,
            pluginDeniedSettingsRoute = if (deniedReason != null) "plugin2/$pluginId" else null,
            runSessionGranted = runSessionGranted,
            learnableScope = false,
            extraTags = setOf("trust_tier:${trustTier.wireValue}"),
        )
        val rawDecision = PolicyEngine.evaluate(request, permissionMode)
        if (rawDecision is PolicyDecision.Deny) {
            val code = when {
                forbiddenHost -> "PLUGIN2_HOST_PRIVILEGE_DENIED"
                capability != null && !permissionGranted ->
                    if (permissionDeclared) "PLUGIN2_PERMISSION_NOT_GRANTED" else "PLUGIN2_PERMISSION_UNDECLARED"
                else -> rawDecision.reasonCode
            }
            return rawDecision.copy(reasonCode = code, settingsRoute = "plugin2/$pluginId")
        }
        return rawDecision
    }

    private fun extractPackage(params: JSONObject): String? =
        listOf("package", "packageName", "package_name", "app_package", "target_package")
            .firstNotNullOfOrNull { key -> params.optString(key).trim().takeIf(String::isNotEmpty) }

    private fun extractButtonLabel(params: JSONObject): String? =
        listOf("button", "button_label", "label", "control_label")
            .firstNotNullOfOrNull { key -> params.optString(key).trim().takeIf(String::isNotEmpty) }

    fun effectFor(risk: PolicyRisk): EffectClass = when (risk) {
        PolicyRisk.READ_ONLY -> EffectClass.READ
        PolicyRisk.STANDARD_WRITE -> EffectClass.REVERSIBLE_WRITE
        PolicyRisk.EXTERNAL_EGRESS -> EffectClass.EXTERNAL_SIDE_EFFECT
        PolicyRisk.HIGH_RISK_IRREVERSIBLE -> EffectClass.HIGH_RISK
    }

    fun classifyRisk(method: String): PolicyRisk = when {
        method in READ_METHODS -> PolicyRisk.READ_ONLY
        isExternalEgress(method) -> PolicyRisk.EXTERNAL_EGRESS
        method in HIGH_SENSITIVITY_CAPTURE_METHODS -> PolicyRisk.HIGH_RISK_IRREVERSIBLE
        else -> PolicyRisk.STANDARD_WRITE
    }
}
